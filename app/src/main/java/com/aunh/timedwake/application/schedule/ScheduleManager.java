package com.aunh.timedwake.application.schedule;

import android.content.Context;
import android.content.SharedPreferences;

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

import java.util.HashSet;
import java.util.Set;

/** 决定下一次执行时间和是否重排，Android 闹钟注册由平台层负责。 */
public final class ScheduleManager {
    private ScheduleManager() {
    }

    /** 从高级设置保存范围。空值删除数字，关开关时调用方传回之前保存的数字。 */
    public static boolean setRandomRange(Context c, boolean enabled, Integer minutes) {
        SharedPreferences prefs = c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE);
        boolean previous = prefs.getBoolean(Config.K_DAILY_RANDOM_ENABLED, false);
        Integer saved = prefs.contains(Config.K_DAILY_RANDOM_MINUTES) ? prefs.getInt(Config.K_DAILY_RANDOM_MINUTES, 0) : null;
        if (previous == enabled && java.util.Objects.equals(saved, minutes)) {
            return true;
        }
        int range = enabled && minutes != null ? minutes : 0;
        boolean changed = range != Config.dailyRandomMinutes(c);
        SharedPreferences.Editor edit = prefs.edit().putBoolean(Config.K_DAILY_RANDOM_ENABLED, enabled);
        SharedPreferences.Editor rollback = prefs.edit().putBoolean(Config.K_DAILY_RANDOM_ENABLED, previous);
        if (minutes == null) {
            edit.remove(Config.K_DAILY_RANDOM_MINUTES);
        } else {
            edit.putInt(Config.K_DAILY_RANDOM_MINUTES, minutes);
        }
        if (saved == null) {
            rollback.remove(Config.K_DAILY_RANDOM_MINUTES);
        } else {
            rollback.putInt(Config.K_DAILY_RANDOM_MINUTES, saved);
        }

        // 和配置一起撤销未来计划的有效标记，防止旧时刻恰在新范围内被误复用。
        // 到期计划由 reconcile 按原时间消费，已入队和执行中的记录不参与这次更新。
        if (changed) {
            JSONArray tasks = TaskRepository.dailyList(c);
            if (tasks == null) {
                TaskAlerts.show(c, 0, 0, "TASK_LIST");
                return false;
            }
            long now = System.currentTimeMillis();
            for (int i = 0; i < tasks.length(); i++) {
                long id = tasks.optJSONObject(i).optLong("id");
                long at = TaskRepository.plannedAt(c, id);
                if (at > now) {
                    edit.remove("planned:" + id);
                    rollback.putLong("planned:" + id, at);
                }
            }
        }
        if (!edit.commit()) {
            rollback.apply();
            return false;
        }
        if (changed) {
            rescheduleIfChanged(c);
        }
        return true;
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

    public static boolean needsMigration(Context c) {
        return !c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).getBoolean("alarm_data_id", false);
    }

    /** 首次迁移与系统时间、时区变更后重新计算未来计划。 */
    public static int scheduleAll(Context c) {
        JSONArray arr = TaskRepository.dailyList(c);
        if (arr == null) {
            TaskAlerts.show(c, 0, 0, "TASK_LIST");
            return 0;
        }
        // 先清理全部旧请求码，避免 ID 相撞时误删刚登记的闹钟。
        if (needsMigration(c)) {
            for (int i = 0; i < arr.length(); i++) {
                AlarmScheduler.cancelLegacy(c, arr.optJSONObject(i).optLong("id"));
            }
            c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).edit().putBoolean("alarm_data_id", true).remove("last_trigger_at").apply();
        }
        int n = 0;
        boolean exact = AlarmScheduler.canScheduleExact(c);
        boolean alarmBlocked = false;
        Set<Long> handled = new HashSet<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            long id = o.optLong("id");
            if (!handled.add(id) || !o.optBoolean("on", true)) {
                continue;
            }
            // 校时或旧版迁移时丢弃未执行的旧时间点，正在前台的实例仍由原计时器交接。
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
        if (alarmBlocked) {
            TaskAlerts.show(c, 0, 0, "ALARM");
        }
        return n;
    }

    /** 在主线程消费任务后，沿用本次已核实的任务配置续排下一次。 */
    public static boolean rescheduleAfterFire(Context c, JSONObject task) {
        long next = DailySchedule.nextOccurrence(c, task);
        if (scheduleDaily(c, task, next) == null) {
            return true;
        }
        if (next > 0) {
            TaskAlerts.show(c, task.optLong("id"), 0, "ALARM");
        }
        return false;
    }

    /** 日历或随机范围改变后先核对到期任务，再按最新配置安排未来计划。 */
    public static int rescheduleIfChanged(Context c) {
        return TaskRecovery.reconcile(c, false, null);
    }
}
