package com.aunh.timedwake.platform.accessibility;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.graphics.Path;
import android.os.Handler;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import com.aunh.timedwake.common.log.LogBuffer;

import java.util.Collections;
import java.util.List;

/** Android 窗口和手势操作。调用方负责判断页面、执行阶段和任务归属。 */
public final class WindowAccess {
    private final AccessibilityService service;
    private boolean addedViewFlag;

    public WindowAccess(AccessibilityService service) {
        this.service = service;
    }

    public AccessibilityNodeInfo root(String pkg) {
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null || root.getPackageName() == null || !pkg.contentEquals(root.getPackageName())) {
            return null;
        }
        return root;
    }

    /**
     * 只处理当前获焦的 USB 用途选择框。返回上次处理的窗口 ID，未阻塞返回 -1。
     * 此 ID 只用于去重和等待飞书重新获焦，不能证明选择框仍在屏幕上。
     * 操作被接受不代表弹窗已经消失，同一窗口只提交一次。空窗口及过渡窗口不能解除已有阻塞。
     */
    public int dismissUsbDialog(int handledWindowId, String targetPackage) {
        // USB 用途框必须是活动且获焦的系统窗口。正常应用在前台时，避免为排除弹窗再向应用请求一次根节点。
        // 已处理过弹窗时仍需读取实际包名和目标窗口焦点，不能仅凭应用窗口类型解除遮挡。
        if (handledWindowId < 0) {
            List<AccessibilityWindowInfo> windows = service.getWindows();
            try {
                int foregroundCount = 0;
                boolean focusedApp = false;
                for (AccessibilityWindowInfo window : windows) {
                    if (window.isActive() || window.isFocused()) {
                        foregroundCount++;
                        focusedApp = window.isActive() && window.isFocused() && window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION;
                    }
                }
                // 窗口缺失、焦点转移或多个窗口状态不一致时，仍按原有控件和窗口信息确认。
                if (foregroundCount == 1 && focusedApp) {
                    return -1;
                }
            } finally {
                for (AccessibilityWindowInfo window : windows) {
                    window.recycle();
                }
            }
        }
        AccessibilityNodeInfo root = service.getRootInActiveWindow();
        if (root == null || root.getPackageName() == null) {
            return handledWindowId;
        }
        if (!"com.android.systemui".contentEquals(root.getPackageName())) {
            if (handledWindowId < 0 || !targetPackage.contentEquals(root.getPackageName())) {
                return handledWindowId;
            }
            AccessibilityWindowInfo target = root.getWindow();
            if (target == null) {
                return handledWindowId;
            }
            try {
                return target.isActive() && target.isFocused() ? -1 : handledWindowId;
            } finally {
                target.recycle();
            }
        }
        int id = root.getWindowId();
        if (id == handledWindowId) {
            return id;
        }
        String prefix = "com.android.systemui:id/";
        AccessibilityNodeInfo title = AppNavigator.unique(root, prefix + "usb_select_title_tv", null);
        AccessibilityNodeInfo list = AppNavigator.unique(root, prefix + "usb_select_list_view", null);
        AccessibilityNodeInfo mask = AppNavigator.unique(root, prefix + "panel_outside", null);
        if (title == null || list == null || mask == null) {
            return handledWindowId;
        }
        if (!mask.refresh() || !mask.isVisibleToUser() || !mask.isEnabled() || !mask.isClickable()) {
            return handledWindowId;
        }
        if (!(prefix + "panel_outside").equals(mask.getViewIdResourceName()) || title.getWindowId() != id || list.getWindowId() != id) {
            return handledWindowId;
        }
        // 只对同一系统窗口的遮罩节点发动作。遮罩覆盖整屏，按坐标点中心反而可能选中 USB 功能。
        AccessibilityWindowInfo window = mask.getWindow();
        if (window == null) {
            return handledWindowId;
        }
        try {
            if (window.getId() != id || window.getType() != AccessibilityWindowInfo.TYPE_SYSTEM || !window.isActive() || !window.isFocused()) {
                return handledWindowId;
            }
            boolean accepted = mask.performAction(AccessibilityNodeInfo.ACTION_CLICK);
            LogBuffer.i("STAGE=USB_DIALOG_DISMISS window=" + id + " accepted=" + accepted);
            return id;
        } finally {
            window.recycle();
        }
    }

    /** 只读取当前窗口证据。目标应用无响应时，不能依赖它返回根节点才能判断系统弹窗是否还在。 */
    public String usbWaitReason(int handledWindowId, String targetPackage) {
        List<AccessibilityWindowInfo> windows = Collections.emptyList();
        try {
            windows = service.getWindows();
            for (AccessibilityWindowInfo window : windows) {
                if (!window.isFocused() || window.getType() != AccessibilityWindowInfo.TYPE_SYSTEM) {
                    continue;
                }
                if (window.getId() != handledWindowId) {
                    // 系统可能只暴露本地化的错误对话框。必须同时匹配系统包、无响应专用按钮和目标应用，绝不点击错误窗口。
                    AccessibilityNodeInfo dialog = window.getRoot();
                    if (dialog == null || dialog.getPackageName() == null || !"android".contentEquals(dialog.getPackageName())) {
                        continue;
                    }
                    if (AppNavigator.unique(dialog, "android:id/aerr_wait", null) == null || AppNavigator.unique(dialog, "android:id/aerr_close", null) == null) {
                        continue;
                    }
                    CharSequence title = window.getTitle();
                    if (title != null && ("Application Not Responding: " + targetPackage).contentEquals(title)) {
                        return "FEISHU_ANR";
                    }
                    AccessibilityNodeInfo heading = AppNavigator.unique(dialog, "android:id/alertTitle", null);
                    Resources resources = service.getResources();
                    int format = resources.getIdentifier("anr_application_process", "string", "android");
                    if (heading != null && heading.getText() != null && format != 0) {
                        PackageManager pm = service.getPackageManager();
                        CharSequence label = pm.getApplicationLabel(pm.getApplicationInfo(targetPackage, 0));
                        String expected = resources.getString(format, label, targetPackage);
                        // 系统给应用名加的双向文本控制符不属于名称本身。
                        if (expected.replaceAll("\\p{Cf}", "").equals(heading.getText().toString().replaceAll("\\p{Cf}", ""))) {
                            return "FEISHU_ANR";
                        }
                    }
                    continue;
                }
                if (!window.isActive()) {
                    continue;
                }
                AccessibilityNodeInfo root = window.getRoot();
                if (root == null || root.getPackageName() == null || !"com.android.systemui".contentEquals(root.getPackageName())) {
                    continue;
                }
                // 超时归因只看用途标题和功能列表，不依赖遮罩仍可点击，也不再次请求关闭。
                String prefix = "com.android.systemui:id/";
                if (AppNavigator.unique(root, prefix + "usb_select_title_tv", null) != null
                        && AppNavigator.unique(root, prefix + "usb_select_list_view", null) != null) {
                    return "USB_BLOCKED";
                }
            }
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            // 诊断读取失败不能中断原来的窗口恢复等待，也不能把未知状态报告成 ANR。
            LogBuffer.i("STAGE=USB_WINDOW_DIAGNOSIS_FAILED reason=" + e.getClass().getSimpleName());
        } finally {
            for (AccessibilityWindowInfo window : windows) {
                window.recycle();
            }
        }
        return "FEISHU_WINDOW_UNAVAILABLE";
    }

    /** 只恢复本次实际修改过的标记，保留系统及用户原有的其他选项。 */
    public void includeDecorations(boolean enabled) {
        AccessibilityServiceInfo info = service.getServiceInfo();
        if (info == null) {
            return;
        }
        int flag = AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
        if (enabled && (info.flags & flag) == 0) {
            info.flags |= flag;
            addedViewFlag = true;
            service.setServiceInfo(info);
        } else if (!enabled && addedViewFlag) {
            info.flags &= ~flag;
            addedViewFlag = false;
            service.setServiceInfo(info);
        }
    }

    /** 返回系统是否接受手势。未接受时同步通知取消，接受后仍需等待系统回调。 */
    public boolean tap(int x, int y, Handler handler, Runnable completed, Runnable cancelled) {
        // 从读取行坐标到派发手势之间可能弹出系统窗口，不能让已算出的飞书坐标落在系统选项上。
        AccessibilityNodeInfo active = service.getRootInActiveWindow();
        if (active == null || active.getPackageName() == null || "com.android.systemui".contentEquals(active.getPackageName())) {
            cancelled.run();
            return false;
        }
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription.Builder builder = new GestureDescription.Builder();
        builder.addStroke(new GestureDescription.StrokeDescription(path, 0, 80));
        boolean accepted = service.dispatchGesture(builder.build(), new AccessibilityService.GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gesture) {
                completed.run();
            }

            @Override
            public void onCancelled(GestureDescription gesture) {
                cancelled.run();
            }
        }, handler);
        if (!accepted) {
            cancelled.run();
        }
        return accepted;
    }
}
