package com.demo.autoclick;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * 仅用于真机自动化验证：锁屏状态下无法点界面，用 adb 广播代替点按钮。
 *   adb shell am broadcast -a com.demo.autoclick.TEST_SCHEDULE --ei mode 0 --ei delay 25 \
 *       -n com.demo.autoclick/.TestTriggerReceiver
 *   adb shell am broadcast -a com.demo.autoclick.TEST_RUN_NOW -n com.demo.autoclick/.TestTriggerReceiver
 *
 * 规则计算验证（不改真实任务，只按给定规则从虚拟时间点往后算并写 logcat）：
 *   adb shell am broadcast -a com.demo.autoclick.TEST_RULE_EVAL \
 *       --ei rep 31 --ez skip true --ez makeup true \
 *       --es from "2026-09-30 20:00" --ei hour 8 --ei count 5 \
 *       -n com.demo.autoclick/.TestTriggerReceiver
 *
 * 节假日同步验证（走 JobScheduler 一次任务，有网才真正下载）：
 *   adb shell am broadcast -a com.demo.autoclick.TEST_HOLIDAY_SYNC -n com.demo.autoclick/.TestTriggerReceiver
 */
public class TestTriggerReceiver extends BroadcastReceiver {

    public static final String ACTION_SCHEDULE = "com.demo.autoclick.TEST_SCHEDULE";
    public static final String ACTION_RUN_NOW = "com.demo.autoclick.TEST_RUN_NOW";
    public static final String ACTION_DAILY_APPLY = "com.demo.autoclick.TEST_DAILY_APPLY";
    public static final String ACTION_RULE_EVAL = "com.demo.autoclick.TEST_RULE_EVAL";
    public static final String ACTION_HOLIDAY_SYNC = "com.demo.autoclick.TEST_HOLIDAY_SYNC";
    /**
     * 仅测试用：插入/更新一条"验证任务"，只按固定 id 合并，绝不动其它已有任务。
     * adb shell am broadcast -a com.demo.autoclick.TEST_DAILY_ADD \
     *     --ei hour 23 --ei minute 50 --ei stay 1 -n com.demo.autoclick/.TestTriggerReceiver
     */
    public static final String ACTION_DAILY_ADD = "com.demo.autoclick.TEST_DAILY_ADD";
    /** 验证任务的固定 id，避免和用户任务的毫秒时间戳 id 撞车。 */
    public static final long ROBUST_TASK_ID = 990001L;
    /**
     * 仅测试用：用 AlarmReceiver 的真实处理逻辑注入一次「每日任务到点」。
     * AlarmReceiver 本身不导出，adb 直接广播会被系统拒绝，所以只能从这条路注入；
     * 注入后走的仍然是同一个 handle()，区别只在传输层（不是真的闹钟到点）。
     * adb shell am broadcast -a com.demo.autoclick.TEST_DAILY_FIRE --el daily_id 990001 \
     *     --ei stay_min 1 -n com.demo.autoclick/.TestTriggerReceiver
     */
    public static final String ACTION_DAILY_FIRE = "com.demo.autoclick.TEST_DAILY_FIRE";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (ACTION_SCHEDULE.equals(action)) {
            int mode = intent.getIntExtra("mode", Config.MODE_ALARM_CLOCK);
            int delay = intent.getIntExtra("delay", 20);
            Config.setAlarmMode(context, mode);
            Config.setDelaySeconds(context, delay);
            LogBuffer.i("STAGE=TEST_SCHEDULE_REQUEST mode=" + mode + " delay=" + delay);
            AlarmScheduler.schedule(context, mode, delay);
        } else if (ACTION_RUN_NOW.equals(action)) {
            int stay = intent.getIntExtra("stay", 0);
            LogBuffer.i("STAGE=TEST_RUN_NOW_REQUEST stayMin=" + stay);
            Intent svc = new Intent(context, WakeupService.class)
                    .putExtra(WakeupService.EXTRA_STAY_MIN, stay);
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(svc);
                } else {
                    context.startService(svc);
                }
            } catch (Exception e) {
                LogBuffer.e("STAGE=TEST_RUN_NOW_FAIL", e);
            }
        } else if (ACTION_DAILY_APPLY.equals(action)) {
            int n = DailySchedule.scheduleAll(context);
            LogBuffer.i("STAGE=TEST_DAILY_APPLY count=" + n
                    + " next=" + DailySchedule.describeNext(context));
        } else if (ACTION_RULE_EVAL.equals(action)) {
            int rep = intent.getIntExtra("rep", DailySchedule.REP_ALL);
            boolean skip = intent.getBooleanExtra("skip", false);
            boolean makeup = intent.getBooleanExtra("makeup", false);
            int hour = intent.getIntExtra("hour", 8);
            int minute = intent.getIntExtra("minute", 0);
            int count = intent.getIntExtra("count", 5);
            long from = parseFrom(intent.getStringExtra("from"));
            LogBuffer.i("STAGE=TEST_RULE_EVAL_REQUEST " + intent.getExtras());
            DailySchedule.logEvaluation(context, rep, skip, makeup, hour, minute, from, count);
        } else if (ACTION_HOLIDAY_SYNC.equals(action)) {
            LogBuffer.i("STAGE=TEST_HOLIDAY_SYNC_REQUEST");
            HolidaySync.ensurePeriodic(context);
            HolidaySync.scheduleOnce(context, HolidaySync.JOB_NOW, "TEST");
        } else if (ACTION_DAILY_ADD.equals(action)) {
            upsertRobustTask(context, intent);
        } else if (ACTION_DAILY_FIRE.equals(action)) {
            long id = intent.getLongExtra("daily_id", ROBUST_TASK_ID);
            org.json.JSONObject cfg = DailySchedule.find(context, id);
            int stayMin = intent.getIntExtra("stay_min",
                    cfg == null ? 1 : cfg.optInt("stay", 1));
            Intent sim = new Intent(context, AlarmReceiver.class)
                    .setAction(AlarmScheduler.ACTION_DAILY)
                    .putExtra(AlarmScheduler.EXTRA_DAILY_ID, id)
                    .putExtra(AlarmScheduler.EXTRA_STAY_MIN, stayMin)
                    .putExtra(AlarmScheduler.EXTRA_HOUR, cfg == null ? -1 : cfg.optInt("h"))
                    .putExtra(AlarmScheduler.EXTRA_MINUTE, cfg == null ? -1 : cfg.optInt("m"))
                    .putExtra(AlarmScheduler.EXTRA_PLANNED_AT, System.currentTimeMillis());
            LogBuffer.i("STAGE=TEST_DAILY_FIRE_INJECT id=" + id + " stayMin=" + stayMin);
            AlarmReceiver.handle(context, sim);
        }
    }

    /** 只按固定 id 插入/更新验证任务，其余任务原样保留。 */
    private void upsertRobustTask(Context c, Intent intent) {
        int h = intent.getIntExtra("hour", 8);
        int m = intent.getIntExtra("minute", 0);
        int stay = intent.getIntExtra("stay", 1);
        int rep = intent.getIntExtra("rep", DailySchedule.REP_ALL);
        boolean skip = intent.getBooleanExtra("skip", true);
        boolean makeup = intent.getBooleanExtra("makeup", true);
        try {
            org.json.JSONObject item = new org.json.JSONObject()
                    .put("id", ROBUST_TASK_ID)
                    .put("h", h).put("m", m).put("stay", stay).put("on", true)
                    .put("rep", rep).put("skipHoliday", skip).put("includeMakeup", makeup);
            org.json.JSONArray arr = Config.dailyList(c);
            org.json.JSONArray out = new org.json.JSONArray();
            boolean merged = false;
            for (int i = 0; i < arr.length(); i++) {
                org.json.JSONObject o = arr.optJSONObject(i);
                if (o != null && o.optLong("id") == ROBUST_TASK_ID) {
                    out.put(item);
                    merged = true;
                } else if (o != null) {
                    out.put(o);
                }
            }
            if (!merged) {
                out.put(item);
            }
            Config.setDailyList(c, out);
            String res = AlarmScheduler.scheduleDaily(c, item);
            LogBuffer.i("STAGE=TEST_DAILY_ADD id=" + ROBUST_TASK_ID
                    + " at=" + String.format(java.util.Locale.US, "%02d:%02d", h, m)
                    + " stayMin=" + stay + " rep=" + rep + " merged=" + merged
                    + " result=" + res + " next=" + DailySchedule.describeNext(c));
        } catch (org.json.JSONException e) {
            LogBuffer.e("STAGE=TEST_DAILY_ADD_FAIL", e);
        }
    }

    private long parseFrom(String s) {
        if (s == null || s.isEmpty()) {
            return System.currentTimeMillis();
        }
        try {
            // adb 里用 2026-09-30T20:00 这种写法可避开空格被命令行拆开
            String normalized = s.replace('T', ' ');
            java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm",
                    java.util.Locale.US);
            f.setLenient(false);
            java.util.Date d = f.parse(normalized);
            return d == null ? System.currentTimeMillis() : d.getTime();
        } catch (Exception e) {
            LogBuffer.e("STAGE=TEST_RULE_EVAL_BAD_FROM value=" + s, e);
            return System.currentTimeMillis();
        }
    }
}
