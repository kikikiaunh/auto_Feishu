package com.aunh.timedwake.data.task;

import android.content.Context;
import android.content.SharedPreferences;

import com.aunh.timedwake.data.config.Config;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.util.Calendar;
import java.util.TimeZone;

/** 统一读写每日任务列表，沿用原存储位置和任务 ID。 */
public final class TaskRepository {
    private TaskRepository() {
    }

    /**
     * 每日定时列表：[{id,h,m,stay,delayMinutes,on,rep,punchType}]。
     * h/m 为 24 小时制，stay 为完成后停留分钟数（0 至 120，0 表示立即交接）；
     * rep 为星期位图（bit0=周一 … bit6=周日，127=每天），旧数据缺省按每天处理。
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
            SharedPreferences prefs = c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE);
            String s = prefs.getString(K_DAILY, "");
            if (s == null || s.isEmpty()) {
                return new JSONArray();
            }
            JSONTokener input = new JSONTokener(s);
            JSONArray tasks = new JSONArray(input);
            if (input.nextClean() != 0) {
                return null;
            }
            // 升级时只移除旧日期开关，保留原星期、任务 ID 和其他字段。
            boolean migrated = false;
            for (int i = 0; i < tasks.length(); i++) {
                JSONObject task = tasks.getJSONObject(i);
                task.getLong("id");
                if (task.has("skipHoliday") || task.has("includeMakeup")) {
                    task.remove("skipHoliday");
                    task.remove("includeMakeup");
                    migrated = true;
                }
            }
            // 全部行通过原有校验后才回写列表，不经过会清除本轮执行记录的单任务保存路径。
            if (migrated) {
                prefs.edit().putString(K_DAILY, tasks.toString()).apply();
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
        SharedPreferences.Editor edit = prefs.edit().putString(K_DAILY, arr.toString()).remove("run:" + id);
        if (!keepPlan) {
            clearPlan(prefs, id, edit, rollback);
        }
        if (clearConsumed) {
            backupConsumed(prefs, id, rollback);
            edit.remove("consumed:" + id).remove("consumedDay:" + id);
        }
        if (edit.commit()) {
            return true;
        }
        rollback.apply();
        return false;
    }

    /** 保存日历上的年月日，不让时区变动重新解释原计划属于哪一天。 */
    public static int dayKey(Calendar day) {
        return day.get(Calendar.YEAR) * 10000 + (day.get(Calendar.MONTH) + 1) * 100 + day.get(Calendar.DAY_OF_MONTH);
    }

    static int dayKey(long at) {
        Calendar day = Calendar.getInstance();
        day.setTimeInMillis(at);
        return dayKey(day);
    }

    /** 下一次计划独立于最近一轮的执行记录，续排不会覆盖本轮状态。 */
    public static void setPlan(Context c, long id, long at) {
        c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).edit()
                .putLong("planned:" + id, at).putInt("plannedDay:" + id, dayKey(at)).apply();
    }

    public static void clearPlan(Context c, long id) {
        c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).edit()
                .remove("planned:" + id).remove("plannedDay:" + id).apply();
    }

    /** 随列表、范围或消费记录一起撤销计划；失败时还原登记值和原日期，兼容旧记录没有日期的情况。 */
    public static void clearPlan(SharedPreferences prefs, long id, SharedPreferences.Editor edit, SharedPreferences.Editor rollback) {
        if (prefs.contains("planned:" + id)) {
            rollback.putLong("planned:" + id, prefs.getLong("planned:" + id, -1L));
        }
        if (prefs.contains("plannedDay:" + id)) {
            rollback.putInt("plannedDay:" + id, prefs.getInt("plannedDay:" + id, 0));
        }
        edit.remove("planned:" + id).remove("plannedDay:" + id);
    }

    /** 先核对当前登记时间，迟到的旧广播不得重排或覆盖新计划。 */
    public static long plannedAt(Context c, long id) {
        return c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).getLong("planned:" + id, -1L);
    }

    /** 还原登记时的本地年月日。只有未保存计划日的旧闹钟才按原时间戳和本机时区推算。 */
    public static Calendar plannedDay(Context c, long id, long at) {
        int key = c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).getInt("plannedDay:" + id, 0);
        if (key == 0) {
            Calendar day = Calendar.getInstance();
            day.setTimeInMillis(at);
            return day;
        }
        // 已有日期只用于核对星期和记录消费日，用固定时区还原，避免设备换时区后重新解释闹钟时刻。
        Calendar day = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        day.clear();
        day.set(key / 10000, key / 100 % 100 - 1, key % 100);
        return day;
    }

    public static long consumedAt(Context c, long id) {
        return c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).getLong("consumed:" + id, -1L);
    }

    /** 消费和清除记录共用回滚规则，首次写入失败时不能留下虚假的已消费日期。 */
    static void backupConsumed(SharedPreferences prefs, long id, SharedPreferences.Editor rollback) {
        if (prefs.contains("consumed:" + id)) {
            rollback.putLong("consumed:" + id, prefs.getLong("consumed:" + id, -1L));
        } else {
            rollback.remove("consumed:" + id);
        }
        if (prefs.contains("consumedDay:" + id)) {
            rollback.putInt("consumedDay:" + id, prefs.getInt("consumedDay:" + id, 0));
        } else {
            rollback.remove("consumedDay:" + id);
        }
    }

    /** 旧版只有计划毫秒值，无法还原历史时区，沿用本地日期推算。 */
    public static int consumedDay(Context c, long id) {
        SharedPreferences prefs = c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE);
        int day = prefs.getInt("consumedDay:" + id, 0);
        if (day != 0) {
            return day;
        }
        long at = consumedAt(c, id);
        return at > 0 ? dayKey(at) : 0;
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
