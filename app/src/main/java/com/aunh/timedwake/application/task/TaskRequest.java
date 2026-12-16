package com.aunh.timedwake.application.task;

import java.util.UUID;

/** 一次计划触发的不可变请求。计划时间用于判断是否过期，运行标识用于隔离异步回调。 */
public final class TaskRequest implements Comparable<TaskRequest> {
    // 排队、节假日重排和首页共同使用同一个等待上限，包含第五分钟的边界。
    public static final long MAX_DELAY_MS = 5 * 60 * 1000L;
    private static long sequence;

    public final long taskId;
    public final long scheduledAt;
    public final String executionId = UUID.randomUUID().toString();
    public final int stayMinutes;
    public final String targetPackage;
    private final long order = sequence++;

    TaskRequest(long taskId, long scheduledAt, int stayMinutes, String targetPackage) {
        this.taskId = taskId;
        this.scheduledAt = scheduledAt;
        this.stayMinutes = stayMinutes;
        this.targetPackage = targetPackage;
    }

    /** 从计划时刻到第五分钟结束（含边界）可以开始，已开始的任务不再判断此期限。 */
    boolean canStart(long now) {
        return now >= scheduledAt && now - scheduledAt <= MAX_DELAY_MS;
    }

    @Override
    public int compareTo(TaskRequest other) {
        int timeOrder = Long.compare(scheduledAt, other.scheduledAt);
        return timeOrder != 0 ? timeOrder : Long.compare(order, other.order);
    }
}
