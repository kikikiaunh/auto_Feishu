package com.aunh.timedwake.ui.permission;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.aunh.timedwake.R;
import com.aunh.timedwake.application.task.TaskExecutor;
import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.feature.launcher.AppLauncher;
import com.aunh.timedwake.platform.compat.DeviceCompat;
import com.aunh.timedwake.platform.compat.MiuiCompat;
import com.aunh.timedwake.platform.permission.PermissionState;

import java.util.ArrayList;
import java.util.List;

/** 首页权限列表和逐项授权会话，只与所属 Activity 同生命周期。 */
public final class PermissionPanel {
    private final Activity activity;
    private final TextView tvAppName;
    private final TextView tvPermissionSummary;
    private final LinearLayout llPerms;
    // -1 表示仅刷新状态。只有用户点击一键申请后，才逐项推进本轮授权。
    private int nextPermission = -1;
    private boolean waitingForNotification;
    // 厂商后台管理没有统一的授权结果，只在用户核对后记录确认。
    private final DeviceCompat device = DeviceCompat.current();
    private PermRow fullBackgroundRow;
    private boolean waitingForBackgroundCheck;
    private AlertDialog backgroundCheckDialog;
    private AlertDialog previewCheckDialog;
    private boolean activityResumed;

    public PermissionPanel(Activity activity, Bundle savedInstanceState) {
        this.activity = activity;
        tvPermissionSummary = activity.findViewById(R.id.tv_permission_summary);
        tvAppName = activity.findViewById(R.id.tv_app_name);
        llPerms = activity.findViewById(R.id.ll_perms);
        buildPermRows();
        // 离开首页操作系统开关时，Activity 可能被回收。只恢复本轮进度，权限状态始终重新读取。
        if (savedInstanceState != null) {
            nextPermission = savedInstanceState.getInt("nextPermission", -1);
            waitingForNotification = savedInstanceState.getBoolean("waitingForNotification");
            waitingForBackgroundCheck = savedInstanceState.getBoolean("waitingForBackgroundCheck");
        }
        activity.findViewById(R.id.btn_request_all_permissions).setOnClickListener(v -> {
            if (nextPermission < 0) {
                nextPermission = 0;
                refreshPerms();
            }
        });
    }

    public void saveState(Bundle outState) {
        outState.putInt("nextPermission", nextPermission);
        outState.putBoolean("waitingForNotification", waitingForNotification);
        outState.putBoolean("waitingForBackgroundCheck", waitingForBackgroundCheck);
    }

    public void resume() {
        activityResumed = true;
        refreshPerms();
    }

    public void pause() {
        activityResumed = false;
    }

    private static class PermRow {
        View dot;
        TextView state;
        LinearLayout row;
    }

    private final List<PermRow> permRows = new ArrayList<>();

    private void buildPermRows() {
        addPermRow("闹钟和提醒", v -> openExactAlarmSettings());
        addPermRow("悬浮窗（后台打开应用）", v -> openOverlaySettings());
        addPermRow("无障碍服务与熄屏", v -> openAccessibilitySettings());
        addPermRow("忽略电池优化", v -> openBatterySettings());
        addPermRow("执行通知", v -> requestNotificationPermission());
        addPermRow("锁屏", v -> toast("请到 设置 → 锁屏，把锁屏方式改成「无」"));
        if (Build.VERSION.SDK_INT >= 34) {
            addPermRow("全屏通知", v -> safeStart(new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                    Uri.parse("package:" + activity.getPackageName())), "无法打开全屏通知设置"));
        }
        if (device != DeviceCompat.ANDROID) {
            addPermRow(device.title, v -> {
                if (waitingForBackgroundCheck) {
                    return;
                }
                try {
                    Toast.makeText(activity, device.guidance, Toast.LENGTH_LONG).show();
                    activity.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + activity.getPackageName())));
                    waitingForBackgroundCheck = true;
                } catch (ActivityNotFoundException | SecurityException e) {
                    LogBuffer.e("STAGE=OPEN_BACKGROUND_SETTINGS_FAILED", e);
                    toast("无法打开应用详情，请在系统设置中核对耗电管理");
                    // 批量申请已推进到下一项，启动失败时不会收到返回事件。
                    if (nextPermission >= 0) {
                        refreshPerms();
                    }
                }
            });
            fullBackgroundRow = permRows.get(permRows.size() - 1);
        }

        if (device == DeviceCompat.COLOR_OS) {
            // 系统撤销跳转许可后，可直接重试当前目标，不重复发起前面的授权。
            addPermRow("目标应用跳转", v -> {
                if (nextPermission < 0) {
                    nextPermission = 8;
                    refreshPerms();
                }
            });
            PermRow preview = permRows.get(permRows.size() - 1);
            preview.dot.setBackgroundResource(R.drawable.bg_dot_info);
            preview.state.setText("重新试打开");
            preview.state.setTextColor(activity.getColor(R.color.brand));
        }
    }

    private void addPermRow(String name, View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(13), dp(16), dp(13));
        row.setClickable(true);
        int[] attrs = {android.R.attr.selectableItemBackground};
        android.content.res.TypedArray ta = activity.obtainStyledAttributes(attrs);
        row.setBackgroundResource(ta.getResourceId(0, 0));
        ta.recycle();
        row.setOnClickListener(onClick);

        View dot = new View(activity);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dotLp.rightMargin = dp(10);
        row.addView(dot, dotLp);

        TextView tv = new TextView(activity);
        tv.setText(name);
        tv.setTextSize(14);
        tv.setTextColor(activity.getColor(R.color.text_primary));
        row.addView(tv, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView state = new TextView(activity);
        state.setTextSize(13);
        row.addView(state);

        TextView arrow = new TextView(activity);
        arrow.setText("›");
        arrow.setTextSize(18);
        arrow.setTextColor(activity.getColor(R.color.text_hint));
        LinearLayout.LayoutParams arrowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        arrowLp.leftMargin = dp(6);
        row.addView(arrow, arrowLp);

        PermRow pr = new PermRow();
        pr.dot = dot;
        pr.state = state;
        pr.row = row;
        permRows.add(pr);
        llPerms.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void refreshPerms() {
        PermissionState state = new PermissionState(activity);
        boolean exact = state.exact;
        boolean overlay = state.overlay;
        boolean a11y = state.a11y;
        boolean battery = state.battery;
        boolean notif = state.notif;
        boolean fullScreen = state.fullScreen;
        boolean secure = state.secure;

        setPermState(permRows.get(0), exact);
        setPermState(permRows.get(1), overlay);
        PermRow accessibility = permRows.get(2);
        setPermState(accessibility, a11y && state.connected);
        if (a11y) {
            accessibility.state.setText(state.connected ? "已连接" : "等待连接");
        }
        setPermState(permRows.get(3), battery);
        setPermState(permRows.get(4), notif);

        PermRow lock = permRows.get(5);
        lock.dot.setBackgroundResource(secure ? R.drawable.bg_dot_off : R.drawable.bg_dot_on);
        lock.state.setText(secure ? "有密码锁，需改为「无」" : "无安全锁");
        lock.state.setTextColor(secure ? 0xFFD97706 : 0xFF059669);
        if (Build.VERSION.SDK_INT >= 34) {
            setPermState(permRows.get(6), fullScreen);
        }

        // 本地记录仅代表用户确认过，和 Android 电池优化白名单、目标应用跳转记录相互独立。
        boolean backgroundConfirmed = false;
        if (fullBackgroundRow != null) {
            backgroundConfirmed = activity.getSharedPreferences(Config.PREFS, Activity.MODE_PRIVATE).getBoolean(device.confirmationKey(), false);
            fullBackgroundRow.dot.setBackgroundResource(backgroundConfirmed ? R.drawable.bg_dot_on : R.drawable.bg_dot_off);
            fullBackgroundRow.state.setText(backgroundConfirmed ? "已确认" : "待确认");
            fullBackgroundRow.state.setTextColor(backgroundConfirmed ? activity.getColor(R.color.ok) : 0xFFB45309);
        }

        // 收起时概括已检测的系统权限。厂商跳转许可仍需用户在实际跳转时核对。
        boolean xiaomi = device == DeviceCompat.XIAOMI;
        boolean popupBlocked = xiaomi && MiuiCompat.isBgPopupBlocked(activity);
        boolean lockBlocked = xiaomi && MiuiCompat.isShowOnLockBlocked(activity);
        activity.findViewById(R.id.tv_miui_hint).setVisibility(xiaomi ? View.VISIBLE : View.GONE);
        if (!exact || !overlay || !a11y || !battery || !notif || !fullScreen || popupBlocked || lockBlocked) {
            tvPermissionSummary.setText("待授权");
            tvPermissionSummary.setTextColor(0xFFB45309);
        } else if (!state.connected) {
            tvPermissionSummary.setText("等待连接");
            tvPermissionSummary.setTextColor(0xFFB45309);
        } else if (fullBackgroundRow != null && (!backgroundConfirmed || nextPermission == 9)) {
            tvPermissionSummary.setText("待确认");
            tvPermissionSummary.setTextColor(0xFFB45309);
        } else if (secure) {
            tvPermissionSummary.setText("有安全锁");
            tvPermissionSummary.setTextColor(0xFFB45309);
        } else {
            tvPermissionSummary.setText(fullBackgroundRow == null ? "已开启" : "后台已确认");
            tvPermissionSummary.setTextColor(activity.getColor(R.color.ok));
        }

        // 单独核对和一键申请共用确认框。返回首页本身不代表开启，弹窗关闭后才继续本轮。
        if (waitingForBackgroundCheck) {
            if (activityResumed && backgroundCheckDialog == null) {
                backgroundCheckDialog = new AlertDialog.Builder(activity)
                        .setTitle("确认后台运行设置")
                        .setMessage(device.guidance + "\n\n不同版本的选项可能不同。请核对本机有的选项，确认后下次将跳过。")
                        .setPositiveButton("已核对", (dialog, which) -> activity.getSharedPreferences(Config.PREFS, Activity.MODE_PRIVATE)
                                .edit().putBoolean(device.confirmationKey(), true).apply())
                        .setNegativeButton("暂未开启", (dialog, which) -> activity.getSharedPreferences(Config.PREFS, Activity.MODE_PRIVATE)
                                .edit().remove(device.confirmationKey()).apply())
                        .setOnDismissListener(dialog -> {
                            backgroundCheckDialog = null;
                            waitingForBackgroundCheck = false;
                            refreshPerms();
                        })
                        .show();
            }
            return;
        }

        // 系统可能先回调通知结果，也可能先恢复首页。两个条件都满足时才打开下一页。
        if (nextPermission < 0 || !activityResumed || waitingForNotification) {
            return;
        }

        // 优先申请首页提示的“闹钟和提醒”。跳转前先记下进度，返回后复核状态并继续下一项。
        if (nextPermission == 0 && !exact) {
            nextPermission = 1;
            openExactAlarmSettings();
            return;
        }
        if (nextPermission <= 1 && !notif) {
            nextPermission = 2;
            requestNotificationPermission();
            return;
        }
        if (nextPermission <= 2 && !overlay) {
            nextPermission = 3;
            openOverlaySettings();
            return;
        }
        if (nextPermission <= 3 && !battery) {
            nextPermission = 4;
            openBatterySettings();
            return;
        }
        if (nextPermission <= 4 && !fullScreen) {
            nextPermission = 5;
            permRows.get(6).row.callOnClick();
            return;
        }
        if (nextPermission <= 5 && !a11y) {
            nextPermission = 6;
            openAccessibilitySettings();
            return;
        }

        // 小米的私有开关只能识别部分明确拒绝的情况。查询不到时保留手动核对提示。
        if (nextPermission <= 6 && (popupBlocked || lockBlocked)) {
            nextPermission = 7;
            if (MiuiCompat.openPermissionEditor(activity)) {
                return;
            }
            toast("无法打开小米权限设置，请手动核对");
        }

        // 在系统权限之后、试打开目标之前核对。先推进进度，未开启或取消时本轮不再重复跳转。
        // 小米第七步用于厂商权限编辑，ColorOS 保留第八步作为用户主动重试跳转。
        int backgroundStep = xiaomi ? 7 : 6;
        if (nextPermission <= backgroundStep && fullBackgroundRow != null && !backgroundConfirmed) {
            nextPermission = backgroundStep + 1;
            fullBackgroundRow.row.callOnClick();
            return;
        }

        // 一加和 OPPO 的跨应用确认由系统在实际跳转时决定，不能从普通权限列表判断。
        List<String> missing = new ArrayList<>();
        String previewMessage = "";
        if (device == DeviceCompat.COLOR_OS) {
            String pkg = Config.targetPackage(activity);
            String act = Config.targetActivity(activity);
            // 只记住用户确认过的包名和启动入口。第 8 步由手动重试进入，直接重新试打开。
            String previewKey = "confirmed_preview:" + pkg + "/" + act;
            if (nextPermission == 9) {
                // 返回首页无法区分取消、单次打开和始终允许。先确认跳转，再复核本轮授权结果。
                if (previewCheckDialog == null) {
                    previewCheckDialog = new AlertDialog.Builder(activity)
                            .setTitle("确认目标应用跳转")
                            .setMessage("如果「" + tvAppName.getText() + "」已直接打开或你已选「始终允许打开」，点「确定」记住此目标。"
                                    + "如果取消了跳转或只选了「打开」，请点「暂不记住」。")
                            .setPositiveButton("确定", (dialog, which) -> activity.getSharedPreferences(Config.PREFS, Activity.MODE_PRIVATE)
                                    .edit().putBoolean(previewKey, true).apply())
                            .setNegativeButton("暂不记住", (dialog, which) -> activity.getSharedPreferences(Config.PREFS, Activity.MODE_PRIVATE)
                                    .edit().remove(previewKey).apply())
                            .setOnCancelListener(dialog -> nextPermission = -1)
                            .setOnDismissListener(dialog -> {
                                previewCheckDialog = null;
                                if (nextPermission == 9) {
                                    nextPermission = 10;
                                }
                                refreshPerms();
                            })
                            .show();
                }
                return;
            } else if (nextPermission == 10) {
                // 本轮已试打开，未确认时只列出缺项，不重复跳转。
                if (!activity.getSharedPreferences(Config.PREFS, Activity.MODE_PRIVATE).getBoolean(previewKey, false)) {
                    missing.add("目标应用跳转");
                }
            } else if (nextPermission < 8 && activity.getSharedPreferences(Config.PREFS, Activity.MODE_PRIVATE).getBoolean(previewKey, false)) {
                previewMessage = "已跳过你确认过的「" + tvAppName.getText() + "」。如需重试，请点「目标应用跳转」。";
            } else if (TaskExecutor.runningTask() != null) {
                missing.add("目标应用跳转");
                previewMessage = "当前任务正在执行，已跳过试打开。请在任务结束后重新申请。";
            } else {
                // 与正式执行使用相同的已保存目标和启动参数，直接打开，不启动唤醒服务或提交无障碍点击任务。
                try {
                    Intent intent = AppLauncher.intentFor(activity, pkg, act);
                    if (intent == null) {
                        missing.add("目标应用跳转");
                        previewMessage = Config.DEFAULT_TARGET_PKG.equals(pkg)
                                ? "飞书未安装或不可用，请安装或启用飞书后重试。"
                                : "找不到目标应用的桌面入口，请确认应用已安装并重新选择。";
                    } else {
                        // 离开首页前推进进度，复用已有的状态保存机制，防止返回或重建时重复打开。
                        nextPermission = 9;
                        toast("如弹出跳转确认，请选「始终允许打开」，再返回本应用");
                        activity.startActivity(intent);
                        LogBuffer.i("STAGE=TARGET_PREVIEW_REQUESTED pkg=" + pkg);
                        return;
                    }
                } catch (ActivityNotFoundException | SecurityException e) {
                    LogBuffer.e("STAGE=TARGET_PREVIEW_FAILED pkg=" + pkg, e);
                    missing.add("目标应用跳转");
                    previewMessage = "无法试打开目标应用，请检查应用入口和系统启动限制。";
                }
            }
        }

        // 完成本轮后先退出引导，后续单独点权限行或切回首页只更新显示。
        nextPermission = -1;
        if (!exact) {
            missing.add("闹钟和提醒");
        }
        if (!notif) {
            missing.add("执行通知");
        }
        if (!overlay) {
            missing.add("悬浮窗");
        }
        if (!battery) {
            missing.add("忽略电池优化");
        }
        if (fullBackgroundRow != null && !backgroundConfirmed) {
            missing.add(device.title);
        }
        if (!fullScreen) {
            missing.add("全屏通知");
        }
        if (!a11y) {
            missing.add("无障碍服务");
        } else if (!state.connected) {
            missing.add("无障碍服务等待连接");
        }
        if (popupBlocked) {
            missing.add("后台弹出界面");
        }
        if (lockBlocked) {
            missing.add("锁屏显示");
        }
        String message = "可检测的权限均已开启。";
        if (!missing.isEmpty()) {
            message = "尚未确认开启的权限\n" + android.text.TextUtils.join("、", missing)
                    + "\n\n可在「权限管理」中逐项设置。";
        }
        if (xiaomi) {
            message += "\n\n请在小米权限管理中核对自启动、后台弹出界面、锁屏显示，并在系统设置中搜索「链式启动管理」允许本应用。";
        }
        if (!previewMessage.isEmpty()) {
            message += "\n\n" + previewMessage;
        }
        // 所有可检测项和本轮需要的手动确认都完成后，才显示授权完成。
        AlertDialog.Builder result = new AlertDialog.Builder(activity)
                .setTitle(missing.isEmpty() ? "授权完成" : "仍有未完成的授权")
                .setMessage(message)
                .setPositiveButton("确定", null);
        if (xiaomi) {
            result.setNegativeButton("小米权限", (dialog, which) -> MiuiCompat.openPermissionEditor(activity));
        }
        // 多次拒绝后系统可能不再显示通知弹窗，保留由用户主动打开设置的入口。
        if (!notif && Build.VERSION.SDK_INT >= 33) {
            result.setNeutralButton("通知设置", (dialog, which) -> safeStart(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName()), "无法打开通知设置"));
        }
        result.show();
    }

    private void setPermState(PermRow row, boolean ok) {
        row.dot.setBackgroundResource(ok ? R.drawable.bg_dot_on : R.drawable.bg_dot_off);
        row.state.setText(ok ? "已开启" : "未开启");
        row.state.setTextColor(ok ? 0xFF059669 : 0xFFD97706);
    }

    private void openExactAlarmSettings() {
        Intent i;
        if (Build.VERSION.SDK_INT >= 31) {
            i = new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                    Uri.parse("package:" + activity.getPackageName()));
        } else {
            i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + activity.getPackageName()));
        }
        safeStart(i, "无法打开「闹钟和提醒」设置");
    }

    private void openOverlaySettings() {
        Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + activity.getPackageName()));
        safeStart(i, "无法打开悬浮窗设置");
    }

    private void openAccessibilitySettings() {
        safeStart(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), "无法打开无障碍设置");
    }

    private void openBatterySettings() {
        Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:" + activity.getPackageName()));
        try {
            activity.startActivity(i);
            return;
        } catch (ActivityNotFoundException | SecurityException ignored) {
        }
        safeStart(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                "无法打开电池优化设置");
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 && activity.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            waitingForNotification = true;
            activity.requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 20);
            return;
        }

        // 已授予运行时权限或无需该权限时，检查应用通知总开关。
        NotificationManager nm = activity.getSystemService(NotificationManager.class);
        if (nm != null && nm.areNotificationsEnabled()) {
            toast("通知权限已开启");
            if (nextPermission >= 0) {
                refreshPerms();
            }
            return;
        }
        if (Build.VERSION.SDK_INT >= 26) {
            safeStart(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName()), "无法打开通知设置");
        } else {
            safeStart(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + activity.getPackageName())), "无法打开应用详情");
        }
    }

    public void onPermissionResult(int requestCode) {
        if (requestCode == 20) {
            waitingForNotification = false;
        }
        refreshPerms();
    }

    private void safeStart(Intent i, String errMsg) {
        try {
            activity.startActivity(i);
        } catch (Exception e) {
            LogBuffer.e("STAGE=OPEN_SETTINGS_FAIL " + i.getAction(), e);
            toast(errMsg);
            // 页面启动失败时没有返回事件，继续本轮剩余项目，最后统一列出未开启项。
            if (nextPermission >= 0) {
                refreshPerms();
            }
        }
    }

    private void toast(String msg) {
        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show();
    }

    private int dp(int v) {
        return (int) (v * activity.getResources().getDisplayMetrics().density);
    }
}
