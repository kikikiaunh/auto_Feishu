package com.aunh.timedwake.platform.permission;

import android.Manifest;
import android.app.KeyguardManager;
import android.app.NotificationManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;

import com.aunh.timedwake.ClickAccessibilityService;
import com.aunh.timedwake.platform.alarm.AlarmScheduler;
import com.aunh.timedwake.platform.compat.MiuiCompat;

/** 根据当前系统状态重新检测权限，各界面只负责展示并引导用户操作。 */
public final class PermissionState {
    public final boolean exact;
    public final boolean overlay;
    public final boolean a11y;
    public final boolean connected;
    public final boolean battery;
    public final boolean notif;
    public final boolean fullScreen;
    public final boolean secure;

    public PermissionState(Context context) {
        exact = AlarmScheduler.canScheduleExact(context);
        overlay = Settings.canDrawOverlays(context);
        a11y = ClickAccessibilityService.isEnabled(context);
        connected = ClickAccessibilityService.isConnected();
        PowerManager pm = context.getSystemService(PowerManager.class);
        battery = pm != null && pm.isIgnoringBatteryOptimizations(context.getPackageName());
        // Android 13 以下也可能在设置里关闭应用通知，不能只判断运行时权限。
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        boolean notifications = nm != null && nm.areNotificationsEnabled();
        if (Build.VERSION.SDK_INT >= 33) {
            notifications = notifications && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED;
        }
        notif = notifications;
        fullScreen = MiuiCompat.isFullScreenIntentAllowed(context);
        KeyguardManager km = context.getSystemService(KeyguardManager.class);
        secure = km != null && km.isKeyguardSecure();
    }
}
