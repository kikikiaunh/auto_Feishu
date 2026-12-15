package com.demo.autoclick.data.config;

import android.content.Context;
import android.content.SharedPreferences;

/** 目标应用、功能开关及同步时间，沿用原有 SharedPreferences 键。 */
public final class Config {

    public static final String PREFS = "demo_cfg";
    public static final String K_TARGET_PKG = "target_pkg";
    public static final String K_TARGET_ACT = "target_act";
    // 旧版 feishu_attendance 只允许打开页面，不能作为自动打卡授权。
    public static final String K_FEISHU_PUNCH = "feishu_punch";
    public static final String K_FEISHU_SWITCH = "feishu_switch";
    public static final String K_FEISHU_ACCOUNT = "feishu_account";
    public static final String K_LAST_TRIGGER = "last_trigger_at";
    public static final String K_DEFAULT_STAY = "default_stay";
    /** 上次尝试同步节假日数据的时间，用于判断启动时是否需要补同步。 */
    public static final String K_HOLIDAY_SYNC_AT = "holiday_sync_at";

    private Config() {
    }

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static String targetPackage(Context c) {
        // 旧版曾把本应用设为默认目标。覆盖安装时将其视为未选择，保留已保存的外部目标。
        String pkg = sp(c).getString(K_TARGET_PKG, "");
        return c.getPackageName().equals(pkg) ? "" : pkg;
    }

    public static String targetActivity(Context c) {
        if (targetPackage(c).isEmpty()) {
            return "";
        }
        return sp(c).getString(K_TARGET_ACT, "");
    }

    public static void setTarget(Context c, String pkg, String act) {
        sp(c).edit().putString(K_TARGET_PKG, pkg).putString(K_TARGET_ACT, act).apply();
    }

    public static boolean feishuPunchEnabled(Context c) {
        return sp(c).getBoolean(K_FEISHU_PUNCH, false);
    }

    public static void setFeishuPunch(Context c, boolean enabled) {
        sp(c).edit().putBoolean(K_FEISHU_PUNCH, enabled).apply();
    }

    public static boolean feishuSwitchEnabled(Context c) {
        return sp(c).getBoolean(K_FEISHU_SWITCH, false);
    }

    /** 空名称按侧栏顺序选下一项，名称不作为身份的唯一标识。 */
    public static String feishuAccount(Context c) {
        return sp(c).getString(K_FEISHU_ACCOUNT, "");
    }

    public static void setFeishuSwitch(Context c, boolean enabled, String account) {
        sp(c).edit().putBoolean(K_FEISHU_SWITCH, enabled).putString(K_FEISHU_ACCOUNT, account).apply();
    }

    /** 记录计划触发时刻，用于误差统计（计划 vs 实际）。 */
    public static void setLastTriggerAt(Context c, long at) {
        sp(c).edit().putLong(K_LAST_TRIGGER, at).apply();
    }

    public static long lastTriggerAt(Context c) {
        return sp(c).getLong(K_LAST_TRIGGER, 0L);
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
