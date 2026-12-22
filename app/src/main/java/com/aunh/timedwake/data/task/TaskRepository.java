package com.aunh.timedwake.data.task;

import android.content.Context;
import android.content.SharedPreferences;

import com.aunh.timedwake.data.config.Config;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

/** 统一读写原有每日任务列表，保持文件名、字段和任务 ID 不变。 */
public final class TaskRepository {
    private TaskRepository() {
    }

    /**
     * 每日定时列表：[{id,h,m,stay,delayMinutes,on,rep,skipHoliday,includeMakeup,punchType}]。
     * h/m 为 24 小时制，stay 为完成后停留分钟数（0 至 120，0 表示立即交接）；
     * rep 为星期位图（bit0=周一 … bit6=周日，127=每天），旧数据缺省按每天处理；
     * skipHoliday=true 表示法定放假日不执行；includeMakeup=true 表示调休上班日照常执行。
     */
    public static final String K_DAILY = "daily_list";

    /** 缺少延迟设置的旧任务沿用五分钟。只在读取配置时处理无效值。 */
    public static int delayMinutes(JSONObject item) {
        int minutes = item == null ? 5 : item.optInt("delayMinutes", 5);
        return minutes >= 1 && minutes <= 60 ? minutes : 5;
    }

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

    /** 未设置时返回空数组，损坏时返回 null。读取失败不能当作已删除全部任务。 */
    public static JSONArray dailyList(Context c) {
        try {
            String s = c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).getString(K_DAILY, "");
            if (s == null || s.isEmpty()) {
                return new JSONArray();
            }
            JSONTokener input = new JSONTokener(s);
            JSONArray tasks = new JSONArray(input);
            if (input.nextClean() != 0) {
                return null;
            }
            // 不允许编辑时静默丢弃无法识别的行，保留原始内容供后续恢复。
            for (int i = 0; i < tasks.length(); i++) {
                tasks.getJSONObject(i).getLong("id");
            }
            return tasks;
        } catch (JSONException | ClassCastException e) {
            return null;
        }
    }

    private static boolean setDailyList(Context c, JSONArray arr, long id, boolean keepPlan, boolean clearConsumed) {
        SharedPreferences prefs = c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE);
        // 列表与旧轮次一起提交。失败时还原内存中的受影响字段，不更改闹钟和等待队列。
        SharedPreferences.Editor rollback = prefs.edit().putString(K_DAILY, prefs.getString(K_DAILY, null))
                .putString("run:" + id, prefs.getString("run:" + id, null));
        if (prefs.contains("planned:" + id)) {
            rollback.putLong("planned:" + id, plannedAt(c, id));
        }
        SharedPreferences.Editor edit = prefs.edit().putString(K_DAILY, arr.toString()).remove("run:" + id);
        if (!keepPlan) {
            edit.remove("planned:" + id);
        }
        if (clearConsumed) {
            if (prefs.contains("consumed:" + id)) {
                rollback.putLong("consumed:" + id, consumedAt(c, id));
            }
            edit.remove("consumed:" + id);
        }
        if (edit.commit()) {
            return true;
        }
        rollback.apply();
        return false;
    }

    /** 下一次计划独立于最近一轮的执行记录，续排不会覆盖本轮状态。 */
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

    public static long consumedAt(Context c, long id) {
        return c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).getLong("consumed:" + id, -1L);
    }

    public static JSONObject find(JSONArray arr, long id) {
        if (arr == null) {
            return null;
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o.optLong("id") == id) {
                return o;
            }
        }
        return null;
    }

    /** 只替换首个同 ID 任务，移除该 ID 的其余重复项。 */
    public static boolean save(Context c, JSONObject item) {
        long id = item.optLong("id");
        JSONArray old = dailyList(c);
        if (old == null) {
            return false;
        }
        JSONArray out = new JSONArray();
        boolean replaced = false;
        boolean keepPlan = false;
        boolean clearConsumed = false;
        for (int i = 0; i < old.length(); i++) {
            JSONObject o = old.optJSONObject(i);
            if (o.optLong("id") == id) {
                if (!replaced) {
                    boolean timeChanged = o.optInt("h") != item.optInt("h") || o.optInt("m") != item.optInt("m");
                    boolean random = Config.dailyRandomMinutes(c) > 0;
                    // 只改停留、延迟等设置时保留原抽取结果，日期是否仍匹配由排程时判断。
                    keepPlan = random && !timeChanged && o.optBoolean("on", true) && item.optBoolean("on", true)
                            && plannedAt(c, id) > System.currentTimeMillis();
                    // 固定模式下显式改钟点仍可安排今天的新时间。单独切换范围、启停任务不重置消费日期。
                    clearConsumed = !random && timeChanged;
                    out.put(item);
                    replaced = true;
                }
            } else {
                out.put(o);
            }
        }
        if (!replaced) {
            out.put(item);
        }
        return setDailyList(c, out, id, keepPlan, clearConsumed);
    }

    public static boolean delete(Context c, long id) {
        JSONArray old = dailyList(c);
        if (old == null) {
            return false;
        }
        JSONArray out = new JSONArray();
        for (int i = 0; i < old.length(); i++) {
            JSONObject o = old.optJSONObject(i);
            if (o.optLong("id") != id) {
                out.put(o);
            }
        }
        return setDailyList(c, out, id, false, true);
    }
}
