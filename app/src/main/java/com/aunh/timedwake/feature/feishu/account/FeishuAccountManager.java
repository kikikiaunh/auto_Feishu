package com.aunh.timedwake.feature.feishu.account;

import android.graphics.Rect;
import android.os.Handler;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityNodeInfo;

import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.data.task.TaskRun;
import com.aunh.timedwake.platform.accessibility.AppNavigator;
import com.aunh.timedwake.platform.accessibility.WindowAccess;

import java.util.List;

/** 处理飞书首页、侧栏的打开和关闭，以及一次身份切换。内部不读取考勤配置。 */
public final class FeishuAccountManager {
    public static final String PACKAGE = "com.ss.android.lark";

    private enum Phase {
        READY, CLOSE_BEFORE_FIRST, OPEN_LIST, SELECT, WAIT_BEFORE_RESTORE, TAPPING_ACCOUNT, WAIT_AFTER_TAP, VERIFY, READ_BACK, CLOSE_AFTER_VERIFY
    }

    private final WindowAccess windows;
    private final Handler handler;
    private final Runnable signal;
    private final FeishuAccountSwitch account;
    private final TaskRun run;
    private Phase phase = Phase.READY;
    private boolean failed;
    private boolean cancelled;
    private boolean restoreReady;

    public FeishuAccountManager(WindowAccess windows, Handler handler, Runnable signal, boolean legacy, TaskRun run, Config.FeishuIdentity expected) {
        this.run = run;
        this.windows = windows;
        this.handler = handler;
        this.signal = signal;
        this.account = expected == null && !run.restoring() ? null : new FeishuAccountSwitch(legacy, run, expected);
    }

    public void cancel() {
        cancelled = true;
    }

    public boolean needsCandidate() {
        return account != null && account.nextCandidate;
    }

    public String problem() {
        return account == null ? null : account.problem;
    }

    /** 进入工作台前需要收好侧栏，仅切换账号则可直接使用已展开的列表。 */
    public AppNavigator.Result prepare(AccessibilityNodeInfo root, boolean closeDrawer, boolean pageReady) {
        return inspect(root, closeDrawer, pageReady);
    }

    public AppNavigator.Result advance(AccessibilityNodeInfo root, boolean closeDrawer) {
        if (phase == Phase.READY || phase == Phase.CLOSE_BEFORE_FIRST) {
            // 恢复时若曾经发送手势，只能打开侧栏核对，不能再次选择身份。
            boolean verifyOnly = run.phase() == TaskRun.Phase.SWITCH_SENT || run.phase() == TaskRun.Phase.RESTORE_SENT || run.verifiedAccount();
            phase = verifyOnly ? Phase.VERIFY : Phase.OPEN_LIST;
        }
        return inspect(root, closeDrawer, false);
    }

    private AppNavigator.Result inspect(AccessibilityNodeInfo root, boolean closeDrawer, boolean pageReady) {
        if (failed || cancelled) {
            return AppNavigator.Result.REJECTED;
        }
        if (root == null || phase == Phase.WAIT_BEFORE_RESTORE || phase == Phase.TAPPING_ACCOUNT || phase == Phase.WAIT_AFTER_TAP) {
            return AppNavigator.Result.WAITING;
        }
        String prefix = PACKAGE + ":id/";
        List<AccessibilityNodeInfo> lists = root.findAccessibilityNodeInfosByViewId(prefix + "tenant_list");
        List<AccessibilityNodeInfo> panels = root.findAccessibilityNodeInfosByViewId(prefix + "drawer_fragment_container");
        List<AccessibilityNodeInfo> avatars = root.findAccessibilityNodeInfosByViewId(prefix + "avatar_click_wrapper");
        boolean listVisible = lists.size() == 1 && lists.get(0).isVisibleToUser();
        boolean panelVisible = panels.size() == 1 && panels.get(0).isVisibleToUser();
        if (lists.size() > 1 || panels.size() > 1 || listVisible != panelVisible) {
            return AppNavigator.Result.WAITING;
        }

        if (!listVisible) {
            if (phase == Phase.READY && closeDrawer) {
                return pageReady ? AppNavigator.Result.COMPLETE : AppNavigator.Result.WAITING;
            }
            if (avatars.size() != 1 || !avatars.get(0).isVisibleToUser()) {
                return AppNavigator.Result.WAITING;
            }
            if (phase == Phase.READY || phase == Phase.CLOSE_BEFORE_FIRST || phase == Phase.CLOSE_AFTER_VERIFY) {
                return AppNavigator.Result.COMPLETE;
            }
            if (phase == Phase.OPEN_LIST || phase == Phase.VERIFY) {
                // 切换后飞书会关闭侧栏，需再次展开读取实际的当前身份。
                AccessibilityNodeInfo avatar = avatars.get(0);
                if (!avatar.isEnabled() || !avatar.isClickable()) {
                    return AppNavigator.Result.WAITING;
                }
                phase = phase == Phase.OPEN_LIST ? Phase.SELECT : Phase.READ_BACK;
                account.resetRows();
                if (!avatar.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=AVATAR_CLICK_REJECTED");
                    return AppNavigator.Result.REJECTED;
                }
            }
            return AppNavigator.Result.WAITING;
        }

        if (phase == Phase.CLOSE_BEFORE_FIRST || phase == Phase.CLOSE_AFTER_VERIFY) {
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
            return AppNavigator.Result.WAITING;
        }
        if (phase == Phase.READY && !closeDrawer) {
            return AppNavigator.Result.COMPLETE;
        }
        if (phase != Phase.READY) {
            boolean selecting = phase == Phase.OPEN_LIST || phase == Phase.SELECT;
            Rect tapBounds = new Rect();
            AppNavigator.Result result = account.inspect(list, panel, listBounds, selecting, tapBounds);
            // 试切到了其他身份时保留侧栏，交给新的核验步骤重新读表。不能进入正式完成流程。
            if (result != AppNavigator.Result.COMPLETE || account.nextCandidate) {
                return result;
            }
            // 完整匹配当前身份时没有待触摸的行，直接收起侧栏。
            if (selecting && !tapBounds.isEmpty()) {
                // 已在原账号时不增加等待。确需回切才等待五秒，随后按最新列表重新选行，不复用旧坐标。
                if (run.phase() == TaskRun.Phase.RESTORING && !restoreReady) {
                    phase = Phase.WAIT_BEFORE_RESTORE;
                    handler.postDelayed(() -> {
                        if (cancelled || phase != Phase.WAIT_BEFORE_RESTORE) {
                            return;
                        }
                        restoreReady = true;
                        account.resetRows();
                        phase = Phase.OPEN_LIST;
                        signal.run();
                    }, 5000L);
                    return AppNavigator.Result.WAITING;
                }
                if (!account.saveSelection()) {
                    account.problem = "STORAGE";
                    return AppNavigator.Result.REJECTED;
                }
                // 切换后飞书可能重排，即使侧栏没有关闭，也不能复用切换前的行或选中标记。
                account.resetRows();
                phase = Phase.TAPPING_ACCOUNT;
                dispatchTap(tapBounds.centerX(), tapBounds.centerY());
                return AppNavigator.Result.WAITING;
            }
            if (!closeDrawer) {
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
        phase = phase == Phase.READY ? Phase.CLOSE_BEFORE_FIRST : Phase.CLOSE_AFTER_VERIFY;
        dispatchTap(x, y);
        return AppNavigator.Result.WAITING;
    }

    private void dispatchTap(int x, int y) {
        Phase sent = phase;
        windows.tap(x, y, handler, () -> {
            // 关闭侧栏的窗口通知可以早于手势回调。只接受当前任务、当前阶段的回调。
            if (cancelled || phase != sent) {
                return;
            }
            if (sent != Phase.TAPPING_ACCOUNT) {
                signal.run();
                return;
            }
            long tapCompletedMs = SystemClock.uptimeMillis();
            phase = Phase.WAIT_AFTER_TAP;
            handler.postAtTime(() -> {
                if (cancelled || phase != Phase.WAIT_AFTER_TAP) {
                    return;
                }
                phase = Phase.VERIFY;
                signal.run();
            }, tapCompletedMs + 5000L);
        }, () -> {
            if (!cancelled && phase == sent) {
                failed = true;
                LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=GESTURE_FAILED phase=" + phase);
                signal.run();
            }
        });
    }
}
