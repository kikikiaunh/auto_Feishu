package com.demo.autoclick;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;

import com.demo.autoclick.application.task.TaskExecutor;
import com.demo.autoclick.common.log.LogBuffer;
import com.demo.autoclick.platform.accessibility.WindowAccess;

/** 保持系统登记的服务名，向执行器转发窗口和生命周期事件。 */
public class ClickAccessibilityService extends AccessibilityService {

    private static ClickAccessibilityService INSTANCE;
    private WindowAccess access;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        INSTANCE = this;
        access = new WindowAccess(this);
        TaskExecutor.connect(access);
        LogBuffer.i("STAGE=A11Y_CONNECTED");
    }

    @Override
    public void onDestroy() {
        TaskExecutor.disconnect(access);
        INSTANCE = null;
        LogBuffer.i("STAGE=A11Y_DISCONNECTED");
        super.onDestroy();
    }

    @Override
    public void onInterrupt() {
        TaskExecutor.interrupt();
        LogBuffer.i("STAGE=A11Y_INTERRUPTED");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        int type = event.getEventType();
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            return;
        }
        TaskExecutor.onWindowChanged(event.getPackageName());
    }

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
}
