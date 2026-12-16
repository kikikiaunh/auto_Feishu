package com.aunh.timedwake.application.task;

import com.aunh.timedwake.common.log.LogBuffer;

import java.util.Iterator;
import java.util.PriorityQueue;

/** 主线程独占等待队列。正在执行的任务已出队，等待时间不占用该任务的停留时间。 */
final class TaskQueue {
    private final PriorityQueue<TaskRequest> pending = new PriorityQueue<>();

    boolean offer(TaskRequest request, long now) {
        if (pending.stream().anyMatch(queued -> queued.run.order == request.run.order)) {
            return false;
        }
        if (!request.canStart(now)) {
            request.run.expire();
            return false;
        }
        return pending.offer(request);
    }

    TaskRequest poll() {
        long now = System.currentTimeMillis();
        while (!pending.isEmpty()) {
            TaskRequest request = pending.remove();
            if (!request.run.matches()) {
                continue;
            }
            if (request.canStart(now)) {
                return request;
            }
            request.run.expire();
            LogBuffer.i("STAGE=TASK_SKIPPED reason=OUTSIDE_WINDOW id=" + request.taskId);
        }
        return null;
    }

    void remove(long id) {
        pending.removeIf(request -> request.taskId == id);
    }

    /** 停用、删除和编辑会直接移除等待项。查询时还需与出队一样核对当前目标和等待时限。 */
    boolean hasReady() {
        long now = System.currentTimeMillis();
        for (TaskRequest request : pending) {
            if (request.run.matches() && request.canStart(now)) {
                return true;
            }
        }
        return false;
    }

    /** 不同任务的允许延迟不同。等待无障碍连接期间按最早截止时间清理，不能只看队首。 */
    long prune(long now) {
        long earliest = Long.MAX_VALUE;
        Iterator<TaskRequest> it = pending.iterator();
        while (it.hasNext()) {
            TaskRequest request = it.next();
            if (!request.run.matches() || !request.canStart(now)) {
                it.remove();
                request.run.expire();
                continue;
            }
            long end = request.run.until() > 0 ? request.run.until() : request.scheduledAt + request.maxDelayMs + 1;
            earliest = Math.min(earliest, end);
        }
        return earliest;
    }

    void clear() {
        pending.clear();
    }
}
