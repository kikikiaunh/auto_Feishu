package com.demo.autoclick.application.task;

/** 一次闹钟触发对应一个上下文。业务执行结束后，原定的亮屏时间仍由唤醒服务维持。 */
public final class TaskContext {
    public enum Status {
        PENDING, RUNNING, SUCCESS, FAILED, SKIPPED, TIMEOUT, CANCELLED
    }

    public final long taskId;
    public final int stayMinutes;
    public final long startedAtMs;
    private Status status = Status.PENDING;

    TaskContext(long taskId, int stayMinutes) {
        this.taskId = taskId;
        this.stayMinutes = stayMinutes;
        this.startedAtMs = System.currentTimeMillis();
    }

    public Status status() {
        return status;
    }

    void setStatus(Status status) {
        this.status = status;
    }
}
