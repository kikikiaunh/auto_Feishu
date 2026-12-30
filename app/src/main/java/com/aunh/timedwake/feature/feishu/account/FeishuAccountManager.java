package com.aunh.timedwake.feature.feishu.account;

import android.graphics.Rect;
import android.os.Handler;
import android.view.Choreographer;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.data.task.TaskRun;
import com.aunh.timedwake.platform.accessibility.AppNavigator;
import com.aunh.timedwake.platform.accessibility.WindowAccess;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** 处理飞书首页、侧栏的打开和关闭，以及一次身份切换。内部不读取考勤配置。 */
public final class FeishuAccountManager {
    public static final String PACKAGE = "com.ss.android.lark";

    private enum Phase {
        READY, CLOSE_BEFORE_FIRST, OPEN_LIST, SELECT, CLOSE_FOR_ORIGINAL, TAPPING_ACCOUNT, WAIT_AFTER_TAP,
        WAIT_FOR_HOME, VERIFY, OPEN_FOR_RECHECK, READ_BACK, RESTORE_MATCHED, CLOSE_AFTER_VERIFY
    }

    private final WindowAccess windows;
    private final Handler handler;
    private final Runnable signal;
    private final FeishuAccountSwitch account;
    private final TaskRun run;
    private Phase phase = Phase.READY;
    private boolean failed;
    private boolean cancelled;
    private boolean gestureObscured;
    // 飞书可在同一窗口重建主页。节点哈希只用于排除旧头像，不能代替选中行和个人资料。
    private Integer sourceAvatar;
    private boolean verifyingOriginal;
    private boolean pageUnavailable;
    private Choreographer.FrameCallback selectionFrame;
    // 只保存同一次收起的几何快照。下一帧核验与已派发手势的依据分开，不跨帧持有控件。
    private List<?> closeSnapshot;
    private List<?> sentClose;
    private boolean closeInFlight;
    private int closeAttempts;
    // 一次换号对应一个管理器。只记录读回时实际看到的侧栏状态，不从手势回调推断侧栏已关闭。
    private String drawerState;
    private boolean readingSwitch;
    private boolean closedSeen;
    private String lastReadback;
    private String readbackProblem;

    public FeishuAccountManager(WindowAccess windows, Handler handler, Runnable signal, boolean legacy, TaskRun run, List<Config.FeishuIdentity> remaining) {
        this.run = run;
        this.windows = windows;
        this.handler = handler;
        this.signal = signal;
        this.account = remaining == null ? null : new FeishuAccountSwitch(legacy, run, remaining);
    }

    public void cancel() {
        cancelled = true;
        closeSnapshot = null;
        sentClose = null;
        if (account != null) {
            account.candidateSnapshot = null;
        }
        if (selectionFrame != null) {
            Choreographer.getInstance().removeFrameCallback(selectionFrame);
            selectionFrame = null;
        }
    }

    public boolean needsCandidate() {
        return account != null && account.nextCandidate;
    }

    /** 选行手势由回调唤醒。手势取消后必须交给原失败或遮挡分支处理。 */
    public boolean waitingForAccountCallback() {
        return !failed && !cancelled && phase == Phase.TAPPING_ACCOUNT;
    }

    /** 换号和回切都先预登记，只有实际手势完成后才通知计划交接读回。 */
    public boolean waitingAfterAccountTap() {
        return phase == Phase.WAIT_AFTER_TAP && (run.phase() == TaskRun.Phase.SWITCH_SENT || run.phase() == TaskRun.Phase.RESTORE_SENT);
    }

    public String problem() {
        // PAGE 只表示本次窗口不能操作，不覆盖分页或独立复核保存的具体原因。
        if (pageUnavailable) {
            return "PAGE";
        }
        if (readbackProblem != null) {
            return readbackProblem;
        }
        return account == null ? null : account.problem;
    }

    /** USB 窗口可能打断侧栏动画或分页。只作废屏幕读取结果，保留本轮已提交的动作和身份依据。 */
    public void onUsbDialog() {
        // 遮挡前的首屏观察不能与解除遮挡后的窗口合并。恢复由原窗口事件重新驱动。
        closeSnapshot = null;
        sentClose = null;
        closeInFlight = false;
        closeAttempts = 0;
        if (selectionFrame != null) {
            Choreographer.getInstance().removeFrameCallback(selectionFrame);
            selectionFrame = null;
        }
        if (account != null) {
            account.resetRows();
        }
        lastReadback = null;
        readbackProblem = null;
        // 遮挡期间收起侧栏的手势可能已完成也可能被取消，恢复后以新窗口为准，不再等待旧动画。
        if (phase == Phase.CLOSE_BEFORE_FIRST) {
            failed = false;
            phase = Phase.READY;
        } else if (phase == Phase.CLOSE_FOR_ORIGINAL) {
            // USB 遮挡可能打断收起手势。保留候选，恢复后按实际窗口判定是否已经收起。
            failed = false;
            phase = Phase.OPEN_LIST;
        } else if (phase == Phase.SELECT) {
            phase = Phase.OPEN_LIST;
        } else if (phase == Phase.CLOSE_AFTER_VERIFY && run.restoring() && !verifyingOriginal) {
            // 已交接首次匹配。遮挡解除后只用新窗口判断是否还需收起，不再选行或重新分配收起时限。
            failed = false;
            phase = Phase.RESTORE_MATCHED;
        } else if (phase == Phase.READ_BACK || phase == Phase.CLOSE_AFTER_VERIFY) {
            failed = false;
            phase = Phase.VERIFY;
        }
        gestureObscured = phase == Phase.TAPPING_ACCOUNT;
    }

    /** 进入工作台前需要收好侧栏，仅切换账号则可直接使用已展开的列表。 */
    public AppNavigator.Result prepare(AccessibilityNodeInfo root, boolean closeDrawer, boolean pageReady) {
        return inspect(root, closeDrawer, pageReady);
    }

    public AppNavigator.Result advance(AccessibilityNodeInfo root, boolean closeDrawer) {
        if (root == null && failed && gestureObscured) {
            // 空窗口通知只撤销观察依据，不能消耗手势取消后应由下一个有效窗口完成的交接。
            return AppNavigator.Result.WAITING;
        }
        // 手势完成后由计划独立启动核验，不能因窗口仍是原账号而再次选行。
        if (waitingAfterAccountTap()) {
            // 手势回调可能早于旧侧栏退场。此时只能观察，不能在旧列表翻页或向旧主页请求展开。
            phase = Phase.WAIT_FOR_HOME;
        }
        if (phase == Phase.READY || phase == Phase.CLOSE_BEFORE_FIRST) {
            // 恢复时若曾经发送手势，只能打开侧栏核对，不能再次选择身份。
            boolean verifyOnly = run.phase() == TaskRun.Phase.SWITCH_SENT || run.phase() == TaskRun.Phase.RESTORE_SENT || run.verifiedAccount();
            phase = verifyOnly ? Phase.VERIFY : Phase.OPEN_LIST;
        }
        // 普通手势被 USB 打断时先完成选行步骤，不能把这次交接当成身份已确认。
        if (failed || cancelled) {
            return inspect(root, closeDrawer, false);
        }
        // 直接命中当前身份和回切不属于普通换号。真正发出过换号时，确认身份后的收起仍归本次读回。
        if (run.phase() == TaskRun.Phase.SWITCH_SENT) {
            readingSwitch = true;
        }
        if (selectionFrame != null && root != null) {
            return AppNavigator.Result.WAITING;
        }
        // 只有真正读到完整侧栏才能沿用跨帧依据。失焦、遮挡、侧栏移动或关闭均中断连续核验。
        drawerState = "UNKNOWN";
        AppNavigator.Result result = inspect(root, closeDrawer, false);
        boolean inspected = "OPEN".equals(drawerState);
        if (!readingSwitch) {
            if (!inspected && account != null) {
                account.candidateSnapshot = null;
            }
            return result;
        }
        // 只撤销当前窗口的证据，不重置已经消耗的试切和滚动次数。
        if (!inspected) {
            account.sourceRow = -1;
            account.readbackRow = -1;
            account.profileReady = false;
            account.sourceCompared = false;
        }
        String state;
        if (result == AppNavigator.Result.REJECTED) {
            state = "REJECTED";
        } else if (result == AppNavigator.Result.COMPLETE) {
            state = account.nextCandidate ? "OTHER_IDENTITY" : "CONFIRMED";
        } else if (pageUnavailable || root == null) {
            state = "SWITCH_WINDOW";
        } else if (run.verifiedAccount()) {
            state = "SWITCH_CLOSE";
        } else if (!inspected) {
            state = "SWITCH_DRAWER";
        } else if (account.problem != null) {
            state = account.problem;
        } else if (account.recheckSource) {
            state = "SOURCE_PENDING";
        } else if (account.readbackRow < 0) {
            state = "SWITCH_SELECTION";
        } else if (!account.profileReady) {
            state = "SWITCH_PROFILE";
        } else {
            state = "SWITCH_UNCONFIRMED";
        }
        // 不记录名称、摘要或坐标。选中行变化只作诊断，同一行也可能已被飞书替换为另一身份。
        String moved = "UNKNOWN";
        if (account.originalPosition >= 0 && account.readbackRow >= 0) {
            moved = Boolean.toString(account.originalPosition != account.readbackRow);
        }
        String changed = account.sourceCompared ? Boolean.toString(account.sourceRow < 0) : "UNKNOWN";
        String observation = " state=" + state + " drawer=" + drawerState + " closedSeen=" + closedSeen
                + " selectedRow=" + account.readbackRow + " rowChanged=" + moved + " profileReady=" + account.profileReady + " identityChanged=" + changed;
        if (!observation.equals(lastReadback)) {
            LogBuffer.i("STAGE=FEISHU_SWITCH_READBACK id=" + run.id + observation);
            lastReadback = observation;
        }
        // 等待依据只对本次读回有效。下一次读取和已有具体错误不沿用之前的推断。
        readbackProblem = null;
        if (result == AppNavigator.Result.WAITING) {
            readbackProblem = "SOURCE_PENDING".equals(state) ? "SWITCH_UNCONFIRMED" : state;
        }
        return result;
    }

    /** 初次匹配并确认侧栏关闭后，重开侧栏独立复核。此步骤没有选择候选和派发切换手势的权限。 */
    public AppNavigator.Result verifyOriginalAccount(AccessibilityNodeInfo root) {
        if (root != null && !verifyingOriginal) {
            if (phase != Phase.OPEN_FOR_RECHECK || !run.restoring() || account.nextCandidate) {
                account.problem = "ORIGINAL_VERIFY";
                return AppNavigator.Result.REJECTED;
            }
            verifyingOriginal = true;
            account.resetRows();
            LogBuffer.i("STAGE=FEISHU_ORIGINAL_RECHECK id=" + run.id);
        }
        return inspect(root, true, false);
    }

    private AppNavigator.Result inspect(AccessibilityNodeInfo root, boolean closeDrawer, boolean pageReady) {
        pageUnavailable = false;
        // 同帧通知不推进核验。空窗口、失焦和中途返回均不能保留上帧可直接使用的触摸依据。
        if (selectionFrame != null && root != null) {
            return AppNavigator.Result.WAITING;
        }
        List<?> previousClose = closeSnapshot;
        closeSnapshot = null;
        if (failed && gestureObscured) {
            // 手势取消和焦点变化通知的顺序不固定。切换动作已预登记，只能读回，不再触摸账号行。
            failed = false;
            gestureObscured = false;
            phase = Phase.VERIFY;
            if (run.phase() == TaskRun.Phase.SWITCH_SENT || run.phase() == TaskRun.Phase.RESTORE_SENT) {
                // USB 打断的手势结果未知。结束定位步骤，让独立读回判断实际身份，不当作手势成功。
                return AppNavigator.Result.COMPLETE;
            }
        }
        if (failed || cancelled) {
            return AppNavigator.Result.REJECTED;
        }
        if (root == null || phase == Phase.TAPPING_ACCOUNT || phase == Phase.WAIT_AFTER_TAP) {
            return AppNavigator.Result.WAITING;
        }
        if (account != null) {
            // 只在换号和回切时检查窗口。焦点不明确或有子窗口时，不能使用下层侧栏的身份和坐标。
            AccessibilityWindowInfo window = root.getWindow();
            if (window == null) {
                pageUnavailable = true;
                return AppNavigator.Result.WAITING;
            }
            try {
                if (window.getId() != root.getWindowId() || window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION
                        || !window.isActive() || !window.isFocused() || window.getChildCount() > 0) {
                    pageUnavailable = true;
                    return AppNavigator.Result.WAITING;
                }
            } finally {
                window.recycle();
            }
            // 标准对话框可能与侧栏控件同时可见。正按钮仅用于识别遮挡，不点击也不推断异常类型。
            for (AccessibilityNodeInfo button : root.findAccessibilityNodeInfosByViewId("android:id/button1")) {
                if (button.isVisibleToUser()) {
                    pageUnavailable = true;
                }
                button.recycle();
            }
            if (pageUnavailable) {
                return AppNavigator.Result.WAITING;
            }
        }
        String prefix = PACKAGE + ":id/";
        // 动画中仅凭列表即可判定本次不能推进时，不再跨进程查资料区和头像。完全缺少列表时仍需识别页面。
        List<AccessibilityNodeInfo> lists = root.findAccessibilityNodeInfosByViewId(prefix + "tenant_list");
        boolean listVisible = lists.size() == 1 && lists.get(0).isVisibleToUser();
        if (phase == Phase.WAIT_FOR_HOME && !lists.isEmpty()) {
            drawerState = listVisible ? "LEAVING" : "HIDDEN";
            return AppNavigator.Result.WAITING;
        }
        // 收起时仍要区分完整展开和动画中，不能仅凭列表可见就把静止的侧栏一直判为动画。
        boolean closing = phase == Phase.CLOSE_FOR_ORIGINAL || phase == Phase.CLOSE_AFTER_VERIFY;
        boolean awaitingHide = phase == Phase.CLOSE_BEFORE_FIRST || phase == Phase.OPEN_FOR_RECHECK;
        boolean awaitingShow = phase == Phase.SELECT || phase == Phase.READ_BACK;
        boolean movingList = (awaitingHide && listVisible) || (awaitingShow && lists.size() == 1 && !listVisible);
        boolean readPanel = lists.size() <= 1 && !movingList;
        List<AccessibilityNodeInfo> panels = readPanel ? root.findAccessibilityNodeInfosByViewId(prefix + "drawer_fragment_container") : Collections.emptyList();
        boolean panelVisible = panels.size() == 1 && panels.get(0).isVisibleToUser();
        boolean readAvatar = readPanel && panels.size() <= 1 && listVisible == panelVisible;
        List<AccessibilityNodeInfo> avatars = readAvatar ? root.findAccessibilityNodeInfosByViewId(prefix + "avatar_click_wrapper") : Collections.emptyList();
        if (lists.size() > 1 || panels.size() > 1 || (account != null && avatars.size() > 1)) {
            pageUnavailable = account != null;
            return AppNavigator.Result.WAITING;
        }
        // 跳过的控件不能当作已隐藏。旧列表仍可见时也不能作为重新展开后的复核证据。
        if (movingList || listVisible != panelVisible) {
            drawerState = "MOVING";
            if (closing && sentClose != null) {
                LogBuffer.i("STAGE=FEISHU_DRAWER_CLOSE id=" + run.id + " phase=" + phase + " state=MOVING");
                sentClose = null;
            }
            return AppNavigator.Result.WAITING;
        }

        if (!listVisible) {
            if (phase == Phase.READY && closeDrawer) {
                return pageReady ? AppNavigator.Result.COMPLETE : AppNavigator.Result.WAITING;
            }
            if (avatars.size() != 1 || !avatars.get(0).isVisibleToUser()) {
                // 已请求开合侧栏时，控件仍在但暂不可见属于动画过渡。完全失去页面特征时才诊断。
                boolean moving = phase == Phase.SELECT || phase == Phase.READ_BACK || phase == Phase.CLOSE_BEFORE_FIRST || phase == Phase.CLOSE_AFTER_VERIFY;
                pageUnavailable = account != null && (!moving || (avatars.isEmpty() && lists.isEmpty() && panels.isEmpty()));
                return AppNavigator.Result.WAITING;
            }
            // 列表和资料区都已隐藏，且唯一头像可见。即使飞书自行收起，也只能进入重新展开复核的入口。
            drawerState = "CLOSED";
            if (closing) {
                LogBuffer.i("STAGE=FEISHU_DRAWER_CLOSE id=" + run.id + " phase=" + phase + " state=HIDDEN attempts=" + closeAttempts
                        + " recheck=" + verifyingOriginal);
                closeInFlight = false;
                closeAttempts = 0;
                sentClose = null;
            }
            if (run.phase() == TaskRun.Phase.SWITCH_SENT) {
                closedSeen = true;
            }
            if (phase == Phase.WAIT_FOR_HOME) {
                // 旧侧栏收起后旧主页仍能接受点击。只有原头像已被替换才请求展开，避免新主页覆盖这次请求。
                if (sourceAvatar != null && sourceAvatar == avatars.get(0).hashCode()) {
                    drawerState = "PREVIOUS_HOME";
                    return AppNavigator.Result.WAITING;
                }
                List<AccessibilityNodeInfo> bars = root.findAccessibilityNodeInfosByViewId(prefix + "main_tab_bottom_bar");
                if (bars.size() != 1 || !bars.get(0).isVisibleToUser() || !avatars.get(0).isEnabled() || !avatars.get(0).isClickable()) {
                    return AppNavigator.Result.WAITING;
                }
                LogBuffer.i("STAGE=FEISHU_SWITCH_HOME id=" + run.id + " restoring=" + run.restoring());
                phase = Phase.VERIFY;
            }
            if (run.restoring() && !verifyingOriginal && (phase == Phase.RESTORE_MATCHED || phase == Phase.CLOSE_AFTER_VERIFY)) {
                phase = Phase.OPEN_FOR_RECHECK;
                return AppNavigator.Result.COMPLETE;
            }
            if (phase == Phase.READY || phase == Phase.CLOSE_BEFORE_FIRST || phase == Phase.CLOSE_AFTER_VERIFY) {
                return AppNavigator.Result.COMPLETE;
            }
            // 首次候选必须经历一次真实的隐藏状态，不能把收起动画里的重复通知当成独立复核。
            if (phase == Phase.CLOSE_FOR_ORIGINAL) {
                phase = Phase.OPEN_LIST;
            }
            if (phase == Phase.OPEN_LIST || phase == Phase.VERIFY || phase == Phase.OPEN_FOR_RECHECK) {
                // 切换后飞书会关闭侧栏，需再次展开读取实际的当前身份。
                AccessibilityNodeInfo avatar = avatars.get(0);
                if (!avatar.isEnabled() || !avatar.isClickable()) {
                    pageUnavailable = true;
                    return AppNavigator.Result.WAITING;
                }
                phase = phase == Phase.OPEN_LIST ? Phase.SELECT : Phase.READ_BACK;
                account.resetRows();
                // 点击请求被接受后仍要等侧栏展开，按实际选中行和个人资料核验身份。
                boolean accepted = avatar.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                if (account != null && run.originalIdentityDigest().isEmpty()) {
                    LogBuffer.i("STAGE=FEISHU_ORIGINAL_OPEN id=" + run.id + " recheck=" + account.closeForOriginal + " accepted=" + accepted);
                }
                if (!accepted) {
                    LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=AVATAR_CLICK_REJECTED");
                    return AppNavigator.Result.REJECTED;
                }
                if (account != null && account.closeForOriginal) {
                    account.closeForOriginal = false;
                    LogBuffer.i("STAGE=FEISHU_ORIGINAL_REOPEN id=" + run.id);
                }
                if (run.restoring()) {
                    LogBuffer.i("STAGE=FEISHU_RESTORE_DRAWER_REQUESTED phase=" + phase + " recheck=" + verifyingOriginal);
                }
            }
            return AppNavigator.Result.WAITING;
        }

        AccessibilityNodeInfo list = lists.get(0);
        AccessibilityNodeInfo panel = panels.get(0);
        Rect listBounds = new Rect();
        Rect panelBounds = new Rect();
        list.getBoundsInScreen(listBounds);
        panel.getBoundsInScreen(panelBounds);
        // 侧栏平移动画期间只会露出部分内容，等待完整的列表和个人资料区。
        if (listBounds.isEmpty() || panelBounds.isEmpty() || listBounds.left != 0 || panelBounds.left < listBounds.right) {
            drawerState = "MOVING";
            if (closing && sentClose != null) {
                LogBuffer.i("STAGE=FEISHU_DRAWER_CLOSE id=" + run.id + " phase=" + phase + " state=MOVING");
                sentClose = null;
            }
            return AppNavigator.Result.WAITING;
        }
        if (phase == Phase.READY && !closeDrawer) {
            return AppNavigator.Result.COMPLETE;
        }
        // 收起侧栏需要头像位置。缺少定位依据时先暂停，避免读表过程中写入身份或发出手势。
        if (account != null && closeDrawer && avatars.isEmpty()) {
            pageUnavailable = true;
            return AppNavigator.Result.WAITING;
        }
        // 已匹配的身份只待确认侧栏隐藏，跨帧核验、手势回调和补收起都不能再读表、选行或提交。
        if (!closing && phase != Phase.READY && phase != Phase.RESTORE_MATCHED) {
            boolean selecting = phase == Phase.OPEN_LIST || phase == Phase.SELECT;
            Rect tapBounds = new Rect();
            drawerState = "OPEN";
            AppNavigator.Result result = account.inspect(list, panel, listBounds, selecting, verifyingOriginal, tapBounds);
            boolean checkingCandidate = account.candidateSnapshot != null;
            if (account.recheckSelection || account.recheckSource || checkingCandidate) {
                // 等待期间可能短暂失去窗口。旧候选作废后仍唤醒原步骤重新取证，不续期、不复用坐标。
                selectionFrame = frameTimeNanos -> {
                    selectionFrame = null;
                    if (!cancelled && (account.recheckSelection || account.recheckSource || checkingCandidate)) {
                        signal.run();
                    }
                };
                Choreographer.getInstance().postFrameCallback(selectionFrame);
                return AppNavigator.Result.WAITING;
            }
            // 只有未命中任何待办身份时才继续试切。已核实的目标交给执行计划处理。
            if (result != AppNavigator.Result.COMPLETE || account.nextCandidate) {
                return result;
            }
            // 完整匹配当前身份时没有待触摸的行，直接收起侧栏。
            if (selecting && !tapBounds.isEmpty()) {
                // 跨页读表可能耗时。窗口已被覆盖时不预登记动作，等新的飞书窗口事件重新定位。
                AccessibilityNodeInfo active = windows.root(PACKAGE);
                if (active == null || active.getWindowId() != root.getWindowId()) {
                    account.resetRows();
                    return AppNavigator.Result.WAITING;
                }
                if (!account.saveSelection()) {
                    account.problem = "STORAGE";
                    return AppNavigator.Result.REJECTED;
                }
                sourceAvatar = avatars.size() == 1 ? avatars.get(0).hashCode() : null;
                // 切换后飞书可能重排，即使侧栏没有关闭，也不能复用切换前的行或选中标记。
                account.resetRows();
                phase = Phase.TAPPING_ACCOUNT;
                dispatchTap(tapBounds.centerX(), tapBounds.centerY());
                return AppNavigator.Result.WAITING;
            }
            if (run.restoring() && !verifyingOriginal) {
                // 身份核实即交接。遮罩手势和收起确认由计划的独立步骤处理，不占用首次匹配剩余时间。
                phase = Phase.RESTORE_MATCHED;
                LogBuffer.i("STAGE=FEISHU_RESTORE_MATCHED recheck=false");
                return AppNavigator.Result.COMPLETE;
            }
            // 即使关闭打卡，首次候选也只允许开合侧栏，不能提前把成功交给任务计划。
            if (!closeDrawer && !account.closeForOriginal) {
                return AppNavigator.Result.COMPLETE;
            }
        }

        // 实测返回键会离开飞书。按当前窗口和侧栏边界计算外侧遮罩位置，不使用固定屏幕坐标。
        Rect window = new Rect();
        root.getBoundsInScreen(window);
        if (panelBounds.right >= window.right || avatars.size() != 1) {
            return AppNavigator.Result.WAITING;
        }
        Rect avatarBounds = new Rect();
        avatars.get(0).getBoundsInScreen(avatarBounds);
        int x = panelBounds.right + (window.right - panelBounds.right) / 2;
        int y = avatarBounds.centerY();
        if (avatarBounds.isEmpty() || !window.contains(x, y)) {
            return AppNavigator.Result.WAITING;
        }
        if (account == null) {
            // 未开启换号的单账号入口沿用原有的关闭方式。
            phase = Phase.CLOSE_BEFORE_FIRST;
        } else {
            if (!closing) {
                phase = account.closeForOriginal ? Phase.CLOSE_FOR_ORIGINAL : Phase.CLOSE_AFTER_VERIFY;
                LogBuffer.i("STAGE=FEISHU_DRAWER_CLOSE id=" + run.id + " phase=" + phase + " state=PREPARE recheck=" + verifyingOriginal);
                if (verifyingOriginal) {
                    LogBuffer.i("STAGE=FEISHU_RESTORE_MATCHED recheck=true");
                }
            }
            if (closeInFlight) {
                return AppNavigator.Result.WAITING;
            }
            List<?> snapshot = Arrays.asList(root.getWindowId(), phase, verifyingOriginal, window, listBounds, panelBounds, avatarBounds);
            if (closeAttempts > 0) {
                // 已有离场迹象、窗口切换或布局变化时只等隐藏，不能在动画中再次触摸下层页面。
                if (sentClose == null || !sentClose.equals(snapshot)) {
                    if (sentClose != null) {
                        LogBuffer.i("STAGE=FEISHU_DRAWER_CLOSE id=" + run.id + " phase=" + phase + " state=MOVING");
                        sentClose = null;
                    }
                    return AppNavigator.Result.WAITING;
                }
                if (closeAttempts >= 2) {
                    return AppNavigator.Result.WAITING;
                }
            }
            // 首次触摸和完成后的观察各自要求连续两帧相同，静止侧栏也能被下一帧唤醒。
            if (!snapshot.equals(previousClose)) {
                closeSnapshot = snapshot;
                selectionFrame = frameTimeNanos -> {
                    selectionFrame = null;
                    if (!cancelled) {
                        signal.run();
                    }
                };
                Choreographer.getInstance().postFrameCallback(selectionFrame);
                return AppNavigator.Result.WAITING;
            }
            // 两帧之间仍可能有迟到的动画。触摸前再次刷新资料区，避免在侧栏已隐藏时点击底层页面。
            if (!panel.refresh() || !panel.isVisibleToUser()) {
                return AppNavigator.Result.WAITING;
            }
            Rect latestPanel = new Rect();
            panel.getBoundsInScreen(latestPanel);
            if (!latestPanel.equals(panelBounds)) {
                return AppNavigator.Result.WAITING;
            }
            // 只对当前仍获焦的同一飞书窗口派发遮罩触摸。
            AccessibilityNodeInfo active = windows.root(PACKAGE);
            if (active == null || active.getWindowId() != root.getWindowId()) {
                pageUnavailable = true;
                return AppNavigator.Result.WAITING;
            }
            if (closeAttempts == 1) {
                LogBuffer.i("STAGE=FEISHU_DRAWER_CLOSE id=" + run.id + " phase=" + phase + " state=STILL_OPEN recheck=" + verifyingOriginal);
            }
            sentClose = snapshot;
            closeInFlight = true;
            closeAttempts++;
            LogBuffer.i("STAGE=FEISHU_DRAWER_CLOSE id=" + run.id + " phase=" + phase + " state=STABLE attempt=" + closeAttempts
                    + " recheck=" + verifyingOriginal);
        }
        dispatchTap(x, y);
        return AppNavigator.Result.WAITING;
    }

    private void dispatchTap(int x, int y) {
        gestureObscured = false;
        Phase sent = phase;
        windows.tap(x, y, handler, () -> {
            // 关闭侧栏的窗口通知可以早于手势回调。只接受当前任务、当前阶段的回调。
            if (cancelled || phase != sent) {
                return;
            }
            if (sent != Phase.TAPPING_ACCOUNT) {
                if (closeInFlight) {
                    closeInFlight = false;
                    LogBuffer.i("STAGE=FEISHU_DRAWER_CLOSE id=" + run.id + " phase=" + sent + " state=GESTURE_DONE attempt=" + closeAttempts);
                }
                signal.run();
                return;
            }
            phase = Phase.WAIT_AFTER_TAP;
            if (run.phase() == TaskRun.Phase.RESTORE_SENT) {
                LogBuffer.i("STAGE=FEISHU_RESTORE_TAP_COMPLETED id=" + run.id);
            } else {
                LogBuffer.i("STAGE=FEISHU_SWITCH_TAP_COMPLETED id=" + run.id);
            }
            // 切换中飞书可能暂时没有活动窗口。先交还选行步骤，由计划立即启动独立读回。
            signal.run();
        }, () -> {
            if (!cancelled && phase == sent) {
                failed = true;
                LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=GESTURE_FAILED phase=" + phase + " id=" + run.id + " closeAttempt=" + closeAttempts);
                signal.run();
            }
        });
    }
}
