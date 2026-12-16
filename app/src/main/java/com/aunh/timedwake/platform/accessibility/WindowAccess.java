package com.aunh.timedwake.platform.accessibility;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.graphics.Path;
import android.os.Handler;
import android.view.accessibility.AccessibilityNodeInfo;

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
