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
    private final boolean ordered;
    private final List<Config.FeishuIdentity> identities;
    private final boolean legacy;
    private FeishuAccountManager accounts;
    private AttendanceTaskManager attendance;
    private String stopReason;
    private WindowStep listening;
    private final TaskRun run;
    private String problem;
    private boolean seenWindow;

    TaskPlan(Context app, Activity activity, TaskRequest request, WindowAccess windows, Handler handler) {
        this.app = app;
        run = request.run;
        this.windows = windows;
        this.handler = handler;
        pkg = request.targetPackage;
        ordered = FeishuAccountManager.PACKAGE.equals(pkg) && Config.feishuSwitchEnabled(app);
        legacy = ordered && Config.legacySwitch(app);
        if (legacy) {
            // 旧版只保存一个目标。把当前身份和切换后的身份分别记进本轮，不改写用户的旧配置。
            identities = Arrays.asList(new Config.FeishuIdentity("legacy-current", "", ""),
                    new Config.FeishuIdentity("legacy-target", Config.feishuAccount(app), ""));
        } else {
            identities = ordered ? Config.identities(app) : Collections.emptyList();
        }
        if (ordered) {
            // 恢复时最后一项可能已落盘，但整轮终态还未写入，此时不再重新打开飞书。
            if (run.accountIndex() < identities.size()) {
                steps.add(new LaunchStep(activity));
            }
            return;
        }
        // 未开启切换时只处理当前身份。是否考勤统一由总开关和任务班次决定。
        steps.add(new LaunchStep(activity));
        attendance = AttendanceTaskManager.forTask(app, run);
        if (windows == null || attendance == null) {
            return;
        }
        accounts = new FeishuAccountManager(windows, handler, this::signal, false, run, null);
        if (run.phase() != TaskRun.Phase.PUNCH_DONE) {
            steps.add(new WindowStep("ATTENDANCE", this::punch));
        }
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
        return accounts != null ? "PAGE" : "TIMEOUT";
    }

    TaskStep next() {
        if (ordered && steps.isEmpty()) {
            int index = run.accountIndex();
            if (identities.isEmpty() || index > identities.size()) {
                stopReason = "IDENTITY";
                return null;
            }
            if (index == identities.size()) {
                // 已完成最后一项，不排入回切或退出假勤动作。
                return null;
            }
            Config.FeishuIdentity expected = identities.get(index);
            if (!run.beginAccount(expected.id)) {
                stopReason = "STORAGE";
                return null;
            }
            if (accounts != null) {
                accounts.cancel();
            }
            accounts = new FeishuAccountManager(windows, handler, this::signal, legacy, run, expected);
            attendance = null;
            // 首次启动、上一项考勤结束及中断恢复都可能停在假勤。只关闭确认为假勤的页面。
            AppNavigator back = FeishuAttendance.close();
            steps.add(new WindowStep("ACCOUNT_HOME", root -> {
                if (FeishuAttendance.isOpen(root)) {
                    return back.advance(root);
                }
                return accounts.prepare(root, false, false);
            }));
            if (!legacy || index > 0) {
                steps.add(new BeforeSwitch(handler));
            }
            steps.add(new WindowStep("VERIFY_ACCOUNT", accounts::advance));
        }
        return steps.poll();
    }

    /** 只有当前步骤的回调通过执行器归属校验后，才允许记录结果和推进账号。 */
    TaskResult afterStep(TaskStep owner, TaskResult result) {
        if (!ordered || result.status == TaskContext.Status.CANCELLED) {
            return result;
        }
        if (!run.matches()) {
            return TaskResult.CANCELLED;
        }
        boolean verifying = "VERIFY_ACCOUNT".equals(owner.name());
        boolean punching = "ATTENDANCE".equals(owner.name());
        boolean success = result.status == TaskContext.Status.SUCCESS;
        if (!verifying && !punching) {
            if (!success && "ACCOUNT_HOME".equals(owner.name())) {
                return TaskResult.failed("IDENTITY");
            }
            return result;
        }
        if (!run.verifiedAccount() || (verifying && !success)) {
            return TaskResult.failed("IDENTITY");
        }
        int index = run.accountIndex();
        Config.FeishuIdentity expected = identities.get(index);
        if (verifying && run.phase() != TaskRun.Phase.PUNCH_DONE) {
            // 所有已核实身份共用相同规则。总开关关闭或本任务不打卡时，工厂返回空。
            attendance = AttendanceTaskManager.forTask(app, run);
            if (attendance != null) {
                steps.add(new WindowStep("ATTENDANCE", this::punch));
                return TaskResult.SUCCESS;
            }
        }
        // 账号或登录失效时已不具备可靠身份，存储失败也不能继续执行后续动作。
        if ("LOGIN".equals(result.reason) || "ACCOUNT".equals(result.reason) || "UPDATE".equals(result.reason)
                || "STORAGE".equals(result.reason)) {
            return result;
        }
        String outcome = run.phase() == TaskRun.Phase.PUNCH_DONE ? "SUCCESS" : "SKIPPED";
        String reason = result.reason;
        if (!success) {
            outcome = "FAILED";
            reason = run.failure(reason);
        }
        if (!run.finishAccount(expected.id, outcome, reason)) {
            return TaskResult.failed("STORAGE");
        }
        LogBuffer.i("STAGE=ACCOUNT_END index=" + index + " outcome=" + outcome + " reason=" + reason);
        if (!success) {
            TaskAlerts.show(app, run.id, run.at, reason, index + 1);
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
        if (windows != null && (ordered || accounts != null)) {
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
            expiresAt = context.expiresAtUptimeMs;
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
            if (listening != this || SystemClock.uptimeMillis() >= expiresAt) {
                return;
            }
            AppNavigator.Result result;
            try {
                if (!run.matches()) {
                    TaskCallback done = callback;
                    cancel();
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
                        cancel();
                        done.complete(TaskResult.failed(problem));
                        return;
                    }
                }
                result = action.apply(root);
            } catch (RuntimeException e) {
                LogBuffer.e("STAGE=WINDOW_STEP_FAIL step=" + name, e);
                TaskCallback done = callback;
                cancel();
                done.complete(TaskResult.failed("WINDOW_OPERATION_FAILED"));
                return;
            }
            if (result != AppNavigator.Result.WAITING) {
                TaskCallback done = callback;
                cancel();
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
                if (ordered || accounts != null) {
                    windows.includeDecorations(true);
                }
                super.start(context, callback);
                return;
            }
            if (windows == null && (run.phase() == TaskRun.Phase.PUNCH_SENT || run.phase() == TaskRun.Phase.SWITCH_SENT)) {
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
            if (windows != null && (ordered || accounts != null)) {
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
        if (accounts == null) {
            return AppNavigator.Result.COMPLETE;
        }
        boolean pageReady = attendance != null && attendance.canStart(root);
        return accounts.prepare(root, attendance != null, pageReady);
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
