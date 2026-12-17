package com.aunh.timedwake.application.task;

import android.os.SystemClock;

import com.aunh.timedwake.data.task.TaskRun;

/** 一次出队对应一个上下文。业务状态和完成后的等待分开保存，停留期间仍可显示业务结果。 */
public final class TaskContext {
    public enum Status {
        PENDING, RUNNING, SUCCESS, FAILED, SKIPPED, TIMEOUT, CANCELLED
    }

    public final long taskId;
    public final long scheduledAt;
    public final String executionId;
    public final int stayMinutes;
    private final TaskRun run;
    final long executionDeadlineElapsedMs;
    private long stayDeadlineElapsedMs;
    int accountTotal;
    private Status status = Status.PENDING;

    TaskContext(TaskRequest request) {
        this.taskId = request.taskId;
        this.scheduledAt = request.scheduledAt;
        this.executionId = request.executionId;
        this.stayMinutes = request.stayMinutes;
        run = request.run;
        // 进程恢复时只换算剩余时间。运行中的倒计时用单调时钟，避免校时影响当前阶段。
        if (run.terminal()) {
            executionDeadlineElapsedMs = 0;
            beginStay();
        } else {
            long left = Math.min(TaskRun.EXECUTION_LIMIT_MS, run.deadlineAt() - System.currentTimeMillis());
            executionDeadlineElapsedMs = SystemClock.elapsedRealtime() + Math.max(0L, left);
        }
    }

    void beginStay() {
        long left = Math.min(stayMinutes * 60000L, run.deadlineAt() - System.currentTimeMillis());
        stayDeadlineElapsedMs = SystemClock.elapsedRealtime() + Math.max(0L, left);
    }

    public boolean staying() {
        return stayDeadlineElapsedMs > 0;
    }

    public long remainingMs() {
        long end = staying() ? stayDeadlineElapsedMs : executionDeadlineElapsedMs;
        return Math.max(0L, end - SystemClock.elapsedRealtime());
    }

    /** 唤醒锁覆盖尚可使用的执行和停留时间。恢复停留时不能重复加上配置值。 */
    public long wakeDurationMs() {
        return remainingMs() + (staying() ? 0L : stayMinutes * 60000L);
    }

    public int totalAccounts() {
        return accountTotal;
    }

    public int completedAccounts() {
        return run.accountIndex();
    }

    public Status status() {
        return status;
    }

    void setStatus(Status status) {
        this.status = status;
    }
}
