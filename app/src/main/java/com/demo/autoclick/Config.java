package com.demo.autoclick;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** 配置读写（SharedPreferences），点击序列用 org.json 存字符串，避免引入三方库。 */
public final class Config {

    public static final String PREFS = "demo_cfg";
    public static final String K_DELAY = "delay_sec";
    public static final String K_MODE = "alarm_mode";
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
    public static final String K_HOLIDAY_SYNC_OK = "holiday_sync_ok";

    public static final int MODE_ALARM_CLOCK = 0;
    public static final int MODE_EXACT_IDLE = 1;

    public static final String DEFAULT_PKG = "com.demo.autoclick";
    public static final String DEFAULT_ACT = "com.demo.autoclick.TargetActivity";

    private Config() {
    }

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static int delaySeconds(Context c) {
        return sp(c).getInt(K_DELAY, 20);
    }

    public static void setDelaySeconds(Context c, int v) {
        sp(c).edit().putInt(K_DELAY, v).apply();
    }

    public static int alarmMode(Context c) {
        return sp(c).getInt(K_MODE, MODE_ALARM_CLOCK);
    }

    public static void setAlarmMode(Context c, int v) {
        sp(c).edit().putInt(K_MODE, v).apply();
    }

    public static String targetPackage(Context c) {
        return sp(c).getString(K_TARGET_PKG, DEFAULT_PKG);
    }

    public static String targetActivity(Context c) {
        return sp(c).getString(K_TARGET_ACT, DEFAULT_ACT);
    }

    public static void setTarget(Context c, String pkg, String act) {
        sp(c).edit().putString(K_TARGET_PKG, pkg).putString(K_TARGET_ACT, act).apply();
    }

    public static JSONArray steps(Context c) {
        String s = sp(c).getString(K_STEPS, "");
        if (s == null || s.isEmpty()) {
            return defaultSteps();
        }
        try {
            return new JSONArray(s);
        } catch (JSONException e) {
            return defaultSteps();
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

    public static boolean holidayLastSyncOk(Context c) {
        return sp(c).getBoolean(K_HOLIDAY_SYNC_OK, false);
    }

    public static String holidayLastSyncResult(Context c) {
        return sp(c).getString(K_HOLIDAY_SYNC_RESULT, "");
    }

    public static void setHolidaySyncState(Context c, boolean ok, String result, long at) {
        sp(c).edit()
                .putLong(K_HOLIDAY_SYNC_AT, at)
                .putBoolean(K_HOLIDAY_SYNC_OK, ok)
                .putString(K_HOLIDAY_SYNC_RESULT, result == null ? "" : result)
                .apply();
    }

    /** 默认一条：在靶子页面点击文本为 TARGET 的按钮，点击前等 2 秒。 */
    public static JSONArray defaultSteps() {
        JSONArray a = new JSONArray();
        try {
            a.put(new JSONObject().put("type", "text").put("value", "TARGET").put("wait", 2000));
        } catch (JSONException ignored) {
        }
        return a;
    }
}
