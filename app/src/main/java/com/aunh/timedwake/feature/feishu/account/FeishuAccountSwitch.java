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
    int originalPosition = -1;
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
    private int scrollTarget = -1;
    private int scrollCount;
    private boolean rowsChanged;
    // 顶部首次缺少选中标记时只保留窗口和可读范围，跨帧不持有控件或点击坐标。
    boolean recheckSelection;
    // 换号与回切只比较相邻两次读表的候选依据，不持有控件，触摸始终使用最新一帧。
    List<?> candidateSnapshot;
    // 只保留本次手势读回的窗口和行号。来源身份仍以轮次里最后一次预登记的摘要为准。
    boolean recheckSource;
    private int sourceWindow;
    int sourceRow = -1;
    int readbackRow = -1;
    boolean profileReady;
    boolean sourceCompared;
    private int selectionWindow;
    private int selectionCount;
    private int selectionLast;
    private final Rect selectionBounds = new Rect();
    private final Rect selectionPanel = new Rect();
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
    private List<Integer> probeRows;
    private int probePrefix;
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
            return run.beforeProbe(probeGroup, probeOrder, probeRank, probeSource, probeLimit, probeRows, names.length, probePrefix, initialGroup, initialOrder);
        }
        return run.phase() != TaskRun.Phase.SWITCH_SENT
                && run.beforeSwitch(digest(targetAccount), targetAccount.equals(originalAccount), originalPosition, selectedPosition);
    }

    void resetRows() {
        recheckSelection = false;
        candidateSnapshot = null;
        recheckSource = false;
        sourceRow = -1;
        readbackRow = -1;
        profileReady = false;
        sourceCompared = false;
        names = null;
        warnings = null;
        selectedProfile = null;
        initialGroup = null;
        initialOrder = null;
        problem = null;
        current = -1;
        scrollFirst = -1;
        scrollLast = -1;
        scrollTarget = -1;
        scrollCount = 0;
        rowsChanged = false;
    }

    /** 只滚动账号列表或其直接滚动区。对同一目标按请求方向核对新读到的行。 */
    private AppNavigator.Result scroll(AccessibilityNodeInfo list, int first, int last, int target, int missing, String reason) {
        problem = "ACCOUNT_LIST";
        // target 是本次要定位的行，missing 是首个未读行。失败日志保留原有 reason，另记触发滚动的原因。
        String range = " id=" + run.id + " phase=" + run.phase() + " first=" + first + " last=" + last + " target=" + target + " restoring=" + restoring + " missing=" + missing;
        String trigger = " scrollReason=" + reason;
        // 可读首尾之间的空缺只能等列表补齐。向任一方向翻页都可能把目标移出窗口。
        if (first < target && target < last) {
            names = null;
            LogBuffer.i("STAGE=FEISHU_LIST_INVALID reason=ROWS_NOT_READY container=tenant_list action=NONE direction=NONE attempted=false accepted=false" + range + trigger);
            return AppNavigator.Result.WAITING;
        }
        // 动画中过渡帧可能只丢失另一端的名称。上翻要看到更小的首行，下翻要看到更大的末行。
        boolean backward = target <= first;
        if (target == scrollTarget && backward == (scrollTarget <= scrollFirst)) {
            if (backward ? first >= scrollFirst : last <= scrollLast) {
                return AppNavigator.Result.WAITING;
            }
        }
        AccessibilityAction action = backward ? AccessibilityAction.ACTION_SCROLL_BACKWARD : AccessibilityAction.ACTION_SCROLL_FORWARD;
        String direction = action == AccessibilityAction.ACTION_SCROLL_BACKWARD ? "BACKWARD" : "FORWARD";
        // 从中间向上、再向下扫完整表、最后定位目标，每趟最多经过总行数个窗口。
        if (++scrollCount > 3L * names.length) {
            LogBuffer.i("STAGE=FEISHU_LIST_STOP reason=SCROLL_LIMIT container=NONE action=NONE attempted=false accepted=false direction=" + direction + range + trigger);
            return AppNavigator.Result.REJECTED;
        }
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
                            // 窗口失效时作废本次读表，未发出的请求不消耗滚动预算。
                            scrollCount--;
                            names = null;
                            LogBuffer.i("STAGE=FEISHU_LIST_INVALID reason=WINDOW_CHANGED container=sv_tenant_list action=NONE"
                                    + " attempted=false accepted=false direction=" + direction + range + trigger);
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
            LogBuffer.i("STAGE=FEISHU_LIST_INVALID reason=ROWS_NOT_READY" + details + trigger);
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
            LogBuffer.i("STAGE=FEISHU_LIST_INVALID reason=SCROLL_STALE" + details + " rowsChanged=" + changed + " stale=" + stale + trigger);
            return AppNavigator.Result.WAITING;
        }
        if (!accepted) {
            LogBuffer.i("STAGE=FEISHU_LIST_STOP reason=SCROLL_REJECTED" + details + trigger);
            return AppNavigator.Result.REJECTED;
        }
        // 仅以系统已经接受的请求为基准，目标或方向改变时可立即转向。
        scrollFirst = first;
        scrollLast = last;
        scrollTarget = target;
        LogBuffer.i("STAGE=FEISHU_LIST_SCROLL" + details + " reason=" + reason);
        return AppNavigator.Result.WAITING;
    }

    AppNavigator.Result inspect(AccessibilityNodeInfo list, AccessibilityNodeInfo panel, Rect listBounds,
                                boolean selecting, boolean verifyOriginal, Rect tapBounds) {
        // 复核依据只交给紧接着的一次读表。后面的行表初始化也会调用 resetRows。
        boolean rechecking = recheckSelection;
        recheckSelection = false;
        // 先接走上一帧，避免整表重新初始化时丢失依据。中途提前返回时旧候选自然作废。
        List<?> previousCandidate = candidateSnapshot;
        candidateSnapshot = null;
        // 每份读数只传给下一次观察。行表可能在本次重新建立，不能因内部清表丢掉上帧的比较依据。
        int previousSourceRow = sourceRow;
        int previousSourceWindow = sourceWindow;
        sourceRow = -1;
        recheckSource = false;
        readbackRow = -1;
        profileReady = false;
        sourceCompared = false;
        if (!selecting && run.phase() == TaskRun.Phase.SWITCH_SENT) {
            problem = null;
        }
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
        // 名称可能先于选中标记出现。只有从第 0 行连续读到末个可见名称、缺口在下方时才暂缓首次下滚。
        // 已经知道选中行、需要往上找或正在翻页时，仍按原来的定位规则处理。
        if (current < 0 && selectedOnPage < 0 && scrollCount == 0 && first == 0 && missing > last) {
            Rect panelBounds = new Rect();
            panel.getBoundsInScreen(panelBounds);
            int window = list.getWindowId();
            boolean stable = rechecking && selectionWindow == window && selectionCount == count && selectionLast == last
                    && selectionBounds.equals(listBounds) && selectionPanel.equals(panelBounds);
            if (!stable) {
                selectionWindow = window;
                selectionCount = count;
                selectionLast = last;
                selectionBounds.set(listBounds);
                selectionPanel.set(panelBounds);
                recheckSelection = true;
                // 作废未选中的行快照，避免下一帧才出现的标记被误判为同一轮扫描中的行冲突。
                names = null;
                LogBuffer.i("STAGE=FEISHU_LIST_SELECTION_CHECK id=" + run.id + " phase=" + run.phase() + " action=WAIT_FRAME last=" + last + " missing=" + missing);
                return AppNavigator.Result.WAITING;
            }
        }
        if (rechecking) {
            LogBuffer.i("STAGE=FEISHU_LIST_SELECTION_CHECK id=" + run.id + " phase=" + run.phase() + " action=READ_BACK"
                    + " current=" + current + " selectedOnPage=" + selectedOnPage + " missing=" + missing);
        }
        if (current < 0) {
            if (missing >= 0) {
                String reason = selectedOnPage >= 0 ? "SELECTED_NAME_MISSING" : "SELECTION_MISSING";
                return scroll(list, first, last, selectedOnPage >= 0 ? selectedOnPage : missing, missing, reason);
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
        if (!selecting && run.phase() == TaskRun.Phase.SWITCH_SENT && selectedOnPage == current && visible.containsKey(current)) {
            // 只记录本页直接看到的选中行，之前分页缓存的行不能作为本次来源复核证据。
            readbackRow = current;
            profileReady = !profile.isEmpty();
        }
        if (warnings[current]) {
            LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=CURRENT_ACCOUNT_WARNING");
            return AppNavigator.Result.REJECTED;
        }
        if (paged || missing >= 0 || scrollCount > 0) {
            // 滚动时选中行可能不在当前页。先核对资料再定位候选，跨页资料发生变化时不得拼接两份列表。
            if (selectedProfile == null) {
                if (selectedOnPage != current || !visible.containsKey(current)) {
                    return scroll(list, first, last, current, missing, "CURRENT_ROW_OFFSCREEN");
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
        // 缺口之前才有可靠的组内序号。选中行在缺口之后仍可核验身份，但不能按局部行号定位其他账号。
        int readPrefix = missing;
        if (missing >= 0 && current >= missing) {
            readPrefix = 0;
        }
        int knownEnd = readPrefix < 0 ? count : readPrefix;
        if (capture) {
            // 旧单目标沿用完整读表规则。新列表首读及独立复核只要求选中行和个人资料同时可见。
            if (legacy && missing >= 0) {
                return scroll(list, first, last, missing, missing, "LEGACY_INITIAL_SCAN");
            }
            // 已在本次复核窗口看清起点后，允许继续翻页定位屏外目标。重排、遮挡和新窗口会清空 initialGroup。
            if (initialGroup == null && (selectedOnPage != current || !visible.containsKey(current))) {
                return scroll(list, first, last, current, missing, "ORIGINAL_ROW_OFFSCREEN");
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
        }
        if (capture || (selecting && !legacy && !restoring && identity.equals(run.originalIdentityDigest()))) {
            // 跨组换号时分别保留原组与目标组的位置。首项直接命中时即使位置未知也可以先记录真实身份。
            initialGroup = currentGroup;
            initialOrder = new ArrayList<>();
            for (int i = 0; i < knownEnd; i++) {
                if (!warnings[i] && currentName.equals(names[i])) {
                    initialOrder.add(i == current ? identity : "");
                }
            }
        }
        Config.FeishuIdentity expected = legacy ? remaining.get(0) : null;
        // 旧模式第一项是当前身份。已核实的项中断后只复核身份摘要，不再发起切换。
        if (legacy && (run.accountIndex() == 0 || run.verifiedAccount())) {
            if (!run.confirmAccount(expected.id, identity, currentGroup, initialOrder, identity, readPrefix)) {
                return AppNavigator.Result.REJECTED;
            }
            return AppNavigator.Result.COMPLETE;
        }
        // 普通试切或回切手势已经发出，仍读到来源身份时等资料刷新，不先为了缺失行发滚动。
        List<String> sources = run.probeSources();
        int pending = run.pendingRank();
        if (!legacy && pending >= 0 && (selecting || sources.isEmpty())) {
            return AppNavigator.Result.WAITING;
        }
        sourceCompared = !legacy && !restoring && pending >= 0 && readbackRow >= 0 && profileReady;
        if (!legacy && pending >= 0 && identity.equals(sources.get(sources.size() - 1))) {
            if (sourceCompared) {
                // 仍是本次出发身份时跨帧重新取证。稳定后只等真实变化，不轮询、不重发手势，也不提前判失败。
                sourceWindow = list.getWindowId();
                sourceRow = current;
                recheckSource = previousSourceWindow != sourceWindow || previousSourceRow != sourceRow;
                if (!recheckSource) {
                    problem = "SWITCH_SOURCE";
                }
                names = null;
            }
            return AppNavigator.Result.WAITING;
        }
        // 失败回切不允许探索未知身份。普通回切可用本轮已有的原身份位置，仍须在手势后独立读回。
        if (missing >= 0 && (legacy || restoring)) {
            boolean originalMatched = restoring && currentGroup.equals(targetAccount) && identity.equals(run.originalIdentityDigest());
            boolean requireOrder = restoring && !originalMatched && (readPrefix == 0 || !run.switchFailure().isEmpty());
            if (requireOrder || (legacy && selecting)) {
                String reason = "LEGACY_SELECTION";
                if (requireOrder) {
                    reason = readPrefix == 0 ? "RESTORE_PREFIX_MISSING" : "FAILURE_RESTORE_SCAN";
                }
                return scroll(list, first, last, missing, missing, reason);
            }
        }
        if (!legacy && !restoring) {
            // 列表外起点中断后只复核此前确认的真实身份，不能把重连时的其他身份当作起点。
            if (run.verifiedAccount() && TaskRun.ORIGINAL_ACCOUNT_ID.equals(run.accountId())) {
                if (selectedOnPage != current || !visible.containsKey(current) || !identity.equals(run.originalIdentityDigest())) {
                    problem = "ORIGINAL_VERIFY";
                    return AppNavigator.Result.WAITING;
                }
                return run.confirmAccount(run.accountId(), identity, currentGroup, null, identity, readPrefix)
                        ? AppNavigator.Result.COMPLETE : AppNavigator.Result.REJECTED;
            }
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
                // 起点已经过收起、重开和两次身份比对。优先消耗匹配的配置，否则先处理列表外的起点。
                if (capture && selecting && expected == null) {
                    if (!run.confirmAccount(TaskRun.ORIGINAL_ACCOUNT_ID, identity, currentGroup, initialOrder, identity, readPrefix)) {
                        return AppNavigator.Result.REJECTED;
                    }
                    LogBuffer.i("STAGE=FEISHU_IDENTITY_CONFIRMED id=" + run.id + " completed=0 originalOutsideList=true");
                    return AppNavigator.Result.COMPLETE;
                }
                if (expected == null && readPrefix != 0) {
                    // 优先使用从顶部连续读到的待办组。未选中行只能作为候选，不能据同名直接确认目标。
                    for (int i = 0; i < knownEnd && expected == null; i++) {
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
            // 仅填名称必须核实全表唯一。资料明确命中时无需组内位置，未命中时必须能安全确定候选的序号。
            boolean direct = expected != null && currentName.equals(expected.name) && !expected.profile.isEmpty() && profile.equals(expected.profile);
            if (missing >= 0 && (expected == null || expected.profile.isEmpty() || (!direct && readPrefix == 0))) {
                String reason = "TARGET_NOT_FOUND";
                if (expected != null) {
                    reason = expected.profile.isEmpty() ? "TARGET_NAME_UNIQUENESS" : "TARGET_PREFIX_MISSING";
                }
                return scroll(list, first, last, missing, missing, reason);
            }
            if (expected == null) {
                problem = "PROBE_EXHAUSTED";
                return AppNavigator.Result.REJECTED;
            }
            targetAccount = expected.name;
        }
        // 中间缺行可能改变后面所有同名行的序号。位置未知时只允许核实当前行，不从其他行选候选。
        int matchingRows = 0;
        List<Integer> eligible = new ArrayList<>();
        int matchStart = readPrefix == 0 ? current : 0;
        int matchEnd = readPrefix == 0 ? current + 1 : knownEnd;
        for (int i = matchStart; i < matchEnd; i++) {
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
            if (matchingRows == 0 && missing >= 0) {
                return scroll(list, first, last, missing, missing, "GROUP_NOT_FOUND");
            }
            if (matchingRows == 0 || (!restoring && matchingRows > 1 && expected.profile.isEmpty())) {
                LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=IDENTITY_NOT_UNIQUE");
                return AppNavigator.Result.REJECTED;
            }
            // 同名候选只有选中后才能读取个人资料。位置和推断顺序永远不能通过身份核验。
            if (!restoring && profile.isEmpty() && (currentRank >= 0 || matchingRows > 1 || !expected.profile.isEmpty())) {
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
            if (matched && (selectedOnPage != current || !visible.containsKey(current))) {
                return scroll(list, first, last, current, missing, "MATCHED_ROW_OFFSCREEN");
            }
            String group = currentGroup;
            if (currentRank < 0) {
                group = restoring ? targetAccount : digest(targetAccount);
            }
            // 延后修正只能依赖本次窗口中可见的选中行和个人资料，不能用分页缓存或待核验的手势推断当前身份。
            String observedIdentity = null;
            if (selecting && pending < 0 && selectedOnPage == current && visible.containsKey(current) && !profile.isEmpty() && !rowsChanged) {
                observedIdentity = identity;
            }
            List<String> order = run.candidateOrder(group, eligible, count, readPrefix, currentRank, observedIdentity);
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
                // 当前范围没有下一次试切机会时先查未读行，保留待回读手势及来源，不能提前报告已穷尽。
                boolean exhausted = sources.size() >= run.probeLimit(eligible.size()) || candidates == 0;
                if (!matched && missing >= 0 && exhausted) {
                    return scroll(list, first, last, missing, missing, "READBACK_EXHAUSTED");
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
                // 读回时只记录同名组内序号及本次是否清空排序，不输出身份内容或摘要。
                LogBuffer.i("STAGE=FEISHU_LIST_ORDER id=" + run.id + " phase=" + run.phase() + " reason=READBACK"
                        + " currentRank=" + currentRank + " pendingRank=" + pending + " orderCleared=" + !consistent
                        + " eligibleCount=" + eligible.size() + " missing=" + missing);
                // 命中普通目标时保留已发送证据，直到下面的 confirmAccount 连同身份和排序一起提交。
                if ((!matched || restoring) && !run.finishProbe(group, order, readPrefix, matched)) {
                    problem = "STORAGE";
                    return AppNavigator.Result.REJECTED;
                }
                if (!matched) {
                    if (exhausted) {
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
                if (!run.confirmAccount(expected.id, targetIdentity, group, capture ? initialOrder : order, identity, readPrefix)) {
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
            probeLimit = sources.isEmpty() ? candidates : run.probeLimit(eligible.size());
            boolean revisiting = sources.contains(identity);
            if (sources.size() >= probeLimit || revisiting || candidates == 0) {
                if (missing >= 0 && !revisiting) {
                    return scroll(list, first, last, missing, missing, "CANDIDATES_EXHAUSTED");
                }
                problem = "PROBE_EXHAUSTED";
                return AppNavigator.Result.REJECTED;
            }
            // 仅标记本次选行是否发生排序冲突，不能把下一次查询不到原位置当成清空证据。
            boolean orderCleared = false;
            if (currentRank >= 0) {
                String guess = order.get(currentRank);
                if ((!guess.isEmpty() && !guess.equals(identity)) || (order.contains(identity) && !guess.equals(identity))) {
                    Collections.fill(order, "");
                    orderCleared = true;
                }
                order.set(currentRank, identity);
            }
            // 优先尝试已知的任一待办身份，再决定未知候选的试切顺序。
            probeRank = restoring ? order.indexOf(targetIdentity) : -1;
            if (restoring || orderCleared) {
                // 普通选行尚未确定候选。仅在回切时记录原身份的位置提示，-1 表示未找到。
                String decision = restoring ? " reason=RESTORE_LOOKUP probeRank=" + probeRank : " reason=SELECT_CONFLICT";
                LogBuffer.i("STAGE=FEISHU_LIST_ORDER id=" + run.id + " phase=" + run.phase() + decision
                        + " currentRank=" + currentRank + " pendingRank=" + pending + " orderCleared=" + orderCleared
                        + " eligibleCount=" + eligible.size() + " missing=" + missing);
            }
            // 历史尾部只用于保留顺序。没有在本次连续范围内确认原位置时，先补读，不能直接按旧行号触摸。
            if (restoring && missing >= 0 && (probeRank < 0 || probeRank >= eligible.size())) {
                String reason = probeRank < 0 ? "RESTORE_RANK_UNKNOWN" : "RESTORE_RANK_OUTSIDE_PREFIX";
                return scroll(list, first, last, missing, missing, reason);
            }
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
                        if (rank >= 0 && rank < eligible.size() && rank != currentRank && !sources.contains(order.get(rank))) {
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
            // 只有已完成的唯一一项是列表外原账号，剩余一项才代表单目标，避免影响多目标的最后一次换号。
            boolean firstSingleTargetProbe = !restoring && probeRank < 0 && sources.isEmpty() && remaining.size() == 1
                    && run.accountIndex() == 1 && run.accountDone(TaskRun.ORIGINAL_ACCOUNT_ID, null) && !run.accountFailed();
            // 回切后上次目标可能紧随原账号。仅在同名组首位仍是原账号、两个未知候选均可用时优先试相邻行，身份仍须读回核验。
            if (firstSingleTargetProbe && currentRank == 0 && run.originalIdentityDigest().equals(observedIdentity)
                    && matchingRows == 3 && eligible.size() == 3 && order.size() == 3 && order.get(1).isEmpty() && order.get(2).isEmpty()) {
                AccessibilityNodeInfo adjacent = visible.get(eligible.get(1));
                AccessibilityNodeInfo lastCandidate = visible.get(eligible.get(2));
                if (adjacent != null && adjacent.isEnabled() && adjacent.isClickable()
                        && lastCandidate != null && lastCandidate.isEnabled() && lastCandidate.isClickable()) {
                    probeRank = 1;
                }
            }
            if (probeRank < 0) {
                for (int i = eligible.size() - 1; i >= 0; i--) {
                    if (i != currentRank && order.get(i).isEmpty()) {
                        probeRank = i;
                        break;
                    }
                }
            }
            if (probeRank < 0 && missing >= 0) {
                return scroll(list, first, last, missing, missing, "NO_UNTRIED_CANDIDATE");
            }
            if (probeRank < 0 || probeRank == currentRank || sources.contains(order.get(probeRank))) {
                problem = "PROBE_EXHAUSTED";
                return AppNavigator.Result.REJECTED;
            }
            probeGroup = group;
            probeSource = identity;
            originalPosition = current;
            probeOrder = order;
            // 只传递有序的同名候选行号，下一次选行必须重新检查实际控件。
            probeRows = eligible;
            probePrefix = readPrefix;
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
                return scroll(list, first, last, candidate, missing, "CANDIDATE_OFFSCREEN");
            }
            if (row == null || !row.isClickable() || !row.isEnabled() || !row.isVisibleToUser()) {
                return AppNavigator.Result.WAITING;
            }
            // 局部选行时侧栏也可能正在移动，刷新后仍须可见且位置一致，不能沿用动画中的坐标。
            if (scrollCount > 0 || missing >= 0) {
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
            // 系统可能已把边缘行裁到列表内部，中心点仍会落在状态栏。用相邻行的实际高度识别这种裁切。
            boolean topEdge = candidate == first && first > 0 && rowBounds.top == listBounds.top;
            boolean bottomEdge = candidate == last && last < count - 1 && rowBounds.bottom == listBounds.bottom;
            if (topEdge || bottomEdge) {
                AccessibilityNodeInfo adjacent = visible.get(topEdge ? candidate + 1 : candidate - 1);
                if (adjacent != null) {
                    Rect adjacentBounds = new Rect();
                    adjacent.getBoundsInScreen(adjacentBounds);
                    if (rowBounds.height() < adjacentBounds.height()) {
                        return scroll(list, first, last, candidate, missing, "CANDIDATE_CLIPPED");
                    }
                }
            }
            if (rowBounds.isEmpty() || !listBounds.contains(rowBounds)) {
                // 外层滚动区可能只露出行名。首次局部选行也要将这行移入可触摸范围。
                boolean clipped = missing >= 0 && !rowBounds.isEmpty();
                return paged || scrollCount > 0 || clipped ? scroll(list, first, last, candidate, missing, "CANDIDATE_BOUNDS") : AppNavigator.Result.WAITING;
            }
            // 两种切换都复核位置，USB 遮挡可能使滚动计数归零。屏外选中行允许沿用已核实的跨页资料。
            Rect panelBounds = new Rect();
            panel.getBoundsInScreen(panelBounds);
            List<?> snapshot = Arrays.asList(list.getWindowId(), identity, current, selectedOnPage, count, first, last, readPrefix,
                    candidate, legacy ? digest(selectedName) : probeGroup, eligible, probeOrder, listBounds, panelBounds, rowBounds);
            if (!snapshot.equals(previousCandidate)) {
                candidateSnapshot = snapshot;
                LogBuffer.i("STAGE=FEISHU_CANDIDATE_CHECK id=" + run.id + " action=WAIT_FRAME");
                return AppNavigator.Result.WAITING;
            }
            LogBuffer.i("STAGE=FEISHU_CANDIDATE_CHECK id=" + run.id + " action=STABLE");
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
        if (!run.confirmAccount(expected.id, identity, null, null, identity, -1)) {
            // 旧版同名切换时资料可能尚未刷新，仍是上一身份就继续等候，不重发手势。
            return run.accountDone(null, identity) ? AppNavigator.Result.WAITING : AppNavigator.Result.REJECTED;
        }
        LogBuffer.i("STAGE=FEISHU_SWITCH_CONFIRMED id=" + run.id + " completed=" + run.accountIndex());
        return AppNavigator.Result.COMPLETE;
    }
}
