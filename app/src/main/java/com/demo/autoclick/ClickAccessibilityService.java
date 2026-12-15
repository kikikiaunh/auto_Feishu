package com.demo.autoclick;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import com.demo.autoclick.attendance.AttendanceTaskManager;

import java.util.List;

/**
 * 监听定时任务的目标窗口，按设置处理飞书假勤、身份切换以及到时熄屏。
 */
public class ClickAccessibilityService extends AccessibilityService {

    public static volatile ClickAccessibilityService INSTANCE;

    // 同一个定时任务可以多次触发，每次执行使用独立标记，丢弃旧手势的异步回调。
    private static Object sJobToken;
    private static String sPkg;
    private static boolean sStarted;
    private static boolean sFinished;

    private final Handler h = new Handler(Looper.getMainLooper());

    // 每次任务最多切换一次身份，核实新身份并关闭侧栏后结束。
    private enum FeishuPhase {
        OFF, READY, CLOSE_BEFORE_FIRST, FIRST, RETURN_TO_WORKPLACE, OPEN_LIST, SELECT, TAPPING_ACCOUNT, WAIT_AFTER_TAP, VERIFY, READ_BACK, CLOSE_BEFORE_SECOND, SECOND
    }

    private FeishuPhase feishuPhase = FeishuPhase.OFF;
    private AttendanceTaskManager attendance;
    private boolean addedViewFlag;
    private String targetAccount;
    private String originalAccount;
    private String originalProfile;
    private int originalPosition;
    private int selectedPosition;
    private String lastVerification;
    private final Runnable feishuUpdate = this::advanceFeishu;
    private final Runnable deadline = this::checkDeadline;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        INSTANCE = this;
        LogBuffer.i("STAGE=A11Y_CONNECTED");
    }

    @Override
    public void onDestroy() {
        cancelJob();
        INSTANCE = null;
        LogBuffer.i("STAGE=A11Y_DISCONNECTED");
        super.onDestroy();
    }

    @Override
    public void onInterrupt() {
        cancelJob();
        LogBuffer.i("STAGE=A11Y_INTERRUPTED");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (sJobToken == null) {
            return;
        }
        int type = event.getEventType();
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            return;
        }
        CharSequence pkg = event.getPackageName();
        if (pkg != null && sPkg != null && sPkg.contentEquals(pkg)) {
            if (!sStarted) {
                startSequence();
            } else if ((attendance != null && attendance.isActive())
                    || (feishuPhase != FeishuPhase.OFF && feishuPhase != FeishuPhase.FIRST && feishuPhase != FeishuPhase.SECOND)) {
                // 窗口通知可能连续到达，每次只根据最新的前台节点推进，不重复发送上一步操作。
                h.removeCallbacks(feishuUpdate);
                h.post(feishuUpdate);
            }
        }
    }

    // ---------------- 对外接口 ----------------

    /**
     * 每日任务停留结束后的退出动作：优先 GLOBAL_ACTION_LOCK_SCREEN（退出并熄屏），
     * 低版本或失败时退化为 GLOBAL_ACTION_HOME。全程只用无障碍全局动作，不需要 force-stop 之类的系统权限。
     */
    public static boolean performAutoExit() {
        ClickAccessibilityService svc = INSTANCE;
        if (svc == null) {
            LogBuffer.i("STAGE=AUTO_EXIT_FAIL reason=ACCESSIBILITY_NOT_ENABLED");
            return false;
        }
        boolean ok = false;
        try {
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                ok = svc.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
                LogBuffer.i("STAGE=AUTO_EXIT_LOCK_SCREEN ok=" + ok);
            }
            if (!ok) {
                ok = svc.performGlobalAction(GLOBAL_ACTION_HOME);
                LogBuffer.i("STAGE=AUTO_EXIT_HOME_FALLBACK ok=" + ok);
            }
        } catch (Exception e) {
            LogBuffer.e("STAGE=AUTO_EXIT_FAIL reason=EXCEPTION", e);
            return false;
        }
        return ok;
    }

    public static boolean isEnabled(Context c) {
        String enabled = Settings.Secure.getString(c.getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (enabled == null) {
            return false;
        }
        // 系统里存的是"短类名"形式（com.demo.autoclick/.ClickAccessibilityService），
        // 只比对全名会把已开启的服务误判成未开启，所以两种写法都要认
        String full = c.getPackageName() + "/" + ClickAccessibilityService.class.getName();
        String shortForm = c.getPackageName() + "/." + ClickAccessibilityService.class.getSimpleName();
        return enabled.contains(full) || enabled.contains(shortForm);
    }

    public static boolean hasFinishedSequence() {
        return sFinished;
    }

    /** 取消本轮待处理的动作及侧栏事件，已发出的手势回调另按任务实例核对。 */
    public static void cancelJob() {
        sJobToken = null;
        sPkg = null;
        sStarted = false;
        ClickAccessibilityService svc = INSTANCE;
        if (svc != null) {
            svc.h.removeCallbacksAndMessages(null);
            svc.feishuPhase = FeishuPhase.OFF;
            svc.attendance = null;
            svc.targetAccount = null;
            svc.originalAccount = null;
            svc.originalProfile = null;
            svc.lastVerification = null;
            // 只撤销本轮临时加入的视图标记，保留无障碍服务原有选项。
            if (svc.addedViewFlag) {
                svc.addedViewFlag = false;
                AccessibilityServiceInfo info = svc.getServiceInfo();
                if (info != null) {
                    info.flags &= ~AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
                    svc.setServiceInfo(info);
                }
            }
        }
    }

    public static void beginJob(String pkg, long taskId) {
        cancelJob();
        sFinished = false;
        ClickAccessibilityService svc = INSTANCE;
        if (svc == null) {
            LogBuffer.i("STAGE=JOB_FAILED reason=ACCESSIBILITY_NOT_ENABLED");
            return;
        }
        sJobToken = new Object();
        sPkg = pkg;
        LogBuffer.i("STAGE=JOB_QUEUED pkg=" + pkg);
        // 两个开关按任务开始时的值生效。未启用切换时 targetAccount 为 null，空字符串表示切换到下一个身份。
        svc.attendance = AttendanceTaskManager.forTask(svc, pkg, taskId);
        if (AttendanceTaskManager.PACKAGE.equals(pkg) && Config.feishuSwitchEnabled(svc)) {
            svc.targetAccount = Config.feishuAccount(svc);
        }
        if (svc.attendance != null || svc.targetAccount != null) {
            // 工作台容器和侧栏选中标记都可能没有文本和点击动作，任务结束时恢复原选项。
            AccessibilityServiceInfo info = svc.getServiceInfo();
            if (info != null && (info.flags & AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS) == 0) {
                info.flags |= AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
                svc.addedViewFlag = true;
                svc.setServiceInfo(info);
            }
            svc.feishuPhase = FeishuPhase.READY;
        }
        // 兜底：有些应用/系统不抛 windowState 事件，主动查一次当前窗口
        svc.h.postDelayed(svc::fallbackCheckWindow, 1800);
        svc.h.postDelayed(svc.deadline, 20000);
    }

    // ---------------- 内部流程 ----------------

    private void fallbackCheckWindow() {
        if (sJobToken == null) {
            return;
        }
        if (sStarted) {
            if (feishuPhase == FeishuPhase.READY || (attendance != null && attendance.isActive())) {
                advanceFeishu();
            }
            return;
        }
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null && sPkg != null && sPkg.contentEquals(root.getPackageName())) {
            LogBuffer.i("STAGE=TARGET_WINDOW_DETECTED_BY_POLL");
            startSequence();
        }
    }

    private void checkDeadline() {
        if (sJobToken == null) {
            return;
        }
        if (!sStarted) {
            LogBuffer.i("STAGE=JOB_FAILED reason=TARGET_WINDOW_NOT_SEEN within=20s pkg=" + sPkg);
        } else if (attendance != null && (attendance.isActive() || feishuPhase == FeishuPhase.READY)) {
            LogBuffer.i("STAGE=FEISHU_ATTENDANCE_STOP reason=TIMEOUT phase=" + feishuPhase);
        } else {
            LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=TIMEOUT phase=" + feishuPhase);
        }
        cancelJob();
    }

    private void startSequence() {
        if (sJobToken == null || sStarted) {
            return;
        }
        sStarted = true;
        LogBuffer.i("STAGE=TARGET_WINDOW_SEEN pkg=" + sPkg);
        if (feishuPhase == FeishuPhase.READY) {
            advanceFeishu();
            return;
        }
        h.removeCallbacks(deadline);
        finishRound();
    }

    /** 首页或假勤已就绪，只有当前账号可以进入考勤流程。 */
    private void startRound(AccessibilityNodeInfo root) {
        h.removeCallbacks(deadline);
        feishuPhase = feishuPhase == FeishuPhase.CLOSE_BEFORE_SECOND ? FeishuPhase.SECOND : FeishuPhase.FIRST;
        LogBuffer.i("STAGE=FEISHU_ROUND phase=" + feishuPhase);
        if (attendance != null && feishuPhase == FeishuPhase.FIRST) {
            attendance.open();
            h.postDelayed(deadline, 20000);
            advanceAttendance(root);
            return;
        }
        finishRound();
    }

    private void advanceAttendance(AccessibilityNodeInfo root) {
        AppNavigator.Result result = attendance.advance(root);
        if (result == AppNavigator.Result.WAITING) {
            return;
        }
        if (result == AppNavigator.Result.REJECTED) {
            LogBuffer.i("STAGE=FEISHU_ATTENDANCE_STOP reason=CLICK_REJECTED phase=" + feishuPhase);
            cancelJob();
            return;
        }
        h.removeCallbacks(deadline);
        if (feishuPhase == FeishuPhase.RETURN_TO_WORKPLACE) {
            // 关闭假勤后重新读前台窗口。工作台和头像均已确认才允许进入原账号切换流程。
            LogBuffer.i("STAGE=FEISHU_WORKPLACE_CONFIRMED");
            feishuPhase = FeishuPhase.OPEN_LIST;
            h.postDelayed(deadline, 20000);
            advanceFeishu();
            return;
        }
        LogBuffer.i("STAGE=FEISHU_ATTENDANCE_COMPLETE phase=" + feishuPhase);
        finishRound();
    }

    /** 导航期间由当前路径独占窗口事件，防止侧栏和工作台同时响应同一事件。 */
    private void advanceFeishu() {
        if (attendance != null && attendance.isActive()) {
            advanceAttendance(getRootInActiveWindow());
            return;
        }
        if (sJobToken == null || feishuPhase == FeishuPhase.OFF || feishuPhase == FeishuPhase.FIRST || feishuPhase == FeishuPhase.SECOND) {
            return;
        }
        // 飞书切换身份期间会连续刷新窗口，不能由这些事件提前再次打开侧栏。
        if (feishuPhase == FeishuPhase.TAPPING_ACCOUNT || feishuPhase == FeishuPhase.WAIT_AFTER_TAP) {
            return;
        }
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null || root.getPackageName() == null || !sPkg.contentEquals(root.getPackageName())) {
            return;
        }
        String prefix = sPkg + ":id/";
        List<AccessibilityNodeInfo> lists = root.findAccessibilityNodeInfosByViewId(prefix + "tenant_list");
        List<AccessibilityNodeInfo> panels = root.findAccessibilityNodeInfosByViewId(prefix + "drawer_fragment_container");
        List<AccessibilityNodeInfo> avatars = root.findAccessibilityNodeInfosByViewId(prefix + "avatar_click_wrapper");
        boolean listVisible = lists.size() == 1 && lists.get(0).isVisibleToUser();
        boolean panelVisible = panels.size() == 1 && panels.get(0).isVisibleToUser();
        if (lists.size() > 1 || panels.size() > 1 || listVisible != panelVisible) {
            return;
        }

        if (!listVisible) {
            // 首轮从底栏进入，也可能直接恢复上次熄屏时的假勤页面。两者都不依赖首页头像。
            if (attendance != null && feishuPhase == FeishuPhase.READY) {
                if (attendance.canStart(root)) {
                    startRound(root);
                }
                return;
            }
            if (avatars.size() != 1 || !avatars.get(0).isVisibleToUser()) {
                return;
            }
            if (feishuPhase == FeishuPhase.READY || feishuPhase == FeishuPhase.CLOSE_BEFORE_FIRST || feishuPhase == FeishuPhase.CLOSE_BEFORE_SECOND) {
                // 侧栏消失且首页头像可见后，才确认已返回飞书首页。
                startRound(root);
                return;
            }
            if (feishuPhase == FeishuPhase.OPEN_LIST || feishuPhase == FeishuPhase.VERIFY) {
                // 切换后飞书会关闭侧栏，需再次展开读取实际的当前身份。
                AccessibilityNodeInfo avatar = avatars.get(0);
                if (!avatar.isEnabled() || !avatar.isClickable()) {
                    return;
                }
                feishuPhase = feishuPhase == FeishuPhase.OPEN_LIST ? FeishuPhase.SELECT : FeishuPhase.READ_BACK;
                LogBuffer.i("STAGE=FEISHU_OPEN_DRAWER phase=" + feishuPhase);
                if (!avatar.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=AVATAR_CLICK_REJECTED");
                    cancelJob();
                }
            }
            return;
        }

        if (feishuPhase == FeishuPhase.CLOSE_BEFORE_FIRST || feishuPhase == FeishuPhase.CLOSE_BEFORE_SECOND) {
            return;
        }
        AccessibilityNodeInfo list = lists.get(0);
        AccessibilityNodeInfo panel = panels.get(0);
        Rect listBounds = new Rect();
        Rect panelBounds = new Rect();
        list.getBoundsInScreen(listBounds);
        panel.getBoundsInScreen(panelBounds);
        // 侧栏平移动画期间只会露出部分内容，等待完整的列表和个人资料区。
        if (listBounds.isEmpty() || panelBounds.isEmpty() || listBounds.left != 0 || panelBounds.left < listBounds.right) {
            return;
        }
        if (feishuPhase == FeishuPhase.READY && attendance == null) {
            // 仅切换账号时可直接在已打开的侧栏中等待，避免反复收起和打开。
            startRound(root);
            return;
        }
        if (feishuPhase != FeishuPhase.READY) {
            // 只枚举账号列表的直接子项，排除聊天头像和列表下方的加入团队入口。
            int count = list.getChildCount();
            if (count == 0 || list.isScrollable()) {
                return;
            }
            int current = -1;
            int candidate = -1;
            String currentName = "";
            for (int i = 0; i < count; i++) {
                AccessibilityNodeInfo row = list.getChild(i);
                if (row == null || !row.isVisibleToUser()) {
                    return;
                }
                List<AccessibilityNodeInfo> labels = row.findAccessibilityNodeInfosByViewId(prefix + "tv_tenant_name");
                if (labels.size() != 1 || !labels.get(0).isVisibleToUser() || labels.get(0).getText() == null) {
                    return;
                }
                String name = labels.get(0).getText().toString().trim();
                if (name.isEmpty()) {
                    return;
                }
                List<AccessibilityNodeInfo> markers = row.findAccessibilityNodeInfosByViewId(prefix + "indicator");
                if (!markers.isEmpty() && markers.get(0).isVisibleToUser()) {
                    if (current >= 0) {
                        return;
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
                return;
            }
            List<AccessibilityNodeInfo> profiles = panel.findAccessibilityNodeInfosByViewId(prefix + "name");
            String profile = "";
            if (profiles.size() == 1 && profiles.get(0).isVisibleToUser() && profiles.get(0).getText() != null) {
                profile = profiles.get(0).getText().toString().trim();
            }
            if (feishuPhase == FeishuPhase.OPEN_LIST || feishuPhase == FeishuPhase.SELECT) {
                if (targetAccount.isEmpty() && count > 1) {
                    candidate = (current + 1) % count;
                }
                if (candidate < 0) {
                    LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=NO_OTHER_MATCH");
                    cancelJob();
                    return;
                }
                AccessibilityNodeInfo row = list.getChild(candidate);
                if (row == null || !row.isClickable() || !row.isEnabled() || !row.isVisibleToUser()) {
                    return;
                }
                // 带异常标记的身份可能需要重新登录，不代替用户登录，也不改选下一条。
                if (!row.findAccessibilityNodeInfosByViewId(prefix + "iv_unvalid_tip").isEmpty()) {
                    LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=ACCOUNT_WARNING");
                    cancelJob();
                    return;
                }
                List<AccessibilityNodeInfo> labels = row.findAccessibilityNodeInfosByViewId(prefix + "tv_tenant_name");
                if (labels.size() != 1 || labels.get(0).getText() == null) {
                    return;
                }
                String selectedName = labels.get(0).getText().toString().trim();
                if (selectedName.isEmpty() || (!targetAccount.isEmpty() && !targetAccount.equals(selectedName))) {
                    return;
                }
                // 按当前可见账号行的屏幕中心触摸，避免列表动画或裁剪期间点到相邻身份。
                Rect rowBounds = new Rect();
                row.getBoundsInScreen(rowBounds);
                if (rowBounds.isEmpty() || !listBounds.contains(rowBounds)) {
                    return;
                }
                targetAccount = selectedName;
                originalAccount = currentName;
                originalProfile = profile;
                originalPosition = current;
                selectedPosition = candidate;
                // 日志行号从 1 开始，仅记录位置和是否同名，不记录账号及个人资料。
                feishuPhase = FeishuPhase.TAPPING_ACCOUNT;
                boolean sameName = currentName.equals(selectedName);
                LogBuffer.i("STAGE=FEISHU_ACCOUNT_TAP fromRow=" + (current + 1) + " toRow=" + (candidate + 1)
                        + " sameName=" + sameName + " bounds=" + rowBounds.toShortString());
                dispatchTap(rowBounds.centerX(), rowBounds.centerY());
                return;
            }

            // 飞书可能把选中身份移到首位。同名且位置不变时，必须看到资料区的个人显示名变化。
            boolean targetMatches = currentName.equals(targetAccount);
            boolean markerMoved = current != originalPosition && current == selectedPosition;
            boolean profileAvailable = !originalProfile.isEmpty() && !profile.isEmpty();
            boolean profileChanged = profileAvailable && !profile.equals(originalProfile);
            String verification = "phase=" + feishuPhase + " currentRow=" + (current + 1) + " targetMatches=" + targetMatches
                    + " markerMoved=" + markerMoved + " profileAvailable=" + profileAvailable + " profileChanged=" + profileChanged;
            if (!verification.equals(lastVerification)) {
                LogBuffer.i("STAGE=FEISHU_VERIFY " + verification);
                lastVerification = verification;
            }
            if (!targetMatches) {
                return;
            }
            if (currentName.equals(originalAccount)) {
                if (!markerMoved && !profileChanged) {
                    return;
                }
            }
            LogBuffer.i("STAGE=FEISHU_SWITCH_CONFIRMED");
        }

        // 实测返回键会离开飞书。按当前窗口和侧栏边界计算外侧遮罩位置，不使用固定屏幕坐标。
        Rect window = new Rect();
        root.getBoundsInScreen(window);
        if (panelBounds.right >= window.right || avatars.size() != 1) {
            return;
        }
        Rect avatarBounds = new Rect();
        avatars.get(0).getBoundsInScreen(avatarBounds);
        int x = panelBounds.right + (window.right - panelBounds.right) / 2;
        int y = avatarBounds.centerY();
        if (avatarBounds.isEmpty() || !window.contains(x, y)) {
            return;
        }
        feishuPhase = feishuPhase == FeishuPhase.READY ? FeishuPhase.CLOSE_BEFORE_FIRST : FeishuPhase.CLOSE_BEFORE_SECOND;
        dispatchTap(x, y);
    }

    /** 当前账号完成后按设置切换一次。普通任务以及切换完成的任务只等待原定熄屏时间。 */
    private void finishRound() {
        if (feishuPhase != FeishuPhase.FIRST || targetAccount == null) {
            LogBuffer.i("STAGE=JOB_DONE");
            sFinished = true;
            cancelJob();
            return;
        }
        // 从首页就绪或确认考勤记录起停留 5 秒，取消任务时由同一 Handler 清除回调。
        long firstRoundStartMs = SystemClock.uptimeMillis();
        h.postAtTime(() -> {
            if (attendance != null) {
                feishuPhase = FeishuPhase.RETURN_TO_WORKPLACE;
                attendance.close();
                LogBuffer.i("STAGE=FEISHU_ATTENDANCE_RETURN elapsedMs=" + (SystemClock.uptimeMillis() - firstRoundStartMs));
            } else {
                feishuPhase = FeishuPhase.OPEN_LIST;
                LogBuffer.i("STAGE=FEISHU_SWITCH_START elapsedMs=" + (SystemClock.uptimeMillis() - firstRoundStartMs));
            }
            h.postDelayed(deadline, 20000);
            advanceFeishu();
        }, firstRoundStartMs + 5000L);
    }

    /** 仅用于选择身份和收起侧栏，触摸位置来自当前窗口的实际控件边界。 */
    private void dispatchTap(int x, int y) {
        Object job = sJobToken;
        // 窗口事件可能先于收起侧栏的手势回调到达，不能把旧阶段的回调当成选中账号。
        FeishuPhase tapPhase = feishuPhase;
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription.Builder builder = new GestureDescription.Builder();
        builder.addStroke(new GestureDescription.StrokeDescription(path, 0, 80));
        boolean accepted = dispatchGesture(builder.build(), new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gestureDescription) {
                super.onCompleted(gestureDescription);
                if (job != sJobToken || tapPhase != feishuPhase) {
                    return;
                }
                if (feishuPhase != FeishuPhase.TAPPING_ACCOUNT) {
                    advanceFeishu();
                    return;
                }
                // 从账号触摸完成起等待 5 秒，给飞书留出刷新首页的时间，不重置原有切换超时。
                long tapCompletedMs = SystemClock.uptimeMillis();
                feishuPhase = FeishuPhase.WAIT_AFTER_TAP;
                LogBuffer.i("STAGE=FEISHU_ACCOUNT_TAP_COMPLETED phase=" + feishuPhase);
                h.postAtTime(() -> {
                    if (job != sJobToken || feishuPhase != FeishuPhase.WAIT_AFTER_TAP) {
                        return;
                    }
                    feishuPhase = FeishuPhase.VERIFY;
                    LogBuffer.i("STAGE=FEISHU_VERIFY_START elapsedMs=" + (SystemClock.uptimeMillis() - tapCompletedMs));
                    advanceFeishu();
                }, tapCompletedMs + 5000L);
            }

            @Override
            public void onCancelled(GestureDescription gestureDescription) {
                super.onCancelled(gestureDescription);
                if (job != sJobToken || tapPhase != feishuPhase) {
                    return;
                }
                LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=GESTURE_CANCELLED phase=" + feishuPhase);
                cancelJob();
            }
        }, h);
        if (!accepted) {
            LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=GESTURE_REJECTED phase=" + feishuPhase);
            cancelJob();
        }
    }
}
