package com.aunh.timedwake.application.schedule;

import android.content.Context;

import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.data.task.TaskRepository;

import org.json.JSONObject;

import java.util.Calendar;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 每日定时任务：同一批配置既用于「排下一次闹钟」，也用于「响铃后自动往后排」。
 *
 * 数据存在 TaskRepository.dailyList：[{id,h,m,stay,delayMinutes,on,rep,punchType}]
 *  - h/m：24 小时制，本机时区；
 *  - stay：任务完成后的停留分钟数，到期无其他待执行任务时尝试熄屏；
 *  - delayMinutes：从登记的计划时刻起允许延迟启动的分钟数，不参与选时；
 *  - on：是否启用；
 *  - rep：按本地日期的星期位图选日，bit0=周一 … bit6=周日（127=每天）。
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

    /** 每次最多检查 400 个候选日期，未匹配只说明本次查找范围内没有计划。 */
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
        return nextOccurrenceFrom(c, rep(item), h, m, System.currentTimeMillis(), item.optLong("id"), false);
    }

    /** 按本地日期查找任务。预览只取首个候选分钟，不消耗随机数或修改计划。 */
    public static long nextOccurrenceFrom(Context c, int rep, int hour, int minute,
                                          long fromMillis, long taskId, boolean preview) {
        if (rep == REP_NONE || hour < 0 || hour > 23 || minute < 0 || minute > 59) {
            return -1L;
        }
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(fromMillis);
        // 逐个比较候选日。向西跨日后，已消费的原计划日可能落在本地的明天。
        int consumedDay = taskId > 0 ? TaskRepository.consumedDay(c, taskId) : 0;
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
                if (TaskRepository.dayKey(cal) == consumedDay || !decide(cal, rep)) {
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
        if (cal.getTimeInMillis() <= fromMillis) {
            cal.add(Calendar.DAY_OF_YEAR, 1);
        }
        for (int i = 0; i < MAX_LOOKAHEAD_DAYS; i++) {
            if (TaskRepository.dayKey(cal) != consumedDay && decide(cal, rep)) {
                return cal.getTimeInMillis();
            }
            cal.add(Calendar.DAY_OF_YEAR, 1);
        }
        return -1L;
    }

    /** 固定任务和随机任务都按用户选中的本地星期执行。 */
    private static boolean decide(Calendar cal, int rep) {
        int bit = bitOf(cal.get(Calendar.DAY_OF_WEEK));
        return (rep & bit) != 0;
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

    /** 任务卡片按实际选中的星期显示重复规则。 */
    public static String ruleSummary(int rep) {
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
        return sb.toString();
    }

    /** 预设只由星期位图决定，重新编辑时直接回显。 */
    public static int presetOf(int rep) {
        if (rep == REP_ALL) {
            return PRESET_DAILY;
        }
        if (rep == REP_WEEKDAY) {
            return PRESET_WEEKDAY;
        }
        if (rep == REP_WEEKEND) {
            return PRESET_WEEKEND;
        }
        return PRESET_CUSTOM;
    }
}
