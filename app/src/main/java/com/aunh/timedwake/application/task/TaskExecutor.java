package com.aunh.timedwake.application.task;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;

import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.platform.accessibility.WindowAccess;

/** 主线程只允许一个执行实例占用前台。业务终态与轮次结束分别清理。 */
public final class TaskExecutor {
    private static TaskExecutor current;
    private static WindowAccess windows;

    private final TaskRequest request;
    private final TaskContext context;
    private final Handler lifecycle = new Handler(Looper.getMainLooper());
    private final Handler work = new Handler(Looper.getMainLooper());
    private final Runnable deadline = () -> finish(TaskResult.TIMEOUT);
    private Runnable onExpiry;
    private TaskPlan plan;
    private TaskStep step;
    private boolean launchPageSeen;

    private TaskExecutor(TaskRequest request) {
        this.request = request;
        context = new TaskContext(request);
    }

    public static TaskExecutor begin(TaskRequest request) {
        if (current != null) {
            throw new IllegalStateException("The active execution still owns the foreground");
        }
        current = new TaskExecutor(request);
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
        lifecycle.postDelayed(show, 400);
        lifecycle.postDelayed(() -> {
            if (!launchPageSeen) {
                retry.run();
            }
        }, 2500);
    }

    /** 无论步骤多早结束，都保留从出队开始计算的完整停留时间。 */
    public void scheduleExpiry(Runnable expired) {
        onExpiry = expired;
        lifecycle.postAtTime(this::stopEarly, context.expiresAtUptimeMs);
        work.postDelayed(deadline, 20000);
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
        plan = new TaskPlan(activity, request, windows, work);
        advance();
        return true;
    }

    private void advance() {
        step = plan.next();
        if (step == null) {
            finish(TaskResult.SUCCESS);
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
        if (result.status != TaskContext.Status.SUCCESS && result.status != TaskContext.Status.SKIPPED) {
            finish(result);
            return;
        }
        work.removeCallbacks(deadline);
        step = null;
        advance();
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
        if (current != null && current.context.status() == TaskContext.Status.RUNNING) {
            current.finish(TaskResult.CANCELLED);
        }
    }

    public static void onWindowChanged(CharSequence packageName) {
        if (current != null && current.step != null) {
            current.step.onWindowChanged(packageName);
        }
    }

    private void finish(TaskResult result) {
        if (context.status() != TaskContext.Status.PENDING && context.status() != TaskContext.Status.RUNNING) {
            return;
        }
        context.setStatus(result.status);
        String stage = step == null ? "" : " step=" + step.name();
        LogBuffer.i("STAGE=TASK_END id=" + context.taskId + " status=" + result.status + " reason=" + result.reason + stage);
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
        close();
        expired.run();
    }

    public void close() {
        onExpiry = null;
        lifecycle.removeCallbacksAndMessages(null);
        finish(TaskResult.CANCELLED);
        if (current == this) {
            current = null;
        }
    }
}
