package com.aunh.timedwake.application.task;

/** 执行器把结果交回主线程，晚到或重复的完成信号不会推进下一步。 */
public interface TaskCallback {
    void complete(TaskResult result);
}
