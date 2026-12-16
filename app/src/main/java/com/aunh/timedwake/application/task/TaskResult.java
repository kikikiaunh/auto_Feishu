package com.aunh.timedwake.application.task;

/** 仅表示终态，运行中的步骤持有回调等待事件。 */
public final class TaskResult {
    public static final TaskResult SUCCESS = new TaskResult(TaskContext.Status.SUCCESS, "OK");
    public static final TaskResult CANCELLED = new TaskResult(TaskContext.Status.CANCELLED, "CANCELLED");
    public static final TaskResult TIMEOUT = new TaskResult(TaskContext.Status.TIMEOUT, "TIMEOUT");

    public final TaskContext.Status status;
    public final String reason;

    private TaskResult(TaskContext.Status status, String reason) {
        this.status = status;
        this.reason = reason;
    }

    public static TaskResult failed(String reason) {
        return new TaskResult(TaskContext.Status.FAILED, reason);
    }

    public static TaskResult skipped(String reason) {
        return new TaskResult(TaskContext.Status.SKIPPED, reason);
    }
}
