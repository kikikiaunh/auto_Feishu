package com.demo.autoclick.data.task;

import android.content.Context;
import android.content.SharedPreferences;

import com.demo.autoclick.data.config.Config;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** 统一读写原有每日任务列表，保持文件名、字段和任务 ID 不变。 */
public final class TaskRepository {
    private TaskRepository() {
    }

    /**
     * 每日定时列表：[{id,h,m,stay,on,rep,skipHoliday,includeMakeup,punchType}]。
     * h/m 为 24 小时制；stay 为停留分钟数；
     * rep 为星期位图（bit0=周一 … bit6=周日，127=每天），旧数据缺省按每天处理；
     * skipHoliday=true 表示法定放假日不执行；includeMakeup=true 表示调休上班日照常执行。
     */
    public static final String K_DAILY = "daily_list";

    public enum PunchType {
        NONE, CLOCK_IN, CLOCK_OUT
    }

    /** 只接受任务中明确保存的班次，旧任务和未知值都不触发打卡。 */
    public static PunchType punchType(JSONObject item) {
        String type = item == null ? "" : item.optString("punchType", "");
        if (PunchType.CLOCK_IN.name().equals(type)) {
            return PunchType.CLOCK_IN;
        }
        if (PunchType.CLOCK_OUT.name().equals(type)) {
            return PunchType.CLOCK_OUT;
        }
        return PunchType.NONE;
    }

    /** 每日定时列表；解析失败时返回空数组，避免旧数据把功能弄崩。 */
    public static JSONArray dailyList(Context c) {
        String s = c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).getString(K_DAILY, "");
        if (s == null || s.isEmpty()) {
            return new JSONArray();
        }
        try {
            return new JSONArray(s);
        } catch (JSONException e) {
            return new JSONArray();
        }
    }

    private static void setDailyList(Context c, JSONArray arr) {
        c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).edit().putString(K_DAILY, arr.toString()).apply();
    }

    /** 每个 ID 仅保留下一次计划和最近一次消费时间，不持久化等待队列。 */
    public static void setPlan(Context c, long id, long at) {
        c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).edit().putLong("planned:" + id, at).apply();
    }

    public static void clearPlan(Context c, long id) {
        c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).edit().remove("planned:" + id).apply();
    }

    /** 先核对当前登记时间，迟到的旧广播不得重排或覆盖新计划。 */
    public static long plannedAt(Context c, long id) {
        return c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).getLong("planned:" + id, -1L);
    }

    /** 主线程串行消费。时间回拨可能再次排到已处理的时刻，这次只续排，不重复执行。 */
    public static boolean consumePlan(Context c, long id, long at) {
        SharedPreferences prefs = c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE);
        boolean first = prefs.getLong("consumed:" + id, -1L) != at;
        prefs.edit().remove("planned:" + id).putLong("consumed:" + id, at).apply();
        return first;
    }

    public static JSONObject find(Context c, long id) {
        JSONArray arr = TaskRepository.dailyList(c);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && o.optLong("id") == id) {
                return o;
            }
        }
        return null;
    }

    /** 用 id 覆盖或追加一条，保证列表里不会出现重复 id。 */
    public static void save(Context c, JSONObject item) {
        long id = item.optLong("id");
        JSONArray old = dailyList(c);
        JSONArray out = new JSONArray();
        boolean replaced = false;
        for (int i = 0; i < old.length(); i++) {
            JSONObject o = old.optJSONObject(i);
            if (o == null) {
                continue;
            }
            if (o.optLong("id") == id) {
                out.put(item);
                replaced = true;
            } else {
                out.put(o);
            }
        }
        if (!replaced) {
            out.put(item);
        }
        setDailyList(c, out);
    }

    public static void delete(Context c, long id) {
        c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).edit().remove("consumed:" + id).remove("planned:" + id).apply();
        JSONArray old = dailyList(c);
        JSONArray out = new JSONArray();
        for (int i = 0; i < old.length(); i++) {
            JSONObject o = old.optJSONObject(i);
            if (o != null && o.optLong("id") != id) {
                out.put(o);
            }
        }
        setDailyList(c, out);
    }
}
