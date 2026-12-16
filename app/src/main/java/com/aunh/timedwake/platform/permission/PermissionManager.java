package com.aunh.timedwake.platform.permission;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.os.Bundle;
import android.text.TextUtils;

import com.aunh.timedwake.ClickAccessibilityService;
import com.aunh.timedwake.platform.permission.PermissionState.Item;
import com.aunh.timedwake.platform.permission.PermissionState.Status;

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
    private boolean awaitingConnection;
    private int generation;
    private AlertDialog completed;

    public PermissionManager(Activity activity, Bundle saved, Consumer<PermissionState> render) {
        this.activity = activity;
        this.render = render;
        requester = new PermissionRequester(activity, saved, this::refresh);
        verifying = saved != null && saved.getBoolean("permissionVerifying");
        awaitingConnection = saved != null && saved.getBoolean("permissionAwaitingConnection");
    }

    public void saveState(Bundle out) {
        requester.saveState(out);
        out.putBoolean("permissionVerifying", verifying);
        out.putBoolean("permissionAwaitingConnection", awaitingConnection);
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

    /** 空项目表示一键申请，单独点行时只打开对应设置。 */
    public void request(Item item) {
        if (resumed && !verifying) {
            awaitingConnection = false;
            requester.start(item, false);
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
                if (completed != null && !state.complete()) {
                    completed.dismiss();
                }
                if (verifying || awaitingConnection) {
                    verifying = false;
                    // 系统可能在返回设置页后才绑定无障碍服务。只等待该项，不阻止用户开始下一轮。
                    awaitingConnection = state.items.get(Item.ACCESSIBILITY) == Status.WAITING
                            && state.verified + state.confirmedItems.size() + 1 == state.required;
                    if (state.complete()) {
                        showCompletion(state);
                    }
                } else if (requester.advance(state)) {
                    // 即使开始时所有项均满足，最后也要再读一次系统，不能根据申请进度判断成功。
                    verifying = true;
                    refresh();
                }
            });
        });
    }

    private void showCompletion(PermissionState state) {
        String message = "系统检测通过 " + state.verified + " 项";
        boolean manual = !state.confirmedItems.isEmpty();
        if (manual) {
            message += "\n手动确认 " + state.confirmedItems.size() + " 项\n\n• " + TextUtils.join("\n• ", state.confirmedItems);
            message += "\n\n以上手动确认项无法由系统完整校验。如已变更，请重新核对。";
            if (state.items.get(Item.PREVIEW) == Status.CONFIRMED) {
                message += "\n重新核对会试打开目标应用。";
            }
        }
        if (state.items.get(Item.APPS) == Status.READABLE) {
            message += "\n已实测可读取当前用户的安装包列表，系统未提供独立的授权查询。";
        }
        if (state.items.get(Item.LOCK) == Status.SECURE) {
            message += "\n设备有安全锁，熄屏时可能需要手动解锁。";
        }
        AlertDialog.Builder dialog = new AlertDialog.Builder(activity)
                .setTitle(manual ? "授权校验完成" : "授权完成")
                .setMessage(message)
                .setPositiveButton("确定", null);
        if (manual) {
            dialog.setNegativeButton("重新核对", (d, which) -> requester.start(null, true));
        }
        completed = dialog.setOnDismissListener(d -> completed = null).show();
    }
}
