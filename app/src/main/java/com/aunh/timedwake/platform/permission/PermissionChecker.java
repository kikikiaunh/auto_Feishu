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

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;

/** 以本应用 UID 查询系统。只有本次无法核验的项目才使用对应的手动记录。 */
public final class PermissionChecker {
    private PermissionChecker() {
    }

    /** 在工作线程按当前用户查询安装包，与选择器使用同一范围，不保存或上报应用清单。 */
    private static Status checkApps(Context c) {
        if (Build.VERSION.SDK_INT >= 30 && c.checkSelfPermission(Manifest.permission.QUERY_ALL_PACKAGES)
                != PackageManager.PERMISSION_GRANTED) {
            return Status.OFF;
        }
        DeviceCompat device = DeviceCompat.current();
        // 小米优先按本机操作编号读取。编号查询无结果时，仍尝试原有的操作名查询。
        int mode = device == DeviceCompat.XIAOMI ? MiuiCompat.installedAppsMode(c) : AppOpsManager.MODE_DEFAULT;
        AppOpsManager ops = c.getSystemService(AppOpsManager.class);
        boolean unsupported = false;
        if (mode == AppOpsManager.MODE_DEFAULT && ops != null) {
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
                // 小米和 ColorOS 有独立开关，能看见部分包不能证明该开关已打开。
                if (unsupported && device != DeviceCompat.COLOR_OS && device != DeviceCompat.XIAOMI) {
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
        SharedPreferences prefs = c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE);
        for (Item item : Item.values()) {
            Status status = item == Item.APPS ? apps : checkItem(c, item);
            // 先看实测结果。拒绝、待连接和不可用均不能由历史确认覆盖，安全锁不属于可授权项。
            if (item != Item.LOCK && PermissionState.unverified(status)) {
                if (prefs.getBoolean(confirmationKey(c, item), false)) {
                    status = Status.CONFIRMED;
                }
            }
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
                    if (!nm.areNotificationsEnabled() || needsNotificationPermission(c)) {
                        return Status.OFF;
                    }
                    // 首次执行前渠道可能尚未创建，已创建且被禁用时不能只看应用通知总开关。
                    if (!blockedChannels(nm).isEmpty()) {
                        return Status.OFF;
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
                case AUTO_START:
                    return device == DeviceCompat.XIAOMI ? xiaomiStatus(MiuiCompat.autoStartMode(c)) : null;
                case POPUP:
                case LOCK_DISPLAY:
                    if (device != DeviceCompat.XIAOMI) {
                        return null;
                    }
                    int mode = item == Item.POPUP ? MiuiCompat.popupMode(c) : MiuiCompat.lockDisplayMode(c);
                    return xiaomiStatus(mode);
                case BACKGROUND:
                    ActivityManager activity = c.getSystemService(ActivityManager.class);
                    if (Build.VERSION.SDK_INT >= 28 && activity != null && activity.isBackgroundRestricted()) {
                        // 真实限制优先于任何历史手动核对。
                        return Status.OFF;
                    }
                    if (device == DeviceCompat.ANDROID) {
                        return null;
                    }
                    // 未被系统限制不能证明厂商的省电、关联启动等开关全部满足。
                    return Status.UNCONFIRMED;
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
                    return Status.UNCONFIRMED;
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
            // 目标入口解析失败时，不能用以前的跳转记录认定当前目标仍可用。
            return item == Item.PREVIEW ? Status.UNAVAILABLE : Status.UNKNOWN;
        }
    }

    static boolean needsNotificationPermission(Context c) {
        return Build.VERSION.SDK_INT >= 33
                && c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED;
    }

    /** 实测与打开通知页前各自读取当前渠道；没有创建的渠道不算关闭。 */
    static List<String> blockedChannels(NotificationManager manager) {
        if (Build.VERSION.SDK_INT < 26) {
            return Collections.emptyList();
        }
        List<String> blocked = new ArrayList<>(2);
        for (String id : new String[]{WakeupService.CHANNEL_ID, TaskAlerts.CHANNEL_ID}) {
            NotificationChannel channel = manager.getNotificationChannel(id);
            if (channel != null && channel.getImportance() == NotificationManager.IMPORTANCE_NONE) {
                blocked.add(id);
            }
        }
        return blocked;
    }

    /** 读写使用同一个按项确认键。后台沿用原键，目标跳转按包名和入口隔离。 */
    static String confirmationKey(Context c, Item item) {
        if (item == Item.PREVIEW) {
            return previewKey(Config.targetPackage(c), Config.targetActivity(c));
        }
        String key = DeviceCompat.current().confirmationKey();
        return item == Item.BACKGROUND ? key : key + ":" + item.name();
    }

    static String previewKey(String pkg, String target) {
        return "confirmed_preview:" + pkg + "/" + target;
    }

    private static Status xiaomiStatus(int mode) {
        if (mode == AppOpsManager.MODE_ALLOWED) {
            return Status.ON;
        }
        if (MiuiCompat.isBackgroundBlocked(mode)) {
            return Status.OFF;
        }
        return Status.UNCONFIRMED;
    }
}
