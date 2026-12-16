package com.demo.autoclick.application.task;

import android.app.Activity;
import android.content.Intent;
import android.os.Handler;
import android.view.accessibility.AccessibilityNodeInfo;

import com.demo.autoclick.common.log.LogBuffer;
import com.demo.autoclick.data.config.Config;
import com.demo.autoclick.feature.feishu.account.FeishuAccountManager;
import com.demo.autoclick.feature.feishu.attendance.AttendanceTaskManager;
import com.demo.autoclick.feature.launcher.AppLauncher;
import com.demo.autoclick.platform.accessibility.AppNavigator;
import com.demo.autoclick.platform.accessibility.WindowAccess;

import java.util.ArrayDeque;
import java.util.function.Function;

/** 组装本轮功能和顺序，具体页面操作仍由各业务模块负责。 */
final class TaskPlan {
    private final ArrayDeque<TaskStep> steps = new ArrayDeque<>();
    private final WindowAccess windows;
    private final Handler handler;
    private final String pkg;
    private final FeishuAccountManager accounts;
    private final AttendanceTaskManager attendance;
    private WindowStep listening;

    TaskPlan(Activity activity, TaskRequest request, WindowAccess windows, Handler handler) {
        this.windows = windows;
        this.handler = handler;
        pkg = request.targetPackage;
        attendance = AttendanceTaskManager.forTask(activity, pkg, request.taskId);
        boolean switchAccount = FeishuAccountManager.PACKAGE.equals(pkg) && Config.feishuSwitchEnabled(activity);
        if (windows != null && (attendance != null || switchAccount)) {
            String target = switchAccount ? Config.feishuAccount(activity) : null;
            accounts = new FeishuAccountManager(windows, handler, this::signal, target);
        } else {
            accounts = null;
        }

        steps.add(new LaunchStep(activity));
        if (accounts == null) {
            return;
        }
        if (attendance != null) {
            steps.add(new WindowStep("ATTENDANCE", root -> {
                attendance.open();
                return attendance.advance(root);
            }));
        }
        if (switchAccount) {
            steps.add(new BeforeSwitch(handler));
            if (attendance != null) {
                steps.add(new WindowStep("RETURN_TO_WORKPLACE", root -> {
                    attendance.close();
                    return attendance.advance(root);
                }));
            }
            steps.add(new WindowStep("SWITCH_ACCOUNT", accounts::advance));
        }
    }

    TaskStep next() {
        return steps.poll();
    }

    void close() {
        steps.clear();
        listening = null;
        if (accounts != null) {
            accounts.cancel();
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
            if (listening != this) {
                return;
            }
            AccessibilityNodeInfo root = windows.root(pkg);
            if (root == null) {
                return;
            }
            AppNavigator.Result result;
            try {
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
                done.complete(result == AppNavigator.Result.COMPLETE ? TaskResult.SUCCESS : TaskResult.failed("ACTION_REJECTED"));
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
            if (!pkg.equals(Config.targetPackage(page))) {
                callback.complete(TaskResult.failed("TARGET_CHANGED"));
                return;
            }
            Intent intent = AppLauncher.intentFor(page, pkg, Config.targetActivity(page));
            if (intent == null) {
                callback.complete(TaskResult.failed("NO_LAUNCH_INTENT"));
                return;
            }
            if (accounts != null) {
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
