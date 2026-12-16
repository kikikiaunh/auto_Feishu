package com.demo.autoclick.application.task;

/** start 在主线程调用一次。非界面步骤可直接通过回调完成，无需窗口事件。 */
public interface TaskStep {
    String name();

    void start(TaskContext context, TaskCallback callback);

    default void onWindowChanged(CharSequence packageName) {
    }

    void cancel();
}
