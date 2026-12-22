package com.aunh.timedwake.platform.permission;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.os.Bundle;
import android.text.TextUtils;

import com.aunh.timedwake.ClickAccessibilityService;
import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.platform.compat.DeviceCompat;
import com.aunh.timedwake.platform.permission.PermissionState.Item;
import com.aunh.timedwake.platform.permission.PermissionState.Status;

import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/** 每个首页持有独立授权会话。点击、返回和最终复核都重新检测，没有权限结果缓存。 */
public final class PermissionManager {
    private final Activity activity;
    private final Consumer<PermissionState> render;
    private final PermissionRequester requester;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Runnable connectionChanged = this::refresh;
    private boolean resumed;
    private boolean verifying;
    private int generation;
    private AlertDialog completed;

    public PermissionManager(Activity activity, Bundle saved, Consumer<PermissionState> render) {
        this.activity = activity;
        this.render = render;
        requester = new PermissionRequester(activity, saved, this::refresh);
        verifying = saved != null && saved.getBoolean("permissionVerifying");
    }

    public void saveState(Bundle out) {
        requester.saveState(out);
        // 页面重建只恢复正在进行的检查或仍打开的结果框，结果内容必须从系统重读。
        out.putBoolean("permissionVerifying", verifying || (completed != null && completed.isShowing()));
    }

    public void resume() {
        resumed = true;
        requester.resumed();
        ClickAccessibilityService.addConnectionListener(connectionChanged);
        refresh();
    }

    public void pause() {
        resumed = false;
        generation++;
        ClickAccessibilityService.removeConnectionListener(connectionChanged);
    }

    public void destroy() {
        pause();
        worker.shutdownNow();
        requester.destroy();
        if (completed != null) {
            completed.dismiss();
        }
    }

    /** 首次一键引导完成后，同一按钮只检查。单独点击权限行仍直接处理该项。 */
    public void request(Item item) {
        if (resumed && !verifying) {
            boolean checkOnly = item == null && activity.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE)
                    .getBoolean(Config.K_PERMISSION_GUIDE_COMPLETED, false);
            if (!requester.start(item, false, checkOnly)) {
                return;
            }
            if (checkOnly) {
                verifying = true;
                refresh();
            }
        }
    }

    public void onPermissionResult(int code) {
        requester.onPermissionResult(code);
    }

    public void refresh() {
        if (!resumed || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        int checkId = ++generation;
        Context app = activity.getApplicationContext();
        worker.execute(() -> {
            Status apps = PermissionChecker.checkItem(app, Item.APPS);
            activity.runOnUiThread(() -> {
                if (!resumed || checkId != generation || activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                PermissionState state = PermissionChecker.check(activity, apps);
                render.accept(state);
                // 无障碍连接或返回前台时同步更新仍可见的结果。用户已关闭时只刷新面板。
                if (completed != null && completed.isShowing()) {
                    completed.dismiss();
                    verifying = true;
                }
                if (verifying) {
                    verifying = false;
                    showCompletion(state);
                } else if (requester.advance(state)) {
                    // 即使开始时所有项均满足，最后也要再读一次系统，不能根据申请进度判断成功。
                    verifying = true;
                    refresh();
                }
            });
        });
    }

    private void showCompletion(PermissionState state) {
        // 与权限面板使用同一份实测结果。待连接和目标不可用不等于权限被拒绝。
        int pending = state.required - state.verified - state.confirmedItems.size();
        boolean canGuide = false;
        DeviceCompat device = DeviceCompat.current();
        StringBuilder details = new StringBuilder();
        for (Map.Entry<Item, Status> entry : state.items.entrySet()) {
            Item item = entry.getKey();
            Status status = entry.getValue();
            if (item == Item.LOCK || status == Status.ON || status == Status.READABLE || status == Status.CONFIRMED) {
                continue;
            }
            String name = item.title;
            if (item == Item.BACKGROUND && device != DeviceCompat.ANDROID) {
                name = device.title;
            }
            String label = switch (status) {
                case OFF -> "未开启";
                case UNCONFIRMED -> "待手动确认";
                case WAITING -> "等待连接";
                case UNAVAILABLE -> item == Item.APPS ? "未读到应用" : "目标不可用，请重新选择应用";
                default -> "无法确认";
            };
            details.append("\n• ").append(name).append("：").append(label);
            if (status == Status.WAITING || (item == Item.PREVIEW && status == Status.UNAVAILABLE)) {
                continue;
            }
            // 小米私有开关只有明确被拒绝才单独跳转，其余情况由后台运行项合并核对。
            if ((item == Item.POPUP || item == Item.LOCK_DISPLAY) && status != Status.OFF) {
                continue;
            }
            canGuide = true;
        }
        String message = "系统检测通过 " + state.verified + " 项";
        if (pending > 0) {
            message = "待处理 " + pending + " 项" + details + "\n\n" + message;
        }
        boolean manual = !state.confirmedItems.isEmpty();
        if (manual) {
            message += "\n手动确认 " + state.confirmedItems.size() + " 项\n\n• " + TextUtils.join("\n• ", state.confirmedItems);
            message += "\n\n以上手动确认项无法由系统完整校验。如已变更，请重新核对。";
            if (state.complete() && state.items.get(Item.PREVIEW) == Status.CONFIRMED) {
                message += "\n重新核对会试打开目标应用。";
            }
        }
        if (state.items.get(Item.APPS) == Status.READABLE) {
            message += "\n已实测可读取当前用户的安装包列表，系统未提供独立的授权查询。";
        }
        if (state.complete()) {
            message += "\n当前没有待处理的权限。";
        }
        if (state.items.get(Item.LOCK) == Status.SECURE) {
            message += "\n设备有安全锁，熄屏时可能需要手动解锁。";
        }
        AlertDialog.Builder dialog = new AlertDialog.Builder(activity)
                .setTitle(state.complete() ? "权限检查完成" : "权限检查结果")
                .setMessage(message);
        if (canGuide) {
            // 只有用户主动补齐才启动新批次；start 会重新检测，跳过刚刚已开启的项目。
            dialog.setNegativeButton("取消", null);
            dialog.setPositiveButton("去开启", (d, which) -> requester.start(null, false, false));
        } else {
            dialog.setPositiveButton("确定", null);
        }
        if (state.complete() && manual) {
            dialog.setNegativeButton("重新核对", (d, which) -> requester.start(null, true, false));
        }
        // 自动复查可能已显示新结果，旧弹窗稍后到达的关闭回调只清理自身。
        completed = dialog.setOnDismissListener(d -> {
            if (completed == d) {
                completed = null;
            }
        }).show();
    }
}
