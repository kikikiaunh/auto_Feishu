package com.demo.autoclick.platform.alarm;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import com.demo.autoclick.AlarmReceiver;
import com.demo.autoclick.MainActivity;
import com.demo.autoclick.common.log.LogBuffer;
import com.demo.autoclick.data.config.Config;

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

    /** 系统登记闹钟成功返回 null，失败返回原因，保持原 PendingIntent 身份。 */
    public static String scheduleDaily(Context c, JSONObject item, long at) {
        long id = item.optLong("id");
        AlarmManager am = c.getSystemService(AlarmManager.class);
        if (am == null) {
            LogBuffer.i("STAGE=DAILY_FAIL id=" + id + " reason=ALARM_MANAGER_UNAVAILABLE");
            return "AlarmManager 不可用";
        }
        Config.setLastTriggerAt(c, at);
        PendingIntent pi = dailyPi(c, item, at);
        try {
            Intent show = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent showPi = PendingIntent.getActivity(c, 3000 + (int) (id % 100000), show,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            am.setAlarmClock(new AlarmManager.AlarmClockInfo(at, showPi), pi);
            LogBuffer.i("STAGE=DAILY_SCHEDULED id=" + id + " plannedAt=" + at);
            return null;
        } catch (SecurityException e) {
            LogBuffer.e("STAGE=DAILY_FAIL id=" + id, e);
            return "失败：" + e.getMessage();
        }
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
