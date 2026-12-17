package com.aunh.timedwake.feature.feishu.account;

import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;

import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.data.task.TaskRun;
import com.aunh.timedwake.platform.accessibility.AppNavigator;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

/** 只在内存中读取侧栏资料，执行记录用本轮摘要，日志不打印姓名。 */
final class FeishuAccountSwitch {
    private String targetAccount;
    private String originalAccount;
    private String originalProfile;
    private int originalPosition;
    private int selectedPosition;

    private final TaskRun run;
    private final Config.FeishuIdentity expected;
    private final boolean legacy;
    private final boolean restoring;

    FeishuAccountSwitch(boolean legacy, TaskRun run, Config.FeishuIdentity expected) {
        this.expected = expected;
        this.restoring = run.restoring();
        this.legacy = legacy && !restoring;
        // 回切目标可能不在配置中，按本轮首次读取的名称摘要筛选。
        this.targetAccount = restoring ? run.originalNameDigest() : expected.name;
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
        if (restoring) {
            // 只有准备阶段允许提交一次回切手势。中断后即使没收到回调也只能读回。
            return run.phase() == TaskRun.Phase.RESTORING && run.mark(TaskRun.Phase.RESTORE_SENT);
        }
        if (!legacy) {
            // 顺序任务已记录配置 ID，恢复时重新读回身份，无需保存易变的列表位置。
            return !run.verifiedAccount() && run.phase() == TaskRun.Phase.LAUNCHING && run.mark(TaskRun.Phase.SWITCH_SENT);
        }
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
        int matchingRows = 0;
        int candidates = 0;
        boolean currentWarning = false;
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
            boolean match = restoring ? digest(name).equals(targetAccount) : name.equals(targetAccount);
            if (match) {
                matchingRows++;
            }
            if (markers.size() > 1) {
                return AppNavigator.Result.WAITING;
            }
            if (!markers.isEmpty() && markers.get(0).isVisibleToUser()) {
                if (current >= 0) {
                    return AppNavigator.Result.WAITING;
                }
                current = i;
                currentName = name;
                currentWarning = !row.findAccessibilityNodeInfosByViewId(prefix + "iv_unvalid_tip").isEmpty();
                continue;
            }
            // 先遍历完整列表再选择，不能用列表位置代替身份核验。
            if (match) {
                candidates++;
                if (candidate < 0) {
                    candidate = i;
                }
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
        if (currentWarning) {
            LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=CURRENT_ACCOUNT_WARNING");
            return AppNavigator.Result.REJECTED;
        }
        // 首次读表和回切都用当前个人资料核验身份。沿用本轮摘要，不保存侧栏位置或姓名原文。
        boolean capture = run.originalIdentityDigest().isEmpty();
        if ((capture || restoring || legacy) && profile.isEmpty()) {
            return AppNavigator.Result.WAITING;
        }
        if (capture) {
            String identity = digest(currentName.length() + ":" + currentName + profile);
            if (!run.rememberOriginal(digest(currentName), identity)) {
                return AppNavigator.Result.REJECTED;
            }
            LogBuffer.i("STAGE=FEISHU_ORIGINAL_SAVED");
        }
        // 旧模式第一项是当前身份。已核实的项中断后只复核身份摘要，不再发起切换。
        if (legacy && (run.accountIndex() == 0 || run.verifiedAccount())) {
            String identity = digest(currentName.length() + ":" + currentName + profile);
            return run.confirmAccount(expected.id, identity) ? AppNavigator.Result.COMPLETE : AppNavigator.Result.REJECTED;
        }
        if (restoring) {
            // 只对回切豁免已访问检查。选中行与个人资料同时匹配才算恢复，禁止按上一次位置回切。
            String identity = digest(currentName.length() + ":" + currentName + profile);
            if (digest(currentName).equals(targetAccount) && identity.equals(run.originalIdentityDigest())) {
                return AppNavigator.Result.COMPLETE;
            }
            if (!selecting || run.phase() == TaskRun.Phase.RESTORE_SENT) {
                return AppNavigator.Result.WAITING;
            }
            if (candidates != 1) {
                LogBuffer.i("STAGE=FEISHU_RESTORE_STOP reason=NO_UNIQUE_CANDIDATE");
                return AppNavigator.Result.REJECTED;
            }
        } else if (!legacy) {
            // 每次读回重新枚举。位置只用于眼前这次点击，不作为目标身份或访问记录。
            if (matchingRows == 0 || (matchingRows > 1 && expected.profile.isEmpty())) {
                LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=IDENTITY_NOT_UNIQUE");
                return AppNavigator.Result.REJECTED;
            }
            boolean sameName = currentName.equals(expected.name);
            if (sameName && !expected.profile.isEmpty() && profile.isEmpty()) {
                return AppNavigator.Result.WAITING;
            }
            if (sameName && (expected.profile.isEmpty() || expected.profile.equals(profile))) {
                // 当前已是目标时只收起侧栏。恢复打卡阶段时核实身份但保留已发送标志。
                String verifiedProfile = expected.profile.isEmpty() ? "" : profile;
                String identity = digest(currentName.length() + ":" + currentName + verifiedProfile);
                boolean firstConfirmation = !run.verifiedAccount();
                if (!run.confirmAccount(expected.id, identity)) {
                    return AppNavigator.Result.REJECTED;
                }
                // 收起侧栏前可能多次读回同一身份。每次都核验，只有首次落盘才记录成功。
                if (firstConfirmation) {
                    LogBuffer.i("STAGE=FEISHU_IDENTITY_CONFIRMED index=" + run.accountIndex());
                }
                return AppNavigator.Result.COMPLETE;
            }
            if (!selecting || run.verifiedAccount() || run.phase() == TaskRun.Phase.SWITCH_SENT) {
                // 资料区可能稍晚于选中标记刷新。仅等待读回，绝不重发手势。
                return AppNavigator.Result.WAITING;
            }
            if (candidates != 1) {
                LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=AMBIGUOUS_CANDIDATE");
                return AppNavigator.Result.REJECTED;
            }
            if (run.visited(digest(expected.name.length() + ":" + expected.name + expected.profile))) {
                LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=ALREADY_VISITED");
                return AppNavigator.Result.REJECTED;
            }
        }
        if (selecting) {
            if (legacy && !targetAccount.isEmpty() && candidates > 1) {
                LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=AMBIGUOUS_CANDIDATE");
                return AppNavigator.Result.REJECTED;
            }
            if (legacy && targetAccount.isEmpty() && count > 1) {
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
            String selectedTarget = restoring ? digest(selectedName) : selectedName;
            if (selectedName.isEmpty() || (!targetAccount.isEmpty() && !targetAccount.equals(selectedTarget))) {
                return AppNavigator.Result.WAITING;
            }
            // 按当前可见账号行的屏幕中心触摸，避免列表动画或裁剪期间点到相邻身份。
            Rect rowBounds = new Rect();
            row.getBoundsInScreen(rowBounds);
            if (rowBounds.isEmpty() || !listBounds.contains(rowBounds)) {
                return AppNavigator.Result.WAITING;
            }
            if (legacy) {
                targetAccount = selectedName;
                originalAccount = currentName;
                originalProfile = profile;
                originalPosition = current;
                selectedPosition = candidate;
            }
            tapBounds.set(rowBounds);
            return AppNavigator.Result.COMPLETE;
        }

        // 重建后没有原始个人资料。只有名称摘要匹配且同名时选中位置确实移动才认可。
        if (originalAccount == null) {
            if (!run.switched(digest(currentName), current)) {
                return AppNavigator.Result.WAITING;
            }
        } else if (!currentName.equals(targetAccount)) {
            return AppNavigator.Result.WAITING;
        }
        // 飞书可能把选中身份移到首位。同名且位置不变时，必须看到资料区的个人显示名变化。
        if (currentName.equals(originalAccount)) {
            boolean markerMoved = current != originalPosition && current == selectedPosition;
            boolean profileChanged = !originalProfile.isEmpty() && !profile.isEmpty() && !profile.equals(originalProfile);
            if (!markerMoved && !profileChanged) {
                return AppNavigator.Result.WAITING;
            }
        }
        String identity = digest(currentName.length() + ":" + currentName + profile);
        if (run.visited(identity)) {
            return AppNavigator.Result.WAITING;
        }
        if (!run.confirmAccount(expected.id, identity)) {
            return AppNavigator.Result.REJECTED;
        }
        LogBuffer.i("STAGE=FEISHU_SWITCH_CONFIRMED");
        return AppNavigator.Result.COMPLETE;
    }
}
