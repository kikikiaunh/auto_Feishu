package com.demo.autoclick;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import org.json.JSONObject;

/** 使用系统精确闹钟为每条启用的每日任务安排下一次执行。 */
public final class AlarmScheduler {

    public static final String ACTION_DAILY = "com.demo.autoclick.DAILY_ALARM";
    public static final String EXTRA_DAILY_ID = "daily_id";
    public static final String EXTRA_STAY_MIN = "stay_min";
    public static final String EXTRA_HOUR = "hour";
    public static final String EXTRA_MINUTE = "minute";
    /**
     * 每个 PendingIntent 自带自己的计划触发时刻。
     * 之前的实现用 Config 里一个全局 last_trigger_at，多条任务时会互相覆盖，
     * 导致"闹钟晚了多少毫秒"的统计串台（可能显示成几小时或负数）。
     */
    public static final String EXTRA_PLANNED_AT = "planned_at";

    private AlarmScheduler() {
    }

    public static boolean canScheduleExact(Context c) {
        if (Build.VERSION.SDK_INT >= 31) {
            AlarmManager am = c.getSystemService(AlarmManager.class);
            return am != null && am.canScheduleExactAlarms();
        }
        return true;
    }

    private static int reqDaily(long id) {
        return 2000 + (int) (id % 100000);
    }

    private static PendingIntent dailyPi(Context c, JSONObject item, long plannedAt) {
        long id = item.optLong("id");
        Intent i = new Intent(c, AlarmReceiver.class)
                .setAction(ACTION_DAILY)
                .putExtra(EXTRA_DAILY_ID, id)
                .putExtra(EXTRA_STAY_MIN, item.optInt("stay", Config.defaultStay(c)))
                .putExtra(EXTRA_HOUR, item.optInt("h"))
                .putExtra(EXTRA_MINUTE, item.optInt("m"))
                .putExtra(EXTRA_PLANNED_AT, plannedAt);
        return PendingIntent.getBroadcast(c, reqDaily(id), i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /**
     * 给单个每日时间点排下一次闹钟：按星期 + 节假日规则逐天向后找，
     * 找到的第一个匹配日才排；天然支持跨周、跨月、跨年。
     */
    public static String scheduleDaily(Context c, JSONObject item) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        if (am == null) {
            return "AlarmManager 不可用";
        }
        if (!canScheduleExact(c)) {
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
            cancelDaily(c, id);
            LogBuffer.i("STAGE=DAILY_NO_MATCH id=" + id
                    + " rule=" + DailySchedule.ruleSummary(item)
                    + " reason=NO_DATE_IN_400_DAYS");
            return "没有匹配日期";
        }
        Config.setLastTriggerAt(c, at);
        PendingIntent pi = dailyPi(c, item, at);
        try {
            Intent show = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent showPi = PendingIntent.getActivity(c, 3000 + (int) (id % 100000), show,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            am.setAlarmClock(new AlarmManager.AlarmClockInfo(at, showPi), pi);
            LogBuffer.i("STAGE=DAILY_SCHEDULED id=" + id + " at=" + String.format("%02d:%02d", h, m)
                    + " stayMin=" + item.optInt("stay", Config.defaultStay(c))
                    + " rule=" + DailySchedule.ruleSummary(item)
                    + " next=" + DailySchedule.formatDay(at)
                    + " holidayData=" + holidayProbe(c, at));
            return "已排 " + DailySchedule.formatDay(at);
        } catch (SecurityException e) {
            LogBuffer.e("STAGE=DAILY_FAIL reason=SecurityException", e);
            return "失败：" + e.getMessage();
        }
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

    public static void cancelDaily(Context c, long id) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        if (am == null) {
            return;
        }
        Intent i = new Intent(c, AlarmReceiver.class)
                .setAction(ACTION_DAILY)
                .putExtra(EXTRA_DAILY_ID, id);
        PendingIntent pi = PendingIntent.getBroadcast(c, reqDaily(id), i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        am.cancel(pi);
        LogBuffer.i("STAGE=DAILY_CANCELLED id=" + id);
    }
}
