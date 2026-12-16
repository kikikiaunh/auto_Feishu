package com.aunh.timedwake;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.content.Context;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.OperationCanceledException;

import com.aunh.timedwake.application.schedule.ScheduleManager;
import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.feature.holiday.HolidaySync;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** 同一进程内各个同步来源串行写文件。运行实例的登记、停止和完成只在主线程处理。 */
public class HolidayJobService extends JobService {
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(
            runnable -> new Thread(runnable, "holiday-sync"));
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<Integer, Run> runs = new HashMap<>();

    private static final class Run {
        final CancellationSignal signal = new CancellationSignal();
        Future<?> future;

        void stop() {
            synchronized (signal) {
                signal.cancel();
            }
            future.cancel(true);
        }
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        int id = params.getJobId();
        Run run = new Run();
        Run old = runs.put(id, run);
        if (old != null) {
            old.stop();
        }
        Context app = getApplicationContext();
        run.future = WORKER.submit(() -> {
            try {
                run.signal.throwIfCanceled();
                List<long[]> before = ScheduleManager.snapshotNext(app);
                int updated = HolidaySync.runSync(app, run.signal);
                main.post(() -> complete(params, run, before, updated));
            } catch (OperationCanceledException ignored) {
                // 系统已停止此实例，不再向 JobScheduler 提交完成回调。
            } catch (RuntimeException e) {
                LogBuffer.e("STAGE=HOLIDAY_JOB_FAIL id=" + id, e);
                main.post(() -> complete(params, run, null, 0));
            }
        });
        return true;
    }

    private void complete(JobParameters params, Run run, List<long[]> before, int updated) {
        int id = params.getJobId();
        if (runs.get(id) != run) {
            return;
        }
        runs.remove(id);
        try {
            if (before != null) {
                // 重新读取最新启用状态，避免旧快照把用户刚刚删除或关闭的任务重新排入系统。
                int count = updated > 0 ? ScheduleManager.rescheduleIfChanged(this, before) : 0;
                Config.setHolidayLastSyncAt(this, System.currentTimeMillis());
                LogBuffer.i("STAGE=HOLIDAY_SYNC_DONE id=" + id + " updatedYears=" + updated + " rescheduled=" + count);
            }
        } finally {
            jobFinished(params, false);
        }
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        Run run = runs.remove(params.getJobId());
        if (run != null) {
            run.stop();
        }
        return false;
    }

    @Override
    public void onDestroy() {
        for (Run run : runs.values()) {
            run.stop();
        }
        runs.clear();
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
