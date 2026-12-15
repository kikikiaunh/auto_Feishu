package com.demo.autoclick;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.PowerManager;

import com.demo.autoclick.application.schedule.ScheduleManager;
import com.demo.autoclick.common.log.LogBuffer;
import com.demo.autoclick.data.config.Config;
import com.demo.autoclick.platform.alarm.AlarmScheduler;

/** 接收每日闹钟，记录触发时刻并启动唤醒服务。 */
public class AlarmReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        // 覆盖安装后，旧版本已提交的单次闹钟仍可能送达，只处理每日任务。
        if (!AlarmScheduler.ACTION_DAILY.equals(intent.getAction())) {
            return;
        }
        long dailyId = intent.getLongExtra(AlarmScheduler.EXTRA_DAILY_ID, -1L);
        if (dailyId <= 0) {
            return;
        }
        int stayMin = intent.getIntExtra(AlarmScheduler.EXTRA_STAY_MIN, 0);
        PowerManager pm = context.getSystemService(PowerManager.class);
        boolean interactive = pm != null && pm.isInteractive();
        boolean deviceIdle = pm != null && pm.isDeviceIdleMode();
        long planned = intent.getLongExtra(AlarmScheduler.EXTRA_PLANNED_AT, -1L);
        if (planned <= 0) {
            // 兼容旧版 PendingIntent（没有 EXTRA_PLANNED_AT 时退回全局记录）
            planned = Config.lastTriggerAt(context);
        }
        long lateMs = planned == 0L ? -1L : (System.currentTimeMillis() - planned);
        LogBuffer.i("STAGE=DAILY_ALARM_FIRED id=" + dailyId
                + " at=" + intent.getIntExtra(AlarmScheduler.EXTRA_HOUR, -1) + ":"
                + intent.getIntExtra(AlarmScheduler.EXTRA_MINUTE, -1)
                + " stayMin=" + stayMin
                + " screenOn=" + interactive + " deviceIdle=" + deviceIdle
                + " lateMs=" + lateMs);

        // 未选择外部目标时不亮屏、不提交点击动作，保留下一次排程。
        if (Config.targetPackage(context).isEmpty()) {
            LogBuffer.i("STAGE=DAILY_SKIP reason=NO_TARGET id=" + dailyId);
            ScheduleManager.rescheduleAfterFire(context, dailyId);
            return;
        }

        Intent svc = new Intent(context, WakeupService.class)
                .putExtra(WakeupService.EXTRA_STAY_MIN, stayMin)
                .putExtra(WakeupService.EXTRA_DAILY_ID, dailyId);
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(svc);
            } else {
                context.startService(svc);
            }
            LogBuffer.i("STAGE=FGS_START_OK");
        } catch (Exception e) {
            LogBuffer.e("STAGE=FGS_START_FAIL", e);
            // 兜底：直接尝试拉起亮屏 Activity（是否成功取决于后台启动豁免）
            try {
                context.startActivity(new Intent(context, LaunchActivity.class)
                        .putExtra(WakeupService.EXTRA_DAILY_ID, dailyId)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                LogBuffer.i("STAGE=BAL_FALLBACK_ACTIVITY_CALLED");
            } catch (Exception e2) {
                LogBuffer.e("STAGE=BAL_FALLBACK_FAIL", e2);
            }
        }

        // 按原有星期及节假日规则安排下一次执行。
        ScheduleManager.rescheduleAfterFire(context, dailyId);
    }
}
