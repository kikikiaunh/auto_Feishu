package com.aunh.timedwake.application.schedule;

import android.content.Context;

import com.aunh.timedwake.application.task.TaskContext;
import com.aunh.timedwake.application.task.TaskExecutor;
import com.aunh.timedwake.application.task.TaskRecovery;
import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.data.task.TaskRepository;
import com.aunh.timedwake.platform.alarm.AlarmScheduler;
import com.aunh.timedwake.platform.notification.TaskAlerts;

import org.json.JSONArray;
import org.json.JSONObject;

/** 决定下一次执行时间和是否重排，Android 闹钟注册由平台层负责。 */
public final class ScheduleManager {
    private ScheduleManager() {
    }

    /** 使用本次已计算的下次触发时间（毫秒），仅系统登记成功时返回 null。 */
    public static String scheduleDaily(Context c, JSONObject item, long at) {
        long id = item.optLong("id");
        if (!item.optBoolean("on", true)) {
            AlarmScheduler.cancelDaily(c, id);
            return "任务已停用";
        }
        if (!AlarmScheduler.canScheduleExact(c)) {
            TaskRepository.clearPlan(c, id);
            LogBuffer.i("STAGE=DAILY_BLOCKED id=" + id + " reason=SCHEDULE_EXACT_ALARM_NOT_GRANTED");
            return "未授予「闹钟和提醒」权限";
        }
        int h = item.optInt("h", -1);
        int m = item.optInt("m", -1);
        if (h < 0 || h > 23 || m < 0 || m > 59) {
            AlarmScheduler.cancelDaily(c, id);
            LogBuffer.i("STAGE=DAILY_SKIP id=" + id + " reason=BAD_TIME h=" + h + " m=" + m);
            return "时间非法";
        }
        if (at <= 0) {
            AlarmScheduler.cancelDaily(c, id);
            LogBuffer.i("STAGE=DAILY_NO_MATCH id=" + id + " reason=NO_DATE_IN_400_DAYS");
            return "没有匹配日期";
        }
        return AlarmScheduler.scheduleDaily(c, item, at);
    }

    /** 先清理所有旧请求码，再批量注册，避免两个旧 ID 相撞时误删刚登记的闹钟。 */
    public static void migrateIfNeeded(Context c) {
        if (!c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).getBoolean("alarm_data_id", false)) {
            // 迁移后紧接着执行恢复检查，由恢复检查统一报告缺少的权限。
            scheduleAll(c, false);
        }
    }

    /** 首次迁移与系统时间、时区变更后重新计算未来计划。 */
    public static int scheduleAll(Context c, boolean reportConditions) {
        JSONArray arr = TaskRepository.dailyList(c);
        if (arr == null) {
            if (reportConditions) {
                TaskAlerts.show(c, 0, 0, "TASK_LIST");
            }
            return 0;
        }
        if (!c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).getBoolean("alarm_data_id", false)) {
            for (int i = 0; i < arr.length(); i++) {
                AlarmScheduler.cancelLegacy(c, arr.optJSONObject(i).optLong("id"));
            }
            c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).edit().putBoolean("alarm_data_id", true).remove("last_trigger_at").apply();
        }
        int n = 0;
        boolean exact = AlarmScheduler.canScheduleExact(c);
        boolean alarmBlocked = false;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (!o.optBoolean("on", true)) {
                continue;
            }
            // 校时或旧版迁移时丢弃未执行的旧时间点，正在前台的实例仍由原计时器交接。
            long id = o.optLong("id");
            TaskContext active = TaskExecutor.runningTask();
            if (active == null || active.taskId != id) {
                c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).edit().remove("run:" + id).apply();
            }
            if (!exact) {
                TaskRepository.clearPlan(c, id);
                alarmBlocked = true;
                continue;
            }
            long next = DailySchedule.nextOccurrence(c, o);
            if (scheduleDaily(c, o, next) == null) {
                n++;
            } else if (next > 0) {
                TaskAlerts.show(c, id, 0, "ALARM");
            }
        }
        if (alarmBlocked && reportConditions) {
            TaskAlerts.show(c, 0, 0, "ALARM");
        }
        return n;
    }

    /** 在主线程消费任务后，沿用本次已核实的任务配置续排下一次。 */
    public static void rescheduleAfterFire(Context c, JSONObject task) {
        if (scheduleDaily(c, task, DailySchedule.nextOccurrence(c, task)) != null) {
            TaskAlerts.show(c, task.optLong("id"), 0, "ALARM");
        }
    }

    /** 同步完成时先核对到期任务，再按新日历和最新配置重排未来计划。 */
    public static int rescheduleIfChanged(Context c) {
        return TaskRecovery.reconcile(c, false);
    }
}
