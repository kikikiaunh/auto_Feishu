package com.aunh.timedwake.platform.alarm;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;

import com.aunh.timedwake.AlarmReceiver;
import com.aunh.timedwake.MainActivity;
import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.task.TaskRepository;

import org.json.JSONObject;

/** 一个任务固定一个闹钟身份，通过完整 ID 区分，更新时只覆盖同一任务。 */
public final class AlarmScheduler {

    public static final String ACTION_DAILY = "com.aunh.timedwake.DAILY_ALARM";
    public static final String EXTRA_DAILY_ID = "daily_id";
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

    public static Uri dataFor(long id) {
        return Uri.parse("autoclick://task/" + id);
    }

    private static Intent alarmIntent(Context c, long id) {
        return new Intent(c, AlarmReceiver.class).setAction(ACTION_DAILY)
                .setData(dataFor(id))
                .putExtra(EXTRA_DAILY_ID, id);
    }

    /** 令牌缺失可以确认需补排。令牌存在不能证明系统仍会投递，开机和重新授权仍强制登记。 */
    public static boolean hasToken(Context c, long id) {
        return PendingIntent.getBroadcast(c, 0, alarmIntent(c, id),
                PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE) != null;
    }

    /** 覆盖安装后，只查找并取消旧版无 Data 的广播，不创建新的旧闹钟。 */
    public static void cancelLegacy(Context c, long id) {
        Intent old = new Intent(c, AlarmReceiver.class).setAction(ACTION_DAILY);
        PendingIntent pi = PendingIntent.getBroadcast(c, 2000 + (int) (id % 100000), old,
                PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
        if (pi != null) {
            AlarmManager am = c.getSystemService(AlarmManager.class);
            if (am != null) {
                am.cancel(pi);
            }
            pi.cancel();
        }
    }

    /** 系统登记成功后才发布有效计划。失败时使旧广播失效。 */
    public static String scheduleDaily(Context c, JSONObject item, long at) {
        long id = item.optLong("id");
        AlarmManager am = c.getSystemService(AlarmManager.class);
        if (am == null) {
            TaskRepository.clearPlan(c, id);
            LogBuffer.i("STAGE=DAILY_FAIL id=" + id + " reason=ALARM_MANAGER_UNAVAILABLE");
            return "AlarmManager 不可用";
        }
        Intent intent = alarmIntent(c, id).putExtra(EXTRA_PLANNED_AT, at);
        try {
            PendingIntent pi = PendingIntent.getBroadcast(c, 0, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Intent show = new Intent(c, MainActivity.class).setData(intent.getData()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent showPi = PendingIntent.getActivity(c, 0, show,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            am.setAlarmClock(new AlarmManager.AlarmClockInfo(at, showPi), pi);
            TaskRepository.setPlan(c, id, at);
            LogBuffer.i("STAGE=DAILY_SCHEDULED id=" + id + " plannedAt=" + at);
            return null;
        } catch (SecurityException | IllegalStateException e) {
            TaskRepository.clearPlan(c, id);
            LogBuffer.e("STAGE=DAILY_FAIL id=" + id, e);
            return e instanceof SecurityException ? "未获系统授权" : "系统拒绝登记闹钟";
        }
    }

    public static void cancelDaily(Context c, long id) {
        TaskRepository.clearPlan(c, id);
        PendingIntent pi = PendingIntent.getBroadcast(c, 0, alarmIntent(c, id),
                PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
        if (pi != null) {
            AlarmManager am = c.getSystemService(AlarmManager.class);
            if (am != null) {
                am.cancel(pi);
            }
            pi.cancel();
        }
    }
}
