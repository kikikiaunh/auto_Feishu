package com.aunh.timedwake.application.task;

import android.content.Context;

import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.data.task.TaskRepository;
import com.aunh.timedwake.data.task.TaskRun;

import org.json.JSONObject;

import java.util.UUID;

/** 每次恢复分配新执行标识以隔离异步回调，继续使用原计划时间和已保存的业务阶段。 */
public final class TaskRequest implements Comparable<TaskRequest> {
    final long maxDelayMs;
    final TaskRun run;
    final boolean resuming;

    public final long taskId;
    public final long scheduledAt;
    public final String executionId = UUID.randomUUID().toString();
    public final int stayMinutes;
    public final String targetPackage;

    TaskRequest(Context c, JSONObject task, TaskRun run) {
        this.run = run;
        resuming = run.until() > 0;
        taskId = run.id;
        scheduledAt = run.at;
        stayMinutes = task.optInt("stay", Config.defaultStay(c));
        maxDelayMs = TaskRepository.delayMinutes(task) * 60000L;
        targetPackage = run.pkg;
    }

    /** 从原计划时刻到允许延迟的最后一毫秒均可开始。 */
    boolean canStart(long now) {
        // 已经出队的轮次只能使用原先剩余的停留时间，不能再取得完整一轮。
        if (run.phase() == TaskRun.Phase.EXPIRED || run.phase() == TaskRun.Phase.CANCELLED) {
            return false;
        }
        if (run.until() > 0) {
            return now >= scheduledAt && now < run.until();
        }
        return !run.terminal() && now >= scheduledAt && now - scheduledAt <= maxDelayMs;
    }

    @Override
    public int compareTo(TaskRequest other) {
        // 中断前已取得前台的轮次优先恢复剩余停留，其余请求仍按原计划、入队顺序排列。
        if (resuming != other.resuming) {
            return resuming ? -1 : 1;
        }
        int timeOrder = Long.compare(scheduledAt, other.scheduledAt);
        return timeOrder != 0 ? timeOrder : Long.compare(run.order, other.run.order);
    }
}
