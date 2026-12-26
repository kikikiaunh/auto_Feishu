package com.aunh.timedwake.application.task;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import com.aunh.timedwake.ClickAccessibilityService;
import com.aunh.timedwake.LaunchActivity;
import com.aunh.timedwake.WakeupService;
import com.aunh.timedwake.application.schedule.DailySchedule;
import com.aunh.timedwake.application.schedule.ScheduleManager;
import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.task.TaskRepository;
import com.aunh.timedwake.data.task.TaskRun;
import com.aunh.timedwake.platform.alarm.AlarmScheduler;
import com.aunh.timedwake.platform.notification.TaskAlerts;
import com.aunh.timedwake.platform.power.WakeLockController;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Calendar;

/** 主线程协调广播、排队、取消和交接。只有当前计划能产生请求，同一计划只消费一次。 */
public final class TaskScheduler {
    private static final TaskQueue queue = new TaskQueue();
    private static final Handler timer = new Handler(Looper.getMainLooper());

    private TaskScheduler() {
    }

    public static void enqueue(Context context, long id, long plannedAt) {
        JSONArray tasks = TaskRepository.dailyList(context);
        if (tasks == null) {
            TaskAlerts.show(context, 0, 0, "TASK_LIST");
            return;
        }
        JSONObject task = TaskRepository.find(tasks, id);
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

        consume(context, task, plannedAt);
        // 只恢复其他任务。本次消费或续排失败也不能在同一广播中再次尝试。
        TaskRecovery.reconcile(context, false, id);
    }

    /** 返回是否成功登记了下一次闹钟。消费失败保留原计划，后续独立检查仍按原计划判断有效期。 */
    static boolean consume(Context c, JSONObject task, long plannedAt) {
        long id = task.optLong("id");
        // 广播和巡检只核对尚未消费的原计划日。0 表示本次不创建新轮次。
        int dayToConsume = 0;
        if (TaskRepository.consumedAt(c, id) != plannedAt) {
            Calendar plannedDay = TaskRepository.plannedDay(c, id, plannedAt);
            if (DailySchedule.decide(plannedDay, DailySchedule.rep(task))) {
                dayToConsume = TaskRepository.dayKey(plannedDay);
            } else {
                // 旧版补班计划可能已到期。只撤销该登记，保留上一轮的排队、回切和消费记录。
                TaskRepository.clearPlan(c, id);
                LogBuffer.i("STAGE=TASK_SKIPPED reason=WEEKDAY_MISMATCH id=" + id + " plannedAt=" + plannedAt);
            }
        }
        TaskRun run;
        if (dayToConsume != 0) {
            run = TaskRun.consume(c, id, plannedAt, dayToConsume);
            if (run == null) {
                return false;
            }
        } else {
            // 已消费或已跳过的计划只能恢复已有记录，不重置执行或停留时间。
            run = TaskRun.read(c, id);
        }
        if (run != null) {
            restore(c, task, run);
        }
        return ScheduleManager.rescheduleAfterFire(c, task);
    }

    static void restore(Context c, JSONObject task, TaskRun run) {
        TaskContext active = TaskExecutor.runningTask();
        if (active != null && active.taskId == run.id && active.scheduledAt == run.at) {
            return;
        }
        if (!run.matches() || (run.terminal() && run.deadlineAt() <= System.currentTimeMillis())) {
            return;
        }
        TaskRequest request = new TaskRequest(c, task, run);
        // 0 只跳过完成后的停留，仍需要完整执行任务。
        if (request.stayMinutes < 0 || request.stayMinutes > 120) {
            if (!run.mark(TaskRun.Phase.CANCELLED)) {
                TaskAlerts.show(c, run.id, run.at, "STORAGE");
            }
            return;
        }
        long now = System.currentTimeMillis();
        if (queue.offer(request, now)) {
            LogBuffer.i("STAGE=TASK_QUEUED id=" + run.id + " delayMs=" + (now - run.at));
        }
    }

    /** 服务开关已开但尚未绑定时等待连接事件，截止后清理。不会用轮询反复唤醒手机。 */
    static void dispatch(Context c) {
        Context app = c.getApplicationContext();
        timer.removeCallbacksAndMessages(null);
        long now = System.currentTimeMillis();
        long end = queue.prune(now);
        if (end == Long.MAX_VALUE) {
            return;
        }
        timer.postDelayed(() -> dispatch(app), Math.max(1L, end - now));
        if (TaskExecutor.current() == null && (queue.restoringStay() || !waitingForService(app))) {
            startService(app);
        }
    }

    private static boolean waitingForService(Context c) {
        return !ClickAccessibilityService.isConnected() && ClickAccessibilityService.isEnabled(c);
    }

    /** 所有启动途径在获得前台资源之前再次核对配置、有效期和连接状态。 */
    public static TaskRequest next(Context c) {
        boolean stayOnly = waitingForService(c);
        if (stayOnly && !queue.restoringStay()) {
            dispatch(c);
            return null;
        }
        JSONArray tasks = TaskRepository.dailyList(c);
        if (tasks == null) {
            TaskAlerts.show(c, 0, 0, "TASK_LIST");
            return null;
        }
        TaskRequest request;
        while ((request = queue.poll(stayOnly)) != null) {
            JSONObject task = TaskRepository.find(tasks, request.taskId);
            if (task == null || !task.optBoolean("on", true)) {
                continue;
            }
            if (request.run.start()) {
                return request;
            }
            TaskAlerts.show(c, request.taskId, request.scheduledAt, "STORAGE");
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

    public static boolean hasPending() {
        return queue.hasReady();
    }

    public static void clearPending() {
        timer.removeCallbacksAndMessages(null);
        queue.clear();
    }

    private static void startService(Context app) {
        Intent intent = new Intent(app, WakeupService.class);
        try {
            // 相邻闹钟可能都申请启动，WakeupService 只在没有当前实例时接管队首。
            ComponentName service = Build.VERSION.SDK_INT >= 26 ? app.startForegroundService(intent) : app.startService(intent);
            if (service != null) {
                return;
            }
            LogBuffer.i("STAGE=FGS_START_FAIL reason=NO_SERVICE");
        } catch (RuntimeException e) {
            LogBuffer.e("STAGE=FGS_START_FAIL", e);
        }
        launchDirect(app);
    }

    /** 保留原服务启动失败时的直接启动入口，仍使用相同的排队规则和执行身份。 */
    private static void launchDirect(Context app) {
        TaskRequest request = next(app);
        if (request == null) {
            return;
        }
        TaskExecutor execution = TaskExecutor.begin(app, request);
        // 直接启动路径没有前台服务持锁，同样需要覆盖业务与后续停留，并在本轮结束时归还。
        WakeLockController power = new WakeLockController();
        power.acquire(app, execution.context().wakeDurationMs());
        execution.scheduleExpiry(() -> {
            power.release("DIRECT_HANDOFF");
            queue.prune(System.currentTimeMillis());
            if (hasPending()) {
                startService(app);
            } else {
                queue.clear();
                ClickAccessibilityService.performAutoExit();
            }
        });
        if (execution.context().status() != TaskContext.Status.PENDING) {
            return;
        }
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
