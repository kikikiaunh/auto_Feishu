package com.demo.autoclick.platform.power;

import android.content.Context;
import android.os.PowerManager;

import com.demo.autoclick.common.log.LogBuffer;

/** 服务持有一个控制器，下一次任务接管或服务销毁时释放上一把锁。 */
public final class WakeLockController {
    private PowerManager.WakeLock wakeLock;

    public void acquire(Context context, int stayMinutes) {
        release("REPLACED");
        long stayMs = stayMinutes * 60000L;
        PowerManager pm = context.getSystemService(PowerManager.class);
        if (pm != null) {
            wakeLock = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                            | PowerManager.ACQUIRE_CAUSES_WAKEUP
                            | PowerManager.ON_AFTER_RELEASE,
                    "AlarmClickDemo:wakeup");
            wakeLock.setReferenceCounted(false);
            try {
                // 停留期间保持亮屏，否则屏幕超时会先熄灭，停留就没有意义了
                wakeLock.acquire(stayMs + 60000L);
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
