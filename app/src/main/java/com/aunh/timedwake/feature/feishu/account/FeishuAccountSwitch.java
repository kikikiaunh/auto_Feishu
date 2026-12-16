package com.aunh.timedwake.feature.feishu.account;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;

import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.task.TaskRun;
import com.aunh.timedwake.platform.accessibility.AppNavigator;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

/** 只有本次选择和回读验证共享身份信息，账号名称、个人资料不写入日志或长期存储。 */
final class FeishuAccountSwitch {
    private String targetAccount;
    private String originalAccount;
    private String originalProfile;
    private int originalPosition;
    private int selectedPosition;

    private final TaskRun run;

    FeishuAccountSwitch(String targetAccount, TaskRun run) {
        this.targetAccount = targetAccount;
        this.run = run;
    }

    // 摘要只用于同一轮恢复，不保留侧栏名称和个人资料原文。
    private String digest(String value) {
        try {
            String input = run.at + ":" + value;
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
            return android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    boolean saveSelection() {
        return run.phase() != TaskRun.Phase.SWITCH_SENT
                && run.beforeSwitch(digest(targetAccount), targetAccount.equals(originalAccount), originalPosition, selectedPosition);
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
            tapBounds.set(rowBounds);
            return AppNavigator.Result.COMPLETE;
        }

        // 重建后没有原始个人资料。只有名称摘要匹配且同名时选中位置确实移动才认可。
        if (originalAccount == null) {
            if (!run.switched(digest(currentName), current)) {
                return AppNavigator.Result.WAITING;
            }
            LogBuffer.i("STAGE=FEISHU_SWITCH_CONFIRMED source=recovery");
            return AppNavigator.Result.COMPLETE;
        }
        // 飞书可能把选中身份移到首位。同名且位置不变时，必须看到资料区的个人显示名变化。
        if (!currentName.equals(targetAccount)) {
            return AppNavigator.Result.WAITING;
        }
        if (currentName.equals(originalAccount)) {
            boolean markerMoved = current != originalPosition && current == selectedPosition;
            boolean profileChanged = !originalProfile.isEmpty() && !profile.isEmpty() && !profile.equals(originalProfile);
            if (!markerMoved && !profileChanged) {
                return AppNavigator.Result.WAITING;
            }
        }
        LogBuffer.i("STAGE=FEISHU_SWITCH_CONFIRMED");
        return AppNavigator.Result.COMPLETE;
    }
}
