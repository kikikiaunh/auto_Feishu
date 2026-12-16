package com.aunh.timedwake.application.task;

import android.content.Context;

import com.aunh.timedwake.application.schedule.DailySchedule;
import com.aunh.timedwake.application.schedule.ScheduleManager;
import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.task.TaskRepository;
import com.aunh.timedwake.platform.alarm.AlarmScheduler;
import com.aunh.timedwake.platform.notification.TaskAlerts;

import org.json.JSONException;
import org.json.JSONObject;

/** 任务编辑和排程的统一入口。先保存配置，排程失败时仍保留用户已保存的数据。 */
public final class TaskManager {
    private final Context context;

    public TaskManager(Context context) {
        this.context = context.getApplicationContext();
    }

    public String setEnabled(JSONObject item, boolean on) {
        try {
            item.put("on", on);
        } catch (JSONException e) {
            LogBuffer.e("STAGE=DAILY_TOGGLE_FAIL", e);
            return "更新任务失败";
        }
        TaskRepository.save(context, item);
        TaskHealthChecker.updateJob(context);
        TaskScheduler.remove(item.optLong("id"), !on);
        if (on) {
            long next = DailySchedule.nextOccurrence(context, item);
            String error = ScheduleManager.scheduleDaily(context, item, next);
            if (error != null) {
                TaskAlerts.show(context, item.optLong("id"), 0, "ALARM");
                return "开启失败：" + error;
            }
        } else {
            AlarmScheduler.cancelDaily(context, item.optLong("id"));
        }
        return null;
    }

    public String saveDaily(JSONObject existing, int h, int m, int stay, int delayMinutes, boolean on,
                           int rep, boolean skipHoliday, boolean includeMakeup, TaskRepository.PunchType punch) {
        long id = existing != null ? existing.optLong("id") : System.currentTimeMillis();
        try {
            JSONObject item = new JSONObject()
                    .put("id", id).put("h", h).put("m", m)
                    .put("stay", stay).put("delayMinutes", delayMinutes).put("on", on)
                    .put("punchType", punch.name())
                    .put("rep", rep)
                    .put("skipHoliday", skipHoliday)
                    .put("includeMakeup", includeMakeup);
            TaskRepository.save(context, item);
            TaskHealthChecker.updateJob(context);
            TaskScheduler.remove(id, !on);
            if (on) {
                long next = DailySchedule.nextOccurrence(context, item);
                String error = ScheduleManager.scheduleDaily(context, item, next);
                if (error != null) {
                    TaskAlerts.show(context, id, 0, "ALARM");
                    return "保存了，但排程失败：" + error;
                } else {
                    return "已保存 · 下次 " + DailySchedule.formatDay(next);
                }
            } else {
                AlarmScheduler.cancelDaily(context, id);
                return "已保存（当前停用）";
            }
        } catch (JSONException e) {
            LogBuffer.e("STAGE=DAILY_SAVE_FAIL", e);
            return "保存失败";
        }
    }

    public void deleteDaily(long id) {
        TaskRepository.delete(context, id);
        TaskHealthChecker.updateJob(context);
        TaskScheduler.remove(id, true);
        AlarmScheduler.cancelDaily(context, id);
        LogBuffer.i("STAGE=DAILY_DELETED id=" + id);
    }
}
