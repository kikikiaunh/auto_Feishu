package com.aunh.timedwake;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.Intent;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;

import com.aunh.timedwake.application.task.TaskExecutor;
import com.aunh.timedwake.application.task.TaskHealthChecker;
import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.platform.accessibility.WindowAccess;

import java.util.HashSet;
import java.util.Set;

/** 保持系统登记的服务名，向执行器转发窗口和生命周期事件。 */
public class ClickAccessibilityService extends AccessibilityService {

    private static ClickAccessibilityService INSTANCE;
    private WindowAccess access;
    // 仅在首页可见时订阅，服务连接与解除绑定都在主线程通知界面重新读取系统状态。
    private static final Set<Runnable> listeners = new HashSet<>();

    public static void addConnectionListener(Runnable listener) {
        listeners.add(listener);
    }

    public static void removeConnectionListener(Runnable listener) {
        listeners.remove(listener);
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        INSTANCE = this;
        access = new WindowAccess(this);
        TaskExecutor.connect(access);
        listeners.forEach(Runnable::run);
        TaskHealthChecker.check(this, false);
        LogBuffer.i("STAGE=A11Y_CONNECTED");
    }

    @Override
    public boolean onUnbind(Intent intent) {
        // 解绑早于销毁，不能继续使用已经失效的窗口连接。
        TaskExecutor.disconnect(access);
        access = null;
        listeners.forEach(Runnable::run);
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        TaskExecutor.disconnect(access);
        if (INSTANCE == this) {
            INSTANCE = null;
            listeners.forEach(Runnable::run);
        }
        LogBuffer.i("STAGE=A11Y_DISCONNECTED");
        super.onDestroy();
    }

    @Override
    public void onInterrupt() {
        if (INSTANCE == this) {
            TaskExecutor.interrupt();
        }
        LogBuffer.i("STAGE=A11Y_INTERRUPTED");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (INSTANCE != this || access == null) {
            return;
        }
        int type = event.getEventType();
        // 窗口集合变化可能没有包名，也可能来自刚消失的弹窗。由执行器重新检查实际焦点。
        if (type == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            TaskExecutor.onWindowChanged(null);
            return;
        }
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && type != AccessibilityEvent.TYPE_VIEW_SCROLLED
                && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            return;
        }
        TaskExecutor.onWindowChanged(event.getPackageName());
    }

    /**
     * 每日任务停留结束后的退出动作：优先 GLOBAL_ACTION_LOCK_SCREEN（退出并熄屏），
     * 低版本或失败时退化为 GLOBAL_ACTION_HOME。全程只用无障碍全局动作，不需要 force-stop 之类的系统权限。
     */
    public static void performAutoExit() {
        ClickAccessibilityService svc = INSTANCE;
        if (svc == null || svc.access == null) {
            LogBuffer.i("STAGE=AUTO_EXIT_FAIL reason=ACCESSIBILITY_NOT_ENABLED");
            return;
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
        }
    }

    public static boolean isConnected() {
        return INSTANCE != null && INSTANCE.access != null;
    }

    public static boolean isEnabled(Context c) {
        String enabled = Settings.Secure.getString(c.getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (enabled == null) {
            return false;
        }
        // 系统里存的是"短类名"形式（com.aunh.timedwake/.ClickAccessibilityService），
        // 只比对全名会把已开启的服务误判成未开启，所以两种写法都要认
        String full = c.getPackageName() + "/" + ClickAccessibilityService.class.getName();
        String shortForm = c.getPackageName() + "/." + ClickAccessibilityService.class.getSimpleName();
        for (String component : enabled.split(":")) {
            if (component.equals(full) || component.equals(shortForm)) {
                return true;
            }
        }
        return false;
    }
}
