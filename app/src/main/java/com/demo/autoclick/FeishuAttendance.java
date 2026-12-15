package com.demo.autoclick;

import android.view.accessibility.AccessibilityNodeInfo;

import static com.demo.autoclick.AppNavigator.unique;

/** 飞书假勤的页面特征和进出路径。账号切换、停留时间和自定义点击仍由服务管理。 */
final class FeishuAttendance {

    static final String PACKAGE = "com.ss.android.lark";
    private static final String ID = PACKAGE + ":id/";

    private FeishuAttendance() {
    }

    static boolean canStart(AccessibilityNodeInfo root) {
        return workplaceTab(root) != null || isOpen(root);
    }

    static AppNavigator open() {
        // 飞书可能恢复上次的工作台或假勤页面。已到达的页面无需再次点击。
        return new AppNavigator(PACKAGE,
                new AppNavigator.Step(root -> isOpen(root) || workplace(root) != null, root -> {
                    AccessibilityNodeInfo tab = workplaceTab(root);
                    if (tab == null || tab.isSelected()) {
                        return null;
                    }
                    return tab.getParent();
                }),
                new AppNavigator.Step(FeishuAttendance::isOpen, root -> {
                    // 消息列表也可能有同名会话，仅允许点击工作台应用名称的直接父控件。
                    AccessibilityNodeInfo name = unique(workplace(root), ID + "name", "假勤");
                    return name == null ? null : name.getParent();
                }));
    }

    static AppNavigator close() {
        return new AppNavigator(PACKAGE,
                new AppNavigator.Step(root -> workplace(root) != null && unique(root, ID + "avatar_click_wrapper", null) != null,
                        root -> isOpen(root) ? unique(root, ID + "microapp_m_titlebar_capsule_back", null) : null));
    }

    private static boolean isOpen(AccessibilityNodeInfo root) {
        // 实测小程序标题没有暴露“假勤”文本。联合识别两个底部标签，不点击标签。
        AccessibilityNodeInfo app = unique(root, ID + "tma_root_layout", null);
        return app != null && unique(app, ID + "microapp_m_tab_tv", "打卡") != null
                && unique(app, ID + "microapp_m_tab_tv", "统计") != null;
    }

    private static AccessibilityNodeInfo workplaceTab(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo bar = unique(root, ID + "main_tab_bottom_bar", null);
        return unique(bar, ID + "textItem", "工作台");
    }

    private static AccessibilityNodeInfo workplace(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo tab = workplaceTab(root);
        if (tab == null || !tab.isSelected()) {
            return null;
        }
        return unique(root, ID + "workplace_fragment_container", null);
    }
}
