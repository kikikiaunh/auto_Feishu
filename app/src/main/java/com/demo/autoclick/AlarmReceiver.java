package com.demo.autoclick;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.PowerManager;

/**
 * 闹钟到点后只做一件事：拉起前台服务（Doze 下也能跑），并记录触发时刻的设备状态，
 * 作为"闹钟是否真的在熄屏休眠中触发"的客观证据。
 */
public class AlarmReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        handle(context, intent);
    }

    /**
     * 真正的处理逻辑。抽成静态方法，供测试接收器用「同一条代码链路」注入触发，
     * 同时保持本 Receiver 不导出（adb/三方应用无法伪造闹钟广播）。
     */
    public static void handle(Context context, Intent intent) {
        boolean daily = AlarmScheduler.ACTION_DAILY.equals(intent.getAction());
        long dailyId = intent.getLongExtra(AlarmScheduler.EXTRA_DAILY_ID, -1L);
        int stayMin = intent.getIntExtra(AlarmScheduler.EXTRA_STAY_MIN, 0);
        int mode = intent.getIntExtra(AlarmScheduler.EXTRA_MODE, -1);
        PowerManager pm = context.getSystemService(PowerManager.class);
        boolean interactive = pm != null && pm.isInteractive();
        boolean deviceIdle = pm != null && pm.isDeviceIdleMode();
        long planned = intent.getLongExtra(AlarmScheduler.EXTRA_PLANNED_AT, -1L);
        if (planned <= 0) {
            // 兼容旧版 PendingIntent（没有 EXTRA_PLANNED_AT 时退回全局记录）
            planned = Config.lastTriggerAt(context);
        }
        long lateMs = planned == 0L ? -1L : (System.currentTimeMillis() - planned);
        if (daily) {
            LogBuffer.i("STAGE=DAILY_ALARM_FIRED id=" + dailyId
                    + " at=" + intent.getIntExtra(AlarmScheduler.EXTRA_HOUR, -1) + ":"
                    + intent.getIntExtra(AlarmScheduler.EXTRA_MINUTE, -1)
                    + " stayMin=" + stayMin
                    + " screenOn=" + interactive + " deviceIdle=" + deviceIdle
                    + " lateMs=" + lateMs);
        } else {
            LogBuffer.i("STAGE=ALARM_FIRED mode=" + (mode == Config.MODE_ALARM_CLOCK ? "setAlarmClock" : "setExactAndAllowWhileIdle")
                    + " screenOn=" + interactive + " deviceIdle=" + deviceIdle
                    + " lateMs=" + lateMs);
        }

        Intent svc = new Intent(context, WakeupService.class)
                .putExtra(AlarmScheduler.EXTRA_MODE, mode)
                .putExtra(WakeupService.EXTRA_STAY_MIN, stayMin)
                .putExtra(WakeupService.EXTRA_DAILY_ID, daily ? dailyId : -1L);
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
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                LogBuffer.i("STAGE=BAL_FALLBACK_ACTIVITY_CALLED");
            } catch (Exception e2) {
                LogBuffer.e("STAGE=BAL_FALLBACK_FAIL", e2);
            }
        }

        // 每日任务：本次响了之后立刻把同一条配置排到明天，保证连续多天可用
        if (daily && dailyId > 0) {
            DailySchedule.rescheduleAfterFire(context, dailyId);
        }
    }
}
