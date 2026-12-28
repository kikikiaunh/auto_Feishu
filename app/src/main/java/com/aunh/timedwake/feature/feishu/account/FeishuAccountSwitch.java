package com.aunh.timedwake.feature.feishu.account;

import android.graphics.Rect;
import android.os.Bundle;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction;

import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.data.task.TaskRun;
import com.aunh.timedwake.platform.accessibility.AppNavigator;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 只在内存中读取侧栏资料，执行记录用本轮摘要，日志不打印姓名。 */
final class FeishuAccountSwitch {
    private String targetAccount;
    private String originalAccount;
    private String originalProfile;
    private int originalPosition;
    private int selectedPosition;

    private final TaskRun run;
    private final List<Config.FeishuIdentity> remaining;
    private final boolean legacy;
    private final boolean restoring;

    // 跨页只保留本次读表的行内容，不持有已滚出窗口的控件和坐标。
    private String[] names;
    private boolean[] warnings;
    private String selectedProfile;
    private int current = -1;
    private int scrollFirst = -1;
    private int scrollLast = -1;
    private int scrollCount;
    private boolean rowsChanged;
    // 首次核验跨两次侧栏读取，只保存摘要。重新开合时清空行缓存，不能把候选当作已提交的原身份。
    private String candidateIdentity;
    private String initialGroup;
    private List<String> initialOrder;
    boolean closeForOriginal;
    private String probeGroup;
    private String probeSource;
    private List<String> probeOrder;
    private int probeRank;
    private int probeLimit;
    boolean nextCandidate;
    String problem;

    FeishuAccountSwitch(boolean legacy, TaskRun run, List<Config.FeishuIdentity> remaining) {
        this.remaining = remaining;
        this.restoring = run.restoring();
        this.legacy = legacy && !restoring;
        // 回切目标可以在配置之外。普通列表在读取当前身份后再决定本次目标。
        if (restoring) {
            targetAccount = run.originalNameDigest();
        } else if (this.legacy) {
            targetAccount = remaining.get(0).name;
        }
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
        if (!legacy) {
            return run.beforeProbe(probeGroup, probeOrder, probeRank, probeSource, probeLimit, initialGroup, initialOrder);
        }
        return run.phase() != TaskRun.Phase.SWITCH_SENT
                && run.beforeSwitch(digest(targetAccount), targetAccount.equals(originalAccount), originalPosition, selectedPosition);
    }

    void resetRows() {
        names = null;
        warnings = null;
        selectedProfile = null;
        problem = null;
        current = -1;
        scrollFirst = -1;
        scrollLast = -1;
        scrollCount = 0;
        rowsChanged = false;
    }

    /** 只滚动账号列表或直接包裹它的飞书账号滚动区。可读行范围没有变化时不重复发送滚动动作。 */
    private AppNavigator.Result scroll(AccessibilityNodeInfo list, int first, int last, int target) {
        problem = "ACCOUNT_LIST";
        if (first == scrollFirst && last == scrollLast) {
            return AppNavigator.Result.WAITING;
        }
        String range = " id=" + run.id + " phase=" + run.phase() + " first=" + first + " last=" + last + " target=" + target + " restoring=" + restoring;
        // 可读首尾之间的空缺只能等列表补齐。向任一方向翻页都可能把目标移出窗口。
        if (first < target && target < last) {
            names = null;
            LogBuffer.i("STAGE=FEISHU_LIST_INVALID reason=ROWS_NOT_READY container=tenant_list action=NONE direction=NONE attempted=false accepted=false" + range);
            return AppNavigator.Result.WAITING;
        }
        AccessibilityAction action = target <= first ? AccessibilityAction.ACTION_SCROLL_BACKWARD : AccessibilityAction.ACTION_SCROLL_FORWARD;
        String direction = action == AccessibilityAction.ACTION_SCROLL_BACKWARD ? "BACKWARD" : "FORWARD";
        // 从中间向上、再向下扫完整表、最后定位目标，每趟最多经过总行数个窗口。
        if (++scrollCount > 3L * names.length) {
            LogBuffer.i("STAGE=FEISHU_LIST_STOP reason=SCROLL_LIMIT container=NONE action=NONE attempted=false accepted=false direction=" + direction + range);
            return AppNavigator.Result.REJECTED;
        }
        scrollFirst = first;
        scrollLast = last;
        String method = direction;
        boolean usedParent = false;
        boolean accepted = false;
        boolean stale = false;
        // 内层列表可能已挂载全部行，末行名称却被外层裁掉。只沿本次列表的父链查找，不碰资料区和其他可滚动控件。
        if (!list.isScrollable()) {
            AccessibilityNodeInfo parent = list.getParent();
            try {
                while (parent != null) {
                    if ((FeishuAccountManager.PACKAGE + ":id/sv_tenant_list").equals(parent.getViewIdResourceName())) {
                        if (parent.getWindowId() != list.getWindowId() || !parent.isVisibleToUser()) {
                            // 不能操作旧窗口，也不能保留尚未派发时的可读范围阻止下一次补读。
                            scrollCount--;
                            names = null;
                            LogBuffer.i("STAGE=FEISHU_LIST_INVALID reason=WINDOW_CHANGED container=sv_tenant_list action=NONE"
                                    + " attempted=false accepted=false direction=" + direction + range);
                            return AppNavigator.Result.WAITING;
                        }
                        if (parent.isScrollable() && parent.getActionList().contains(action)) {
                            usedParent = true;
                            accepted = parent.performAction(action.getId());
                            if (!accepted) {
                                stale = !parent.refresh() || !parent.isVisibleToUser() || !parent.isScrollable() || !parent.getActionList().contains(action);
                            }
                        }
                        break;
                    }
                    AccessibilityNodeInfo next = parent.getParent();
                    parent.recycle();
                    parent = next;
                }
            } finally {
                if (parent != null) {
                    parent.recycle();
                }
            }
        }
        boolean attempted = usedParent;
        List<AccessibilityAction> actions = list.getActionList();
        // 外层已经派发过动作时，不能再操作内层。按位置滚动优先于方向滚动。
        if (!attempted && actions.contains(AccessibilityAction.ACTION_SCROLL_TO_POSITION)) {
            Bundle args = new Bundle();
            args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_ROW_INT, target);
            args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_COLUMN_INT, 0);
            action = AccessibilityAction.ACTION_SCROLL_TO_POSITION;
            method = "TO_POSITION";
            attempted = true;
            accepted = list.performAction(action.getId(), args);
        } else if (!attempted && actions.contains(action)) {
            attempted = true;
            accepted = list.performAction(action.getId());
        }
        String container = usedParent ? "sv_tenant_list" : "tenant_list";
        if (!attempted) {
            method = "NONE";
        }
        String details = range + " container=" + container + " action=" + method + " direction=" + direction + " attempted=" + attempted + " accepted=" + accepted;
        if (!attempted) {
            // 可滚动不表示当前方向可用，等新窗口更新后再读表，未派发不消耗动作预算。
            scrollCount--;
            names = null;
            LogBuffer.i("STAGE=FEISHU_LIST_INVALID reason=ROWS_NOT_READY" + details);
            return AppNavigator.Result.WAITING;
        }
        boolean changed = rowsChanged;
        rowsChanged = false;
        if (!accepted && !usedParent) {
            stale = !list.refresh() || !list.isVisibleToUser() || !list.getActionList().contains(action);
        }
        // 失效证据只用于这一次派发。保留已消耗的滚动次数和原截止时间，稳定窗口仍拒绝时立即失败。
        if (!accepted && (changed || stale)) {
            names = null;
            LogBuffer.i("STAGE=FEISHU_LIST_INVALID reason=SCROLL_STALE" + details + " rowsChanged=" + changed + " stale=" + stale);
            return AppNavigator.Result.WAITING;
        }
        if (!accepted) {
            LogBuffer.i("STAGE=FEISHU_LIST_STOP reason=SCROLL_REJECTED" + details);
            return AppNavigator.Result.REJECTED;
        }
        LogBuffer.i("STAGE=FEISHU_LIST_SCROLL" + details);
        return AppNavigator.Result.WAITING;
    }

    AppNavigator.Result inspect(AccessibilityNodeInfo list, AccessibilityNodeInfo panel, Rect listBounds,
                                boolean selecting, boolean verifyOriginal, Rect tapBounds) {
        String prefix = FeishuAccountManager.PACKAGE + ":id/";
        int visibleCount = list.getChildCount();
        if (visibleCount == 0) {
            return AppNavigator.Result.WAITING;
        }
        AccessibilityNodeInfo.CollectionInfo info = list.getCollectionInfo();
        boolean paged = list.isScrollable() || (info != null && info.getRowCount() > visibleCount);
        // 换号和回切都可能读到重排中的侧栏。作废整次扫描，下一次窗口事件重建行表，不沿用旧选中标记或重发手势。
        if (paged && (info == null || info.getRowCount() <= 0)) {
            LogBuffer.i("STAGE=FEISHU_LIST_INVALID reason=COLLECTION_INFO restoring=" + restoring);
            names = null;
            problem = "ACCOUNT_LIST";
            return AppNavigator.Result.WAITING;
        }
        int count = paged ? info.getRowCount() : visibleCount;
        if (names == null || (!paged && scrollCount == 0)) {
            // 外层滚动时内层仍是同一整表，按子节点位置合并。重排导致读表失效时仍保留本次滚动预算。
            int usedScrolls = scrollCount;
            boolean changed = rowsChanged;
            resetRows();
            scrollCount = usedScrolls;
            rowsChanged = changed;
            names = new String[count];
            warnings = new boolean[count];
        } else if (count != names.length) {
            // 同一次扫描不能拼接不同版本的列表。
            LogBuffer.i("STAGE=FEISHU_LIST_INVALID reason=ROW_COUNT restoring=" + restoring);
            rowsChanged = true;
            names = null;
            problem = "ACCOUNT_LIST";
            return AppNavigator.Result.WAITING;
        }
        Map<Integer, AccessibilityNodeInfo> visible = new HashMap<>();
        int first = count;
        int last = -1;
        int previous = -1;
        int selectedOnPage = -1;
        for (int i = 0; i < visibleCount; i++) {
            AccessibilityNodeInfo row = list.getChild(i);
            if (row == null || !row.isVisibleToUser()) {
                continue;
            }
            int position = i;
            if (paged) {
                AccessibilityNodeInfo.CollectionItemInfo item = row.getCollectionItemInfo();
                if (item == null || item.getRowIndex() < 0 || item.getRowIndex() >= count || item.getRowSpan() != 1) {
                    LogBuffer.i("STAGE=FEISHU_LIST_INVALID reason=ROW_METADATA restoring=" + restoring);
                    names = null;
                    problem = "ACCOUNT_LIST";
                    return AppNavigator.Result.WAITING;
                }
                position = item.getRowIndex();
            }
            if (position <= previous) {
                LogBuffer.i("STAGE=FEISHU_LIST_INVALID reason=ROW_ORDER restoring=" + restoring);
                names = null;
                problem = "ACCOUNT_LIST";
                return AppNavigator.Result.WAITING;
            }
            previous = position;
            // 即使某行只露出头像，也不能漏掉第二个选中标记。缺少名称的行稍后补读，不作为已识别身份。
            List<AccessibilityNodeInfo> markers = row.findAccessibilityNodeInfosByViewId(prefix + "indicator");
            if (markers.size() > 1) {
                return AppNavigator.Result.WAITING;
            }
            boolean selected = !markers.isEmpty() && markers.get(0).isVisibleToUser();
            if (selected) {
                if (selectedOnPage >= 0 || (current >= 0 && current != position)) {
                    LogBuffer.i("STAGE=FEISHU_LIST_INVALID reason=MULTIPLE_SELECTED restoring=" + restoring);
                    rowsChanged = true;
                    names = null;
                    problem = "ACCOUNT_LIST";
                    return AppNavigator.Result.WAITING;
                }
                selectedOnPage = position;
            }
            List<AccessibilityNodeInfo> labels = row.findAccessibilityNodeInfosByViewId(prefix + "tv_tenant_name");
            if (labels.size() != 1 || !labels.get(0).isVisibleToUser() || labels.get(0).getText() == null) {
                continue;
            }
            String name = labels.get(0).getText().toString().trim();
            if (name.isEmpty()) {
                continue;
            }
            // 用实际读到名称的首尾行判断方向。只露半行时，行节点范围可能在滚动前后完全一样。
            first = Math.min(first, position);
            last = position;
            boolean warning = !row.findAccessibilityNodeInfosByViewId(prefix + "iv_unvalid_tip").isEmpty();
            if (names[position] != null && (!name.equals(names[position]) || warnings[position] != warning || selected != (position == current))) {
                LogBuffer.i("STAGE=FEISHU_LIST_INVALID reason=ROW_CHANGED restoring=" + restoring);
                rowsChanged = true;
                names = null;
                problem = "ACCOUNT_LIST";
                return AppNavigator.Result.WAITING;
            }
            if (selected) {
                current = position;
            }
            names[position] = name;
            warnings[position] = warning;
            visible.put(position, row);
        }
        if (last < 0) {
            return AppNavigator.Result.WAITING;
        }
        int missing = -1;
        for (int i = 0; i < count; i++) {
            if (names[i] == null) {
                missing = i;
                break;
            }
        }
        problem = null;
        if (current < 0) {
            if (missing >= 0) {
                return scroll(list, first, last, selectedOnPage >= 0 ? selectedOnPage : missing);
            }
            resetRows();
            return AppNavigator.Result.WAITING;
        }
        String currentName = names[current];
        List<AccessibilityNodeInfo> profiles = panel.findAccessibilityNodeInfosByViewId(prefix + "name");
        String profile = "";
        if (profiles.size() == 1 && profiles.get(0).isVisibleToUser() && profiles.get(0).getText() != null) {
            profile = profiles.get(0).getText().toString().trim();
        }
        if (warnings[current]) {
            LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=CURRENT_ACCOUNT_WARNING");
            return AppNavigator.Result.REJECTED;
        }
        if (paged || missing >= 0 || scrollCount > 0) {
            // 滚动时选中行可能不在当前页。先核对资料再定位候选，跨页资料发生变化时不得拼接两份列表。
            if (selectedProfile == null) {
                if (selectedOnPage != current || !visible.containsKey(current)) {
                    return scroll(list, first, last, current);
                }
                if (profile.isEmpty()) {
                    return AppNavigator.Result.WAITING;
                }
                selectedProfile = profile;
            } else if (!selectedProfile.equals(profile)) {
                LogBuffer.i("STAGE=FEISHU_LIST_INVALID reason=PROFILE_CHANGED restoring=" + restoring);
                rowsChanged = true;
                names = null;
                problem = "ACCOUNT_LIST";
                return AppNavigator.Result.WAITING;
            }
        }
        // 首次读表和回切都用当前个人资料核验身份。只保存本轮同名组内的摘要顺序。
        boolean capture = run.originalIdentityDigest().isEmpty();
        if ((capture || restoring || legacy) && profile.isEmpty()) {
            return AppNavigator.Result.WAITING;
        }
        // 同一次侧栏快照只计算一次当前身份，首次记录、试切回读和旧版校验共用这一结果。
        String identity = digest(currentName.length() + ":" + currentName + profile);
        String currentGroup = digest(currentName);
        // 独立复核只能读当前侧栏，不能更新起点、尝试其他候选或写入新的考勤结果。
        if (verifyOriginal) {
            if (selectedOnPage != current || !visible.containsKey(current)
                    || !currentGroup.equals(run.originalNameDigest()) || !identity.equals(run.originalIdentityDigest())) {
                problem = "ORIGINAL_VERIFY";
                return AppNavigator.Result.WAITING;
            }
            return AppNavigator.Result.COMPLETE;
        }
        if (capture) {
            // 补齐侧栏并回到可见选中行，避免把不同页面的选中标记、名称和个人资料当作同一份起点。
            if (missing >= 0) {
                return scroll(list, first, last, missing);
            }
            if (selectedOnPage != current || !visible.containsKey(current)) {
                return scroll(list, first, last, current);
            }
            if (candidateIdentity == null) {
                candidateIdentity = identity;
                closeForOriginal = true;
                LogBuffer.i("STAGE=FEISHU_ORIGINAL_CANDIDATE id=" + run.id);
            }
            if (closeForOriginal) {
                // 本次仅通知管理器收起侧栏。确认隐藏并重新展开后才允许比较。
                problem = "ORIGINAL_IDENTITY";
                return AppNavigator.Result.COMPLETE;
            }
            if (!candidateIdentity.equals(identity)) {
                // 冷启动资料发生变化，作废首读。新读数仍是候选，等下一次窗口事件完整重读，不能直接换号。
                candidateIdentity = identity;
                names = null;
                problem = "ORIGINAL_IDENTITY";
                LogBuffer.i("STAGE=FEISHU_ORIGINAL_CANDIDATE_CHANGED id=" + run.id);
                return AppNavigator.Result.WAITING;
            }
            // 此处只准备本次有效读数的顺序，直到首个动作预登记或当前身份确认时才与起点一起提交。
            initialGroup = currentGroup;
            initialOrder = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                if (!warnings[i] && currentName.equals(names[i])) {
                    initialOrder.add(i == current ? identity : "");
                }
            }
        }
        Config.FeishuIdentity expected = legacy ? remaining.get(0) : null;
        // 旧模式第一项是当前身份。已核实的项中断后只复核身份摘要，不再发起切换。
        if (legacy && (run.accountIndex() == 0 || run.verifiedAccount())) {
            if (!run.confirmAccount(expected.id, identity, currentGroup, initialOrder, identity)) {
                return AppNavigator.Result.REJECTED;
            }
            return AppNavigator.Result.COMPLETE;
        }
        // 普通试切或回切手势已经发出，仍读到来源身份时等资料刷新，不先为了缺失行发滚动。
        List<String> sources = run.probeSources();
        int pending = run.pendingRank();
        if (!legacy && pending >= 0 && (selecting || sources.isEmpty() || identity.equals(sources.get(sources.size() - 1)))) {
            return AppNavigator.Result.WAITING;
        }
        // 已在原身份时可直接核对，真正需要定位回切候选或按旧配置选行时必须补齐同名组。
        if (missing >= 0 && (legacy || restoring)) {
            boolean originalMatched = restoring && currentGroup.equals(targetAccount) && identity.equals(run.originalIdentityDigest());
            if ((restoring && !originalMatched) || (legacy && selecting)) {
                return scroll(list, first, last, missing);
            }
        }
        if (!legacy && !restoring) {
            // 已确认身份时只允许复核原 ID。未确认的试切只限定同名组，不能把候选行当作已匹配身份。
            String groupHint = run.probeGroup();
            boolean sent = run.phase() == TaskRun.Phase.SWITCH_SENT;
            boolean pinned = run.verifiedAccount() || (sent && run.pendingRank() < 0 && !run.accountId().isEmpty());
            if (pinned || (groupHint.isEmpty() && !run.accountId().isEmpty())) {
                for (Config.FeishuIdentity item : remaining) {
                    if (item.id.equals(run.accountId())) {
                        if (pinned) {
                            expected = item;
                        } else if (sent || !run.probeSources().isEmpty()) {
                            // 升级前的试切记录用预选 ID 表示正在查找的组。
                            groupHint = digest(item.name);
                        }
                        break;
                    }
                }
            }
            if (sent && !groupHint.isEmpty() && !groupHint.equals(currentGroup)) {
                return AppNavigator.Result.WAITING;
            }
            if (!pinned) {
                // 先核对屏幕上已选中的身份。试到另一个待办项时当场处理，不再切走后重新查找。
                for (Config.FeishuIdentity item : remaining) {
                    if (!currentName.equals(item.name)) {
                        continue;
                    }
                    if (!item.profile.isEmpty() && profile.isEmpty()) {
                        return AppNavigator.Result.WAITING;
                    }
                    if (item.profile.isEmpty() || item.profile.equals(profile)) {
                        if (expected != null) {
                            return AppNavigator.Result.REJECTED;
                        }
                        expected = item;
                    }
                }
                if (expected == null && missing < 0) {
                    // 只寻找仍有待办的组。按侧栏查找可用名称，当前组内的下一次试切继续沿用原限额。
                    for (int i = 0; i < count && expected == null; i++) {
                        if (warnings[i] || (i == current && groupHint.isEmpty())) {
                            continue;
                        }
                        if (!groupHint.isEmpty() && !groupHint.equals(digest(names[i]))) {
                            continue;
                        }
                        for (Config.FeishuIdentity item : remaining) {
                            if (names[i].equals(item.name)) {
                                expected = item;
                                break;
                            }
                        }
                    }
                }
            }
            // 侧栏名称和个人资料同时命中才可以跳过未读行。仅凭名称不能断言唯一，也不能据残缺列表决定试切范围。
            if (missing >= 0 && (expected == null || !currentName.equals(expected.name) || expected.profile.isEmpty() || !profile.equals(expected.profile))) {
                return scroll(list, first, last, missing);
            }
            if (expected == null) {
                problem = "PROBE_EXHAUSTED";
                return AppNavigator.Result.REJECTED;
            }
            targetAccount = expected.name;
        }
        // 只把无异常标记的同行纳入试切顺序。判定是否重名时仍统计全部匹配行。
        int matchingRows = 0;
        List<Integer> eligible = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            if (names[i] == null) {
                continue;
            }
            boolean match = restoring ? digest(names[i]).equals(targetAccount) : names[i].equals(targetAccount);
            if (match) {
                matchingRows++;
                if (!warnings[i]) {
                    eligible.add(i);
                }
            }
        }
        int currentRank = eligible.indexOf(current);
        int candidates = eligible.size() - (currentRank >= 0 ? 1 : 0);
        int candidate = -1;
        if (!legacy) {
            if (matchingRows == 0 || (!restoring && matchingRows > 1 && expected.profile.isEmpty())) {
                LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=IDENTITY_NOT_UNIQUE");
                return AppNavigator.Result.REJECTED;
            }
            // 同名候选只有选中后才能读取个人资料。位置和推断顺序永远不能通过身份核验。
            if (!restoring && profile.isEmpty() && (matchingRows > 1 || !expected.profile.isEmpty())) {
                return AppNavigator.Result.WAITING;
            }
            String targetIdentity;
            if (restoring) {
                targetIdentity = run.originalIdentityDigest();
            } else if (currentRank >= 0 && expected.profile.equals(profile)) {
                targetIdentity = identity;
            } else {
                targetIdentity = digest(expected.name.length() + ":" + expected.name + expected.profile);
            }
            boolean matched = currentRank >= 0 && (identity.equals(targetIdentity) || (!restoring && expected.profile.isEmpty()));
            String group = currentGroup;
            if (currentRank < 0) {
                group = restoring ? targetAccount : digest(targetAccount);
            }
            List<String> order = run.candidateOrder(group, eligible.size());
            boolean failureRestore = restoring && !run.switchFailure().isEmpty();
            if (failureRestore && !matched) {
                // 回切已发送后只读回，不能在未命中时转入下一个同名候选。
                if (!selecting || run.phase() == TaskRun.Phase.RESTORE_SENT) {
                    problem = "RESTORE_UNCONFIRMED";
                    return AppNavigator.Result.WAITING;
                }
                // 只允许从已完成的身份或当前能核实的配置目标返回。无显示名的配置必须在完整列表中唯一。
                boolean knownCurrent = run.accountDone(null, identity);
                for (Config.FeishuIdentity item : remaining) {
                    if (!currentName.equals(item.name)) {
                        continue;
                    }
                    if (profile.equals(item.profile) || (item.profile.isEmpty() && Collections.frequency(Arrays.asList(names), currentName) == 1)) {
                        knownCurrent = true;
                        break;
                    }
                }
                if (!knownCurrent) {
                    problem = "ORIGINAL_VERIFY";
                    return AppNavigator.Result.WAITING;
                }
                // 普通手势可能已经把同名目标移到首位，失败前的原行号不能直接用于回切。
                // 仅按本轮已登记的选行和当前核实的身份更新提示，位置冲突时不探索其他账号。
                int sentRank = run.interruptedRank();
                if (sentRank >= 0) {
                    if (currentRank < 0 || sentRank >= order.size()) {
                        problem = "ORIGINAL_VERIFY";
                        return AppNavigator.Result.REJECTED;
                    }
                    if (!order.get(currentRank).equals(identity)) {
                        String priorIdentity = order.get(sentRank);
                        boolean conflictingRank = currentRank != 0 && currentRank != sentRank;
                        boolean conflictingIdentity = !priorIdentity.equals(identity) && (!priorIdentity.isEmpty() || order.contains(identity));
                        if (conflictingRank || conflictingIdentity) {
                            problem = "ORIGINAL_VERIFY";
                            return AppNavigator.Result.REJECTED;
                        }
                        order.remove(sentRank);
                        order.add(currentRank, identity);
                    }
                }
            }
            if (pending >= 0) {
                // 来源身份已在补读前排除，这里还需确认已进入预期同名组。
                if (currentRank < 0) {
                    return AppNavigator.Result.WAITING;
                }
                if (sources.contains(identity)) {
                    problem = "PROBE_EXHAUSTED";
                    return AppNavigator.Result.REJECTED;
                }
                // 实测切换会让所选行前移。若回读位置、已知身份或名单与推断冲突，丢弃旧位置再按实况建立提示。
                boolean consistent = pending < order.size() && (currentRank == 0 || currentRank == pending);
                if (consistent) {
                    String guess = order.get(pending);
                    consistent = (guess.isEmpty() || guess.equals(identity)) && (!order.contains(identity) || identity.equals(guess));
                }
                if (consistent) {
                    order.remove(pending);
                    order.add(currentRank, identity);
                } else {
                    Collections.fill(order, "");
                    order.set(currentRank, identity);
                }
                // 命中普通目标时保留已发送证据，直到下面的 confirmAccount 连同身份和排序一起提交。
                if ((!matched || restoring) && !run.finishProbe(group, order, matched)) {
                    problem = "STORAGE";
                    return AppNavigator.Result.REJECTED;
                }
                if (!matched) {
                    if (sources.size() >= run.probeLimit() || candidates == 0) {
                        problem = "PROBE_EXHAUSTED";
                        return AppNavigator.Result.REJECTED;
                    }
                    // 只有未命中待办集合才继续试切，不写正式结果、不打开假勤。
                    nextCandidate = true;
                    LogBuffer.i("STAGE=FEISHU_PROBE_MISMATCH id=" + run.id + " attempt=" + sources.size() + " restoring=" + restoring);
                    return AppNavigator.Result.COMPLETE;
                }
            }
            if (matched) {
                if (restoring) {
                    return AppNavigator.Result.COMPLETE;
                }
                boolean firstConfirmation = !run.verifiedAccount();
                boolean switched = run.phase() == TaskRun.Phase.SWITCH_SENT;
                if (!run.confirmAccount(expected.id, targetIdentity, group, capture ? initialOrder : order, identity)) {
                    return AppNavigator.Result.REJECTED;
                }
                if (firstConfirmation) {
                    String stage = switched ? "FEISHU_SWITCH_CONFIRMED" : "FEISHU_IDENTITY_CONFIRMED";
                    LogBuffer.i("STAGE=" + stage + " id=" + run.id + " completed=" + run.accountIndex());
                }
                return AppNavigator.Result.COMPLETE;
            }
            if (!selecting || run.verifiedAccount() || run.phase() == TaskRun.Phase.SWITCH_SENT || run.phase() == TaskRun.Phase.RESTORE_SENT) {
                // 兼容升级前没有试切证据的已发出动作，中断恢复也只能读回。
                return AppNavigator.Result.WAITING;
            }
            if (!restoring && run.accountDone(expected.id, targetIdentity)) {
                LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=ALREADY_VISITED");
                return AppNavigator.Result.REJECTED;
            }
            probeLimit = sources.isEmpty() ? candidates : run.probeLimit();
            if (sources.size() >= probeLimit || sources.contains(identity) || candidates == 0) {
                problem = "PROBE_EXHAUSTED";
                return AppNavigator.Result.REJECTED;
            }
            if (currentRank >= 0) {
                String guess = order.get(currentRank);
                if ((!guess.isEmpty() && !guess.equals(identity)) || (order.contains(identity) && !guess.equals(identity))) {
                    Collections.fill(order, "");
                }
                order.set(currentRank, identity);
            }
            // 优先尝试已知的任一待办身份。没有可靠提示时才从组尾探索未知行。
            probeRank = restoring ? order.indexOf(targetIdentity) : -1;
            // 失败回切没有普通试切的探索权限。仅唯一、未冲突的原身份提示可用于选行，成功仍须独立复核。
            if (failureRestore && (probeRank < 0 || probeRank != order.lastIndexOf(targetIdentity))) {
                problem = "ORIGINAL_VERIFY";
                return AppNavigator.Result.REJECTED;
            }
            if (!restoring) {
                for (Config.FeishuIdentity item : remaining) {
                    if (item.name.equals(targetAccount)) {
                        String hint = item == expected ? targetIdentity : digest(item.name.length() + ":" + item.name + item.profile);
                        int rank = order.indexOf(hint);
                        if (rank >= 0 && rank != currentRank && !sources.contains(order.get(rank))) {
                            probeRank = rank;
                            break;
                        }
                    }
                }
            }
            // 名称唯一且未指定个人显示名时，配置摘要不带个人名，仍可使用唯一的非当前行。
            if (!restoring && matchingRows == 1 && expected.profile.isEmpty() && candidates == 1) {
                probeRank = 0;
            }
            if (probeRank < 0) {
                for (int i = order.size() - 1; i >= 0; i--) {
                    if (i != currentRank && order.get(i).isEmpty()) {
                        probeRank = i;
                        break;
                    }
                }
            }
            if (probeRank < 0 || probeRank == currentRank || sources.contains(order.get(probeRank))) {
                problem = "PROBE_EXHAUSTED";
                return AppNavigator.Result.REJECTED;
            }
            probeGroup = group;
            probeSource = identity;
            probeOrder = order;
            candidate = eligible.get(probeRank);
        }
        if (selecting) {
            if (legacy && !targetAccount.isEmpty() && matchingRows - (currentRank >= 0 ? 1 : 0) > 1) {
                LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=AMBIGUOUS_CANDIDATE");
                return AppNavigator.Result.REJECTED;
            }
            if (legacy && !targetAccount.isEmpty() && candidates == 1) {
                candidate = eligible.get(currentRank == 0 ? 1 : 0);
            }
            if (legacy && targetAccount.isEmpty() && count > 1) {
                candidate = (current + 1) % count;
            }
            if (candidate < 0) {
                LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=NO_OTHER_MATCH");
                return AppNavigator.Result.REJECTED;
            }
            AccessibilityNodeInfo row = visible.get(candidate);
            if (row == null && (paged || scrollCount > 0)) {
                return scroll(list, first, last, candidate);
            }
            if (row == null || !row.isClickable() || !row.isEnabled() || !row.isVisibleToUser()) {
                return AppNavigator.Result.WAITING;
            }
            // 补读后列表可能仍在滚动，行位置发生变化时等下一次窗口更新重新定位，不能按移动前的坐标点击。
            if (scrollCount > 0) {
                Rect before = new Rect();
                row.getBoundsInScreen(before);
                if (!row.refresh() || !row.isVisibleToUser() || !row.isClickable() || !row.isEnabled()) {
                    return AppNavigator.Result.WAITING;
                }
                Rect after = new Rect();
                row.getBoundsInScreen(after);
                if (!before.equals(after)) {
                    return AppNavigator.Result.WAITING;
                }
            }
            // 带异常标记的身份可能需要重新登录，不代替用户登录，也不改选下一条。
            if (!row.findAccessibilityNodeInfosByViewId(prefix + "iv_unvalid_tip").isEmpty()) {
                LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=ACCOUNT_WARNING");
                return AppNavigator.Result.REJECTED;
            }
            List<AccessibilityNodeInfo> labels = row.findAccessibilityNodeInfosByViewId(prefix + "tv_tenant_name");
            if (labels.size() != 1 || !labels.get(0).isVisibleToUser() || labels.get(0).getText() == null) {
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
                return paged || scrollCount > 0 ? scroll(list, first, last, candidate) : AppNavigator.Result.WAITING;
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
            if (!run.switched(currentGroup, current)) {
                return AppNavigator.Result.WAITING;
            }
        } else if (!currentName.equals(targetAccount)) {
            return AppNavigator.Result.WAITING;
        }
        // 飞书可能把选中身份移到首位。同名且位置不变时，必须看到资料区的个人显示名变化。
        if (currentName.equals(originalAccount)) {
            boolean markerMoved = current != originalPosition && current == selectedPosition;
            // 旧版在选择前和回读时均已要求个人资料非空。
            boolean profileChanged = !profile.equals(originalProfile);
            if (!markerMoved && !profileChanged) {
                return AppNavigator.Result.WAITING;
            }
        }
        if (!run.confirmAccount(expected.id, identity, null, null, identity)) {
            // 旧版同名切换时资料可能尚未刷新，仍是上一身份就继续等候，不重发手势。
            return run.accountDone(null, identity) ? AppNavigator.Result.WAITING : AppNavigator.Result.REJECTED;
        }
        LogBuffer.i("STAGE=FEISHU_SWITCH_CONFIRMED id=" + run.id + " completed=" + run.accountIndex());
        return AppNavigator.Result.COMPLETE;
    }
}
