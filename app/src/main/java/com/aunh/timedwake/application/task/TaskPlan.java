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
    private String problem;
    private boolean seenWindow;

    TaskPlan(Context app, Activity activity, TaskRequest request, TaskContext context, WindowAccess windows, Handler handler) {
        this.app = app;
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
            // 恢复时按已写入结果的配置 ID 排除，不假设列表前几项已经处理完。
            for (Config.FeishuIdentity item : identities) {
                if (!run.accountDone(item.id, null)) {
                    remaining.add(item);
                }
            }
            // 中断后待回切或待回读仍需要飞书窗口。已核实回切的轮次只汇总，不再打开飞书。
            if (!remaining.isEmpty() || run.restoring()) {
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
        if (run.phase() == TaskRun.Phase.LAUNCHING || run.phase() == TaskRun.Phase.ACCOUNT_CONFIRMED) {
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
        if (problem != null) {
            return problem;
        }
        if (!seenWindow) {
            return "LAUNCH_FAILED";
        }
        // 纯计时步骤没有待识别的页面，整轮在等待中到期时按超时报告。
        if (listening == null) {
            return "TIMEOUT";
        }
        return accounts != null ? "PAGE" : "TIMEOUT";
    }

    /** 通知按配置列表的显示位置定位。尚未确定是哪一项时，不以已处理数量猜测。 */
    int accountNumber() {
        if (remaining.isEmpty() || run.restoring()) {
            return 0;
        }
        String id = run.accountId();
        if (!run.verifiedAccount() && !legacy) {
            return remaining.size() == 1 && id.isEmpty() ? identities.indexOf(remaining.get(0)) + 1 : 0;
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
            if (identities.isEmpty() || run.accountIndex() + remaining.size() != identities.size()) {
                stopReason = "IDENTITY";
                return null;
            }
            boolean restoring = remaining.isEmpty();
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
                if ((!id.isEmpty() && remaining.stream().noneMatch(item -> item.id.equals(id))) || !run.beginAccount(id)) {
                    stopReason = run.failure("ACCOUNT_RECOVERY");
                    return null;
                }
            }
            // 查找待办身份期间共用本轮班次配置。回切不创建考勤，已收到回执时不重复执行。
            if (accounts == null || !accounts.needsCandidate()) {
                attendance = restoring || run.phase() == TaskRun.Phase.PUNCH_DONE ? null : AttendanceTaskManager.forTask(app, run);
            }
            if (accounts != null) {
                accounts.cancel();
            }
            accounts = new FeishuAccountManager(windows, handler, this::signal, legacy, run, remaining);
            // 首次启动、上一项考勤结束及中断恢复都可能停在假勤。只关闭确认为假勤的页面。
            AppNavigator back = FeishuAttendance.close();
            steps.add(new WindowStep("ACCOUNT_HOME", root -> {
                if (FeishuAttendance.isOpen(root)) {
                    return back.advance(root);
                }
                return accounts.prepare(root, false, false);
            }));
            if (restoring) {
                // 回切前的等待由账号模块在确认确需切换后启动。重连时已发出手势则先等待再只读核验。
                if (run.phase() == TaskRun.Phase.RESTORE_SENT) {
                    steps.add(new BeforeSwitch(handler));
                }
                steps.add(new WindowStep("RESTORE_ACCOUNT", root -> accounts.advance(root, true)));
                return steps.poll();
            }
            boolean legacyCurrent = legacy && run.accountIndex() == 0;
            if (!legacyCurrent) {
                steps.add(new BeforeSwitch(handler));
            }
            // 正式核实后需要进入假勤时必须收起侧栏。试切不匹配时由账号模块保持侧栏展开。
            steps.add(new WindowStep("VERIFY_ACCOUNT", root -> accounts.advance(root, attendance != null)));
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
        boolean verifying = "VERIFY_ACCOUNT".equals(owner.name());
        boolean restoringAccount = "RESTORE_ACCOUNT".equals(owner.name());
        boolean success = result.status == TaskContext.Status.SUCCESS;
        // 试到列表外或已处理的身份时不消耗目标，保留原始身份并给下一次尝试分配独立时限。
        if (success && (verifying || restoringAccount) && accounts.needsCandidate()) {
            return TaskResult.SUCCESS;
        }
        if (run.restoring()) {
            // 回切成功后只提交恢复进度，不追加考勤结果，也不清除已有账号的失败状态。
            if (restoringAccount && success) {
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
                return TaskResult.failed("IDENTITY");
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
        // 只在验证成功后排入考勤。总开关关闭、任务不打卡或已有回执时直接完成该项。
        if (verifying && attendance != null) {
            steps.add(new WindowStep("ATTENDANCE", this::punch));
            return TaskResult.SUCCESS;
        }
        String outcome = run.phase() == TaskRun.Phase.PUNCH_DONE ? "SUCCESS" : "SKIPPED";
        String reason = result.reason;
        if (!success) {
            outcome = "FAILED";
            reason = run.failure(reason);
        }
        if (!run.finishAccount(matchedId, outcome, reason, remaining.size() == 1)) {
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
            listening.signal();
        }
    }

    /** 当前窗口步骤订阅事件，结束时解除订阅。连续通知只按最新窗口推进。 */
    private class WindowStep implements TaskStep {
        private final String name;
        private final Function<AccessibilityNodeInfo, AppNavigator.Result> action;
        private final Runnable update = this::advance;
        private TaskCallback callback;
        private long expiresAt;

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
            signal();
        }

        @Override
        public void onWindowChanged(CharSequence packageName) {
            if (packageName != null && pkg.contentEquals(packageName)) {
                signal();
            }
        }

        void signal() {
            handler.removeCallbacks(update);
            handler.post(update);
        }

        private void advance() {
            if (listening != this || callback == null || SystemClock.elapsedRealtime() >= expiresAt) {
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
                AccessibilityNodeInfo root = windows.root(pkg);
                if (root == null) {
                    return;
                }
                seenWindow = true;
                if (FeishuAccountManager.PACKAGE.equals(pkg)) {
                    problem = FeishuStatus.problem(root);
                    // 等待新的窗口事件并沿用当前步骤的截止时间，不反复点击重试。
                    if ("NETWORK".equals(problem) && "ACCOUNT_HOME".equals(name) && FeishuAttendance.isOpen(root)) {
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
                result = action.apply(root);
                if ("VERIFY_ACCOUNT".equals(name) || "RESTORE_ACCOUNT".equals(name)) {
                    problem = accounts.problem();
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

    /** 计时步骤仅由时钟完成，不受飞书界面连续刷新的影响。 */
    private static final class BeforeSwitch implements TaskStep {
        private final Handler handler;
        private Runnable done;

        BeforeSwitch(Handler handler) {
            this.handler = handler;
        }

        @Override
        public String name() {
            return "BEFORE_SWITCH";
        }

        @Override
        public void start(TaskContext context, TaskCallback callback) {
            done = () -> callback.complete(TaskResult.SUCCESS);
            handler.postDelayed(done, 5000L);
        }

        @Override
        public void cancel() {
            if (done != null) {
                handler.removeCallbacks(done);
                done = null;
            }
        }
    }
}
