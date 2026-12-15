package com.demo.autoclick.application.schedule;

import android.content.Context;

import com.demo.autoclick.common.log.LogBuffer;
import com.demo.autoclick.data.holiday.HolidayRepo;
import com.demo.autoclick.data.task.TaskRepository;
import com.demo.autoclick.platform.alarm.AlarmScheduler;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** 决定下一次执行时间和是否重排，Android 闹钟注册由平台层负责。 */
public final class ScheduleManager {
    private ScheduleManager() {
    }

    /**
     * 给单个每日时间点排下一次闹钟：按星期 + 节假日规则逐天向后找，
     * 找到的第一个匹配日才排；天然支持跨周、跨月、跨年。
     */
    public static String scheduleDaily(Context c, JSONObject item) {
        if (!AlarmScheduler.canScheduleExact(c)) {
            LogBuffer.i("STAGE=DAILY_BLOCKED reason=SCHEDULE_EXACT_ALARM_NOT_GRANTED");
            return "失败：未授予「闹钟和提醒」权限";
        }
        int h = item.optInt("h", -1);
        int m = item.optInt("m", -1);
        if (h < 0 || h > 23 || m < 0 || m > 59) {
            LogBuffer.i("STAGE=DAILY_SKIP reason=BAD_TIME h=" + h + " m=" + m);
            return "时间非法";
        }
        long id = item.optLong("id");
        long at = DailySchedule.nextOccurrence(c, item);
        if (at <= 0) {
            AlarmScheduler.cancelDaily(c, id);
            LogBuffer.i("STAGE=DAILY_NO_MATCH id=" + id
                    + " rule=" + DailySchedule.ruleSummary(item)
                    + " reason=NO_DATE_IN_400_DAYS");
            return "没有匹配日期";
        }
        String rule = DailySchedule.ruleSummary(item);
        String next = DailySchedule.formatDay(at);
        return AlarmScheduler.scheduleDaily(c, item, at, rule, next, holidayProbe(c, at));
    }

    /** 日志用：把下次触发当天为什么被选中说清楚（假日/调休/无数据）。 */
    private static String holidayProbe(Context c, long at) {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.setTimeInMillis(at);
        HolidayRepo.Day d = HolidayRepo.info(c, cal);
        if (d == null) {
            return HolidayRepo.hasYear(c, cal.get(java.util.Calendar.YEAR))
                    ? "工作日" : "无数据(按星期)";
        }
        return (d.offDay ? "offDay" : "makeup") + ":" + d.label();
    }

    /** 开机、覆盖安装、系统时间或时区变更后，重新安排所有已启用的任务。 */
    public static int scheduleAll(Context c) {
        JSONArray arr = TaskRepository.dailyList(c);
        int n = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null || !o.optBoolean("on", true)) {
                continue;
            }
            String r = scheduleDaily(c, o);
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
        JSONObject o = TaskRepository.find(c, id);
        if (o == null) {
            LogBuffer.i("STAGE=DAILY_RESCHEDULE_MISS id=" + id);
            return;
        }
        String r = scheduleDaily(c, o);
        LogBuffer.i("STAGE=DAILY_RESCHEDULED id=" + id + " " + r);
    }

    /** 供界面显示「下一次触发」。 */
    public static String describeNext(Context c) {
        JSONArray arr = TaskRepository.dailyList(c);
        long best = Long.MAX_VALUE;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null || !o.optBoolean("on", true)) {
                continue;
            }
            long t = DailySchedule.nextOccurrence(c, o);
            if (t > 0 && t < best) {
                best = t;
            }
        }
        if (best == Long.MAX_VALUE) {
            return "（没有匹配日期）";
        }
        return DailySchedule.formatDay(best);
    }

    /** 同步前记下每条启用任务的下次触发，用于判断是否需要重排。 */
    public static List<long[]> snapshotNext(Context c) {
        List<long[]> out = new ArrayList<>();
        JSONArray arr = TaskRepository.dailyList(c);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null || !o.optBoolean("on", true)) {
                continue;
            }
            out.add(new long[]{o.optLong("id"), DailySchedule.nextOccurrence(c, o)});
        }
        return out;
    }

    /**
     * 新数据可能让「节假日任务」的下次触发换天：只对真正变化的条目重排，并记录原因。
     */
    public static int rescheduleIfChanged(Context c, List<long[]> before) {
        int n = 0;
        JSONArray arr = TaskRepository.dailyList(c);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null || !o.optBoolean("on", true)) {
                continue;
            }
            long id = o.optLong("id");
            long nowNext = DailySchedule.nextOccurrence(c, o);
            long oldNext = -2L;
            for (long[] pair : before) {
                if (pair[0] == id) {
                    oldNext = pair[1];
                    break;
                }
            }
            if (oldNext == -2L || oldNext == nowNext) {
                continue;
            }
            if (nowNext <= 0) {
                AlarmScheduler.cancelDaily(c, id);
                LogBuffer.i("STAGE=HOLIDAY_RESCHEDULE id=" + id + " old="
                        + DailySchedule.format(oldNext) + " new=NONE"
                        + " rule=" + DailySchedule.ruleSummary(o) + " reason=DATA_UPDATED");
                continue;
            }
            String r = scheduleDaily(c, o);
            n++;
            LogBuffer.i("STAGE=HOLIDAY_RESCHEDULE id=" + id
                    + " old=" + DailySchedule.format(oldNext)
                    + " new=" + DailySchedule.format(nowNext)
                    + " rule=" + DailySchedule.ruleSummary(o)
                    + " reason=DATA_UPDATED result=" + r);
        }
        return n;
    }
}
