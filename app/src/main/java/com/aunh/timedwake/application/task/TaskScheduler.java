package com.aunh.timedwake.application.task;

import android.content.Context;
import android.content.Intent;
import android.os.Build;

import com.aunh.timedwake.ClickAccessibilityService;
import com.aunh.timedwake.LaunchActivity;
import com.aunh.timedwake.WakeupService;
import com.aunh.timedwake.application.schedule.ScheduleManager;
import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.data.task.TaskRepository;
import com.aunh.timedwake.platform.alarm.AlarmScheduler;

import org.json.JSONObject;

/** 主线程协调广播、排队、取消和交接。只有当前计划能产生请求，同一计划只消费一次。 */
public final class TaskScheduler {
    private static final TaskQueue queue = new TaskQueue();

    private TaskScheduler() {
    }

    public static void enqueue(Context context, long id, long plannedAt) {
        JSONObject task = TaskRepository.find(context, id);
        if (task == null || !task.optBoolean("on", true)) {
            AlarmScheduler.cancelDaily(context, id);
            queue.remove(id);
            return;
        }
        long now = System.currentTimeMillis();
        if (plannedAt <= 0 || plannedAt > now || TaskRepository.plannedAt(context, id) != plannedAt) {
            LogBuffer.i("STAGE=TASK_SKIPPED reason=STALE_OR_DUPLICATE id=" + id);
            return;
        }

        // 即使本次已过期或停留时间无效，仍需恢复下一次排程。
        boolean first = TaskRepository.consumePlan(context, id, plannedAt);
        ScheduleManager.rescheduleAfterFire(context, id);
        if (!first) {
            LogBuffer.i("STAGE=TASK_SKIPPED reason=ALREADY_CONSUMED id=" + id);
            return;
        }
        String pkg = Config.targetPackage(context);
        int stay = task.optInt("stay", Config.defaultStay(context));
        if (stay <= 0) {
            LogBuffer.i("STAGE=TASK_SKIPPED reason=INVALID_CONFIG id=" + id);
            return;
        }
        TaskRequest request = new TaskRequest(id, plannedAt, stay, pkg);
        if (!queue.offer(request, now)) {
            LogBuffer.i("STAGE=TASK_SKIPPED reason=EXPIRED_OR_DUPLICATE id=" + id);
            return;
        }
        LogBuffer.i("STAGE=TASK_QUEUED id=" + id + " delayMs=" + (now - plannedAt));
        if (TaskExecutor.current() == null) {
            startService(context.getApplicationContext());
        }
    }

    /** 队首才获得前台资源，重新核对排队期间的停用、删除和目标应用变更。 */
    public static TaskRequest next(Context c) {
        TaskRequest request;
        while ((request = queue.poll()) != null) {
            JSONObject task = TaskRepository.find(c, request.taskId);
            if (task != null && task.optBoolean("on", true) && request.targetPackage.equals(Config.targetPackage(c))) {
                return request;
            }
            LogBuffer.i("STAGE=TASK_SKIPPED reason=CONFIG_CHANGED id=" + request.taskId);
        }
        return null;
    }

    public static void remove(long id, boolean stopActive) {
        queue.remove(id);
        TaskExecutor active = TaskExecutor.current();
        if (active != null && active.context().taskId == id
                && (stopActive || active.context().status() == TaskContext.Status.PENDING)) {
            active.stopEarly();
        }
    }

    public static boolean hasPending(Context c) {
        return queue.hasReady(Config.targetPackage(c));
    }

    public static void clearPending() {
        queue.clear();
    }

    private static void startService(Context app) {
        Intent intent = new Intent(app, WakeupService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                app.startForegroundService(intent);
            } else {
                app.startService(intent);
            }
        } catch (RuntimeException e) {
            LogBuffer.e("STAGE=FGS_START_FAIL", e);
            launchDirect(app);
        }
    }

    /** 保留原服务启动失败时的直接启动入口，仍使用相同的排队规则和执行身份。 */
    private static void launchDirect(Context app) {
        TaskRequest request = next(app);
        if (request == null) {
            return;
        }
        TaskExecutor execution = TaskExecutor.begin(request);
        execution.scheduleExpiry(() -> {
            if (hasPending(app)) {
                startService(app);
            } else {
                queue.clear();
                ClickAccessibilityService.performAutoExit();
            }
        });
        try {
            app.startActivity(new Intent(app, LaunchActivity.class)
                    .putExtra(LaunchActivity.EXTRA_EXECUTION_ID, request.executionId)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            execution.launchFailed();
            LogBuffer.e("STAGE=BAL_FALLBACK_FAIL", e);
        }
    }
}
