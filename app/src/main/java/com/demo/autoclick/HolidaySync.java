package com.demo.autoclick;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 节假日数据同步。两条触发路径：
 * 1) JobScheduler 周期任务：约束 NETWORK_TYPE_ANY，周期 24h，persisted=true（重启后仍在）；
 * 2) 手动「更新节假日数据」按钮 / adb 验证广播：立即跑一次。
 *
 * 原则：
 * - 只在「年份正确 + days 非空」时才写本地文件，写临时文件再 rename，失败/超时/空数据一律保留旧文件；
 * - 同步只更新数据，不改变任何任务是否执行的前提；排程判定永远只读本地；
 * - 同步成功后对比每条任务的下次触发时间，变了就重排并记日志。
 */
public final class HolidaySync {

    public static final int JOB_PERIODIC = 4201;
    public static final int JOB_NOW = 4202;
    public static final int JOB_BOOT = 4203;
    public static final int JOB_STALE = 4204;

    /** 主源 + 备源，两个都试，任何一个成功即可。 */
    private static final String[] URLS = {
            "https://cdn.jsdelivr.net/gh/NateScarlet/holiday-cn@master/%d.json",
            "https://raw.githubusercontent.com/NateScarlet/holiday-cn/master/%d.json"
    };

    private static final int CONNECT_TIMEOUT_MS = 8000;
    private static final int READ_TIMEOUT_MS = 12000;
    private static final int MAX_BODY_BYTES = 512 * 1024;
    private static final long STALE_MS = TimeUnit.DAYS.toMillis(30);

    public static final class Result {
        public boolean anySuccess;
        public String message = "";
        public int rescheduled;
    }

    private HolidaySync() {
    }

    // ---------------- 任务调度 ----------------

    /** 有网时每天一次；persisted 让任务在重启后仍然保留（JobScheduler 自己恢复）。 */
    public static void ensurePeriodic(Context c) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js == null) {
            LogBuffer.i("STAGE=HOLIDAY_JOB_SKIP reason=JobScheduler_null");
            return;
        }
        long interval = TimeUnit.HOURS.toMillis(24);
        long flex = TimeUnit.HOURS.toMillis(1);
        JobInfo pending = js.getPendingJob(JOB_PERIODIC);
        // 系统会把 flex 向上取整到周期的 5%（24h → 1h12m），所以不能用 1h 精确比较，
        // 只要明显小于旧版本的 24h 弹性就算已注册，避免每次打开界面都重复注册。
        if (pending != null && pending.getIntervalMillis() == interval
                && pending.getFlexMillis() > 0
                && pending.getFlexMillis() <= interval / 4) {
            LogBuffer.i("STAGE=HOLIDAY_JOB_PRESENT id=" + JOB_PERIODIC
                    + " period=24h flex=" + TimeUnit.MILLISECONDS.toMinutes(pending.getFlexMillis()) + "min");
            return;
        }
        if (pending != null) {
            // 旧版本注册过 24h+24h 弹性的任务：纠正成 24h+1h，保证真的每天跑一次
            js.cancel(JOB_PERIODIC);
            LogBuffer.i("STAGE=HOLIDAY_JOB_UPDATE reason=INTERVAL_CHANGED");
        }
        try {
            JobInfo job = new JobInfo.Builder(JOB_PERIODIC,
                    new ComponentName(c, HolidayJobService.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    // 周期 24h + 最多 1h 弹性，既保证每天一次，也给系统留调度余量
                    .setPeriodic(interval, flex)
                    .build();
            int r = js.schedule(job);
            LogBuffer.i("STAGE=HOLIDAY_JOB_REGISTER id=" + JOB_PERIODIC
                    + " period=24h flex=1h network=ANY persisted=true result=" + r);
        } catch (Exception e) {
            LogBuffer.e("STAGE=HOLIDAY_JOB_REGISTER_FAIL", e);
        }
    }

    /** 开机后立刻尝试一次，避免只在 24h 周期里等。 */
    public static void scheduleBootOnce(Context c) {
        scheduleOnce(c, JOB_BOOT, "BOOT");
    }

    /** 兜底：距上次同步超过 30 天（例如周期任务被系统杀掉/被限流）就在有网时补一次。 */
    public static void maybeSyncIfStale(Context c) {
        long last = Config.holidayLastSyncAt(c);
        long age = System.currentTimeMillis() - last;
        if (last > 0L && age < STALE_MS) {
            return;
        }
        long days = last == 0L ? -1 : TimeUnit.MILLISECONDS.toDays(age);
        scheduleOnce(c, JOB_STALE, "STALE ageDays=" + days);
    }

    public static boolean scheduleOnce(Context c, int jobId, String tag) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js == null) {
            return false;
        }
        try {
            // 同 id 只保留一个待执行任务，避免重启/多次进界面后堆积重复的一次性任务
            js.cancel(jobId);
            JobInfo job = new JobInfo.Builder(jobId, new ComponentName(c, HolidayJobService.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .build();
            int r = js.schedule(job);
            LogBuffer.i("STAGE=HOLIDAY_JOB_ONCE tag=" + tag + " id=" + jobId
                    + " network=ANY result=" + r);
            return r == JobScheduler.RESULT_SUCCESS;
        } catch (Exception e) {
            LogBuffer.e("STAGE=HOLIDAY_JOB_ONCE_FAIL tag=" + tag, e);
            return false;
        }
    }

    // ---------------- 同步主体 ----------------

    /** 同步阻塞，必须在工作线程调用。永远不抛异常，失败只记录结果并保留本地数据。 */
    public static Result runSync(Context c, String trigger) {
        Result result = new Result();
        Calendar now = Calendar.getInstance();
        int y0 = now.get(Calendar.YEAR);
        LogBuffer.i("STAGE=HOLIDAY_SYNC_START trigger=" + trigger
                + " years=" + y0 + "," + (y0 + 1)
                + " localYears=" + HolidayRepo.yearsText(c));

        List<long[]> before = snapshotNext(c);
        StringBuilder okYears = new StringBuilder();
        StringBuilder failYears = new StringBuilder();
        boolean wrote = false;

        for (int y = y0; y <= y0 + 1; y++) {
            Fetch fetch = fetch(c, y);
            if (fetch.body == null) {
                append(failYears, y + "(" + fetch.failReason + ")");
                LogBuffer.i("STAGE=HOLIDAY_SYNC_YEAR_FAIL year=" + y + " reason=" + fetch.failReason);
                continue;
            }
            Map<String, HolidayRepo.Day> parsed = HolidayRepo.parse(fetch.body, y);
            if (parsed == null) {
                append(failYears, y + "(数据不合法)");
                LogBuffer.i("STAGE=HOLIDAY_SYNC_YEAR_INVALID year=" + y
                        + " bytes=" + fetch.body.length() + " action=keep_old");
                continue;
            }
            if (!writeLocal(c, y, fetch.body)) {
                append(failYears, y + "(写盘失败)");
                LogBuffer.i("STAGE=HOLIDAY_SYNC_WRITE_FAIL year=" + y + " action=keep_old");
                continue;
            }
            wrote = true;
            append(okYears, y + "(" + parsed.size() + "天)");
            LogBuffer.i("STAGE=HOLIDAY_SYNC_YEAR_OK year=" + y + " days=" + parsed.size()
                    + " url=" + fetch.usedUrl + " action=write_local");
        }

        int days = 0;
        if (wrote) {
            HolidayRepo.reload(c);
            days = rescheduleIfChanged(c, before);
        }

        result.anySuccess = okYears.length() > 0;
        result.rescheduled = days;
        if (result.anySuccess) {
            result.message = "成功 · " + okYears
                    + (failYears.length() > 0 ? "；未更新 " + failYears : "");
        } else {
            result.message = "失败 · " + (failYears.length() > 0 ? failYears : "网络不可用")
                    + "，已保留本地数据";
        }
        Config.setHolidaySyncState(c, result.anySuccess, result.message, System.currentTimeMillis());
        LogBuffer.i("STAGE=HOLIDAY_SYNC_DONE trigger=" + trigger
                + " ok=" + result.anySuccess + " rescheduled=" + result.rescheduled
                + " msg=" + result.message);
        return result;
    }

    private static void append(StringBuilder sb, String s) {
        if (sb.length() > 0) {
            sb.append("、");
        }
        sb.append(s);
    }

    /** 同步前记下每条启用任务的下次触发，用于判断是否需要重排。 */
    private static List<long[]> snapshotNext(Context c) {
        List<long[]> out = new ArrayList<>();
        JSONArray arr = Config.dailyList(c);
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
    private static int rescheduleIfChanged(Context c, List<long[]> before) {
        int n = 0;
        JSONArray arr = Config.dailyList(c);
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
            String r = AlarmScheduler.scheduleDaily(c, o);
            n++;
            LogBuffer.i("STAGE=HOLIDAY_RESCHEDULE id=" + id
                    + " old=" + DailySchedule.format(oldNext)
                    + " new=" + DailySchedule.format(nowNext)
                    + " rule=" + DailySchedule.ruleSummary(o)
                    + " reason=DATA_UPDATED result=" + r);
        }
        return n;
    }

    // ---------------- 网络与落盘 ----------------

    private static final class Fetch {
        String body;
        String failReason = "网络不可用";
        String usedUrl = "";
    }

    private static Fetch fetch(Context c, int year) {
        Fetch f = new Fetch();
        for (String tpl : URLS) {
            String url = String.format(Locale.US, tpl, year);
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("User-Agent", "AlarmAutoClick/1.0 (Android)");
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    f.failReason = "HTTP " + code;
                    LogBuffer.i("STAGE=HOLIDAY_HTTP_FAIL year=" + year + " code=" + code
                            + " host=" + host(url));
                    continue;
                }
                String body = readBody(conn.getInputStream());
                if (body == null) {
                    f.failReason = "读取超时";
                    continue;
                }
                f.body = body;
                f.usedUrl = host(url);
                return f;
            } catch (Exception e) {
                f.failReason = e.getClass().getSimpleName();
                LogBuffer.e("STAGE=HOLIDAY_NET_FAIL year=" + year + " host=" + host(url), e);
            } finally {
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        return f;
    }

    private static String readBody(InputStream in) {
        if (in == null) {
            return null;
        }
        try (InputStream src = in) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            long total = 0;
            while ((n = src.read(buf)) > 0) {
                total += n;
                if (total > MAX_BODY_BYTES) {
                    return null;
                }
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Exception e) {
            return null;
        }
    }

    private static String host(String url) {
        try {
            return new URL(url).getHost();
        } catch (Exception e) {
            return url;
        }
    }

    /** 先写临时文件再 rename；任何一步失败都不会破坏已有的正式文件。 */
    private static boolean writeLocal(Context c, int year, String body) {
        File dir = new File(c.getFilesDir(), HolidayRepo.LOCAL_DIR);
        if (!dir.exists() && !dir.mkdirs()) {
            return false;
        }
        File tmp = new File(dir, year + ".json.tmp");
        File dst = new File(dir, year + ".json");
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(body.getBytes("UTF-8"));
                fos.getFD().sync();
            }
            if (tmp.renameTo(dst)) {
                return true;
            }
            // rename 偶发失败（目标已存在被占用）：退回覆盖写
            try (FileOutputStream fos = new FileOutputStream(dst)) {
                fos.write(body.getBytes("UTF-8"));
                fos.getFD().sync();
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return true;
        } catch (Exception e) {
            LogBuffer.e("STAGE=HOLIDAY_WRITE_FAIL year=" + year, e);
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
    }

    /** 界面展示用的一行数据状态。 */
    public static String dataStatus(Context c) {
        List<Integer> missing = HolidayRepo.missingYears(c, 400);
        StringBuilder sb = new StringBuilder();
        sb.append("本地数据：").append(HolidayRepo.yearsText(c)).append(" 已就绪")
                .append("（排程只读本地，不依赖网络）");
        if (!missing.isEmpty()) {
            sb.append("\n缺 ").append(join(missing))
                    .append(" 年数据：该年按星期规则执行，等数据发布后自动补上");
        }
        return sb.toString();
    }

    private static String join(List<Integer> list) {
        StringBuilder sb = new StringBuilder();
        for (Integer i : list) {
            if (sb.length() > 0) {
                sb.append("、");
            }
            sb.append(i);
        }
        return sb.toString();
    }
}
