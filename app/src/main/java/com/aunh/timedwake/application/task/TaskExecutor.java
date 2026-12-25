package com.aunh.timedwake.application.task;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.task.TaskRun;
import com.aunh.timedwake.feature.feishu.account.FeishuAccountManager;
import com.aunh.timedwake.platform.accessibility.WindowAccess;
import com.aunh.timedwake.platform.notification.TaskAlerts;

/** 主线程只允许一个执行实例占用前台。业务终态与轮次结束分别清理。 */
public final class TaskExecutor {
    private static TaskExecutor current;
    private static WindowAccess windows;

    private final Context app;
    private final TaskRequest request;
    private final TaskContext context;
    private final Handler lifecycle = new Handler(Looper.getMainLooper());
    private final Handler work = new Handler(Looper.getMainLooper());
    private final Runnable deadline = this::timeout;
    private Runnable onExpiry;
    private Runnable onStay;
    private TaskPlan plan;
    private TaskStep step;
    private boolean launchPageSeen;
    private boolean suspended;
    // 仅保存本轮弹窗实例和时间，不跨事件保存节点。单步与 Handler 使用相同的 uptime 时钟。
    private int usbWindowId = -1;
    private boolean feishuAnrObserved;
    private long usbBlockedAt;
    private long stepDeadlineAt;

    private TaskExecutor(Context app, TaskRequest request) {
        this.app = app.getApplicationContext();
        this.request = request;
        context = new TaskContext(request);
        // 业务已结束但尚未交接时进程被回收，只延续剩余停留，不再唤起目标应用。
        if (request.run.terminal()) {
            context.setStatus(request.run.phase() == TaskRun.Phase.SUCCESS ? TaskContext.Status.SUCCESS : TaskContext.Status.FAILED);
        } else if (request.resuming && windows != null && windows.root(request.targetPackage) != null) {
            // 进程恢复时若目标仍在前台，直接检查该页，避免再次启动导致假勤页或身份侧栏丢失。
            context.setStatus(TaskContext.Status.RUNNING);
        }
    }

    public static TaskExecutor begin(Context app, TaskRequest request) {
        if (current != null) {
            throw new IllegalStateException("The active execution still owns the foreground");
        }
        current = new TaskExecutor(app, request);
        return current;
    }

    public static TaskExecutor current() {
        return current;
    }

    public static TaskContext runningTask() {
        return current == null ? null : current.context;
    }

    public TaskContext context() {
        return context;
    }

    public void scheduleWakeup(Runnable show, Runnable retry, Runnable staying, Runnable expired) {
        onStay = staying;
        scheduleExpiry(expired);
        if (context.status() != TaskContext.Status.PENDING) {
            return;
        }
        // 全屏通知可能已在延迟期间打开中介页。两个启动入口都以实际绑定结果为准。
        lifecycle.postDelayed(() -> {
            if (!launchPageSeen && context.status() == TaskContext.Status.PENDING && context.remainingMs() > 0) {
                show.run();
            }
        }, 400);
        lifecycle.postDelayed(() -> {
            if (!launchPageSeen && context.status() == TaskContext.Status.PENDING && context.remainingMs() > 0) {
                retry.run();
            }
        }, 2500);
    }

    /** 首次执行、业务中断和已完成停留共用调度入口，恢复停留时绝不启动业务。 */
    public void scheduleExpiry(Runnable expired) {
        onExpiry = expired;
        if (context.staying()) {
            lifecycle.postDelayed(this::handoff, context.remainingMs());
            return;
        }
        // 生命周期计时独立于工作步骤；无障碍断开时清除工作回调也不能延长执行上限。
        lifecycle.postDelayed(this::timeout, context.remainingMs());
        if (context.status() == TaskContext.Status.RUNNING) {
            startPlan(null);
        } else if (context.status() == TaskContext.Status.PENDING) {
            stepDeadlineAt = SystemClock.uptimeMillis() + 20000;
            work.postAtTime(deadline, stepDeadlineAt);
            // 任务启动前弹窗可能已经存在，此时不会再收到它首次显示的通知。
            onWindowChanged(null);
        }
    }

    /** 两种启动途径可能同时到达，但仅当前实例的第一个中介页可以启动业务。 */
    public boolean accepts(String executionId) {
        return current == this && context.executionId.equals(executionId)
                && context.status() == TaskContext.Status.PENDING && context.remainingMs() > 0;
    }

    public void onLaunchPage() {
        launchPageSeen = true;
    }

    public void launchFailed() {
        finish(TaskResult.failed("LAUNCH_PAGE_FAILED"));
    }

    public boolean launch(Activity activity) {
        // 中介页绑定时已校验外部 ID，延迟启动时只需确认实例仍持有前台且尚未启动。
        if (current != this || context.status() != TaskContext.Status.PENDING) {
            return false;
        }
        work.removeCallbacks(deadline);
        context.setStatus(TaskContext.Status.RUNNING);
        startPlan(activity);
        return true;
    }

    private void startPlan(Activity page) {
        if (!request.run.matches()) {
            finish(TaskResult.CANCELLED);
            return;
        }
        if (context.remainingMs() == 0) {
            finish(TaskResult.TIMEOUT);
            return;
        }
        suspended = false;
        try {
            plan = new TaskPlan(app, page, request, context, windows, work);
            advance();
        } catch (RuntimeException e) {
            LogBuffer.e("STAGE=TASK_PLAN_FAIL id=" + context.taskId, e);
            finish(TaskResult.failed("STEP_START_FAILED"));
        }
    }

    private void timeout() {
        long timeoutAtMs = SystemClock.uptimeMillis();
        if (context.status() != TaskContext.Status.PENDING && context.status() != TaskContext.Status.RUNNING) {
            return;
        }
        if (suspended) {
            finish(TaskResult.failed("DISCONNECTED"));
        } else if (usbWindowId >= 0) {
            // 已点击的窗口可能早已消失。只有当前仍然看到同一个 USB 选择框，才能报告持续遮挡。
            String reason = "FEISHU_WINDOW_UNAVAILABLE";
            if (windows != null) {
                reason = windows.usbWaitReason(usbWindowId, request.targetPackage);
            }
            if (feishuAnrObserved && "FEISHU_WINDOW_UNAVAILABLE".equals(reason)) {
                reason = "FEISHU_ANR";
            }
            LogBuffer.i("STAGE=USB_WAIT_TIMEOUT window=" + usbWindowId + " reason=" + reason + " phase=" + request.run.phase());
            finish(TaskResult.failed(reason));
        } else if (context.remainingMs() == 0) {
            // 整轮上限优先于单步超时，不能在到期时转入下一账号或完成后停留。
            finish(TaskResult.TIMEOUT);
        } else if (plan == null) {
            finish(TaskResult.failed("LAUNCH_PAGE_FAILED"));
        } else {
            // 仅比较普通单步的实际回调时间与当前截止时间，USB 暂停和整轮到期由前面的分支处理。
            if (step != null && FeishuAccountManager.PACKAGE.equals(request.targetPackage)) {
                LogBuffer.i("STAGE=FEISHU_TIMEOUT_TIMING step=" + step.name() + " deadlineMs=" + stepDeadlineAt
                        + " callbackMs=" + timeoutAtMs + " lateMs=" + (timeoutAtMs - stepDeadlineAt));
            }
            String reason = plan.timeoutReason();
            TaskResult result = "TIMEOUT".equals(reason) ? TaskResult.TIMEOUT : TaskResult.failed(reason);
            // 单步超时仍允许计划记录已验证身份的考勤失败并继续。
            if (step != null) {
                complete(step, result);
            } else {
                finish(result);
            }
        }
    }

    private void advance() {
        if (context.remainingMs() == 0) {
            finish(TaskResult.TIMEOUT);
            return;
        }
        step = plan.next();
        if (step == null) {
            finish(plan.result());
            return;
        }
        TaskStep owner = step;
        stepDeadlineAt = SystemClock.uptimeMillis() + 20000;
        // 定时步骤可能在遮挡期间完成。新步骤不能重置同一段遮挡的截止时刻。
        work.postAtTime(deadline, usbWindowId < 0 ? stepDeadlineAt : usbBlockedAt + 20000);
        // 每个回调都绑定本轮和当前步骤，后台线程、迟到手势以及重复通知都不能越过所属步骤。
        try {
            owner.start(context, result -> {
                // 窗口读取可能跨过单步截止点。主线程交出结果后，不能让已排队的旧超时抢在结果前结算。
                // 失效步骤不得撤销新步骤的计时；USB 遮挡上限和独立的整轮到期回调仍然有效。
                if (Looper.myLooper() == work.getLooper() && current == this && step == owner && usbWindowId < 0) {
                    work.removeCallbacks(deadline);
                }
                work.post(() -> complete(owner, result));
            });
            // 覆盖中介页交接、重连重建和窗口先于步骤出现的情况。
            if (FeishuAccountManager.PACKAGE.equals(request.targetPackage)) {
                onWindowChanged(null);
            }
        } catch (RuntimeException e) {
            LogBuffer.e("STAGE=STEP_START_FAIL step=" + owner.name(), e);
            finish(TaskResult.failed("STEP_START_FAILED"));
        }
    }

    private void complete(TaskStep owner, TaskResult result) {
        if (current != this || step != owner || context.status() != TaskContext.Status.RUNNING) {
            return;
        }
        if (context.remainingMs() == 0) {
            finish(TaskResult.TIMEOUT);
            return;
        }
        result = plan.afterStep(owner, result);
        if (result.status != TaskContext.Status.SUCCESS) {
            finish(result);
            return;
        }
        work.removeCallbacks(deadline);
        // 步骤成功或考勤超时后继续下一项时在此释放。终止整轮时由 clearSteps 释放。
        owner.cancel();
        step = null;
        advance();
    }

    public static void connect(WindowAccess access) {
        windows = access;
        if (current != null && current.suspended) {
            // 重连后重新读取前台窗口，无需持有旧 Activity 或再发一次启动请求。
            current.startPlan(null);
        }
    }

    public static void disconnect(WindowAccess access) {
        if (windows != access || access == null) {
            return;
        }
        windows = null;
        interrupt();
    }

    public static void interrupt() {
        if (current != null && !current.suspended && current.context.status() == TaskContext.Status.RUNNING) {
            // 中断通知本身不能证明服务已关闭。清除旧操作，保留本轮原有的到期回调。
            current.suspended = true;
            current.clearSteps();
            LogBuffer.i("STAGE=TASK_WAIT_CONNECTION id=" + current.context.taskId);
        }
    }

    public static void onWindowChanged(CharSequence packageName) {
        if (current != null && current.suspended && windows != null && packageName != null
                && current.request.targetPackage.contentEquals(packageName)) {
            // 仍然绑定时，只有目标窗口的新事件才能恢复。真正解绑则必须等待 connect。
            current.startPlan(null);
            return;
        }
        TaskExecutor active = current;
        if (active != null && windows != null && !active.suspended && FeishuAccountManager.PACKAGE.equals(active.request.targetPackage)
                && (active.context.status() == TaskContext.Status.PENDING || active.context.status() == TaskContext.Status.RUNNING)
                && (packageName == null || "com.android.systemui".contentEquals(packageName) || active.usbWindowId >= 0)) {
            if (active.context.remainingMs() == 0 || !active.request.run.matches()) {
                return;
            }
            // 即使未命中弹窗也会读取活动窗口。将这次检查与后续业务步骤自己读取根节点的耗时分开。
            String checkedStep = active.step == null ? "PENDING" : active.step.name();
            long usbStartedMs = SystemClock.uptimeMillis();
            long dialogMs = -1;
            try {
                int id = windows.dismissUsbDialog(active.usbWindowId, active.request.targetPackage);
                dialogMs = SystemClock.uptimeMillis() - usbStartedMs;
                if (id >= 0) {
                    if (id != active.usbWindowId) {
                        active.feishuAnrObserved = false;
                    }
                    if (active.usbWindowId < 0) {
                        // 仅首次命中暂停原步骤。重复事件、同一段遮挡内更换弹窗均不续期。
                        active.usbBlockedAt = SystemClock.uptimeMillis();
                        active.work.removeCallbacks(active.deadline);
                        active.work.postAtTime(active.deadline, active.usbBlockedAt + 20000);
                    }
                    active.usbWindowId = id;
                }
                if (active.usbWindowId >= 0) {
                    // 弹窗消失和目标获焦可能分属两次事件，中间的空窗口不能解除阻塞。
                    boolean blocked = id >= 0;
                    if (active.plan != null) {
                        active.plan.setUsbBlocked(blocked);
                    }
                    if (blocked) {
                        // 系统可能在我们的等待期限之前关闭无响应窗口。仅记住本次遮挡期间明确出现的证据。
                        if (!active.feishuAnrObserved && (packageName == null || "android".contentEquals(packageName))) {
                            active.feishuAnrObserved = "FEISHU_ANR".equals(windows.usbWaitReason(id, active.request.targetPackage));
                        }
                        return;
                    }
                    long now = SystemClock.uptimeMillis();
                    long remaining = Math.min(20000L, Math.max(0L, active.stepDeadlineAt - active.usbBlockedAt));
                    active.stepDeadlineAt = now + remaining;
                    active.work.removeCallbacks(active.deadline);
                    active.work.postAtTime(active.deadline, active.stepDeadlineAt);
                    LogBuffer.i("STAGE=USB_DIALOG_CLEARED blockedMs=" + (now - active.usbBlockedAt) + " remainingMs=" + remaining);
                    active.usbWindowId = -1;
                    active.feishuAnrObserved = false;
                    packageName = active.request.targetPackage;
                } else if (packageName == null) {
                    packageName = active.request.targetPackage;
                }
            } catch (RuntimeException e) {
                LogBuffer.e("STAGE=USB_WINDOW_CHECK_FAILED", e);
                active.finish(TaskResult.failed("WINDOW_OPERATION_FAILED"));
                return;
            } finally {
                // 总时长含弹窗识别及已有的焦点恢复处理，不把两次窗口事件之间的等待计入本次检查。
                long elapsedMs = SystemClock.uptimeMillis() - usbStartedMs;
                LogBuffer.i("STAGE=FEISHU_USB_TIMING step=" + checkedStep + " startMs=" + usbStartedMs
                        + " dialogMs=" + dialogMs + " elapsedMs=" + elapsedMs);
            }
        }
        if (current != null && current.step != null) {
            current.step.onWindowChanged(packageName);
        }
    }

    private void finish(TaskResult result) {
        if (context.status() != TaskContext.Status.PENDING && context.status() != TaskContext.Status.RUNNING) {
            return;
        }
        suspended = false;
        TaskContext.Status status = result.status;
        String reason = result.reason;
        int stayMinutes = 0;
        // 写入终态会改变阶段，先保存回切信息，供通知和结束日志共同使用。
        String restorePhase = request.run.restoring() ? request.run.phase().name() : null;
        // 任务被编辑、停用或删除时，旧轮次已失效，不能用旧终态覆盖新配置。
        if (!request.run.matches()) {
            status = TaskContext.Status.CANCELLED;
            reason = TaskResult.CANCELLED.reason;
        } else {
            TaskRun.Phase terminal = TaskRun.Phase.FAILED;
            if (status == TaskContext.Status.SUCCESS) {
                terminal = TaskRun.Phase.SUCCESS;
            } else if (status == TaskContext.Status.CANCELLED) {
                terminal = TaskRun.Phase.CANCELLED;
            } else {
                // 保留存储错误的优先级。USB 超时时也要告知用户哪项操作已经发出、不能重复执行。
                String failure = request.run.failure(reason);
                boolean windowFailure = "USB_BLOCKED".equals(reason) || "FEISHU_WINDOW_UNAVAILABLE".equals(reason) || "FEISHU_ANR".equals(reason);
                if (windowFailure && ("PUNCH_SENT".equals(failure) || "SWITCH_SENT".equals(failure))) {
                    reason = reason + "_" + failure;
                } else {
                    reason = failure;
                }
            }
            // 只有业务成功或全员处理完且原始身份已核实的部分失败，才开始独立停留。
            if (status == TaskContext.Status.SUCCESS
                    || ("ACCOUNT_PARTIAL".equals(reason) && request.run.phase() == TaskRun.Phase.RESTORED)) {
                stayMinutes = context.stayMinutes;
            }
            if (!request.run.finish(terminal, stayMinutes)) {
                stayMinutes = 0;
                status = TaskContext.Status.FAILED;
                reason = "STORAGE";
            }
        }
        context.setStatus(status);
        if (status == TaskContext.Status.FAILED || status == TaskContext.Status.TIMEOUT) {
            boolean accountProblem = "IDENTITY".equals(reason) || "ACCOUNT_RECOVERY".equals(reason)
                    || "PROBE_EXHAUSTED".equals(reason) || "ACCOUNT_LIST".equals(reason);
            int accountNumber = plan != null && (accountProblem || request.run.verifiedAccount()) ? plan.accountNumber() : 0;
            TaskAlerts.show(app, context.taskId, context.scheduledAt, reason, accountNumber, restorePhase);
        }
        String stage = step == null ? "" : " step=" + step.name();
        if (restorePhase != null) {
            stage += " restorePhase=" + restorePhase;
        }
        LogBuffer.i("STAGE=TASK_END id=" + context.taskId + " status=" + status + " reason=" + reason + stage + " stayMinutes=" + stayMinutes);
        clearSteps();
        // 业务结束后撤销执行上限和残留的启动回调，以免五分钟到期时截断后续停留。
        lifecycle.removeCallbacksAndMessages(null);
        if (stayMinutes > 0) {
            context.beginStay();
            long remaining = context.remainingMs();
            if (remaining > 0) {
                lifecycle.postDelayed(this::handoff, remaining);
                if (onStay != null) {
                    onStay.run();
                }
                return;
            }
        }
        // 交接放到本次调用返回后，避免同步恢复时递归启动队首。
        lifecycle.post(this::handoff);
    }

    private void clearSteps() {
        // 暂时解绑时保留本轮已经处理的窗口，重连不能再次点击仍显示的同一遮罩。
        if (!suspended) {
            usbWindowId = -1;
        }
        if (step != null) {
            step.cancel();
            step = null;
        }
        if (plan != null) {
            plan.close();
            plan = null;
        }
        work.removeCallbacksAndMessages(null);
    }

    /** 执行中手动停止记为取消，停留中手动结束保留已经写入的业务结果。 */
    public void stopEarly() {
        if (current != this || onExpiry == null) {
            return;
        }
        finish(TaskResult.CANCELLED);
        handoff();
    }

    /** 停留到期、立即结束和手动结束只交还一次前台资源。 */
    private void handoff() {
        if (current != this || onExpiry == null) {
            return;
        }
        Runnable expired = onExpiry;
        request.run.release();
        close();
        expired.run();
    }

    public void close() {
        onExpiry = null;
        onStay = null;
        lifecycle.removeCallbacksAndMessages(null);
        // 服务被销毁并不代表用户主动取消。中断时保留持久化阶段，交给下一次恢复入口。
        clearSteps();
        if (current == this) {
            current = null;
        }
    }
}
