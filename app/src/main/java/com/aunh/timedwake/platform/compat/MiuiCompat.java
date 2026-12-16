package com.aunh.timedwake.platform.compat;

import android.app.AppOpsManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Process;
import android.provider.Settings;

import com.aunh.timedwake.common.log.LogBuffer;

/**
 * MIUI 专有权限探测。
 *
 * 实测（见 实测结论.md 第七节）：MIUI 在标准的 Android "后台启动 Activity" 限制之外，
 * 还额外看两个自有 appops：
 *  - 10020「后台弹出界面」：ignore 时，即使设备已解锁、已点亮，中介页也起不来；
 *  - 10021「锁屏显示」：ignore 时，锁屏上无法显示中介页。
 * 这两个开关会被 MIUI 在重启 / 长时间未使用后重置为 ignore，是"插电行、拔电不行"的真实原因。
 * 这里只做查询与引导，不改系统设置。
 */
public final class MiuiCompat {

    /** MIUI「后台弹出界面」。 */
    private static final int OP_BG_POPUP = 10020;
    /** MIUI「锁屏显示」。 */
    private static final int OP_SHOW_ON_LOCK = 10021;

    private MiuiCompat() {
    }

    /** 返回 true 表示该 op 被显式拒绝（ignore）。查询失败（非 MIUI/接口变更）时按"通过"处理，避免误报。 */
    private static boolean isIgnored(Context c, int code) {
        try {
            AppOpsManager am = c.getSystemService(AppOpsManager.class);
            if (am == null) {
                return false;
            }
            java.lang.reflect.Method m = AppOpsManager.class.getMethod(
                    "checkOpNoThrow", int.class, int.class, String.class);
            Object r = m.invoke(am, code, Process.myUid(), c.getPackageName());
            return r instanceof Integer && (Integer) r == AppOpsManager.MODE_IGNORED;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isBgPopupBlocked(Context c) {
        return isIgnored(c, OP_BG_POPUP);
    }

    public static boolean isShowOnLockBlocked(Context c) {
        return isIgnored(c, OP_SHOW_ON_LOCK);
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

    /** 跳 MIUI 的应用权限编辑页（后台弹出界面 / 锁屏显示都在这一页）；失败则退回应用详情。 */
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
            // 两个入口都不可用时不会收到返回事件，首页需直接汇总本轮结果。
            return false;
        }
    }
}
