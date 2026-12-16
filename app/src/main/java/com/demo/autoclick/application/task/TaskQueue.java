package com.demo.autoclick.application.task;

import com.demo.autoclick.common.log.LogBuffer;

import java.util.PriorityQueue;

/** 主线程独占等待队列。正在执行的任务已出队，等待时间不占用该任务的停留时间。 */
final class TaskQueue {
    private final PriorityQueue<TaskRequest> pending = new PriorityQueue<>();

    boolean offer(TaskRequest request, long now) {
        if (!request.canStart(now)) {
            return false;
        }
        for (TaskRequest queued : pending) {
            if (queued.taskId == request.taskId && queued.scheduledAt == request.scheduledAt) {
                return false;
            }
        }
        return pending.offer(request);
    }

    TaskRequest poll() {
        long now = System.currentTimeMillis();
        while (!pending.isEmpty()) {
            TaskRequest request = pending.remove();
            if (request.canStart(now)) {
                return request;
            }
            LogBuffer.i("STAGE=TASK_SKIPPED reason=OUTSIDE_WINDOW id=" + request.taskId);
        }
        return null;
    }

    void remove(long id) {
        pending.removeIf(request -> request.taskId == id);
    }

    /** 首页查询只读取队列，清理工作统一由出队操作完成。 */
    boolean hasReady() {
        long now = System.currentTimeMillis();
        for (TaskRequest request : pending) {
            if (request.canStart(now)) {
                return true;
            }
        }
        return false;
    }

    void clear() {
        pending.clear();
    }
}
