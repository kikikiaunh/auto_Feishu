package com.aunh.timedwake.platform.permission;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Toast;

import com.aunh.timedwake.application.task.TaskExecutor;
import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.feature.launcher.AppLauncher;
import com.aunh.timedwake.platform.compat.DeviceCompat;
import com.aunh.timedwake.platform.compat.MiuiCompat;
import com.aunh.timedwake.platform.permission.PermissionState.Item;
import com.aunh.timedwake.platform.permission.PermissionState.Status;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.Map;

/** 本轮进度随页面恢复，完整引导的结束标记跨启动保留。两者都不能证明已授权。 */
final class PermissionRequester {
    private static final int NOTIFICATION_REQUEST = 20;
    private final Activity activity;
    private final DeviceCompat device = DeviceCompat.current();
    private final Runnable refresh;
    private final EnumSet<Item> attempted = EnumSet.noneOf(Item.class);
    private boolean batch;
    private boolean manualOnly;
    private boolean waitingNotification;
    private boolean openingSettings;
    private boolean notificationAsked;
    private Item pending;
    private String previewKey;
    private AlertDialog confirmation;

    PermissionRequester(Activity activity, Bundle saved, Runnable refresh) {
        this.activity = activity;
        this.refresh = refresh;
        if (saved == null) {
            return;
        }
        batch = saved.getBoolean("permissionBatch");
        manualOnly = saved.getBoolean("permissionManualOnly");
        waitingNotification = saved.getBoolean("permissionWaitingNotification");
        notificationAsked = saved.getBoolean("permissionNotificationAsked");
        previewKey = saved.getString("permissionPreview");
        String returned = saved.getString("permissionPending");
        if (returned != null) {
            pending = Item.valueOf(returned);
        }
        ArrayList<String> previous = saved.getStringArrayList("permissionAttempted");
        if (previous != null) {
            for (String name : previous) {
                attempted.add(Item.valueOf(name));
            }
        }
    }

    void saveState(Bundle out) {
        out.putBoolean("permissionBatch", batch);
        out.putBoolean("permissionManualOnly", manualOnly);
        out.putBoolean("permissionWaitingNotification", waitingNotification);
        out.putBoolean("permissionNotificationAsked", notificationAsked);
        out.putString("permissionPreview", previewKey);
        out.putString("permissionPending", pending == null ? null : pending.name());
        ArrayList<String> names = new ArrayList<>();
        for (Item item : attempted) {
            names.add(item.name());
        }
        out.putStringArrayList("permissionAttempted", names);
    }

    void resumed() {
        openingSettings = false;
    }

    /** 复查也遵守当前会话的占用条件，避免从设置返回时的点击打断正在推进的引导。 */
    boolean start(Item single, boolean manualOnly, boolean checkOnly) {
        if (batch || pending != null || waitingNotification || openingSettings) {
            return false;
        }
        // 只检查时由管理器复用最终实测流程，不建立新的申请批次。
        if (checkOnly) {
            return true;
        }
        attempted.clear();
        batch = single == null;
        this.manualOnly = manualOnly;
        if (batch) {
            refresh.run();
        } else {
            request(single);
        }
        return true;
    }

    void onPermissionResult(int code) {
        if (code == NOTIFICATION_REQUEST) {
            waitingNotification = false;
            refresh.run();
        }
    }

    /** 顺序按权限标识确定，返回 true 表示本轮已走完，交由管理器重新实测全部项目。 */
    boolean advance(PermissionState state) {
        if (waitingNotification || openingSettings || confirmation != null) {
            return false;
        }
        if (pending != null) {
            confirmReturn();
            return false;
        }
        if (!batch) {
            return false;
        }
        for (Map.Entry<Item, Status> entry : state.items.entrySet()) {
            Item item = entry.getKey();
            Status status = entry.getValue();
            if (attempted.contains(item) || item == Item.LOCK) {
                continue;
            }
            if (manualOnly) {
                // 重新核对只处理最新检测仍标为手动确认的项目。小米两项私有开关与后台设置共用一次人工核对。
                if (status != Status.CONFIRMED || item == Item.POPUP || item == Item.LOCK_DISPLAY) {
                    continue;
                }
            } else if (status == Status.ON || status == Status.READABLE || status == Status.CONFIRMED || status == Status.WAITING) {
                continue;
            }
            // 目标没有可用入口时，跳转授权无法解决；由检查结果提示用户重新选择应用。
            if (item == Item.PREVIEW && status == Status.UNAVAILABLE) {
                continue;
            }
            // 小米两个开关共用权限编辑页。无法查询的开关交由后台设置核对，避免连续打开同一页。
            if (item == Item.POPUP || item == Item.LOCK_DISPLAY) {
                if (status != Status.OFF) {
                    continue;
                }
                attempted.add(Item.POPUP);
                attempted.add(Item.LOCK_DISPLAY);
            }
            attempted.add(item);
            request(item);
            return false;
        }
        // 只有走完普通批量引导才进入后续检查模式。用户跳过或拒绝某项也算走完，
        // 单项申请、手动复核和等待用户从设置返回都不能提前写入这个标记。
        if (!manualOnly) {
            SharedPreferences prefs = activity.getSharedPreferences(Config.PREFS, Activity.MODE_PRIVATE);
            if (!prefs.getBoolean(Config.K_PERMISSION_GUIDE_COMPLETED, false)) {
                prefs.edit().putBoolean(Config.K_PERMISSION_GUIDE_COMPLETED, true).apply();
            }
        }
        batch = false;
        manualOnly = false;
        return true;
    }

    private void request(Item item) {
        Uri uri = Uri.parse("package:" + activity.getPackageName());
        Intent details = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, uri);
        // 无障碍服务变化等事件也会触发刷新，系统页面返回前不能提前推进下一项。
        openingSettings = true;
        try {
            switch (item) {
                case ALARM:
                    activity.startActivity(Build.VERSION.SDK_INT >= 31 ? new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, uri) : details);
                    return;
                case APPS:
                    // 当前手机可解析应用详情。没有统一的应用列表运行时权限弹窗，返回后必须重新查询。
                    toast("请在准点的权限管理中核对「读取应用列表」或「获取已安装应用列表」");
                    activity.startActivity(details);
                    return;
                case NOTIFICATIONS:
                    boolean missing = Build.VERSION.SDK_INT >= 33
                            && activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED;
                    if (missing && (!notificationAsked || activity.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))) {
                        openingSettings = false;
                        waitingNotification = true;
                        notificationAsked = true;
                        activity.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATION_REQUEST);
                    } else if (Build.VERSION.SDK_INT >= 26) {
                        activity.startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName()));
                    } else {
                        activity.startActivity(details);
                    }
                    return;
                case OVERLAY:
                    activity.startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, uri));
                    return;
                case BATTERY:
                    try {
                        activity.startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, uri));
                    } catch (android.content.ActivityNotFoundException | SecurityException e) {
                        activity.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                    }
                    return;
                case FULL_SCREEN:
                    if (Build.VERSION.SDK_INT >= 34) {
                        activity.startActivity(new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, uri));
                    }
                    return;
                case ACCESSIBILITY:
                    activity.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    return;
                case POPUP:
                case LOCK_DISPLAY:
                    if (!MiuiCompat.openPermissionEditor(activity)) {
                        openingSettings = false;
                        toast("无法打开小米权限设置，请手动核对");
                        refresh.run();
                    }
                    return;
                case BACKGROUND:
                    if (device != DeviceCompat.ANDROID) {
                        pending = item;
                        toast(device.guidance);
                    } else {
                        toast("请在应用详情中核对后台运行限制");
                    }
                    activity.startActivity(details);
                    return;
                case PREVIEW:
                    preview();
                    return;
                case LOCK:
                    openingSettings = false;
                    toast("安全锁可能阻止熄屏时打开应用，程序无法代替你解锁。");
                    return;
            }
        } catch (RuntimeException e) {
            if (pending == Item.PREVIEW) {
                // 当前入口已被系统拒绝，手动重试前保存的确认不能继续作为本次核对结果。
                activity.getSharedPreferences(Config.PREFS, Activity.MODE_PRIVATE).edit().remove(previewKey).apply();
            }
            pending = null;
            openingSettings = false;
            waitingNotification = false;
            LogBuffer.e("STAGE=PERMISSION_OPEN_FAILED item=" + item, e);
            toast("无法打开对应页面，请在系统设置中核对");
            // 页面未启动时不会收到恢复事件，重新检测后继续其余项。
            refresh.run();
        }
    }

    private void preview() {
        if (TaskExecutor.runningTask() != null) {
            openingSettings = false;
            toast("当前任务正在执行，请在任务结束后核对目标应用跳转");
            refresh.run();
            return;
        }
        String pkg = Config.targetPackage(activity);
        String target = Config.targetActivity(activity);
        Intent intent = AppLauncher.intentFor(activity, pkg, target);
        if (intent == null) {
            openingSettings = false;
            toast(Config.DEFAULT_TARGET_PKG.equals(pkg) ? "飞书未安装或不可用" : "找不到目标应用入口，请重新选择");
            refresh.run();
            return;
        }
        // 仅用户发起授权才试打开目标，不提交自动点击任务。记录本次入口，不能确认另一目标。
        previewKey = PermissionChecker.previewKey(pkg, target);
        pending = Item.PREVIEW;
        toast("如弹出跳转确认，请选「始终允许打开」，再返回准点");
        activity.startActivity(intent);
    }

    private void confirmReturn() {
        boolean preview = pending == Item.PREVIEW;
        if (preview && !PermissionChecker.previewKey(Config.targetPackage(activity), Config.targetActivity(activity)).equals(previewKey)) {
            pending = null;
            refresh.run();
            return;
        }
        String key = preview ? previewKey : device.confirmationKey();
        SharedPreferences prefs = activity.getSharedPreferences(Config.PREFS, Activity.MODE_PRIVATE);
        String message = preview ? "目标应用是否已直接打开或已选「始终允许打开」？只允许本次或取消跳转时，请选「暂未确认」。"
                : device.guidance + "\n\n请核对本机提供的选项。";
        confirmation = new AlertDialog.Builder(activity)
                .setTitle(preview ? "确认目标应用跳转" : "确认后台运行设置")
                .setMessage(message + "\n\n此项仅记录你的确认，系统实际授权无法完整读取。")
                .setPositiveButton("已确认", (dialog, which) -> prefs.edit().putBoolean(key, true).apply())
                .setNegativeButton("暂未确认", (dialog, which) -> prefs.edit().remove(key).apply())
                .setOnCancelListener(dialog -> prefs.edit().remove(key).apply())
                .setOnDismissListener(dialog -> {
                    confirmation = null;
                    pending = null;
                    refresh.run();
                }).show();
    }

    void destroy() {
        if (confirmation != null) {
            confirmation.setOnDismissListener(null);
            confirmation.dismiss();
            confirmation = null;
        }
    }

    private void toast(String text) {
        Toast.makeText(activity, text, Toast.LENGTH_LONG).show();
    }
}
