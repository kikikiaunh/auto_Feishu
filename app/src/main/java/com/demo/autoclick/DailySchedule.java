package com.demo.autoclick;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 每日定时任务：同一批配置既用于「排下一次闹钟」，也用于「响铃后自动往后排」。
 *
 * 数据存在 Config.dailyList：[{id,h,m,stay,on,rep,skipHoliday,includeMakeup}]
 *  - h/m：24 小时制，本机时区；
 *  - stay：本次唤醒后停留分钟数，到点用无障碍 GLOBAL_ACTION_LOCK_SCREEN 退出并熄屏；
 *  - on：是否启用；
 *  - rep：星期位图，bit0=周一 … bit6=周日（127=每天）；
 *  - skipHoliday：法定放假日（isOffDay=true）不执行；
 *  - includeMakeup：调休上班日（isOffDay=false）即使当天星期没勾也执行。
 *
 * 判定顺序：
 * 1) 先算星期规则（rep）；
 * 2) 查本地节假日数据：放假日 + skipHoliday → 不执行；调休日 + includeMakeup → 执行；
 * 3) 该年没有节假日数据 → 只按星期规则执行（降级，不静默失效）。
 * 这里不会发起任何网络请求，网络状态不影响任务是否执行。
 */
public final class DailySchedule {

    public static final int REP_ALL = 0b1111111;      // 每天
    public static final int REP_WEEKDAY = 0b0011111;  // 周一至周五
    public static final int REP_WEEKEND = 0b1100000;  // 周六、周日
    public static final int REP_NONE = 0;

    public static final int PRESET_DAILY = 0;
    public static final int PRESET_WEEKDAY = 1;
    public static final int PRESET_WEEKEND = 2;
    public static final int PRESET_CUSTOM = 3;

    /** 最多向后找 400 天：覆盖闰年 + 跨年，再多就视为「规则永远不触发」。 */
    private static final int MAX_LOOKAHEAD_DAYS = 400;

    private static final String[] DAY_NAMES = {"周一", "周二", "周三", "周四", "周五", "周六", "周日"};

    private DailySchedule() {
    }

    // ---------------- 规则字段 ----------------

    public static int rep(JSONObject item) {
        if (item == null) {
            return REP_ALL;
        }
        // 旧数据没有 rep 字段，按「每天」兼容，不让历史任务静默失效
        int v = item.optInt("rep", REP_ALL);
        return v & REP_ALL;
    }

    public static boolean skipHoliday(JSONObject item) {
        return item != null && item.optBoolean("skipHoliday", false);
    }

    public static boolean includeMakeup(JSONObject item) {
        return item != null && item.optBoolean("includeMakeup", false);
    }

    /** Calendar.DAY_OF_WEEK → 位图位。 */
    public static int bitOf(int calendarDayOfWeek) {
        switch (calendarDayOfWeek) {
            case Calendar.MONDAY:
                return 1;
            case Calendar.TUESDAY:
                return 1 << 1;
            case Calendar.WEDNESDAY:
                return 1 << 2;
            case Calendar.THURSDAY:
                return 1 << 3;
            case Calendar.FRIDAY:
                return 1 << 4;
            case Calendar.SATURDAY:
                return 1 << 5;
            case Calendar.SUNDAY:
                return 1 << 6;
            default:
                return 0;
        }
    }

    public static String weekdayName(int calendarDayOfWeek) {
        int bit = bitOf(calendarDayOfWeek);
        int idx = 0;
        while ((bit >>= 1) > 0) {
            idx++;
        }
        return DAY_NAMES[Math.min(DAY_NAMES.length - 1, Math.max(0, idx))];
    }

    // ---------------- 下次触发 ----------------

    /** 单条任务的下一次触发；返回 -1 表示未来 400 天没有匹配日期。 */
    public static long nextOccurrence(Context c, JSONObject item) {
        if (item == null) {
            return -1L;
        }
        int h = item.optInt("h", -1);
        int m = item.optInt("m", -1);
        if (h < 0 || h > 23 || m < 0 || m > 59) {
            return -1L;
        }
        return nextOccurrenceFrom(c, rep(item), skipHoliday(item), includeMakeup(item),
                h, m, System.currentTimeMillis());
    }

    /** 可指定「虚拟现在」的版本，供真机验证与同步后重排共用同一套算法。 */
    public static long nextOccurrenceFrom(Context c, int rep, boolean skipHoliday,
                                          boolean includeMakeup, int hour, int minute,
                                          long fromMillis) {
        if (rep == REP_NONE || hour < 0 || hour > 23 || minute < 0 || minute > 59) {
            return -1L;
        }
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(fromMillis);
        cal.set(Calendar.HOUR_OF_DAY, hour);
        cal.set(Calendar.MINUTE, minute);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        if (cal.getTimeInMillis() <= fromMillis) {
            cal.add(Calendar.DAY_OF_YEAR, 1);
        }
        for (int i = 0; i < MAX_LOOKAHEAD_DAYS; i++) {
            if (decide(c, cal, rep, skipHoliday, includeMakeup).run) {
                return cal.getTimeInMillis();
            }
            cal.add(Calendar.DAY_OF_YEAR, 1);
        }
        return -1L;
    }

    /** 给某一天做判定，返回是否执行 + 人话原因，供日志与真机验证使用。 */
    public static final class Decision {
        public final boolean run;
        public final String reason;
        public final String holidayName;
        public final boolean hasData;

        Decision(boolean run, String reason, String holidayName, boolean hasData) {
            this.run = run;
            this.reason = reason;
            this.holidayName = holidayName == null ? "" : holidayName;
            this.hasData = hasData;
        }

        public String describe() {
            return "run=" + run + " reason=" + reason
                    + (holidayName.isEmpty() ? "" : " name=" + holidayName)
                    + " data=" + (hasData ? "yes" : "no");
        }
    }

    private static Decision decide(Context c, Calendar cal, int rep,
                                   boolean skipHoliday, boolean includeMakeup) {
        int bit = bitOf(cal.get(Calendar.DAY_OF_WEEK));
        boolean base = (rep & bit) != 0;
        HolidayRepo.Day day = HolidayRepo.info(c, cal);
        // day == null 有两种情况：该年数据缺失 / 该年数据已就绪但这一天是普通工作日
        boolean hasData = day != null || HolidayRepo.hasYear(c, cal.get(Calendar.YEAR));
        if (day == null) {
            if (!hasData) {
                return new Decision(base,
                        base ? "WEEKDAY_RUN_NO_DATA" : "WEEKDAY_SKIP_NO_DATA", "", false);
            }
            return new Decision(base,
                    base ? "WORKDAY_RUN" : "WORKDAY_NOT_SELECTED", "", true);
        }
        if (day.offDay) {
            if (skipHoliday) {
                return new Decision(false, "HOLIDAY_SKIP", day.label(), true);
            }
            return new Decision(base, base ? "HOLIDAY_RUN_NOT_SKIPPED" : "HOLIDAY_WEEK_NOT_SELECTED",
                    day.label(), true);
        }
        if (includeMakeup) {
            return new Decision(true, "MAKEUP_RUN", day.label(), true);
        }
        return new Decision(base, base ? "MAKEUP_WEEKDAY_RUN" : "MAKEUP_WEEK_NOT_SELECTED",
                day.label(), true);
    }

    /** 真机验证用：从虚拟时间点连续输出多次触发及原因。 */
    public static void logEvaluation(Context c, int rep, boolean skipHoliday, boolean includeMakeup,
                                     int hour, int minute, long fromMillis, int count) {
        LogBuffer.i("STAGE=RULE_EVAL_BEGIN rep=" + rep + "(" + repMaskText(rep) + ")"
                + " skipHoliday=" + skipHoliday + " includeMakeup=" + includeMakeup
                + " time=" + String.format(Locale.US, "%02d:%02d", hour, minute)
                + " from=" + format(fromMillis));
        long cursor = fromMillis;
        for (int i = 1; i <= count; i++) {
            long at = nextOccurrenceFrom(c, rep, skipHoliday, includeMakeup, hour, minute, cursor);
            if (at <= 0) {
                LogBuffer.i("STAGE=RULE_EVAL n=" + i + " result=NONE_WITHIN_400_DAYS");
                return;
            }
            Calendar cal = Calendar.getInstance();
            cal.setTimeInMillis(at);
            Decision d = decide(c, cal, rep, skipHoliday, includeMakeup);
            LogBuffer.i("STAGE=RULE_EVAL n=" + i + " at=" + formatDay(at)
                    + " weekday=" + weekdayName(cal.get(Calendar.DAY_OF_WEEK))
                    + " " + d.describe()
                    + " holidayYear=" + cal.get(Calendar.YEAR));
            cursor = at + 60_000L;
        }
    }

    public static String repMaskText(int rep) {
        if (rep == REP_ALL) {
            return "每天";
        }
        if (rep == REP_WEEKDAY) {
            return "工作日";
        }
        if (rep == REP_WEEKEND) {
            return "周末";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 7; i++) {
            if ((rep & (1 << i)) != 0) {
                if (sb.length() > 0) {
                    sb.append(",");
                }
                sb.append(DAY_NAMES[i]);
            }
        }
        return sb.length() == 0 ? "无" : sb.toString();
    }

    public static String format(long millis) {
        SimpleDateFormat f = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault());
        return f.format(new Date(millis));
    }

    /** 卡片/日志用：带星期，一眼看出为什么是这天。 */
    public static String formatDay(long millis) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(millis);
        return String.format(Locale.CHINA, "%02d-%02d %s %02d:%02d",
                cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH),
                weekdayName(cal.get(Calendar.DAY_OF_WEEK)),
                cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE));
    }

    // ---------------- 规则摘要 / 预设 ----------------

    /** 任务卡上的一行规则，例如「周一至周五 · 跳过法定节假日 · 调休日照常执行」。 */
    public static String ruleSummary(JSONObject item) {
        return ruleSummary(rep(item), skipHoliday(item), includeMakeup(item));
    }

    public static String ruleSummary(int rep, boolean skipHoliday, boolean includeMakeup) {
        StringBuilder sb = new StringBuilder();
        if (rep == REP_ALL) {
            sb.append("每天");
        } else if (rep == REP_WEEKDAY) {
            sb.append("周一至周五");
        } else if (rep == REP_WEEKEND) {
            sb.append("周六、周日");
        } else {
            for (int i = 0; i < 7; i++) {
                if ((rep & (1 << i)) != 0) {
                    if (sb.length() > 0) {
                        sb.append("、");
                    }
                    sb.append(DAY_NAMES[i]);
                }
            }
            if (sb.length() == 0) {
                sb.append("未选星期");
            }
        }
        if (skipHoliday) {
            sb.append(" · 跳过法定节假日");
        }
        if (includeMakeup) {
            sb.append(" · 调休日照常执行");
        }
        return sb.toString();
    }

    /** 当前配置恰好等于哪个预设；不等则为自定义。 */
    public static int presetOf(JSONObject item) {
        int rep = rep(item);
        boolean skip = skipHoliday(item);
        boolean makeup = includeMakeup(item);
        if (rep == REP_ALL && skip && makeup) {
            return PRESET_DAILY;
        }
        if (rep == REP_WEEKDAY && skip && makeup) {
            return PRESET_WEEKDAY;
        }
        if (rep == REP_WEEKEND && skip && !makeup) {
            return PRESET_WEEKEND;
        }
        return PRESET_CUSTOM;
    }

    // ---------------- 存储与批量排程 ----------------

    public static JSONObject find(Context c, long id) {
        JSONArray arr = Config.dailyList(c);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && o.optLong("id") == id) {
                return o;
            }
        }
        return null;
    }

    /** 遍历启用项全部排一次（开机、改配置、手动重排时调用）。 */
    public static int scheduleAll(Context c) {
        JSONArray arr = Config.dailyList(c);
        int n = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null || !o.optBoolean("on", true)) {
                continue;
            }
            String r = AlarmScheduler.scheduleDaily(c, o);
            if (!r.startsWith("失败") && !r.equals("时间非法") && !r.equals("没有匹配日期")) {
                n++;
            }
        }
        LogBuffer.i("STAGE=DAILY_SCHEDULE_ALL count=" + n
                + " next=" + describeNext(c));
        return n;
    }

    /** 某条响过之后，用它的配置重排下一次。 */
    public static void rescheduleAfterFire(Context c, long id) {
        JSONObject o = find(c, id);
        if (o == null) {
            LogBuffer.i("STAGE=DAILY_RESCHEDULE_MISS id=" + id);
            return;
        }
        String r = AlarmScheduler.scheduleDaily(c, o);
        LogBuffer.i("STAGE=DAILY_RESCHEDULED id=" + id + " " + r);
    }

    /** 供界面显示「下一次触发」。 */
    public static String describeNext(Context c) {
        JSONArray arr = Config.dailyList(c);
        long best = Long.MAX_VALUE;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null || !o.optBoolean("on", true)) {
                continue;
            }
            long t = nextOccurrence(c, o);
            if (t > 0 && t < best) {
                best = t;
            }
        }
        if (best == Long.MAX_VALUE) {
            return "（没有匹配日期）";
        }
        return formatDay(best);
    }
}
