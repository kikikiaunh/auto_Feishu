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

import java.util.HashSet;
import java.util.Set;

/** 主线程检查最近一轮与下一次计划。只补登记过的到期计划，不能根据当前时间凭空补做。 */
public final class TaskRecovery {
    private TaskRecovery() {
    }

    /** handledId 是本次广播已处理的任务。其他恢复入口传 null，返回成功登记的闹钟总数。 */
    public static int reconcile(Context c, boolean rebuild, Long handledId) {
        JSONArray tasks = TaskRepository.dailyList(c);
        if (tasks == null) {
            TaskAlerts.show(c, 0, 0, "TASK_LIST");
            return 0;
        }
        boolean exact = AlarmScheduler.canScheduleExact(c);
        boolean alarmBlocked = false;
        int count = 0;
        // 兼容旧列表的重复 ID。一次检查内同一计划即使消费或登记失败，也不再重复处理。
        Set<Long> handled = new HashSet<>();
        if (handledId != null) {
            handled.add(handledId);
        }
        for (int i = 0; i < tasks.length(); i++) {
            JSONObject task = tasks.optJSONObject(i);
            long id = task.optLong("id");
            // 与 TaskRepository.find 一致，旧数据出现重复 ID 时以第一条记录为准。
            if (!handled.add(id) || !task.optBoolean("on", true)) {
                continue;
            }
            // 已到期计划由 consume 统一恢复、消费并续排。未获精确闹钟权限时仍可恢复已入队的轮次。
            long planned = TaskRepository.plannedAt(c, id);
            if (exact && planned > 0 && planned <= System.currentTimeMillis()) {
                if (TaskScheduler.consume(c, task, planned)) {
                    count++;
                }
                continue;
            }
            TaskRun run = TaskRun.read(c, id);
            if (run != null) {
                TaskScheduler.restore(c, task, run);
            }
            if (!exact) {
                // 缺少精确闹钟权限时不能重新登记，先撤销不再符合星期的未消费计划。
                if (planned > 0 && TaskRepository.consumedAt(c, id) != planned
                        && !DailySchedule.decide(TaskRepository.plannedDay(c, id, planned), DailySchedule.rep(task))) {
                    TaskRepository.clearPlan(c, id);
                }
                alarmBlocked = true;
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
