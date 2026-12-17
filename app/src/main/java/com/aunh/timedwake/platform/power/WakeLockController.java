package com.aunh.timedwake.platform.power;

import android.content.Context;
import android.os.PowerManager;

import com.aunh.timedwake.common.log.LogBuffer;

/** 服务持有一个控制器，下一次任务接管或服务销毁时释放上一把锁。 */
public final class WakeLockController {
    private PowerManager.WakeLock wakeLock;

    public void acquire(Context context, long durationMs) {
        release("REPLACED");
        PowerManager pm = context.getSystemService(PowerManager.class);
        if (pm != null) {
            wakeLock = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                            | PowerManager.ACQUIRE_CAUSES_WAKEUP
                            | PowerManager.ON_AFTER_RELEASE,
                    "AlarmClickDemo:wakeup");
            wakeLock.setReferenceCounted(false);
            try {
                // 包含剩余执行和停留，额外一分钟只作系统自动释放保险，正常交接立即主动释放。
                wakeLock.acquire(durationMs + 60000L);
                LogBuffer.i("STAGE=WAKE_WAKELOCK_ACQUIRED screenOnNow=" + pm.isInteractive());
            } catch (Exception e) {
                LogBuffer.e("STAGE=WAKE_WAKELOCK_FAIL", e);
            }
        }
    }

    public void release(String why) {
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
            LogBuffer.i("STAGE=WAKE_WAKELOCK_RELEASED reason=" + why);
        }
    }
}
