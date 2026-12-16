package com.aunh.timedwake.application.task;

import android.os.SystemClock;

/** 一次闹钟触发对应一个上下文。业务执行结束后，原定的亮屏时间仍由唤醒服务维持。 */
public final class TaskContext {
    public enum Status {
        PENDING, RUNNING, SUCCESS, FAILED, SKIPPED, TIMEOUT, CANCELLED
    }

    public final long taskId;
    public final long scheduledAt;
    public final String executionId;
    public final int stayMinutes;
    // 与 Handler 使用同一时间基准，手动校时不会让首页倒计时和交接时刻脱节。
    public final long expiresAtUptimeMs;
    private Status status = Status.PENDING;

    TaskContext(TaskRequest request) {
        this.taskId = request.taskId;
        this.scheduledAt = request.scheduledAt;
        this.executionId = request.executionId;
        this.stayMinutes = request.stayMinutes;
        long remaining = Math.min(stayMinutes * 60000L, request.run.until() - System.currentTimeMillis());
        this.expiresAtUptimeMs = SystemClock.uptimeMillis() + Math.max(0L, remaining);
    }

    public Status status() {
        return status;
    }

    void setStatus(Status status) {
        this.status = status;
    }
}
