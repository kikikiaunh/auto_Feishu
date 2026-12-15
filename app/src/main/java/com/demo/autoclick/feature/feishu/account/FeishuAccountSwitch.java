package com.demo.autoclick.feature.feishu.account;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;

import com.demo.autoclick.common.log.LogBuffer;
import com.demo.autoclick.platform.accessibility.AppNavigator;

import java.util.List;

/** 只有本次选择和回读验证共享身份信息，账号名称、个人资料不写入日志或长期存储。 */
final class FeishuAccountSwitch {
    private String targetAccount;
    private String originalAccount;
    private String originalProfile;
    private int originalPosition;
    private int selectedPosition;
    private String lastVerification;

    FeishuAccountSwitch(String targetAccount) {
        this.targetAccount = targetAccount;
    }

    AppNavigator.Result inspect(AccessibilityNodeInfo list, AccessibilityNodeInfo panel, Rect listBounds,
                                boolean selecting, Rect tapBounds) {
        String prefix = FeishuAccountManager.PACKAGE + ":id/";
        // 只枚举账号列表的直接子项，排除聊天头像和列表下方的加入团队入口。
        int count = list.getChildCount();
        if (count == 0 || list.isScrollable()) {
            return AppNavigator.Result.WAITING;
        }
        int current = -1;
        int candidate = -1;
        String currentName = "";
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo row = list.getChild(i);
            if (row == null || !row.isVisibleToUser()) {
                return AppNavigator.Result.WAITING;
            }
            List<AccessibilityNodeInfo> labels = row.findAccessibilityNodeInfosByViewId(prefix + "tv_tenant_name");
            if (labels.size() != 1 || !labels.get(0).isVisibleToUser() || labels.get(0).getText() == null) {
                return AppNavigator.Result.WAITING;
            }
            String name = labels.get(0).getText().toString().trim();
            if (name.isEmpty()) {
                return AppNavigator.Result.WAITING;
            }
            List<AccessibilityNodeInfo> markers = row.findAccessibilityNodeInfosByViewId(prefix + "indicator");
            if (!markers.isEmpty() && markers.get(0).isVisibleToUser()) {
                if (current >= 0) {
                    return AppNavigator.Result.WAITING;
                }
                current = i;
                currentName = name;
                continue;
            }
            // 同名时只记录从上到下第一个非当前项，不依赖账号名称唯一。
            if (candidate < 0 && name.equals(targetAccount)) {
                candidate = i;
            }
        }
        if (current < 0) {
            return AppNavigator.Result.WAITING;
        }
        List<AccessibilityNodeInfo> profiles = panel.findAccessibilityNodeInfosByViewId(prefix + "name");
        String profile = "";
        if (profiles.size() == 1 && profiles.get(0).isVisibleToUser() && profiles.get(0).getText() != null) {
            profile = profiles.get(0).getText().toString().trim();
        }
        if (selecting) {
            if (targetAccount.isEmpty() && count > 1) {
                candidate = (current + 1) % count;
            }
            if (candidate < 0) {
                LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=NO_OTHER_MATCH");
                return AppNavigator.Result.REJECTED;
            }
            AccessibilityNodeInfo row = list.getChild(candidate);
            if (row == null || !row.isClickable() || !row.isEnabled() || !row.isVisibleToUser()) {
                return AppNavigator.Result.WAITING;
            }
            // 带异常标记的身份可能需要重新登录，不代替用户登录，也不改选下一条。
            if (!row.findAccessibilityNodeInfosByViewId(prefix + "iv_unvalid_tip").isEmpty()) {
                LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=ACCOUNT_WARNING");
                return AppNavigator.Result.REJECTED;
            }
            List<AccessibilityNodeInfo> labels = row.findAccessibilityNodeInfosByViewId(prefix + "tv_tenant_name");
            if (labels.size() != 1 || labels.get(0).getText() == null) {
                return AppNavigator.Result.WAITING;
            }
            String selectedName = labels.get(0).getText().toString().trim();
            if (selectedName.isEmpty() || (!targetAccount.isEmpty() && !targetAccount.equals(selectedName))) {
                return AppNavigator.Result.WAITING;
            }
            // 按当前可见账号行的屏幕中心触摸，避免列表动画或裁剪期间点到相邻身份。
            Rect rowBounds = new Rect();
            row.getBoundsInScreen(rowBounds);
            if (rowBounds.isEmpty() || !listBounds.contains(rowBounds)) {
                return AppNavigator.Result.WAITING;
            }
            targetAccount = selectedName;
            originalAccount = currentName;
            originalProfile = profile;
            originalPosition = current;
            selectedPosition = candidate;
            // 日志行号从 1 开始，仅记录位置和是否同名，不记录账号及个人资料。
            boolean sameName = currentName.equals(selectedName);
            LogBuffer.i("STAGE=FEISHU_ACCOUNT_TAP fromRow=" + (current + 1) + " toRow=" + (candidate + 1)
                    + " sameName=" + sameName + " bounds=" + rowBounds.toShortString());
            tapBounds.set(rowBounds);
            return AppNavigator.Result.COMPLETE;
        }

        // 飞书可能把选中身份移到首位。同名且位置不变时，必须看到资料区的个人显示名变化。
        boolean targetMatches = currentName.equals(targetAccount);
        boolean markerMoved = current != originalPosition && current == selectedPosition;
        boolean profileAvailable = !originalProfile.isEmpty() && !profile.isEmpty();
        boolean profileChanged = profileAvailable && !profile.equals(originalProfile);
        String verification = "currentRow=" + (current + 1) + " targetMatches=" + targetMatches
                + " markerMoved=" + markerMoved + " profileAvailable=" + profileAvailable + " profileChanged=" + profileChanged;
        if (!verification.equals(lastVerification)) {
            LogBuffer.i("STAGE=FEISHU_VERIFY " + verification);
            lastVerification = verification;
        }
        if (!targetMatches) {
            return AppNavigator.Result.WAITING;
        }
        if (currentName.equals(originalAccount)) {
            if (!markerMoved && !profileChanged) {
                return AppNavigator.Result.WAITING;
            }
        }
        LogBuffer.i("STAGE=FEISHU_SWITCH_CONFIRMED");
        return AppNavigator.Result.COMPLETE;
    }
}
