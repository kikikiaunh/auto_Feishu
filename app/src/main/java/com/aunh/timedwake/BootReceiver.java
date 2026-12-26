package com.aunh.timedwake;

import android.app.AlarmManager;
import android.app.job.JobScheduler;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import com.aunh.timedwake.application.schedule.ScheduleManager;
import com.aunh.timedwake.application.task.TaskScheduler;
import com.aunh.timedwake.application.task.TaskHealthChecker;
import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.platform.alarm.AlarmScheduler;

/**
 * 重启后恢复每日定时：AlarmManager 里的闹钟在重启时会被清空，必须重新排。
 * 注意 MIUI 需要给本应用开启「自启动」，否则开机广播可能收不到。
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        boolean bootLike = Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action);
        // 手动改时间 / 换时区后，AlarmManager 里的 RTC 闹钟仍指向"旧的绝对时刻"，
        // 本地钟点会整体漂移；此时必须按当前时区重新求下一次触发，否则 08:00 的任务会变成别的钟点。
        boolean clockChanged = Intent.ACTION_TIME_CHANGED.equals(action)
                || Intent.ACTION_TIMEZONE_CHANGED.equals(action);
        // 系统权限广播到达前授权也可能再次被撤销，按当前系统结果决定是否重建。
        boolean granted = AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED.equals(action)
                && AlarmScheduler.canScheduleExact(context);
        if (!bootLike && !clockChanged && !granted) {
            return;
        }
        // BOOT_COMPLETED 在首次解锁可访问应用配置后处理。只有校时和时区变化废弃旧等待请求。
        int n;
        if (clockChanged) {
            TaskScheduler.clearPending();
            n = ScheduleManager.scheduleAll(context);
            TaskHealthChecker.updateJob(context);
        } else {
            n = TaskHealthChecker.check(context, true);
        }
        LogBuffer.i("STAGE=TASKS_RESCHEDULED action=" + action + " count=" + n);

        if (!bootLike) {
            return;
        }

        // 覆盖安装时撤销旧版同步作业。若开机时仍有旧同步记录，也在这里处理，保留任务巡检 4210。
        SharedPreferences prefs = context.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE);
        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(action) || prefs.contains("holiday_sync_at")) {
            JobScheduler jobs = context.getSystemService(JobScheduler.class);
            if (jobs != null) {
                try {
                    jobs.cancel(4201);
                    jobs.cancel(4203);
                    jobs.cancel(4204);
                    prefs.edit().remove("holiday_sync_at").apply();
                } catch (RuntimeException e) {
                    LogBuffer.e("STAGE=LEGACY_SYNC_CANCEL_FAIL", e);
                }
            }
        }
    }
}
