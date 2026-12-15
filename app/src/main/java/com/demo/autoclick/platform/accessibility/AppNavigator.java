package com.demo.autoclick.platform.accessibility;

import android.view.accessibility.AccessibilityNodeInfo;

import java.util.function.Function;
import java.util.function.Predicate;

/** 每次导航只使用当前前台窗口。调用方负责窗口事件、超时和取消。 */
public final class AppNavigator {

    public enum Result {
        WAITING, COMPLETE, REJECTED
    }

    /** 目标页面已出现时直接通过，否则只能在当前页面寻找这一步的入口。 */
    public static final class Step {
        final Predicate<AccessibilityNodeInfo> reached;
        final Function<AccessibilityNodeInfo, AccessibilityNodeInfo> findEntry;

        public Step(Predicate<AccessibilityNodeInfo> reached, Function<AccessibilityNodeInfo, AccessibilityNodeInfo> findEntry) {
            this.reached = reached;
            this.findEntry = findEntry;
        }
    }

    private final String packageName;
    private final Step[] steps;
    private int index;
    private boolean clickSent;

    public AppNavigator(String packageName, Step... steps) {
        this.packageName = packageName;
        this.steps = steps;
    }

    public Result advance(AccessibilityNodeInfo root) {
        if (root == null || root.getPackageName() == null || !packageName.contentEquals(root.getPackageName())) {
            return Result.WAITING;
        }
        while (index < steps.length) {
            Step step = steps[index];
            if (step.reached.test(root)) {
                index++;
                clickSent = false;
                continue;
            }
            // 点击请求被接受并不表示页面已打开。等待后续事件确认，避免刷新期间重复点击。
            if (clickSent) {
                return Result.WAITING;
            }
            AccessibilityNodeInfo entry = step.findEntry.apply(root);
            if (entry == null || !entry.isVisibleToUser() || !entry.isEnabled() || !entry.isClickable()) {
                return Result.WAITING;
            }
            if (!entry.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return Result.REJECTED;
            }
            clickSent = true;
            return Result.WAITING;
        }
        return Result.COMPLETE;
    }

    /** 在指定容器内按完整控件 ID 和可选的精确文本查找，多个可见匹配项时不猜测。 */
    public static AccessibilityNodeInfo unique(AccessibilityNodeInfo container, String id, String text) {
        if (container == null) {
            return null;
        }
        AccessibilityNodeInfo match = null;
        for (AccessibilityNodeInfo node : container.findAccessibilityNodeInfosByViewId(id)) {
            if (!node.isVisibleToUser()) {
                continue;
            }
            if (text != null && (node.getText() == null || !text.contentEquals(node.getText()))) {
                continue;
            }
            if (match != null) {
                return null;
            }
            match = node;
        }
        return match;
    }
}
