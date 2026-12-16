package com.aunh.timedwake.application.task;

import android.content.Context;

import com.aunh.timedwake.application.schedule.DailySchedule;
import com.aunh.timedwake.application.schedule.ScheduleManager;
import com.aunh.timedwake.data.task.TaskRepository;
import com.aunh.timedwake.data.task.TaskRun;
import com.aunh.timedwake.platform.alarm.AlarmScheduler;
import com.aunh.timedwake.platform.notification.TaskAlerts;

import org.json.JSONArray;
import org.json.JSONObject;

/** 主线程检查最近一轮与下一次计划。只补登记过的到期计划，不能根据当前时间凭空补做。 */
public final class TaskRecovery {
    private TaskRecovery() {
    }

    public static int reconcile(Context c, boolean rebuild) {
        JSONArray tasks = TaskRepository.dailyList(c);
        if (tasks == null) {
            TaskAlerts.show(c, 0, 0, "TASK_LIST");
            return 0;
        }
        boolean exact = AlarmScheduler.canScheduleExact(c);
        boolean alarmBlocked = false;
        int count = 0;
        for (int i = 0; i < tasks.length(); i++) {
            JSONObject task = tasks.optJSONObject(i);
            if (!task.optBoolean("on", true)) {
                continue;
            }
            long id = task.optLong("id");
            TaskRun run = TaskRun.read(c, id);
            if (run != null) {
                TaskScheduler.restore(c, task, run);
            }
            if (!exact) {
                alarmBlocked = true;
                continue;
            }
            // 先检查原计划再判断是否续排。开机和任务广播先后到达都只能消费一次。
            long planned = TaskRepository.plannedAt(c, id);
            if (planned > 0 && planned <= System.currentTimeMillis()) {
                TaskScheduler.consume(c, task, planned);
                continue;
            }
            long next = DailySchedule.nextOccurrence(c, task);
            if (planned == next && (next <= 0 || (!rebuild && AlarmScheduler.hasToken(c, id)))) {
                continue;
            }
            if (ScheduleManager.scheduleDaily(c, task, next) == null) {
                count++;
            } else if (next > 0) {
                TaskAlerts.show(c, id, 0, "ALARM");
            }
        }
        // 精确闹钟权限对整个应用生效，同一次巡检只报告一次。单个闹钟登记失败仍保留任务 ID。
        if (alarmBlocked) {
            TaskAlerts.show(c, 0, 0, "ALARM");
        }
        TaskScheduler.dispatch(c);
        return count;
    }
}
