package com.aunh.timedwake.application.task;

import com.aunh.timedwake.common.log.LogBuffer;

import java.util.Iterator;
import java.util.PriorityQueue;

/** 主线程独占等待队列。等待出队不占用执行时间和完成后的停留时间。 */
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

    /** 停留只需恢复亮屏计时，不能因为无障碍尚未重连而错过整个停留阶段。 */
    boolean restoringStay() {
        TaskRequest first = pending.peek();
        return first != null && first.run.terminal();
    }

    TaskRequest poll(boolean stayOnly) {
        long now = System.currentTimeMillis();
        while (!pending.isEmpty()) {
            // 如果恢复项刚好失效，不能顺带取走仍需等待无障碍的下一条业务任务。
            if (stayOnly && !restoringStay()) {
                return null;
            }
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
            long end = request.resuming ? request.run.deadlineAt() : request.scheduledAt + request.maxDelayMs + 1;
            earliest = Math.min(earliest, end);
        }
        return earliest;
    }

    void clear() {
        pending.clear();
    }
}
