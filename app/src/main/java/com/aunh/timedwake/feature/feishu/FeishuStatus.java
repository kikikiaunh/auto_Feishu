package com.aunh.timedwake.feature.feishu;

import android.view.accessibility.AccessibilityNodeInfo;

import java.util.List;

/** 只读取目标窗口。版本改变时沿用可确认的控件特征，不用版本号推测按钮位置。 */
public final class FeishuStatus {
    private FeishuStatus() {
    }

    public static String problem(AccessibilityNodeInfo root) {
        // 同类提示按共同词查询一次，再在本地核对完整文案。保留异常优先级和手机号与验证码的组合条件。
        String problem = null;
        if (visible(root, "登录", "登录已过期", "登录已失效", "重新登录", "登录飞书")
                || (visible(root, "手机号") && visible(root, "获取验证码"))) {
            problem = "LOGIN";
        } else if (visible(root, "立即", "立即更新", "立即升级") || visible(root, "版本过低")) {
            problem = "UPDATE";
        } else if (visible(root, "账号", "账号已停用", "账号异常") || visible(root, "身份已失效")) {
            problem = "ACCOUNT";
        } else if (visible(root, "网络", "网络异常", "网络连接失败", "网络不可用")) {
            problem = "NETWORK";
        }
        return problem;
    }

    private static boolean visible(AccessibilityNodeInfo root, String keyword, String... labels) {
        List<AccessibilityNodeInfo> matches = root.findAccessibilityNodeInfosByText(keyword);
        for (AccessibilityNodeInfo node : matches) {
            if (!node.isVisibleToUser()) {
                continue;
            }
            // 单条提示直接核对查询词。多条提示只接受列出的完整文案，避免将包含共同词的正常内容识别为异常。
            String text = String.valueOf(node.getText());
            String description = String.valueOf(node.getContentDescription());
            if (labels.length == 0 && (keyword.equals(text) || keyword.equals(description))) {
                return true;
            }
            for (String label : labels) {
                if (label.equals(text) || label.equals(description)) {
                    return true;
                }
            }
        }
        return false;
    }
}
