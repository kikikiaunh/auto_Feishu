package com.aunh.timedwake;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.aunh.timedwake.application.task.TaskScheduler;
import com.aunh.timedwake.platform.alarm.AlarmScheduler;

/** 只接收当前版本为完整任务 ID 登记的闹钟，旧广播由覆盖安装时的重排替换。 */
public class AlarmReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        long id = intent.getLongExtra(AlarmScheduler.EXTRA_DAILY_ID, -1L);
        if (!AlarmScheduler.ACTION_DAILY.equals(intent.getAction()) || id <= 0 || !AlarmScheduler.dataFor(id).equals(intent.getData())) {
            return;
        }
        TaskScheduler.enqueue(context, id, intent.getLongExtra(AlarmScheduler.EXTRA_PLANNED_AT, -1L));
    }
}
