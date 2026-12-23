package com.aunh.timedwake.platform.permission;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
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
import java.util.List;

/** 本轮进度随页面恢复，完整引导的结束标记跨启动保留。两者都不能证明已授权。 */
final class PermissionRequester {
    private static final int NOTIFICATION_REQUEST = 20;
    private static final String NOTIFICATION_ASKED = "permissionNotificationAsked";
    private static final EnumSet<Item> MIUI_EDITOR = EnumSet.of(Item.APPS, Item.POPUP, Item.LOCK_DISPLAY);
    private final Activity activity;
    private final DeviceCompat device = DeviceCompat.current();
    private final Runnable refresh;
    private final EnumSet<Item> attempted = EnumSet.noneOf(Item.class);
    private boolean batch;
    private boolean waitingNotification;
    private boolean openingSettings;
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
        waitingNotification = saved.getBoolean("permissionWaitingNotification");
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
        out.putBoolean("permissionWaitingNotification", waitingNotification);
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
    boolean start(Item single, boolean checkOnly) {
        if (batch || pending != null || waitingNotification || openingSettings) {
            return false;
        }
        // 只检查时由管理器复用最终实测流程，不建立新的申请批次。
        if (checkOnly) {
            return true;
        }
        attempted.clear();
        batch = single == null;
        if (batch) {
            refresh.run();
        } else {
            request(single);
            // 仅主动点行且确实打开了页面才有待核对项。系统授权弹窗和跳转失败不进入人工确认。
            if (openingSettings) {
                pending = single;
            }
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
            Status current = state.items.get(pending);
            // 返回后按最新实测决定是否还需要询问；已手动确认的行允许再次核对并撤销。
            if (!batch && (PermissionState.unverified(current) || current == Status.CONFIRMED)) {
                confirmReturn();
                return false;
            }
            pending = null;
        }
        if (!batch) {
            return false;
        }
        SharedPreferences prefs = activity.getSharedPreferences(Config.PREFS, Activity.MODE_PRIVATE);
        boolean firstGuide = !prefs.getBoolean(Config.K_PERMISSION_GUIDE_COMPLETED, false);
        for (Item item : state.items.keySet()) {
            if (attempted.contains(item) || !state.needsGuide(item, firstGuide)) {
                continue;
            }
            // 仅批量引导合并小米同页项目。只提示本次需要处理的项，返回后逐项实测。
            if (device == DeviceCompat.XIAOMI && MIUI_EDITOR.contains(item)) {
                List<String> names = new ArrayList<>();
                for (Item related : MIUI_EDITOR) {
                    if (state.needsGuide(related, firstGuide)) {
                        names.add(related.title);
                    }
                }
                attempted.addAll(MIUI_EDITOR);
                toast("请核对准点的「" + TextUtils.join("」、「", names) + "」");
            } else {
                attempted.add(item);
            }
            request(item);
            return false;
        }
        // 走完首轮即进入检查模式，拒绝某项也算走完。单行操作不会写入这个标记。
        if (firstGuide) {
            prefs.edit().putBoolean(Config.K_PERMISSION_GUIDE_COMPLETED, true).apply();
        }
        batch = false;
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
                case NOTIFICATIONS:
                    boolean missing = PermissionChecker.needsNotificationPermission(activity);
                    SharedPreferences prefs = activity.getSharedPreferences(Config.PREFS, Activity.MODE_PRIVATE);
                    // 申请历史只用于选入口。首次或系统仍允许询问时申请，持续拒绝后直达通知设置。
                    if (missing && (!prefs.getBoolean(NOTIFICATION_ASKED, false)
                            || activity.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))) {
                        openingSettings = false;
                        waitingNotification = true;
                        activity.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATION_REQUEST);
                        prefs.edit().putBoolean(NOTIFICATION_ASKED, true).apply();
                    } else if (Build.VERSION.SDK_INT >= 26) {
                        // 总开关可用且只关闭一个已创建渠道时，直接进入该渠道；其余情况进入应用通知页。
                        String channel = null;
                        try {
                            NotificationManager nm = activity.getSystemService(NotificationManager.class);
                            if (!missing && nm != null && nm.areNotificationsEnabled()) {
                                List<String> blocked = PermissionChecker.blockedChannels(nm);
                                if (blocked.size() == 1) {
                                    channel = blocked.get(0);
                                }
                            }
                        } catch (RuntimeException e) {
                            // 无法查询渠道时仍可引导用户检查应用通知总开关。
                            LogBuffer.e("STAGE=PERMISSION_CHANNEL_QUERY_FAILED", e);
                        }
                        if (channel != null) {
                            try {
                                activity.startActivity(new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                                        .putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName())
                                        .putExtra(Settings.EXTRA_CHANNEL_ID, channel));
                                return;
                            } catch (ActivityNotFoundException | SecurityException e) {
                                // 部分系统没有可用的单渠道入口，继续打开应用通知页。
                            }
                        }
                        activity.startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName()));
                    } else {
                        activity.startActivity(details);
                    }
                    return;
                case OVERLAY:
                    if (Build.VERSION.SDK_INT >= 30) {
                        toast("如显示应用列表，请选择准点并允许显示悬浮窗");
                    }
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
                    toast("请在无障碍设置中选择准点并开启服务");
                    activity.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    return;
                case AUTO_START:
                    toast("请在自启动管理中允许准点自启动");
                    try {
                        activity.startActivity(new Intent("miui.intent.action.OP_AUTO_START")
                                .setClassName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"));
                    } catch (ActivityNotFoundException | SecurityException e) {
                        activity.startActivity(details);
                    }
                    return;
                case APPS:
                case POPUP:
                case LOCK_DISPLAY:
                    if (device != DeviceCompat.XIAOMI) {
                        toast("请在准点的权限管理中核对「读取应用列表」或「获取已安装应用列表」");
                        activity.startActivity(details);
                        return;
                    }
                    if (!batch) {
                        toast("请核对准点的「" + item.title + "」");
                    }
                    if (!MiuiCompat.openPermissionEditor(activity)) {
                        openingSettings = false;
                        toast("无法打开小米权限设置，请手动核对");
                        refresh.run();
                    }
                    return;
                case BACKGROUND:
                    if (device != DeviceCompat.ANDROID) {
                        toast(device.guidance);
                    } else {
                        toast("请在应用详情中核对后台运行限制");
                    }
                    // 耗电详情可直接核对当前应用的后台策略，部分系统只提供应用详情。
                    try {
                        activity.startActivity(new Intent("android.settings.VIEW_ADVANCED_POWER_USAGE_DETAIL", uri));
                    } catch (ActivityNotFoundException | SecurityException e) {
                        activity.startActivity(details);
                    }
                    return;
                case PREVIEW:
                    previewKey = null;
                    preview();
                    return;
                case LOCK:
                    openingSettings = false;
                    toast("安全锁可能阻止熄屏时打开应用，程序无法代替你解锁。");
                    return;
            }
        } catch (RuntimeException e) {
            if (item == Item.PREVIEW && previewKey != null) {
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
        toast("如弹出跳转确认，请选「始终允许打开」，再返回准点");
        activity.startActivity(intent);
    }

    private void confirmReturn() {
        boolean preview = pending == Item.PREVIEW;
        String key = PermissionChecker.confirmationKey(activity, pending);
        if (preview && !key.equals(previewKey)) {
            pending = null;
            refresh.run();
            return;
        }
        // 后台及目标跳转沿用原键；同页的其他开关也要按行独立记录。
        String title = pending.title;
        String message = "请确认已在系统设置中开启「" + title + "」。";
        if (preview) {
            message = "目标应用是否已直接打开或已选「始终允许打开」？只允许本次或取消跳转时，请选「取消」。";
        } else if (pending == Item.BACKGROUND && device != DeviceCompat.ANDROID) {
            title = device.title;
            message = device.guidance;
        }
        SharedPreferences prefs = activity.getSharedPreferences(Config.PREFS, Activity.MODE_PRIVATE);
        confirmation = new AlertDialog.Builder(activity)
                .setTitle("确认" + title)
                .setMessage(message + "\n\n准点无法自动核验此项。点「已确认」记录本次核对，取消或返回将清除此项的手动确认。")
                .setPositiveButton("已确认", (dialog, which) -> prefs.edit().putBoolean(key, true).apply())
                .setNegativeButton("取消", (dialog, which) -> prefs.edit().remove(key).apply())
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
