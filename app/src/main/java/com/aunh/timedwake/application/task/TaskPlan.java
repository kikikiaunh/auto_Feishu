package com.aunh.timedwake.application.task;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;

import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.data.task.TaskRun;
import com.aunh.timedwake.feature.feishu.FeishuStatus;
import com.aunh.timedwake.feature.feishu.account.FeishuAccountManager;
import com.aunh.timedwake.feature.feishu.attendance.AttendanceTaskManager;
import com.aunh.timedwake.feature.feishu.attendance.FeishuAttendance;
import com.aunh.timedwake.feature.launcher.AppLauncher;
import com.aunh.timedwake.platform.accessibility.AppNavigator;
import com.aunh.timedwake.platform.accessibility.WindowAccess;
import com.aunh.timedwake.platform.notification.TaskAlerts;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;

/** 组装本轮功能和顺序，具体页面操作仍由各业务模块负责。 */
final class TaskPlan {
    private final ArrayDeque<TaskStep> steps = new ArrayDeque<>();
    private final WindowAccess windows;
    private final Handler handler;
    private final String pkg;
    private final Context app;
    private final boolean switching;
    private final List<Config.FeishuIdentity> identities;
    private final List<Config.FeishuIdentity> remaining = new ArrayList<>();
    private final boolean legacy;
    private FeishuAccountManager accounts;
    private AttendanceTaskManager attendance;
    private String stopReason;
    private WindowStep listening;
    private final TaskRun run;
    private final TaskContext context;
    private String problem;
    private boolean seenWindow;
    private boolean usbBlocked;

    TaskPlan(Context app, Activity activity, TaskRequest request, TaskContext context, WindowAccess windows, Handler handler) {
        this.app = app;
        this.context = context;
        run = request.run;
        this.windows = windows;
        this.handler = handler;
        pkg = request.targetPackage;
        switching = FeishuAccountManager.PACKAGE.equals(pkg) && Config.feishuSwitchEnabled(app);
        legacy = switching && Config.legacySwitch(app);
        if (legacy) {
            // 旧版只保存一个目标。把当前身份和切换后的身份分别记进本轮，不改写用户的旧配置。
            identities = Arrays.asList(new Config.FeishuIdentity("legacy-current", "", ""),
                    new Config.FeishuIdentity("legacy-target", Config.feishuAccount(app), ""));
        } else {
            identities = switching ? Config.identities(app) : Collections.emptyList();
        }
        if (switching) {
            context.accountTotal = identities.size();
            // 只按已经落盘的本轮起点恢复额外进度，不能给升级前已换号的轮次补做一次业务。
            if (!legacy && (TaskRun.ORIGINAL_ACCOUNT_ID.equals(run.accountId()) || run.accountDone(TaskRun.ORIGINAL_ACCOUNT_ID, null))) {
                context.accountTotal++;
            }
            // 恢复时按已写入结果的配置 ID 排除，不假设列表前几项已经处理完。
            for (Config.FeishuIdentity item : identities) {
                if (!run.accountDone(item.id, null)) {
                    remaining.add(item);
                }
            }
            // 中断后待回切或待回读仍需要飞书窗口。已核实回切的轮次只汇总，不再打开飞书。
            if (run.phase() != TaskRun.Phase.RESTORED && (!remaining.isEmpty() || run.restoring())) {
                steps.add(new LaunchStep(activity));
            }
            return;
        }
        // 单账号已核实打卡但总结果尚未提交时，只收尾，避免恢复时再次启动飞书。
        if (run.phase() == TaskRun.Phase.PUNCH_DONE) {
            return;
        }
        // 未开启切换时只处理当前身份。是否考勤统一由总开关和任务班次决定。
        steps.add(new LaunchStep(activity));
        attendance = AttendanceTaskManager.forTask(app, run);
        if (windows == null || attendance == null) {
            return;
        }
        accounts = new FeishuAccountManager(windows, handler, this::signal, false, run, null);
        steps.add(new WindowStep("ATTENDANCE", this::punch));
    }

    private AppNavigator.Result punch(AccessibilityNodeInfo root) {
        // 仅打开假勤不进入主动打卡阶段，重连时仍按已确认的身份复核。
        if (!attendance.openOnly() && (run.phase() == TaskRun.Phase.LAUNCHING || run.phase() == TaskRun.Phase.ACCOUNT_CONFIRMED)) {
            if (!run.mark(TaskRun.Phase.ATTENDANCE)) {
                problem = "STORAGE";
                return AppNavigator.Result.REJECTED;
            }
        }
        attendance.open();
        AppNavigator.Result result = attendance.advance(root, windows, handler, this::signal);
        problem = attendance.punchProblem();
        return result;
    }

    String timeoutReason() {
        if (switching && listening != null) {
            // 保留原有超时归因，补充超时时是否已有起始身份、业务身份以及最近一次可用的判断。
            LogBuffer.i("STAGE=FEISHU_ACCOUNT_TIMEOUT id=" + run.id + " step=" + listening.name() + " phase=" + run.phase()
                    + " originalSaved=" + !run.originalIdentityDigest().isEmpty() + " verified=" + run.verifiedAccount()
                    + " problem=" + (problem == null ? "NONE" : problem));
        }
        if (problem != null) {
            return problem;
        }
        if (!seenWindow) {
            return "LAUNCH_FAILED";
        }
        // 步骤交接期间没有待识别的页面。
        if (listening == null) {
            return "TIMEOUT";
        }
        // 未取得有效观察时只报告读回未确认，不把窗口等待误报为目标身份配置错误。
        if ("SWITCH_READBACK".equals(listening.name())) {
            return "SWITCH_UNCONFIRMED";
        }
        if ("VERIFY_ORIGINAL".equals(listening.name())) {
            return "ORIGINAL_VERIFY";
        }
        // 首次读回或收起超时都不能据此断言账号未切换，日志中的步骤名可区分两者。
        if ("RESTORE_READBACK".equals(listening.name()) || "RESTORE_CLOSE".equals(listening.name())
                || ("RESTORE_ACCOUNT".equals(listening.name()) && run.phase() == TaskRun.Phase.RESTORE_SENT)) {
            return "RESTORE_UNCONFIRMED";
        }
        return accounts != null ? "PAGE" : "TIMEOUT";
    }

    /** 通知按配置列表的显示位置定位。尚未确定是哪一项时，不以已处理数量猜测。 */
    int accountNumber() {
        if (remaining.isEmpty() || run.restoring() || !run.switchFailure().isEmpty()) {
            return 0;
        }
        String id = run.accountId();
        if (TaskRun.ORIGINAL_ACCOUNT_ID.equals(id)) {
            // 列表外原账号没有配置行号，通知单独标识，其他账号仍按原来的配置位置显示。
            return -1;
        }
        if (!run.verifiedAccount() && !legacy) {
            return !run.originalIdentityDigest().isEmpty() && remaining.size() == 1 && id.isEmpty() ? identities.indexOf(remaining.get(0)) + 1 : 0;
        }
        for (Config.FeishuIdentity item : remaining) {
            if (item.id.equals(id)) {
                return identities.indexOf(item) + 1;
            }
        }
        return 0;
    }

    TaskStep next() {
        // 首项在唤起飞书之前核对恢复记录，之后仅在上一项全部结束时准备下一项。
        if (switching && (accounts == null || steps.isEmpty())) {
            // remaining 只包含正式配置。列表外原账号计入实际进度，不占用配置名额。
            int configuredDone = run.accountIndex() - (run.accountDone(TaskRun.ORIGINAL_ACCOUNT_ID, null) ? 1 : 0);
            if (identities.isEmpty() || configuredDone + remaining.size() != identities.size()) {
                stopReason = "IDENTITY";
                return null;
            }
            // 失败回切保留未处理目标供核对身份。即使断开重建，也不得再从剩余集合安排业务。
            boolean restoring = remaining.isEmpty() || !run.switchFailure().isEmpty();
            if (restoring && run.phase() == TaskRun.Phase.RESTORED) {
                return null;
            }
            // 回切不占用账号下标。旧轮次缺失起点、或阶段与已完成项数不符时不能猜测目标。
            if (restoring != run.restoring() || (restoring && (run.originalNameDigest().isEmpty() || run.originalIdentityDigest().isEmpty()))) {
                stopReason = "RESTORING";
                return null;
            }
            if (!restoring) {
                // 只有旧版单目标按固定的“当前、目标”顺序处理。已绑定的中断记录必须属于剩余集合。
                String id = legacy ? remaining.get(0).id : run.accountId();
                boolean resumeOriginal = run.verifiedAccount() && TaskRun.ORIGINAL_ACCOUNT_ID.equals(id);
                if ((!resumeOriginal && !id.isEmpty() && remaining.stream().noneMatch(item -> item.id.equals(id))) || !run.beginAccount(id)) {
                    stopReason = run.failure("ACCOUNT_RECOVERY");
                    return null;
                }
            }
            // 查找待办身份期间共用本轮班次配置。回切不创建考勤，已收到回执时不重复执行。
            if (accounts == null || !accounts.needsCandidate()) {
                attendance = restoring || run.phase() == TaskRun.Phase.PUNCH_DONE ? null : AttendanceTaskManager.forTask(app, run);
                if (run.phase() == TaskRun.Phase.PUNCH_SENT && attendance == null) {
                    // 已提交的请求不能降级为仅打开或跳过，保留结果未确认的原因。
                    stopReason = "PUNCH_SENT";
                    return null;
                }
            }
            if (accounts != null) {
                accounts.cancel();
            }
            accounts = new FeishuAccountManager(windows, handler, this::signal, legacy, run, remaining);
            // 退出假勤的导航器在同一步骤内复用。窗口回调确认仍在假勤时才交给它处理。
            AppNavigator back = FeishuAttendance.close();
            steps.add(new WindowStep("ACCOUNT_HOME", back::advance));
            if (restoring) {
                // 重连时已登记回切，ACCOUNT_HOME 完成后由 afterStep 安排只读核验，不再进入选行步骤。
                if (run.phase() == TaskRun.Phase.RESTORE_SENT) {
                    return steps.poll();
                }
                steps.add(new WindowStep("RESTORE_ACCOUNT", root -> accounts.advance(root, true)));
                return steps.poll();
            }
            // 已登记换号的重连只核对实际身份，正常任务直接核验当前账号。
            String accountStep = run.phase() == TaskRun.Phase.SWITCH_SENT ? "SWITCH_READBACK" : "VERIFY_ACCOUNT";
            steps.add(new WindowStep(accountStep, root -> accounts.advance(root, attendance != null)));
        }
        return steps.poll();
    }

    /** 只有当前步骤的回调通过执行器归属校验后，才允许记录结果和推进账号。 */
    TaskResult afterStep(TaskStep owner, TaskResult result) {
        if (!switching || result.status == TaskContext.Status.CANCELLED) {
            return result;
        }
        if (!run.matches()) {
            return TaskResult.CANCELLED;
        }
        boolean selectingAccount = "VERIFY_ACCOUNT".equals(owner.name());
        boolean verifying = selectingAccount || "SWITCH_READBACK".equals(owner.name());
        boolean restoringAccount = "RESTORE_ACCOUNT".equals(owner.name());
        boolean readingBack = "RESTORE_READBACK".equals(owner.name());
        boolean success = result.status == TaskContext.Status.SUCCESS;
        // 试到列表外或已处理的身份时不消耗目标，保留原始身份并给下一次尝试分配独立时限。
        if (success && (verifying || restoringAccount || readingBack) && accounts.needsCandidate()) {
            return TaskResult.SUCCESS;
        }
        // 仅实际派发过的普通换号需要独立读回。当前身份已经匹配时直接走下方的考勤或结果处理。
        if (success && selectingAccount && run.phase() == TaskRun.Phase.SWITCH_SENT) {
            // 手势交接后直接核验。USB 打断并取消的手势只读回，仍保留原有试切预算。
            steps.add(new WindowStep("SWITCH_READBACK", root -> accounts.advance(root, attendance != null)));
            return result;
        }
        if (run.restoring()) {
            // 成功回调、重连和 USB 打断都只核实实际身份，不能重发已登记的手势。
            boolean resuming = "ACCOUNT_HOME".equals(owner.name());
            if (success && (restoringAccount || resuming) && run.phase() == TaskRun.Phase.RESTORE_SENT) {
                // 保留同一账号管理器和试切记录。首次核验从新步骤启动时独立计时，不随窗口刷新续期。
                steps.add(new WindowStep("RESTORE_READBACK", root -> accounts.advance(root, true)));
                return result;
            }
            // 已在原身份和实际回切两条路径共用收起步骤。沿用单步上限，收起后立即推进，不等待满额。
            if ((restoringAccount || readingBack) && success) {
                steps.add(new WindowStep("RESTORE_CLOSE", root -> accounts.advance(root, true)));
            } else if ("RESTORE_CLOSE".equals(owner.name()) && success) {
                // 遮罩手势完成不能代替页面确认。重新打开侧栏后才允许核对实际身份。
                LogBuffer.i("STAGE=FEISHU_RESTORE_CLOSED id=" + run.id);
                steps.add(new WindowStep("VERIFY_ORIGINAL", accounts::verifyOriginalAccount));
            }
            // 复核前仍沿用原来的回切阶段。已发送的回切在重连后只能读回，不能再次选择账号。
            if ("VERIFY_ORIGINAL".equals(owner.name()) && success) {
                if (!run.mark(TaskRun.Phase.RESTORED)) {
                    return TaskResult.failed("STORAGE");
                }
                LogBuffer.i("STAGE=FEISHU_ORIGINAL_RESTORED id=" + run.id);
            }
            return result;
        }
        boolean punching = "ATTENDANCE".equals(owner.name());
        // 登录、版本、账号或存储异常必须停止。网络异常仅在身份已核实的考勤步骤中按单项失败处理。
        if ("LOGIN".equals(result.reason) || "ACCOUNT".equals(result.reason) || "UPDATE".equals(result.reason)
                || "STORAGE".equals(result.reason)) {
            return result;
        }
        if (!success && !punching) {
            if ((verifying || "ACCOUNT_HOME".equals(owner.name()))
                    && ("PAGE".equals(result.reason) || "ACTION_REJECTED".equals(result.reason))) {
                if (verifying && run.originalIdentityDigest().isEmpty()) {
                    return TaskResult.failed("ORIGINAL_IDENTITY");
                }
                result = TaskResult.failed("IDENTITY");
            }
            // 仅换号步骤遇到可重新核验的身份或列表问题时尝试恢复。尚未派发、已取消及打卡未决时不触发。
            boolean switchStep = verifying || "ACCOUNT_HOME".equals(owner.name());
            // 读回诊断细分后仍走原来的受限回切，不能清空业务失败或重新派发普通换号。
            boolean readbackFailure = "SWITCH_READBACK".equals(owner.name()) && ("SWITCH_WINDOW".equals(result.reason)
                    || "SWITCH_DRAWER".equals(result.reason) || "SWITCH_SELECTION".equals(result.reason)
                    || "SWITCH_PROFILE".equals(result.reason) || "SWITCH_SOURCE".equals(result.reason)
                    || "SWITCH_UNCONFIRMED".equals(result.reason) || "SWITCH_CLOSE".equals(result.reason));
            boolean recoverable = readbackFailure || "ACCOUNT_LIST".equals(result.reason) || "IDENTITY".equals(result.reason) || "PROBE_EXHAUSTED".equals(result.reason);
            boolean switched = run.phase() == TaskRun.Phase.SWITCH_SENT || run.phase() == TaskRun.Phase.ACCOUNT_CONFIRMED
                    || (run.phase() == TaskRun.Phase.LAUNCHING && (run.accountIndex() > 0 || !run.probeSources().isEmpty()));
            if (switchStep && recoverable && switched && !run.originalNameDigest().isEmpty() && !run.originalIdentityDigest().isEmpty()) {
                if (!run.beginFailureRestore(result.reason)) {
                    return TaskResult.failed("STORAGE");
                }
                // 进度和原失败已持久化。仅放行执行器调度回切，回切本身的失败由上面的恢复分支直接交还。
                steps.clear();
                attendance = null;
                LogBuffer.i("STAGE=FEISHU_FAILURE_RESTORE_START id=" + run.id + " step=" + owner.name() + " reason=" + result.reason);
                return TaskResult.SUCCESS;
            }
            return result;
        }
        if (!verifying && !punching) {
            return result;
        }
        if (!run.verifiedAccount()) {
            return TaskResult.failed("IDENTITY");
        }
        int number = accountNumber();
        if (number == 0) {
            return TaskResult.failed("ACCOUNT_RECOVERY");
        }
        String matchedId = run.accountId();
        boolean extraOriginal = TaskRun.ORIGINAL_ACCOUNT_ID.equals(matchedId);
        if (extraOriginal) {
            context.accountTotal = identities.size() + 1;
        }
        // 只在验证成功后排入考勤。总开关关闭、任务不打卡或已有回执时直接完成该项。
        if (verifying && attendance != null) {
            steps.add(new WindowStep("ATTENDANCE", this::punch));
            return TaskResult.SUCCESS;
        }
        String outcome = run.phase() == TaskRun.Phase.PUNCH_DONE ? "SUCCESS" : "SKIPPED";
        if (punching && success && attendance.openOnly()) {
            // 页面可识别只证明导航完成，不能用它表示飞书极速打卡已经成功。
            outcome = "OPENED";
        }
        String reason = result.reason;
        if (!success) {
            outcome = "FAILED";
            reason = run.failure(reason);
        }
        if (!run.finishAccount(matchedId, outcome, reason, !extraOriginal && remaining.size() == 1)) {
            return TaskResult.failed("STORAGE");
        }
        remaining.removeIf(item -> item.id.equals(matchedId));
        LogBuffer.i("STAGE=ACCOUNT_END accountNumber=" + number + " outcome=" + outcome + " reason=" + reason);
        if (!success) {
            TaskAlerts.show(app, run.id, run.at, reason, number, null);
        }
        return TaskResult.SUCCESS;
    }

    TaskResult result() {
        if (stopReason != null) {
            return TaskResult.failed(stopReason);
        }
        // 原身份复核成功只表示恢复完成，不能覆盖换号失败，也不进入部分考勤失败的停留路径。
        if (!run.switchFailure().isEmpty()) {
            return TaskResult.failed(run.switchFailure());
        }
        return run.accountFailed() ? TaskResult.failed("ACCOUNT_PARTIAL") : TaskResult.SUCCESS;
    }

    void close() {
        steps.clear();
        listening = null;
        if (accounts != null) {
            accounts.cancel();
        }
        if (windows != null && (switching || accounts != null)) {
            windows.includeDecorations(false);
        }
    }

    private void signal() {
        if (listening != null) {
            // 手势完成时飞书窗口可能尚未就绪，交还当前步骤，待执行器核实归属后启动独立读回。
            boolean selecting = "VERIFY_ACCOUNT".equals(listening.name()) || "RESTORE_ACCOUNT".equals(listening.name());
            if (selecting && listening.callback != null && accounts.waitingAfterAccountTap()) {
                TaskCallback done = listening.callback;
                listening.callback = null;
                done.complete(TaskResult.SUCCESS);
                return;
            }
            listening.signal();
        }
    }

    /** 阻止已经排入主线程的窗口回调越过遮挡。恢复后由执行器转发新的飞书窗口事件。 */
    void setUsbBlocked(boolean blocked) {
        if (blocked && !usbBlocked && accounts != null && listening != null && listening.callback != null) {
            accounts.onUsbDialog();
        }
        usbBlocked = blocked;
    }

    /** 当前窗口步骤订阅事件，结束时解除订阅。连续通知只按最新窗口推进。 */
    private class WindowStep implements TaskStep {
        private final String name;
        private final Function<AccessibilityNodeInfo, AppNavigator.Result> action;
        private final Runnable update = this::advance;
        private TaskCallback callback;
        private long expiresAt;
        // 飞书连续窗口事件共用首次入队的回调，出队或取消后才能再次调度。
        private boolean updatePending;

        WindowStep(String name, Function<AccessibilityNodeInfo, AppNavigator.Result> action) {
            this.name = name;
            this.action = action;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public void start(TaskContext context, TaskCallback callback) {
            this.callback = callback;
            expiresAt = context.executionDeadlineElapsedMs;
            problem = null;
            listening = this;
            if ("RESTORE_READBACK".equals(name)) {
                LogBuffer.i("STAGE=FEISHU_RESTORE_READBACK_READY id=" + run.id);
            } else if ("RESTORE_CLOSE".equals(name)) {
                LogBuffer.i("STAGE=FEISHU_RESTORE_CLOSE_READY id=" + run.id);
            } else if ("SWITCH_READBACK".equals(name)) {
                LogBuffer.i("STAGE=FEISHU_SWITCH_READBACK_READY id=" + run.id);
            }
            signal();
        }

        @Override
        public void onWindowChanged(CharSequence packageName) {
            if (packageName != null && pkg.contentEquals(packageName)) {
                signal();
            }
        }

        void signal() {
            // 回调执行时才读取最新窗口。连续的飞书通知不撤销已排队的更新，避免把它反复移到队尾。
            // 遮挡解除后执行器会重新转发目标窗口事件，已交出结果的步骤无需再入队。
            if (FeishuAccountManager.PACKAGE.equals(pkg) && (updatePending || usbBlocked || callback == null)) {
                return;
            }
            handler.removeCallbacks(update);
            updatePending = handler.post(update);
        }

        private void advance() {
            // 被遮挡的回调也已出队，恢复焦点后必须允许新事件重新入队。
            updatePending = false;
            if (usbBlocked || listening != this || callback == null || SystemClock.elapsedRealtime() >= expiresAt) {
                return;
            }
            AppNavigator.Result result;
            try {
                if (!run.matches()) {
                    TaskCallback done = callback;
                    callback = null;
                    done.complete(TaskResult.CANCELLED);
                    return;
                }
                // 选行手势由回调唤醒，等待中无需重复读取飞书窗口。USB 遮挡仍由执行器处理。
                if (("VERIFY_ACCOUNT".equals(name) || "RESTORE_ACCOUNT".equals(name)) && accounts.waitingForAccountCallback()) {
                    return;
                }
                AccessibilityNodeInfo root = windows.root(pkg);
                if (root == null) {
                    // 临时失去窗口时作废候选和遮罩快照，重新获焦后必须重新取得连续两帧证据。
                    if ("VERIFY_ACCOUNT".equals(name) || "RESTORE_ACCOUNT".equals(name) || "RESTORE_READBACK".equals(name)
                            || "RESTORE_CLOSE".equals(name) || "VERIFY_ORIGINAL".equals(name)) {
                        action.apply(null);
                    }
                    if ("SWITCH_READBACK".equals(name)) {
                        action.apply(null);
                        if (!"NETWORK".equals(problem)) {
                            problem = "SWITCH_WINDOW";
                        }
                    }
                    return;
                }
                seenWindow = true;
                // 首页只判断一次是否需要退出假勤。普通账号页面由侧栏识别结果决定是否检查异常文字。
                boolean accountHome = "ACCOUNT_HOME".equals(name);
                boolean closingAttendance = accountHome && FeishuAttendance.isOpen(root);
                boolean accountWindow = switching && !closingAttendance && (accountHome || "VERIFY_ACCOUNT".equals(name)
                        || "SWITCH_READBACK".equals(name) || "RESTORE_ACCOUNT".equals(name) || "RESTORE_READBACK".equals(name)
                        || "RESTORE_CLOSE".equals(name) || "VERIFY_ORIGINAL".equals(name));
                // 换号启动只接收窗口，后续首页负责识别。已发现网络异常时必须先复查，不能因侧栏可见就恢复操作。
                boolean switchLaunch = switching && "LAUNCH".equals(name);
                boolean checkFirst = (!accountWindow && !switchLaunch) || "NETWORK".equals(problem);
                if (FeishuAccountManager.PACKAGE.equals(pkg) && checkFirst) {
                    problem = FeishuStatus.problem(root);
                    // 等待新的窗口事件并沿用当前步骤的截止时间，不反复点击重试。
                    if ("NETWORK".equals(problem) && closingAttendance) {
                        // 前一账号因网络异常失败时，仍可通过已验证的假勤关闭入口退回侧栏。
                        problem = null;
                    }
                    if ("NETWORK".equals(problem)) {
                        return;
                    }
                    if (problem != null) {
                        TaskCallback done = callback;
                        callback = null;
                        done.complete(TaskResult.failed(problem));
                        return;
                    }
                }
                if (accountHome && !closingAttendance) {
                    result = accounts.prepare(root, false, false);
                } else {
                    result = action.apply(root);
                }
                if (accountWindow) {
                    String accountProblem = accounts.problem();
                    if (result == AppNavigator.Result.WAITING && "PAGE".equals(accountProblem)) {
                        // 页面不可操作时本次只诊断。已复查过网络或没有匹配文案时仍等新窗口，保留原有超时归因。
                        String status = checkFirst ? null : FeishuStatus.problem(root);
                        if (status == null) {
                            if ("SWITCH_READBACK".equals(name)) {
                                problem = "SWITCH_WINDOW";
                            }
                            return;
                        }
                        problem = status;
                        if ("NETWORK".equals(problem)) {
                            return;
                        }
                        result = AppNavigator.Result.REJECTED;
                    } else {
                        problem = accountProblem;
                    }
                    if ("VERIFY_ORIGINAL".equals(name) && result == AppNavigator.Result.REJECTED && problem == null) {
                        problem = "ORIGINAL_VERIFY";
                    }
                }
            } catch (RuntimeException e) {
                LogBuffer.e("STAGE=WINDOW_STEP_FAIL step=" + name, e);
                TaskCallback done = callback;
                callback = null;
                done.complete(TaskResult.failed("WINDOW_OPERATION_FAILED"));
                return;
            }
            if (result != AppNavigator.Result.WAITING) {
                TaskCallback done = callback;
                // 执行器异步接收结果。交接前不再处理窗口事件，步骤资源由执行器统一释放。
                callback = null;
                // 首次匹配、收起成功与原截止消息共用同一队列。及时结果在截止前交接，跨过期限的同步查询不能撤销已到期的超时。
                boolean firstMatch = "RESTORE_READBACK".equals(name) || ("RESTORE_ACCOUNT".equals(name) && run.phase() == TaskRun.Phase.RESTORING);
                if (result == AppNavigator.Result.COMPLETE && ("RESTORE_CLOSE".equals(name) || (firstMatch && !accounts.needsCandidate()))) {
                    handler.post(() -> done.complete(TaskResult.SUCCESS));
                    return;
                }
                String reason = problem == null ? "ACTION_REJECTED" : problem;
                done.complete(result == AppNavigator.Result.COMPLETE ? TaskResult.SUCCESS : TaskResult.failed(reason));
            }
        }

        @Override
        public void cancel() {
            if (listening == this) {
                listening = null;
            }
            handler.removeCallbacks(update);
            updatePending = false;
            callback = null;
        }
    }

    /** 首个步骤仅在启动调用期间持有中介页，窗口识别和首页就绪共享原 20 秒时限。 */
    private final class LaunchStep extends WindowStep {
        private Activity activity;
        private final Runnable poll = this::signal;

        LaunchStep(Activity activity) {
            super("LAUNCH", TaskPlan.this::prepare);
            this.activity = activity;
        }

        @Override
        public void start(TaskContext context, TaskCallback callback) {
            Activity page = activity;
            activity = null;
            if (page == null) {
                // 服务重连时原 Activity 已销毁，核对当前窗口并从保存的阶段继续。
                if (switching || accounts != null) {
                    windows.includeDecorations(true);
                }
                super.start(context, callback);
                return;
            }
            if (windows == null && (run.restoring() || run.phase() == TaskRun.Phase.PUNCH_SENT || run.phase() == TaskRun.Phase.SWITCH_SENT)) {
                // 缺少读回条件时不重新唤起可能自行触发业务的应用。
                callback.complete(TaskResult.failed("ACCESSIBILITY_NOT_ENABLED"));
                return;
            }
            if (!pkg.equals(Config.targetPackage(page))) {
                callback.complete(TaskResult.failed("TARGET_CHANGED"));
                return;
            }
            Intent intent = AppLauncher.intentFor(page, pkg, Config.targetActivity(page));
            if (intent == null) {
                callback.complete(TaskResult.failed("NO_LAUNCH_INTENT"));
                return;
            }
            if (windows != null && (switching || accounts != null)) {
                windows.includeDecorations(true);
            }
            if (windows != null) {
                super.start(context, callback);
                handler.postDelayed(poll, 1800);
            }
            try {
                page.startActivity(intent);
                if (windows == null) {
                    callback.complete(TaskResult.failed("ACCESSIBILITY_NOT_ENABLED"));
                }
            } catch (RuntimeException e) {
                cancel();
                LogBuffer.e("STAGE=TARGET_LAUNCH_THROW pkg=" + pkg, e);
                callback.complete(TaskResult.failed("LAUNCH_FAILED"));
            }
        }

        @Override
        public void cancel() {
            handler.removeCallbacks(poll);
            super.cancel();
            activity = null;
        }
    }

    private AppNavigator.Result prepare(AccessibilityNodeInfo root) {
        // 换号任务下一步由 ACCOUNT_HOME 负责关闭假勤或确认侧栏，不在启动步骤重复操作。
        if (switching || accounts == null) {
            return AppNavigator.Result.COMPLETE;
        }
        return accounts.prepare(root, true, attendance.canStart(root));
    }

}
