package com.aunh.timedwake.platform.permission;

import android.Manifest;
import android.app.ActivityManager;
import android.app.AppOpsManager;
import android.app.KeyguardManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.PowerManager;
import android.os.Process;
import android.provider.Settings;

import com.aunh.timedwake.ClickAccessibilityService;
import com.aunh.timedwake.WakeupService;
import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.feature.launcher.AppLauncher;
import com.aunh.timedwake.platform.alarm.AlarmScheduler;
import com.aunh.timedwake.platform.compat.DeviceCompat;
import com.aunh.timedwake.platform.compat.MiuiCompat;
import com.aunh.timedwake.platform.notification.TaskAlerts;
import com.aunh.timedwake.platform.permission.PermissionState.Item;
import com.aunh.timedwake.platform.permission.PermissionState.Status;

import java.util.EnumMap;

/** 以本应用 UID 查询系统。历史确认只用于没有公开查询接口的人工核对项。 */
public final class PermissionChecker {
    private PermissionChecker() {
    }

    /** 在工作线程按当前用户查询安装包，与选择器使用同一范围，不保存或上报应用清单。 */
    private static Status checkApps(Context c) {
        if (Build.VERSION.SDK_INT >= 30 && c.checkSelfPermission(Manifest.permission.QUERY_ALL_PACKAGES)
                != PackageManager.PERMISSION_GRANTED) {
            return Status.OFF;
        }
        AppOpsManager ops = c.getSystemService(AppOpsManager.class);
        int mode = AppOpsManager.MODE_DEFAULT;
        boolean unsupported = false;
        if (ops != null) {
            try {
                String op = "android:get_installed_apps";
                if (Build.VERSION.SDK_INT >= 29) {
                    mode = ops.unsafeCheckOpRawNoThrow(op, Process.myUid(), c.getPackageName());
                } else {
                    mode = ops.checkOpNoThrow(op, Process.myUid(), c.getPackageName());
                }
            } catch (IllegalArgumentException e) {
                // 部分系统没有这项独立的厂商开关，此时只报告实测读取能力。
                unsupported = true;
            } catch (RuntimeException e) {
                return Status.UNKNOWN;
            }
        }
        if (mode == AppOpsManager.MODE_IGNORED || mode == AppOpsManager.MODE_ERRORED) {
            return Status.OFF;
        }
        try {
            for (ApplicationInfo info : c.getPackageManager().getInstalledApplications(0)) {
                if (c.getPackageName().equals(info.packageName)) {
                    continue;
                }
                if (mode == AppOpsManager.MODE_ALLOWED) {
                    return Status.ON;
                }
                // 非空不能证明厂商私有权限已开启，尤其是已知具有独立开关的 ColorOS。
                if (unsupported && DeviceCompat.current() != DeviceCompat.COLOR_OS) {
                    return Status.READABLE;
                }
                return Status.UNKNOWN;
            }
        } catch (SecurityException e) {
            return Status.OFF;
        } catch (RuntimeException e) {
            return Status.UNKNOWN;
        }
        return Status.UNAVAILABLE;
    }

    /** 安装包查询完成后在主线程采集其余实时状态，尤其是无障碍服务的实际连接。 */
    static PermissionState check(Context c, Status apps) {
        EnumMap<Item, Status> result = new EnumMap<>(Item.class);
        for (Item item : Item.values()) {
            Status status = item == Item.APPS ? apps : checkItem(c, item);
            if (status != null) {
                result.put(item, status);
            }
        }
        return new PermissionState(c, result);
    }

    /** 不适用的项目不进入表格。系统拒绝查询时只将该项标为未知，不影响其余项目。 */
    static Status checkItem(Context c, Item item) {
        try {
            DeviceCompat device = DeviceCompat.current();
            switch (item) {
                case ALARM:
                    return AlarmScheduler.canScheduleExact(c) ? Status.ON : Status.OFF;
                case APPS:
                    return checkApps(c);
                case NOTIFICATIONS:
                    NotificationManager nm = c.getSystemService(NotificationManager.class);
                    if (nm == null) {
                        return Status.UNKNOWN;
                    }
                    if (!nm.areNotificationsEnabled() || (Build.VERSION.SDK_INT >= 33
                            && c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)) {
                        return Status.OFF;
                    }
                    // 首次执行前渠道可能尚未创建，已创建且被禁用时不能只看应用通知总开关。
                    if (Build.VERSION.SDK_INT >= 26) {
                        NotificationChannel execution = nm.getNotificationChannel(WakeupService.CHANNEL_ID);
                        NotificationChannel alerts = nm.getNotificationChannel(TaskAlerts.CHANNEL_ID);
                        if ((execution != null && execution.getImportance() == NotificationManager.IMPORTANCE_NONE)
                                || (alerts != null && alerts.getImportance() == NotificationManager.IMPORTANCE_NONE)) {
                            return Status.OFF;
                        }
                    }
                    return Status.ON;
                case OVERLAY:
                    return Settings.canDrawOverlays(c) ? Status.ON : Status.OFF;
                case BATTERY:
                    PowerManager power = c.getSystemService(PowerManager.class);
                    if (power == null) {
                        return Status.UNKNOWN;
                    }
                    return power.isIgnoringBatteryOptimizations(c.getPackageName()) ? Status.ON : Status.OFF;
                case FULL_SCREEN:
                    if (Build.VERSION.SDK_INT < 34) {
                        return null;
                    }
                    NotificationManager manager = c.getSystemService(NotificationManager.class);
                    if (manager == null) {
                        return Status.UNKNOWN;
                    }
                    return manager.canUseFullScreenIntent() ? Status.ON : Status.OFF;
                case ACCESSIBILITY:
                    if (!ClickAccessibilityService.isEnabled(c)) {
                        return Status.OFF;
                    }
                    return ClickAccessibilityService.isConnected() ? Status.ON : Status.WAITING;
                case POPUP:
                case LOCK_DISPLAY:
                    if (device != DeviceCompat.XIAOMI) {
                        return null;
                    }
                    int mode = item == Item.POPUP ? MiuiCompat.popupMode(c) : MiuiCompat.lockDisplayMode(c);
                    return xiaomiStatus(mode, backgroundConfirmed(c, device));
                case BACKGROUND:
                    ActivityManager activity = c.getSystemService(ActivityManager.class);
                    if (Build.VERSION.SDK_INT >= 28 && activity != null && activity.isBackgroundRestricted()) {
                        // 真实限制优先于任何历史手动核对。
                        return Status.OFF;
                    }
                    if (device == DeviceCompat.ANDROID) {
                        return null;
                    }
                    return backgroundConfirmed(c, device) ? Status.CONFIRMED : Status.UNCONFIRMED;
                case PREVIEW:
                    if (device != DeviceCompat.COLOR_OS) {
                        return null;
                    }
                    String pkg = Config.targetPackage(c);
                    String target = Config.targetActivity(c);
                    Intent intent = AppLauncher.intentFor(c, pkg, target);
                    if (intent == null || c.getPackageManager().resolveActivity(intent, 0) == null) {
                        return Status.UNAVAILABLE;
                    }
                    SharedPreferences prefs = c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE);
                    return prefs.getBoolean(previewKey(pkg, target), false) ? Status.CONFIRMED : Status.UNCONFIRMED;
                case LOCK:
                    KeyguardManager lock = c.getSystemService(KeyguardManager.class);
                    if (lock == null) {
                        return Status.UNKNOWN;
                    }
                    return lock.isKeyguardSecure() ? Status.SECURE : Status.CLEAR;
                default:
                    return Status.UNKNOWN;
            }
        } catch (RuntimeException e) {
            LogBuffer.e("STAGE=PERMISSION_CHECK_FAILED item=" + item, e);
            return Status.UNKNOWN;
        }
    }

    private static boolean backgroundConfirmed(Context c, DeviceCompat device) {
        return c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).getBoolean(device.confirmationKey(), false);
    }

    static String previewKey(String pkg, String target) {
        return "confirmed_preview:" + pkg + "/" + target;
    }

    private static Status xiaomiStatus(int mode, boolean checked) {
        if (mode == AppOpsManager.MODE_ALLOWED) {
            return Status.ON;
        }
        if (mode == AppOpsManager.MODE_IGNORED || mode == AppOpsManager.MODE_ERRORED || mode == AppOpsManager.MODE_FOREGROUND) {
            return Status.OFF;
        }
        return checked ? Status.CONFIRMED : Status.UNCONFIRMED;
    }
}
