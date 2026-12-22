package com.aunh.timedwake.application.schedule;

import android.content.Context;

import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.data.holiday.HolidayRepo;
import com.aunh.timedwake.data.task.TaskRepository;

import org.json.JSONObject;

import java.util.Calendar;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 每日定时任务：同一批配置既用于「排下一次闹钟」，也用于「响铃后自动往后排」。
 *
 * 数据存在 TaskRepository.dailyList：[{id,h,m,stay,on,rep,skipHoliday,includeMakeup,punchType}]
 *  - h/m：24 小时制，本机时区；
 *  - stay：任务完成后的停留分钟数，到期无其他待执行任务时尝试熄屏；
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
        return nextOccurrenceFrom(c, rep(item), skipHoliday(item), includeMakeup(item),
                h, m, System.currentTimeMillis(), item.optLong("id"), false);
    }

    /** 按本地日期查找任务。预览只取首个候选分钟，不消耗随机数或修改计划。 */
    public static long nextOccurrenceFrom(Context c, int rep, boolean skipHoliday,
                                          boolean includeMakeup, int hour, int minute,
                                          long fromMillis, long taskId, boolean preview) {
        if (rep == REP_NONE || hour < 0 || hour > 23 || minute < 0 || minute > 59) {
            return -1L;
        }
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(fromMillis);
        // 按已消费的计划日期去重。提前到点后关闭或清空范围，也不能再排今天的原钟点。
        long consumedAt = taskId > 0 ? TaskRepository.consumedAt(c, taskId) : -1L;
        Calendar consumed = Calendar.getInstance();
        consumed.setTimeInMillis(consumedAt);
        boolean consumedToday = consumedAt > 0 && consumed.get(Calendar.YEAR) == cal.get(Calendar.YEAR)
                && consumed.get(Calendar.DAY_OF_YEAR) == cal.get(Calendar.DAY_OF_YEAR);
        int range = Config.dailyRandomMinutes(c);
        if (range > 0) {
            // 每天都从原始时分计算闭区间，跨午夜部分截在本地日期的两端。
            int base = hour * 60 + minute;
            int first = Math.max(0, base - range);
            int last = Math.min(23 * 60 + 59, base + range);
            long planned = taskId > 0 ? TaskRepository.plannedAt(c, taskId) : -1L;
            long[] candidates = new long[last - first + 1];
            cal.set(Calendar.HOUR_OF_DAY, 12);
            cal.set(Calendar.MINUTE, 0);
            cal.set(Calendar.SECOND, 0);
            cal.set(Calendar.MILLISECOND, 0);
            Calendar candidate = (Calendar) cal.clone();
            for (int i = 0; i < MAX_LOOKAHEAD_DAYS; i++, cal.add(Calendar.DAY_OF_YEAR, 1)) {
                if ((i == 0 && consumedToday) || !decide(c, cal, rep, skipHoliday, includeMakeup)) {
                    continue;
                }
                int count = 0;
                for (int value = first; value <= last; value++) {
                    candidate.setTimeInMillis(cal.getTimeInMillis());
                    candidate.set(Calendar.HOUR_OF_DAY, value / 60);
                    candidate.set(Calendar.MINUTE, value % 60);
                    long at = candidate.getTimeInMillis();
                    // 排除已过的整分钟及夏令时跳变时被 Calendar 自动移到其他钟点的值。
                    if (at <= fromMillis || candidate.get(Calendar.HOUR_OF_DAY) * 60 + candidate.get(Calendar.MINUTE) != value) {
                        continue;
                    }
                    if (preview || at == planned) {
                        return at;
                    }
                    candidates[count++] = at;
                }
                // 本日仍有可用分钟且没有可复用的登记，才为这条任务独立抽取一次。
                if (count > 0) {
                    return candidates[ThreadLocalRandom.current().nextInt(count)];
                }
            }
            return -1L;
        }

        cal.set(Calendar.HOUR_OF_DAY, hour);
        cal.set(Calendar.MINUTE, minute);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        if (consumedToday || cal.getTimeInMillis() <= fromMillis) {
            cal.add(Calendar.DAY_OF_YEAR, 1);
        }
        for (int i = 0; i < MAX_LOOKAHEAD_DAYS; i++) {
            if (decide(c, cal, rep, skipHoliday, includeMakeup)) {
                return cal.getTimeInMillis();
            }
            cal.add(Calendar.DAY_OF_YEAR, 1);
        }
        return -1L;
    }

    /** 普通日期按星期执行，法定假日和调休上班日分别受对应开关控制。 */
    private static boolean decide(Context c, Calendar cal, int rep,
                                   boolean skipHoliday, boolean includeMakeup) {
        int bit = bitOf(cal.get(Calendar.DAY_OF_WEEK));
        boolean base = (rep & bit) != 0;
        HolidayRepo.Day day = HolidayRepo.info(c, cal);
        // 普通日期及缺少当年数据的日期，都沿用用户勾选的星期。
        if (day == null) {
            return base;
        }
        if (day.offDay) {
            return !skipHoliday && base;
        }
        return includeMakeup || base;
    }

    /** 编辑预览和保存提示共用带星期的日期格式。 */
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

    /** 列表和编辑页使用同一套星期、节假日与调休规则识别预设。 */
    public static int presetOf(int rep, boolean skip, boolean makeup) {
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
}
