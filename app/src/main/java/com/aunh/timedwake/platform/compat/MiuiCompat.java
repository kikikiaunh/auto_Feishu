package com.aunh.timedwake.platform.compat;

import android.app.AppOpsManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Process;
import android.provider.Settings;

import com.aunh.timedwake.common.log.LogBuffer;

/**
 * MIUI 专有权限探测。
 *
 * 自启动、应用列表、后台弹出和锁屏显示由独立的 AppOps 项控制。
 * 编号已对照小米 14 Pro（OS4.0.2.0.XNBCNXM）的 AppOpsManager 定义核实。
 * 这里只做查询与引导，不改系统设置。
 */
public final class MiuiCompat {

    /** MIUI「自启动」与后台弹出是两个独立的开关。 */
    private static final int OP_AUTO_START = 10008;
    /** MIUI「读取已安装应用列表」，还需结合实际读取结果判断。 */
    private static final int OP_GET_INSTALLED_APPS = 10022;
    /** MIUI「后台弹出界面」，对应 OP_BACKGROUND_START_ACTIVITY。 */
    private static final int OP_BG_POPUP = 10021;
    /** MIUI「锁屏显示」，对应 OP_SHOW_WHEN_LOCKED。 */
    private static final int OP_SHOW_ON_LOCK = 10020;

    private MiuiCompat() {
    }

    /** 只有明确允许或拒绝才输出确定结论，接口缺失、默认模式和未知值均保留为未知。 */
    private static int mode(Context c, int code) {
        try {
            AppOpsManager am = c.getSystemService(AppOpsManager.class);
            if (am == null) {
                return AppOpsManager.MODE_DEFAULT;
            }
            // 普通查询可能把「仅前台」折算为当前允许，不能据此推断后台能力。
            // 支持原始模式的系统若不开放厂商编号查询，按未知处理。
            String query = Build.VERSION.SDK_INT >= 29 ? "unsafeCheckOpRawNoThrow" : "checkOpNoThrow";
            java.lang.reflect.Method m = AppOpsManager.class.getMethod(query, int.class, int.class, String.class);
            Object result = m.invoke(am, code, Process.myUid(), c.getPackageName());
            return result instanceof Integer ? (Integer) result : AppOpsManager.MODE_DEFAULT;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return AppOpsManager.MODE_DEFAULT;
        }
    }

    public static int autoStartMode(Context c) {
        return mode(c, OP_AUTO_START);
    }

    public static int installedAppsMode(Context c) {
        return mode(c, OP_GET_INSTALLED_APPS);
    }

    public static int popupMode(Context c) {
        return mode(c, OP_BG_POPUP);
    }

    public static int lockDisplayMode(Context c) {
        return mode(c, OP_SHOW_ON_LOCK);
    }

    /** 仅前台可用不满足后台启动要求。首页和权限表都只在明确受限时提示未开启。 */
    public static boolean isBackgroundBlocked(int mode) {
        return mode == AppOpsManager.MODE_IGNORED || mode == AppOpsManager.MODE_ERRORED || mode == AppOpsManager.MODE_FOREGROUND;
    }

    public static boolean isBgPopupBlocked(Context c) {
        return isBackgroundBlocked(popupMode(c));
    }

    public static boolean isShowOnLockBlocked(Context c) {
        return isBackgroundBlocked(lockDisplayMode(c));
    }

    /** Android 14 起核对全屏通知开关，无法查询时不能把它显示为已开启。 */
    public static boolean isFullScreenIntentAllowed(Context c) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 34) {
                android.app.NotificationManager nm =
                        c.getSystemService(android.app.NotificationManager.class);
                return nm != null && nm.canUseFullScreenIntent();
            }
            return true;
        } catch (Throwable t) {
            LogBuffer.e("STAGE=CHECK_FULL_SCREEN_INTENT_FAIL", t);
            return false;
        }
    }

    /** 日志用：一次把两个开关的实际状态取出来。 */
    public static String state(Context c) {
        return "miuiBgPopup=" + (isBgPopupBlocked(c) ? "ignore" : "unknown_or_allowed")
                + " miuiShowOnLock=" + (isShowOnLockBlocked(c) ? "ignore" : "unknown_or_allowed");
    }

    /** 跳 MIUI 的应用权限编辑页，核对应用列表、后台弹出及锁屏显示；失败则退回应用详情。 */
    public static boolean openPermissionEditor(Context c) {
        try {
            Intent i = new Intent("miui.intent.action.APP_PERM_EDITOR")
                    .setClassName("com.miui.securitycenter",
                            "com.miui.permcenter.permissions.PermissionsEditorActivity")
                    .putExtra("extra_pkgname", c.getPackageName())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            return true;
        } catch (Exception ignored) {
            // 非 MIUI 或页面改名
        }
        try {
            c.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + c.getPackageName()))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return true;
        } catch (Exception e) {
            LogBuffer.e("STAGE=OPEN_MIUI_PERM_FAIL", e);
            // 两个入口都不可用时不会收到返回事件，由申请器复查并继续处理其余项目。
            return false;
        }
    }
}
