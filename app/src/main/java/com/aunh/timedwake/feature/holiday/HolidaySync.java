package com.aunh.timedwake.feature.holiday;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.os.CancellationSignal;
import android.util.Pair;

import com.aunh.timedwake.HolidayJobService;
import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.data.holiday.HolidayRepo;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Calendar;
import java.util.Locale;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;

/**
 * 节假日数据由系统联网任务自动更新，首次使用、开机、覆盖安装和长期未同步时补充调度。
 *
 * 原则：
 * - 只在「年份正确 + days 非空」时才写本地文件，写临时文件再 rename，失败/超时/空数据一律保留旧文件；
 * - 同步只更新数据，不改变任何任务是否执行的前提；排程判定永远只读本地；
 * - 同步成功后对比每条任务的下次触发时间，变了就重排并记日志。
 */
public final class HolidaySync {

    public static final int JOB_PERIODIC = 4201;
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

    private HolidaySync() {
    }

    // ---------------- 任务调度 ----------------

    /** 注册需要联网的周期任务，实际运行时间由系统调度。 */
    public static void ensurePeriodic(Context c) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js == null) {
            LogBuffer.i("STAGE=HOLIDAY_JOB_SKIP id=" + JOB_PERIODIC + " reason=NO_JOB_SCHEDULER");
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
            return;
        }
        if (pending != null) {
            // 替换旧版弹性窗口过大的周期任务。
            js.cancel(JOB_PERIODIC);
        }
        try {
            JobInfo job = new JobInfo.Builder(JOB_PERIODIC,
                    new ComponentName(c, HolidayJobService.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    // 请求 24 小时周期，具体弹性窗口由系统决定。
                    .setPeriodic(interval, flex)
                    .build();
            if (js.schedule(job) != JobScheduler.RESULT_SUCCESS) {
                LogBuffer.i("STAGE=HOLIDAY_JOB_REGISTER_FAIL id=" + JOB_PERIODIC + " reason=REJECTED");
            }
        } catch (Exception e) {
            LogBuffer.e("STAGE=HOLIDAY_JOB_REGISTER_FAIL id=" + JOB_PERIODIC, e);
        }
    }

    /** 开机后立刻尝试一次，避免只在 24h 周期里等。 */
    public static void scheduleBootOnce(Context c) {
        scheduleOnce(c, JOB_BOOT);
    }

    /** 兜底：距上次同步超过 30 天（例如周期任务被系统杀掉/被限流）就在有网时补一次。 */
    public static void maybeSyncIfStale(Context c) {
        long last = Config.holidayLastSyncAt(c);
        long age = System.currentTimeMillis() - last;
        if (last > 0L && age < STALE_MS) {
            return;
        }
        scheduleOnce(c, JOB_STALE);
    }

    private static void scheduleOnce(Context c, int jobId) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js == null) {
            LogBuffer.i("STAGE=HOLIDAY_JOB_SKIP id=" + jobId + " reason=NO_JOB_SCHEDULER");
            return;
        }
        try {
            // 同 id 只保留一个待执行任务，避免重启/多次进界面后堆积重复的一次性任务
            js.cancel(jobId);
            JobInfo job = new JobInfo.Builder(jobId, new ComponentName(c, HolidayJobService.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .build();
            if (js.schedule(job) != JobScheduler.RESULT_SUCCESS) {
                LogBuffer.i("STAGE=HOLIDAY_JOB_ONCE_FAIL id=" + jobId + " reason=REJECTED");
            }
        } catch (Exception e) {
            LogBuffer.e("STAGE=HOLIDAY_JOB_ONCE_FAIL id=" + jobId, e);
        }
    }

    // ---------------- 同步主体 ----------------

    /** 逐年校验并替换当年和下一年的数据，返回实际更新、内容未变的年份数。 */
    public static Pair<Integer, Integer> runSync(Context c, CancellationSignal signal) {
        int y0 = Calendar.getInstance().get(Calendar.YEAR);
        int updatedYears = 0;
        int unchangedYears = 0;

        for (int y = y0; y <= y0 + 1; y++) {
            signal.throwIfCanceled();
            String body = fetch(y, signal);
            signal.throwIfCanceled();
            if (body == null) {
                continue;
            }
            if (HolidayRepo.parse(body, y) == null) {
                LogBuffer.i("STAGE=HOLIDAY_SYNC_YEAR_INVALID year=" + y + " action=keep_old");
                continue;
            }
            int result = HolidayRepo.writeLocal(c, y, body, signal);
            if (result > 0) {
                // 各年份独立提交。在下一次可取消操作前刷新缓存，避免后续年份取消后仍沿用旧日历。
                HolidayRepo.reload(c);
                updatedYears++;
            } else if (result == 0) {
                unchangedYears++;
            }
        }

        signal.throwIfCanceled();
        return Pair.create(updatedYears, unchangedYears);
    }

    // ---------------- 网络读取 ----------------

    private static String fetch(int year, CancellationSignal signal) {
        for (String tpl : URLS) {
            signal.throwIfCanceled();
            URL url = null;
            HttpURLConnection conn = null;
            try {
                url = new URL(String.format(Locale.US, tpl, year));
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestProperty("User-Agent", "AlarmAutoClick/1.0 (Android)");
                // onStopJob 运行在主线程，关闭阻塞中的网络连接交给后台，避免拖住系统回调。
                HttpURLConnection active = conn;
                signal.setOnCancelListener(() -> ForkJoinPool.commonPool().execute(active::disconnect));
                signal.throwIfCanceled();
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    LogBuffer.i("STAGE=HOLIDAY_HTTP_FAIL year=" + year + " code=" + code
                            + " host=" + url.getHost());
                    continue;
                }
                return readBody(conn.getInputStream(), signal);
            } catch (Exception e) {
                signal.throwIfCanceled();
                // 保留原始异常类型，区分超时、响应过大与其他读取错误，随后尝试下一数据源。
                LogBuffer.e("STAGE=HOLIDAY_NET_FAIL year=" + year + " host=" + (url == null ? "unknown" : url.getHost()), e);
            } finally {
                signal.setOnCancelListener(null);
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        return null;
    }

    private static String readBody(InputStream in, CancellationSignal signal) throws IOException {
        if (in == null) {
            throw new IOException("Missing response stream");
        }
        try (InputStream src = in) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            long total = 0;
            while ((n = src.read(buf)) > 0) {
                signal.throwIfCanceled();
                total += n;
                if (total > MAX_BODY_BYTES) {
                    throw new IOException("Response exceeds " + MAX_BODY_BYTES + " bytes");
                }
                bos.write(buf, 0, n);
            }
            return new String(bos.toByteArray(), "UTF-8");
        }
    }
}
