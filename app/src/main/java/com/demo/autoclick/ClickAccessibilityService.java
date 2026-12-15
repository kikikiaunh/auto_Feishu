package com.demo.autoclick;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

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

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        INSTANCE = this;
        LogBuffer.i("STAGE=A11Y_CONNECTED");
    }

    @Override
    public void onDestroy() {
        INSTANCE = null;
        LogBuffer.i("STAGE=A11Y_DISCONNECTED");
        super.onDestroy();
    }

    @Override
    public void onInterrupt() {
        LogBuffer.i("STAGE=A11Y_INTERRUPTED");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (sSteps == null || sStarted) {
            return;
        }
        int type = event.getEventType();
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            return;
        }
        CharSequence pkg = event.getPackageName();
        if (pkg != null && sPkg != null && sPkg.contentEquals(pkg)) {
            startSequence();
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

    public static void beginJob(JSONArray steps, String pkg) {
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
        // 兜底：有些应用/系统不抛 windowState 事件，主动查一次当前窗口
        svc.h.postDelayed(svc::fallbackCheckWindow, 1800);
        svc.h.postDelayed(svc::checkDeadline, 20000);
    }

    // ---------------- 内部流程 ----------------

    private void fallbackCheckWindow() {
        if (sSteps == null || sStarted) {
            return;
        }
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null && sPkg != null && sPkg.contentEquals(root.getPackageName())) {
            LogBuffer.i("STAGE=TARGET_WINDOW_DETECTED_BY_POLL");
            startSequence();
        }
    }

    private void checkDeadline() {
        if (sSteps != null && !sStarted) {
            LogBuffer.i("STAGE=CLICK_FAILED reason=TARGET_WINDOW_NOT_SEEN within=20s pkg=" + sPkg);
            sSteps = null;
        }
    }

    private void startSequence() {
        if (sSteps == null || sStarted) {
            return;
        }
        sStarted = true;
        LogBuffer.i("STAGE=TARGET_WINDOW_SEEN pkg=" + sPkg);
        executeStep(0);
    }

    private void executeStep(int index) {
        JSONArray steps = sSteps;
        if (steps == null) {
            return;
        }
        if (index >= steps.length()) {
            LogBuffer.i("STAGE=CLICK_SEQUENCE_DONE total=" + steps.length());
            sSteps = null;
            sFinished = true;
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

        AccessibilityNodeInfo root = findTargetRoot();
        AccessibilityNodeInfo node = null;
        String how = type;

        if ("text".equals(type) && root != null) {
            // 注意：findAccessibilityNodeInfosByText 是"包含 + 忽略大小写"的模糊匹配，
            // 直接用会把 "com.demo.autoclick.TargetActivity" 这类输入框文本也命中，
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
        Path path = new Path();
        path.moveTo(x, y);
        GestureDescription.Builder builder = new GestureDescription.Builder();
        builder.addStroke(new GestureDescription.StrokeDescription(path, 0, 80));
        boolean accepted = dispatchGesture(builder.build(), new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gestureDescription) {
                super.onCompleted(gestureDescription);
                LogBuffer.i("STAGE=CLICK_OK idx=" + index + " at=(" + x + "," + y + ")");
                executeStep(index + 1);
            }

            @Override
            public void onCancelled(GestureDescription gestureDescription) {
                super.onCancelled(gestureDescription);
                LogBuffer.i("STAGE=CLICK_CANCELLED idx=" + index);
                executeStep(index + 1);
            }
        }, h);
        if (!accepted) {
            LogBuffer.i("STAGE=CLICK_DISPATCH_REJECTED idx=" + index);
            executeStep(index + 1);
        }
    }
}
