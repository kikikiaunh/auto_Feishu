package com.aunh.timedwake.feature.feishu;

import android.view.accessibility.AccessibilityNodeInfo;

/** 只读取目标窗口。版本改变时沿用可确认的控件特征，不用版本号推测按钮位置。 */
public final class FeishuStatus {
    private FeishuStatus() {
    }

    public static String problem(AccessibilityNodeInfo root) {
        if (visible(root, "登录已过期") || visible(root, "登录已失效") || visible(root, "重新登录")
                || visible(root, "登录飞书") || (visible(root, "手机号") && visible(root, "获取验证码"))) {
            return "LOGIN";
        }
        if (visible(root, "立即更新") || visible(root, "立即升级") || visible(root, "版本过低")) {
            return "UPDATE";
        }
        if (visible(root, "账号已停用") || visible(root, "身份已失效") || visible(root, "账号异常")) {
            return "ACCOUNT";
        }
        if (visible(root, "网络异常") || visible(root, "网络连接失败") || visible(root, "网络不可用")) {
            return "NETWORK";
        }
        return null;
    }

    private static boolean visible(AccessibilityNodeInfo root, String label) {
        for (AccessibilityNodeInfo node : root.findAccessibilityNodeInfosByText(label)) {
            if (node.isVisibleToUser() && (label.equals(String.valueOf(node.getText())) || label.equals(String.valueOf(node.getContentDescription())))) {
                return true;
            }
        }
        return false;
    }
}
