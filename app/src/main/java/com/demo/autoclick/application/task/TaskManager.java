package com.demo.autoclick.application.task;

import android.content.Context;

import com.demo.autoclick.application.schedule.DailySchedule;
import com.demo.autoclick.application.schedule.ScheduleManager;
import com.demo.autoclick.common.log.LogBuffer;
import com.demo.autoclick.data.task.TaskRepository;
import com.demo.autoclick.platform.alarm.AlarmScheduler;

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
            return null;
        }
        TaskRepository.save(context, item);
        if (on) {
            long next = DailySchedule.nextOccurrence(context, item);
            String error = ScheduleManager.scheduleDaily(context, item, next);
            if (error != null && error.startsWith("失败")) {
                return "开启失败：" + error;
            }
        } else {
            AlarmScheduler.cancelDaily(context, item.optLong("id"));
        }
        return null;
    }

    public String saveDaily(JSONObject existing, int h, int m, int stay, boolean on,
                           int rep, boolean skipHoliday, boolean includeMakeup, TaskRepository.PunchType punch) {
        long id = existing != null ? existing.optLong("id") : System.currentTimeMillis();
        try {
            JSONObject item = new JSONObject()
                    .put("id", id).put("h", h).put("m", m)
                    .put("stay", stay).put("on", on)
                    .put("punchType", punch.name())
                    .put("rep", rep)
                    .put("skipHoliday", skipHoliday)
                    .put("includeMakeup", includeMakeup);
            TaskRepository.save(context, item);
            if (on) {
                long next = DailySchedule.nextOccurrence(context, item);
                String error = ScheduleManager.scheduleDaily(context, item, next);
                if (error != null && error.startsWith("失败")) {
                    return "保存了，但排程失败：" + error;
                } else if (next <= 0) {
                    return "已保存，但规则在未来一年内没有匹配日期";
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
        AlarmScheduler.cancelDaily(context, id);
        LogBuffer.i("STAGE=DAILY_DELETED id=" + id);
    }
}
