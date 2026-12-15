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
import android.view.accessibility.AccessibilityWindowInfo;

import com.demo.autoclick.attendance.AttendanceTaskManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;

/**
 * 自动点击服务：监听目标应用的窗口事件，然后按配置的点击序列逐条执行。
 * 定位优先级：节点 id → 节点文本 → 固定坐标兜底；点击动作统一用 dispatchGesture() 真实注入触摸。
 */
public class ClickAccessibilityService extends AccessibilityService {

    public static volatile ClickAccessibilityService INSTANCE;

    private static JSONArray sSteps;
    private static String sPkg;
    private static boolean sStarted;
    private static boolean sFinished;

    private final Handler h = new Handler(Looper.getMainLooper());

    // 每次任务最多选一次身份。第一轮和第二轮共用同一份动作，第二轮结束后不再进入侧栏。
    private enum FeishuPhase {
        OFF, READY, CLOSE_BEFORE_FIRST, FIRST, RETURN_TO_WORKPLACE, OPEN_LIST, SELECT, TAPPING_ACCOUNT, WAIT_AFTER_TAP, VERIFY, READ_BACK, CLOSE_BEFORE_SECOND, SECOND
    }

    private FeishuPhase feishuPhase = FeishuPhase.OFF;
    private AttendanceTaskManager attendance;
    private long firstRoundStartMs;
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
        if (sSteps == null) {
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
        sSteps = null;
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

    public static void beginJob(JSONArray steps, String pkg, long taskId) {
        cancelJob();
        sSteps = steps;
        sPkg = pkg;
        sStarted = false;
        sFinished = false;
        int n = steps == null ? 0 : steps.length();
        LogBuffer.i("STAGE=CLICK_JOB_QUEUED pkg=" + pkg + " steps=" + n
                + " a11yConnected=" + (INSTANCE != null));
        ClickAccessibilityService svc = INSTANCE;
        if (svc == null) {
            LogBuffer.i("STAGE=CLICK_FAILED reason=ACCESSIBILITY_NOT_ENABLED");
            sSteps = null;
            return;
        }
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
        if (sSteps == null) {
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
        if (sSteps == null) {
            return;
        }
        if (!sStarted) {
            LogBuffer.i("STAGE=CLICK_FAILED reason=TARGET_WINDOW_NOT_SEEN within=20s pkg=" + sPkg);
        } else if (attendance != null && (attendance.isActive() || feishuPhase == FeishuPhase.READY)) {
            LogBuffer.i("STAGE=FEISHU_ATTENDANCE_STOP reason=TIMEOUT phase=" + feishuPhase);
        } else {
            LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=TIMEOUT phase=" + feishuPhase);
        }
        cancelJob();
    }

    private void startSequence() {
        if (sSteps == null || sStarted) {
            return;
        }
        sStarted = true;
        LogBuffer.i("STAGE=TARGET_WINDOW_SEEN pkg=" + sPkg);
        if (feishuPhase == FeishuPhase.READY) {
            advanceFeishu();
            return;
        }
        h.removeCallbacks(deadline);
        executeStep(0);
    }

    /** 先确认本轮目标页面，再开始计算停留时间并执行自定义动作。 */
    private void startRound(AccessibilityNodeInfo root) {
        h.removeCallbacks(deadline);
        feishuPhase = feishuPhase == FeishuPhase.CLOSE_BEFORE_SECOND ? FeishuPhase.SECOND : FeishuPhase.FIRST;
        LogBuffer.i("STAGE=FEISHU_ROUND phase=" + feishuPhase);
        // 切换后的第二轮只执行原有自定义动作，不再进入假勤或提交打卡。
        if (attendance != null && feishuPhase == FeishuPhase.FIRST) {
            attendance.open();
            h.postDelayed(deadline, 20000);
            advanceAttendance(root);
            return;
        }
        executeStep(0);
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
        executeStep(0);
    }

    /** 导航期间由当前路径独占窗口事件，防止侧栏和工作台同时响应同一事件。 */
    private void advanceFeishu() {
        if (attendance != null && attendance.isActive()) {
            advanceAttendance(getRootInActiveWindow());
            return;
        }
        if (sSteps == null || feishuPhase == FeishuPhase.OFF || feishuPhase == FeishuPhase.FIRST || feishuPhase == FeishuPhase.SECOND) {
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
                // 侧栏消失且首页头像可见后才能点击，避免把配置的坐标点在侧栏上。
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
        if (feishuPhase == FeishuPhase.READY && sSteps.length() == 0 && attendance == null) {
            // 已在侧栏且没有动作时也从第一轮开始计时，不重复收起和打开侧栏。
            h.removeCallbacks(deadline);
            feishuPhase = FeishuPhase.FIRST;
            LogBuffer.i("STAGE=FEISHU_ROUND phase=" + feishuPhase);
            executeStep(0);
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
                dispatchTap(-1, rowBounds.centerX(), rowBounds.centerY());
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
        dispatchTap(-1, x, y);
    }

    private void executeStep(int index) {
        JSONArray steps = sSteps;
        if (steps == null) {
            return;
        }
        // 考勤任务从确认指定班次记录后计时，普通切换仍从首页开始计时。
        if (index == 0 && feishuPhase == FeishuPhase.FIRST) {
            firstRoundStartMs = SystemClock.uptimeMillis();
        }
        if (index >= steps.length()) {
            if (feishuPhase == FeishuPhase.FIRST && targetAccount != null) {
                // 第一轮动作计入 5 秒。到期前保持 FIRST，避免窗口事件提前切换；已满 5 秒则立即排入执行。
                // 与其他动作共用同一 Handler，任务终止时由 cancelJob 移除尚未执行的切换。
                h.postAtTime(() -> {
                    if (attendance != null) {
                        // 即使自定义动作为空，也要让首个账号的假勤页面保留至少 5 秒。
                        feishuPhase = FeishuPhase.RETURN_TO_WORKPLACE;
                        attendance.close();
                        LogBuffer.i("STAGE=FEISHU_ATTENDANCE_RETURN elapsedMs=" + (SystemClock.uptimeMillis() - firstRoundStartMs));
                        h.postDelayed(deadline, 20000);
                        advanceFeishu();
                        return;
                    }
                    feishuPhase = FeishuPhase.OPEN_LIST;
                    LogBuffer.i("STAGE=FEISHU_SWITCH_START elapsedMs=" + (SystemClock.uptimeMillis() - firstRoundStartMs));
                    // 进入切换流程后才开始原有的 20 秒超时计时。
                    h.postDelayed(deadline, 20000);
                    advanceFeishu();
                }, firstRoundStartMs + 5000L);
                return;
            }
            LogBuffer.i("STAGE=CLICK_SEQUENCE_DONE total=" + steps.length());
            sFinished = true;
            cancelJob();
            return;
        }
        JSONObject st = steps.optJSONObject(index);
        if (st == null) {
            executeStep(index + 1);
            return;
        }
        int wait = st.optInt("wait", 1000);
        h.postDelayed(() -> doStep(index, st), Math.max(0, wait));
    }

    private void doStep(int index, JSONObject st) {
        String type = st.optString("type", "text");
        String value = st.optString("value", "");
        int fallbackX = st.optInt("x", -1);
        int fallbackY = st.optInt("y", -1);

        AccessibilityNodeInfo root;
        if (feishuPhase != FeishuPhase.OFF) {
            // 两轮动作都必须在飞书前台执行，登录、授权等其他应用窗口不能接收坐标点击。
            root = getRootInActiveWindow();
            if (root == null || !sPkg.contentEquals(root.getPackageName())) {
                LogBuffer.i("STAGE=FEISHU_SWITCH_STOP reason=FOREGROUND_CHANGED");
                cancelJob();
                return;
            }
        } else {
            root = findTargetRoot();
        }
        AccessibilityNodeInfo node = null;
        String how = type;

        if ("text".equals(type) && root != null) {
            // 注意：findAccessibilityNodeInfosByText 是"包含 + 忽略大小写"的模糊匹配，
            // 直接使用会误命中包含目标文字的其他控件，
            // 所以这里必须再做一次精确等值校验。
            List<AccessibilityNodeInfo> nodes = root.findAccessibilityNodeInfosByText(value);
            if (nodes != null) {
                for (AccessibilityNodeInfo n : nodes) {
                    if (!n.isVisibleToUser()) {
                        continue;
                    }
                    CharSequence t = n.getText();
                    if (t != null && t.toString().trim().equalsIgnoreCase(value.trim())) {
                        node = n;
                        break;
                    }
                }
                if (node == null) {
                    LogBuffer.i("STAGE=CLICK_TEXT_EXACT_MISS value=" + value
                            + " fuzzyCandidates=" + nodes.size());
                }
            }
        } else if ("id".equals(type) && root != null) {
            try {
                List<AccessibilityNodeInfo> nodes =
                        root.findAccessibilityNodeInfosByViewId(sPkg + ":id/" + value);
                if (nodes != null && !nodes.isEmpty()) {
                    node = nodes.get(0);
                }
            } catch (Exception e) {
                LogBuffer.e("STAGE=CLICK_ID_QUERY_ERR id=" + value, e);
            }
        }

        int x;
        int y;
        String bounds = "";
        if (node != null) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            x = r.centerX();
            y = r.centerY();
            bounds = " bounds=" + r.toShortString();
            how = type + "_node";
        } else if (fallbackX >= 0 && fallbackY >= 0) {
            x = fallbackX;
            y = fallbackY;
            how = "coordinate_fallback";
        } else {
            LogBuffer.i("STAGE=CLICK_STEP_SKIP idx=" + index + " by=" + type
                    + " value=" + value + " reason=node_not_found_and_no_fallback");
            executeStep(index + 1);
            return;
        }

        LogBuffer.i("STAGE=CLICK_STEP idx=" + index + " by=" + how
                + " value=" + value + " at=(" + x + "," + y + ")" + bounds);
        dispatchTap(index, x, y);
    }

    private AccessibilityNodeInfo findTargetRoot() {
        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows != null) {
                for (AccessibilityWindowInfo w : windows) {
                    AccessibilityNodeInfo r = w.getRoot();
                    if (r != null && sPkg != null && sPkg.contentEquals(r.getPackageName())) {
                        return r;
                    }
                }
            }
        } catch (Exception e) {
            LogBuffer.e("STAGE=A11Y_GET_WINDOWS_ERR", e);
        }
        return getRootInActiveWindow();
    }

    private void dispatchTap(int index, int x, int y) {
        // 负索引用于选择账号和收起侧栏，不占用用户点击序列的步骤。
        JSONArray job = sSteps;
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
                if (job != sSteps || tapPhase != feishuPhase) {
                    return;
                }
                if (index < 0) {
                    if (feishuPhase == FeishuPhase.TAPPING_ACCOUNT) {
                        // 从账号触摸完成起等待 5 秒，给飞书留出刷新首页的时间，不重置原有切换超时。
                        long tapCompletedMs = SystemClock.uptimeMillis();
                        feishuPhase = FeishuPhase.WAIT_AFTER_TAP;
                        LogBuffer.i("STAGE=FEISHU_ACCOUNT_TAP_COMPLETED phase=" + feishuPhase);
                        h.postAtTime(() -> {
                            if (job != sSteps || feishuPhase != FeishuPhase.WAIT_AFTER_TAP) {
                                return;
                            }
                            // 到期主动读取当前窗口，仍需核实身份变化才允许第二轮点击。
                            feishuPhase = FeishuPhase.VERIFY;
                            LogBuffer.i("STAGE=FEISHU_VERIFY_START elapsedMs=" + (SystemClock.uptimeMillis() - tapCompletedMs));
                            advanceFeishu();
                        }, tapCompletedMs + 5000L);
                        return;
                    }
                    advanceFeishu();
                    return;
                }
                LogBuffer.i("STAGE=CLICK_OK idx=" + index + " at=(" + x + "," + y + ")");
                executeStep(index + 1);
            }

            @Override
            public void onCancelled(GestureDescription gestureDescription) {
                super.onCancelled(gestureDescription);
                if (job != sSteps || tapPhase != feishuPhase) {
                    return;
                }
                LogBuffer.i("STAGE=CLICK_CANCELLED idx=" + index + " phase=" + feishuPhase);
                if (index < 0) {
                    cancelJob();
                    return;
                }
                executeStep(index + 1);
            }
        }, h);
        if (!accepted) {
            LogBuffer.i("STAGE=CLICK_DISPATCH_REJECTED idx=" + index + " phase=" + feishuPhase);
            if (index < 0) {
                cancelJob();
                return;
            }
            executeStep(index + 1);
        }
    }
}
