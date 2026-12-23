package com.aunh.timedwake.application.task;

import android.content.Context;

import com.aunh.timedwake.application.schedule.DailySchedule;
import com.aunh.timedwake.application.schedule.ScheduleManager;
import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.task.TaskRepository;
import com.aunh.timedwake.data.task.TaskRun;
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
            // 写入失败时，首页仍持有原来的开关状态。
            item = new JSONObject(item.toString()).put("on", on);
        } catch (JSONException e) {
            LogBuffer.e("STAGE=DAILY_TOGGLE_FAIL", e);
            return "更新任务失败";
        }
        if (!TaskRepository.save(context, item)) {
            return "无法读写任务列表，开关未更改";
        }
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

    /** 保存前在主线程核对本轮。前台实例以实际交接为界，等待和恢复沿用原任务的出队时限。 */
    public boolean hasActiveRun(JSONObject existing) {
        long id = existing.optLong("id");
        TaskContext active = TaskExecutor.runningTask();
        if (active != null && active.taskId == id) {
            return true;
        }
        TaskRun run = TaskRun.read(context, id);
        return run != null && run.matches() && new TaskRequest(context, existing, run).canStart(System.currentTimeMillis());
    }

    /** 返回 null 表示未保存，需要保留编辑内容。排程失败时任务已保存，返回具体提示。 */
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
            if (!TaskRepository.save(context, item)) {
                return null;
            }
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
            return null;
        }
    }

    public boolean deleteDaily(long id) {
        if (!TaskRepository.delete(context, id)) {
            return false;
        }
        TaskHealthChecker.updateJob(context);
        TaskScheduler.remove(id, true);
        AlarmScheduler.cancelDaily(context, id);
        LogBuffer.i("STAGE=DAILY_DELETED id=" + id);
        return true;
    }
}
