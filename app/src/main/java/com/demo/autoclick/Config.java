package com.demo.autoclick;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;

/** 配置读写（SharedPreferences），点击序列用 org.json 存字符串，避免引入三方库。 */
public final class Config {

    public static final String PREFS = "demo_cfg";
    public static final String K_TARGET_PKG = "target_pkg";
    public static final String K_TARGET_ACT = "target_act";
    public static final String K_STEPS = "steps";
    public static final String K_LAST_TRIGGER = "last_trigger_at";
    /**
     * 每日定时列表：[{id,h,m,stay,on,rep,skipHoliday,includeMakeup}]。
     * h/m 为 24 小时制；stay 为停留分钟数；
     * rep 为星期位图（bit0=周一 … bit6=周日，127=每天），旧数据缺省按每天处理；
     * skipHoliday=true 表示法定放假日不执行；includeMakeup=true 表示调休上班日照常执行。
     */
    public static final String K_DAILY = "daily_list";
    public static final String K_DEFAULT_STAY = "default_stay";
    /** 节假日数据同步：上次尝试时间 / 结果文案 / 是否成功。 */
    public static final String K_HOLIDAY_SYNC_AT = "holiday_sync_at";
    public static final String K_HOLIDAY_SYNC_RESULT = "holiday_sync_result";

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

    public static JSONArray steps(Context c) {
        String s = sp(c).getString(K_STEPS, "");
        if (s == null || s.isEmpty()) {
            return new JSONArray();
        }
        try {
            return new JSONArray(s);
        } catch (JSONException e) {
            return new JSONArray();
        }
    }

    public static void setStepsJson(Context c, String json) {
        sp(c).edit().putString(K_STEPS, json).apply();
    }

    /** 记录计划触发时刻，用于误差统计（计划 vs 实际）。 */
    public static void setLastTriggerAt(Context c, long at) {
        sp(c).edit().putLong(K_LAST_TRIGGER, at).apply();
    }

    public static long lastTriggerAt(Context c) {
        return sp(c).getLong(K_LAST_TRIGGER, 0L);
    }

    /** 每日定时列表；解析失败时返回空数组，避免旧数据把功能弄崩。 */
    public static JSONArray dailyList(Context c) {
        String s = sp(c).getString(K_DAILY, "");
        if (s == null || s.isEmpty()) {
            return new JSONArray();
        }
        try {
            return new JSONArray(s);
        } catch (JSONException e) {
            return new JSONArray();
        }
    }

    public static void setDailyList(Context c, JSONArray arr) {
        sp(c).edit().putString(K_DAILY, arr.toString()).apply();
    }

    /** 新增时间点时的默认停留分钟数。 */
    public static int defaultStay(Context c) {
        return sp(c).getInt(K_DEFAULT_STAY, 10);
    }

    public static void setDefaultStay(Context c, int minutes) {
        sp(c).edit().putInt(K_DEFAULT_STAY, minutes).apply();
    }

    public static long holidayLastSyncAt(Context c) {
        return sp(c).getLong(K_HOLIDAY_SYNC_AT, 0L);
    }

    public static String holidayLastSyncResult(Context c) {
        return sp(c).getString(K_HOLIDAY_SYNC_RESULT, "");
    }

    public static void setHolidaySyncState(Context c, String result, long at) {
        sp(c).edit()
                .putLong(K_HOLIDAY_SYNC_AT, at)
                .putString(K_HOLIDAY_SYNC_RESULT, result == null ? "" : result)
                .apply();
    }
}
