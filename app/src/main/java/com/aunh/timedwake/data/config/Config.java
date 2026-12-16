package com.aunh.timedwake.data.config;

import android.content.Context;
import android.content.SharedPreferences;

/** 目标应用、功能开关及同步时间，沿用原有 SharedPreferences 键。 */
public final class Config {

    public static final String PREFS = "demo_cfg";
    public static final String DEFAULT_TARGET_PKG = "com.ss.android.lark";
    public static final String K_TARGET_PKG = "target_pkg";
    public static final String K_TARGET_ACT = "target_act";
    // 旧版 feishu_attendance 只允许打开页面，不能作为自动打卡授权。
    public static final String K_FEISHU_PUNCH = "feishu_punch";
    public static final String K_FEISHU_SWITCH = "feishu_switch";
    public static final String K_FEISHU_ACCOUNT = "feishu_account";
    public static final String K_DEFAULT_STAY = "default_stay";
    /** 上次尝试同步节假日数据的时间，用于判断启动时是否需要补同步。 */
    public static final String K_HOLIDAY_SYNC_AT = "holiday_sync_at";

    private Config() {
    }

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static String targetPackage(Context c) {
        // 首次使用和旧版误选自身时默认打开飞书，保留用户手动选择的其他应用。
        String pkg = sp(c).getString(K_TARGET_PKG, "");
        if (pkg.isEmpty() || c.getPackageName().equals(pkg)) {
            return DEFAULT_TARGET_PKG;
        }
        return pkg;
    }

    public static String targetActivity(Context c) {
        // 默认目标走飞书的桌面入口，不能带入旧配置中其他包的 Activity。
        String pkg = sp(c).getString(K_TARGET_PKG, "");
        if (pkg.isEmpty() || c.getPackageName().equals(pkg)) {
            return "";
        }
        return sp(c).getString(K_TARGET_ACT, "");
    }

    public static void setTarget(Context c, String pkg, String act) {
        SharedPreferences.Editor edit = sp(c).edit().putString(K_TARGET_PKG, pkg).putString(K_TARGET_ACT, act);
        if (!pkg.equals(targetPackage(c)) || !act.equals(targetActivity(c))) {
            edit.putLong("action_revision", actionRevision(c) + 1);
        }
        edit.apply();
    }

    /** 只记录配置代次，恢复时无需复制账号名。变更后旧任务不得在新配置下补做。 */
    public static long actionRevision(Context c) {
        return sp(c).getLong("action_revision", 0L);
    }

    public static boolean feishuPunchEnabled(Context c) {
        return sp(c).getBoolean(K_FEISHU_PUNCH, false);
    }

    public static void setFeishuPunch(Context c, boolean enabled) {
        if (enabled != feishuPunchEnabled(c)) {
            sp(c).edit().putBoolean(K_FEISHU_PUNCH, enabled).putLong("action_revision", actionRevision(c) + 1).apply();
        }
    }

    public static boolean feishuSwitchEnabled(Context c) {
        return sp(c).getBoolean(K_FEISHU_SWITCH, false);
    }

    /** 空名称按侧栏顺序选下一项，名称不作为身份的唯一标识。 */
    public static String feishuAccount(Context c) {
        return sp(c).getString(K_FEISHU_ACCOUNT, "");
    }

    public static void setFeishuSwitch(Context c, boolean enabled, String account) {
        if (enabled != feishuSwitchEnabled(c) || !account.equals(feishuAccount(c))) {
            sp(c).edit().putBoolean(K_FEISHU_SWITCH, enabled).putString(K_FEISHU_ACCOUNT, account)
                    .putLong("action_revision", actionRevision(c) + 1).apply();
        }
    }

    /** 新增时间点时的默认停留分钟数。 */
    public static int defaultStay(Context c) {
        return sp(c).getInt(K_DEFAULT_STAY, 10);
    }

    public static long holidayLastSyncAt(Context c) {
        return sp(c).getLong(K_HOLIDAY_SYNC_AT, 0L);
    }

    public static void setHolidayLastSyncAt(Context c, long at) {
        sp(c).edit().putLong(K_HOLIDAY_SYNC_AT, at).apply();
    }
}
