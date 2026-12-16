package com.aunh.timedwake.feature.feishu.attendance;

import android.view.accessibility.AccessibilityNodeInfo;

import com.aunh.timedwake.platform.accessibility.AppNavigator;

import static com.aunh.timedwake.platform.accessibility.AppNavigator.unique;

/** 只在飞书工作台查找假勤，按小程序的页面特征确认进入和退出。 */
public final class FeishuAttendance {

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
                }),
                new AppNavigator.Step(root -> punchPage(root) != null, root -> {
                    // 恢复到统计等其他标签时，仅选择底部导航中的“打卡”，不在正文里模糊查找。
                    if (!isOpen(root)) {
                        return null;
                    }
                    AccessibilityNodeInfo app = unique(root, ID + "tma_root_layout", null);
                    AccessibilityNodeInfo tab = unique(app, ID + "microapp_m_tab_tv", "打卡");
                    if (tab == null || tab.isSelected()) {
                        return null;
                    }
                    // 实测文字和直接父容器都可能不可点击。只允许使用包含该单个标签的可点击容器。
                    AccessibilityNodeInfo entry = tab;
                    while (entry != null && !entry.equals(app)) {
                        if (entry.isClickable()) {
                            if (entry.equals(tab) || entry.findAccessibilityNodeInfosByViewId(ID + "microapp_m_tab_tv").size() == 1) {
                                return entry;
                            }
                            return null;
                        }
                        entry = entry.getParent();
                    }
                    return null;
                }));
    }

    public static AppNavigator close() {
        return new AppNavigator(PACKAGE,
                new AppNavigator.Step(root -> workplace(root) != null && unique(root, ID + "avatar_click_wrapper", null) != null,
                        root -> isOpen(root) ? unique(root, ID + "microapp_m_titlebar_capsule_back", null) : null));
    }

    /** 统计页也有相同的底栏，只有打卡标签已选中时才读取考勤记录。 */
    static AccessibilityNodeInfo punchPage(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo app = unique(root, ID + "tma_root_layout", null);
        AccessibilityNodeInfo tab = unique(app, ID + "microapp_m_tab_tv", "打卡");
        if (tab == null || !tab.isSelected() || unique(app, ID + "microapp_m_tab_tv", "统计") == null) {
            return null;
        }
        return app;
    }

    public static boolean isOpen(AccessibilityNodeInfo root) {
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
