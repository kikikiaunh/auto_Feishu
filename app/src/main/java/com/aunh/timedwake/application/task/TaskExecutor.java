package com.aunh.timedwake.application.task;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.task.TaskRun;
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
    private TaskPlan plan;
    private TaskStep step;
    private boolean launchPageSeen;
    private boolean suspended;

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

    public void scheduleWakeup(Runnable show, Runnable retry, Runnable expired) {
        scheduleExpiry(expired);
        if (context.status() != TaskContext.Status.PENDING) {
            return;
        }
        // 全屏通知可能已在延迟期间打开中介页。两个启动入口都以实际绑定结果为准。
        lifecycle.postDelayed(() -> {
            if (!launchPageSeen && context.status() == TaskContext.Status.PENDING) {
                show.run();
            }
        }, 400);
        lifecycle.postDelayed(() -> {
            if (!launchPageSeen && context.status() == TaskContext.Status.PENDING) {
                retry.run();
            }
        }, 2500);
    }

    /** 无论步骤多早结束，都保留从出队开始计算的完整停留时间。 */
    public void scheduleExpiry(Runnable expired) {
        onExpiry = expired;
        lifecycle.postAtTime(() -> {
            timeout();
            stopEarly();
        }, context.expiresAtUptimeMs);
        if (context.status() == TaskContext.Status.RUNNING) {
            startPlan(null);
        } else if (context.status() == TaskContext.Status.PENDING) {
            work.postDelayed(deadline, 20000);
        }
    }

    /** 两种启动途径可能同时到达，但仅当前实例的第一个中介页可以启动业务。 */
    public boolean accepts(String executionId) {
        return current == this && context.executionId.equals(executionId)
                && context.status() == TaskContext.Status.PENDING;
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
        if (!request.run.matches() || SystemClock.uptimeMillis() >= context.expiresAtUptimeMs) {
            finish(TaskResult.CANCELLED);
            return;
        }
        suspended = false;
        try {
            plan = new TaskPlan(app, page, request, windows, work);
            advance();
        } catch (RuntimeException e) {
            LogBuffer.e("STAGE=TASK_PLAN_FAIL id=" + context.taskId, e);
            finish(TaskResult.failed("STEP_START_FAILED"));
        }
    }

    private void timeout() {
        if (context.status() != TaskContext.Status.PENDING && context.status() != TaskContext.Status.RUNNING) {
            return;
        }
        if (suspended) {
            finish(TaskResult.failed("DISCONNECTED"));
        } else if (plan == null) {
            finish(TaskResult.failed("LAUNCH_PAGE_FAILED"));
        } else {
            String reason = plan.timeoutReason();
            TaskResult result = "TIMEOUT".equals(reason) ? TaskResult.TIMEOUT : TaskResult.failed(reason);
            // 步骤超时允许计划处理已验证身份的考勤失败。整轮到期绝不推进下一个身份。
            if (step != null && SystemClock.uptimeMillis() < context.expiresAtUptimeMs) {
                complete(step, result);
            } else {
                finish(result);
            }
        }
    }

    private void advance() {
        step = plan.next();
        if (step == null) {
            finish(plan.result());
            return;
        }
        TaskStep owner = step;
        work.postDelayed(deadline, 20000);
        // 每个回调都绑定本轮和当前步骤，后台线程、迟到手势以及重复通知都不能越过所属步骤。
        try {
            owner.start(context, result -> work.post(() -> complete(owner, result)));
        } catch (RuntimeException e) {
            LogBuffer.e("STAGE=STEP_START_FAIL step=" + owner.name(), e);
            finish(TaskResult.failed("STEP_START_FAILED"));
        }
    }

    private void complete(TaskStep owner, TaskResult result) {
        if (current != this || step != owner || context.status() != TaskContext.Status.RUNNING) {
            return;
        }
        result = plan.afterStep(owner, result);
        if (result.status != TaskContext.Status.SUCCESS && result.status != TaskContext.Status.SKIPPED) {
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
                reason = request.run.failure(reason);
            }
            if (!request.run.mark(terminal)) {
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
        LogBuffer.i("STAGE=TASK_END id=" + context.taskId + " status=" + status + " reason=" + reason + stage);
        clearSteps();
    }

    private void clearSteps() {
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

    /** 仅本轮可以交还前台资源。到期和主动停止共用一次性回调。 */
    public void stopEarly() {
        if (current != this || onExpiry == null) {
            return;
        }
        Runnable expired = onExpiry;
        finish(TaskResult.CANCELLED);
        request.run.release();
        close();
        expired.run();
    }

    public void close() {
        onExpiry = null;
        lifecycle.removeCallbacksAndMessages(null);
        // 服务被销毁并不代表用户主动取消。中断时保留持久化阶段，交给下一次恢复入口。
        clearSteps();
        if (current == this) {
            current = null;
        }
    }
}
