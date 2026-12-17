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
        resuming = run.phase() != TaskRun.Phase.WAITING;
        taskId = run.id;
        scheduledAt = run.at;
        stayMinutes = task.optInt("stay", Config.defaultStay(c));
        maxDelayMs = TaskRepository.delayMinutes(task) * 60000L;
        targetPackage = run.pkg;
    }

    /** 从原计划时刻到允许延迟的最后一毫秒均可开始。 */
    boolean canStart(long now) {
        // 只允许新请求使用启动宽限期。已出队的执行或停留到期即失效，不能退回等待阶段。
        if (resuming) {
            return now >= scheduledAt && now < run.deadlineAt();
        }
        return now >= scheduledAt && now - scheduledAt <= maxDelayMs;
    }

    @Override
    public int compareTo(TaskRequest other) {
        // 已经取得过前台的轮次优先恢复剩余执行或停留，其余请求仍按原计划、入队顺序排列。
        if (resuming != other.resuming) {
            return resuming ? -1 : 1;
        }
        int timeOrder = Long.compare(scheduledAt, other.scheduledAt);
        return timeOrder != 0 ? timeOrder : Long.compare(run.order, other.run.order);
    }
}
