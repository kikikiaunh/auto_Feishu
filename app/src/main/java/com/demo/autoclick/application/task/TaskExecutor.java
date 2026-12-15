package com.demo.autoclick.application.task;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;

import com.demo.autoclick.common.log.LogBuffer;
import com.demo.autoclick.data.config.Config;
import com.demo.autoclick.feature.feishu.account.FeishuAccountManager;
import com.demo.autoclick.feature.feishu.attendance.AttendanceTaskManager;
import com.demo.autoclick.feature.launcher.AppLauncher;
import com.demo.autoclick.platform.accessibility.AppNavigator;
import com.demo.autoclick.platform.accessibility.WindowAccess;

import java.util.ArrayDeque;
import java.util.function.Supplier;

/**
 * 一次触发对应一个执行器。所有入口在主线程调用，窗口通知只推进当前步骤。
 * 业务终态会释放步骤及其回调，服务的停留和熄屏计时独立保留。
 */
public final class TaskExecutor {
    private static TaskExecutor current;
    private static WindowAccess windows;
    private static long lastTargetLaunchAt;

    private final TaskContext context;
    private final Handler lifecycle = new Handler(Looper.getMainLooper());
    private final Handler work = new Handler(Looper.getMainLooper());
    private final ArrayDeque<Step> steps = new ArrayDeque<>();
    private final Runnable update = this::advance;
    private final Runnable deadline = () -> finish(TaskContext.Status.TIMEOUT);
    private String pkg;
    private FeishuAccountManager accounts;
    private boolean windowSeen;
    private boolean launchPageSeen;

    /** 步骤返回运行中时等待事件或定时回调，成功或跳过才推进下一步。 */
    private static final class Step {
        final String name;
        final Supplier<TaskContext.Status> action;

        Step(String name, Supplier<TaskContext.Status> action) {
            this.name = name;
            this.action = action;
        }
    }

    private TaskExecutor(long id, int minutes) {
        context = new TaskContext(id, minutes);
    }

    public static TaskExecutor begin(long id, int minutes) {
        if (current != null) {
            current.close();
        }
        current = new TaskExecutor(id, minutes);
        return current;
    }

    public static TaskExecutor current() {
        return current;
    }

    /** 只有持有唤醒服务的任务显示倒计时，服务启动失败时的直接启动没有停留计时。 */
    public static TaskContext runningTask() {
        return current == null || current.context.stayMinutes <= 0 ? null : current.context;
    }

    public TaskContext.Status status() {
        return context.status();
    }

    public void scheduleWakeup(Runnable show, Runnable retry, Runnable exit, Runnable stop) {
        long stayMs = context.stayMinutes * 60000L;
        lifecycle.postDelayed(show, 400);
        lifecycle.postDelayed(() -> {
            if (!launchPageSeen) {
                retry.run();
            } else {
                LogBuffer.i("STAGE=LAUNCH_ACTIVITY_CONFIRMED");
            }
        }, 2500);
        lifecycle.postDelayed(exit, stayMs);
        lifecycle.postDelayed(stop, stayMs + 5000L);
    }

    public void onLaunchPage() {
        launchPageSeen = true;
    }

    /** 在前台中介页调用，不持有 Activity。先准备窗口处理，再启动目标，防止漏掉首个事件。 */
    public boolean launch(Activity activity) {
        if (current != this || status() != TaskContext.Status.PENDING) {
            return false;
        }
        // 全屏通知和服务直启可能同时到达，同一轮只启动一次，继续保留原有的三秒去重窗口。
        long now = System.currentTimeMillis();
        if (now - lastTargetLaunchAt < 3000L) {
            LogBuffer.i("STAGE=TARGET_LAUNCH_SKIPPED reason=DUPLICATE_WITHIN_3S");
            finish(TaskContext.Status.SKIPPED);
            return false;
        }
        lastTargetLaunchAt = now;
        pkg = Config.targetPackage(activity);
        String act = Config.targetActivity(activity);
        Intent intent = AppLauncher.intentFor(activity, pkg, act);
        if (intent == null) {
            LogBuffer.i("STAGE=TARGET_LAUNCH_FAIL reason=no_launch_intent pkg=" + pkg);
            finish(TaskContext.Status.FAILED);
            return false;
        }
        context.setStatus(TaskContext.Status.RUNNING);
        if (windows != null) {
            plan(activity.getApplicationContext());
            work.postDelayed(deadline, 20000);
            work.postDelayed(() -> {
                if (!windowSeen && windows.root(pkg) != null) {
                    windowSeen = true;
                    LogBuffer.i("STAGE=TARGET_WINDOW_DETECTED_BY_POLL");
                }
                advance();
            }, 1800);
        }
        try {
            activity.startActivity(intent);
            LogBuffer.i("STAGE=TARGET_LAUNCHED pkg=" + pkg + " act=" + act);
            if (windows == null) {
                LogBuffer.i("STAGE=JOB_FAILED reason=ACCESSIBILITY_NOT_ENABLED");
                finish(TaskContext.Status.FAILED);
            }
        } catch (Exception e) {
            finish(TaskContext.Status.FAILED);
            LogBuffer.e("STAGE=TARGET_LAUNCH_THROW pkg=" + pkg, e);
        }
        return true;
    }

    /** 集中决定功能组合。后续功能可在此按条件加入步骤，不需要改窗口监听或任务调度。 */
    private void plan(Context app) {
        AttendanceTaskManager attendance = AttendanceTaskManager.forTask(app, pkg, context.taskId);
        boolean switchAccount = FeishuAccountManager.PACKAGE.equals(pkg) && Config.feishuSwitchEnabled(app);
        if (attendance == null && !switchAccount) {
            return;
        }
        windows.includeDecorations(true);
        String target = switchAccount ? Config.feishuAccount(app) : null;
        accounts = new FeishuAccountManager(windows, work, this::signal, target);
        steps.add(new Step("FEISHU_READY", () -> {
            AccessibilityNodeInfo root = windows.root(pkg);
            boolean ready = root != null && attendance != null && attendance.canStart(root);
            return result(accounts.prepare(root, attendance != null, ready));
        }));
        if (attendance != null) {
            steps.add(new Step("ATTENDANCE", () -> {
                attendance.open();
                return result(attendance.advance(windows.root(pkg)));
            }));
        }
        if (!switchAccount) {
            return;
        }
        // 等待从首页就绪或确认当前班次记录开始计时，第二次等待由账号模块从触摸完成起计算。
        steps.add(new Step("BEFORE_SWITCH", new Supplier<TaskContext.Status>() {
            private long until;

            @Override
            public TaskContext.Status get() {
                long now = SystemClock.uptimeMillis();
                if (until == 0) {
                    until = now + 5000L;
                    work.postAtTime(TaskExecutor.this::signal, until);
                }
                return now >= until ? TaskContext.Status.SUCCESS : TaskContext.Status.RUNNING;
            }
        }));
        if (attendance != null) {
            steps.add(new Step("RETURN_TO_WORKPLACE", () -> {
                attendance.close();
                return result(attendance.advance(windows.root(pkg)));
            }));
        }
        steps.add(new Step("SWITCH_ACCOUNT", () -> result(accounts.advance(windows.root(pkg)))));
    }

    private static TaskContext.Status result(AppNavigator.Result result) {
        switch (result) {
            case COMPLETE:
                return TaskContext.Status.SUCCESS;
            case WAITING:
                return TaskContext.Status.RUNNING;
            default:
                return TaskContext.Status.FAILED;
        }
    }

    public static void connect(WindowAccess access) {
        windows = access;
    }

    public static void disconnect(WindowAccess access) {
        if (windows == access) {
            interrupt();
            windows = null;
        }
    }

    public static void interrupt() {
        if (current != null && current.status() == TaskContext.Status.RUNNING) {
            current.cancel();
        }
    }

    public static void onWindowChanged(CharSequence packageName) {
        TaskExecutor task = current;
        if (task != null && task.status() == TaskContext.Status.RUNNING
                && packageName != null && task.pkg.contentEquals(packageName)) {
            task.windowSeen = true;
            task.signal();
        }
    }

    private void signal() {
        if (current == this && status() == TaskContext.Status.RUNNING) {
            work.removeCallbacks(update);
            work.post(update);
        }
    }

    /** 使用同一轮步骤和时限，重复窗口事件不会重新创建步骤或延长超时。 */
    private void advance() {
        if (current != this || status() != TaskContext.Status.RUNNING || !windowSeen) {
            return;
        }
        while (!steps.isEmpty()) {
            Step step = steps.getFirst();
            TaskContext.Status state = step.action.get();
            if (state == TaskContext.Status.RUNNING) {
                return;
            }
            if (state != TaskContext.Status.SUCCESS && state != TaskContext.Status.SKIPPED) {
                finish(state);
                return;
            }
            LogBuffer.i("STAGE=TASK_STEP_DONE step=" + step.name + " status=" + state);
            steps.removeFirst();
            work.removeCallbacks(deadline);
            if (!steps.isEmpty()) {
                work.postDelayed(deadline, 20000);
            }
        }
        finish(TaskContext.Status.SUCCESS);
    }

    private void finish(TaskContext.Status result) {
        if (status() != TaskContext.Status.PENDING && status() != TaskContext.Status.RUNNING) {
            return;
        }
        context.setStatus(result);
        LogBuffer.i("STAGE=TASK_END id=" + context.taskId + " status=" + result
                + " step=" + (steps.isEmpty() ? "TARGET" : steps.getFirst().name));
        work.removeCallbacksAndMessages(null);
        steps.clear();
        if (accounts != null) {
            accounts.cancel();
            accounts = null;
            if (windows != null) {
                windows.includeDecorations(false);
            }
        }
        if (context.stayMinutes == 0 && current == this) {
            current = null;
        }
    }

    public void cancel() {
        finish(TaskContext.Status.CANCELLED);
    }

    public void close() {
        lifecycle.removeCallbacksAndMessages(null);
        cancel();
        if (current == this) {
            current = null;
        }
    }
}
