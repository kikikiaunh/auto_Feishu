package com.demo.autoclick;

import android.app.job.JobParameters;
import android.app.job.JobService;

import com.demo.autoclick.common.log.LogBuffer;
import com.demo.autoclick.feature.holiday.HolidaySync;

/** JobScheduler 的执行壳：真正同步在工作线程跑，跑完再 jobFinished。 */
public class HolidayJobService extends JobService {

    @Override
    public boolean onStartJob(final JobParameters params) {
        LogBuffer.i("STAGE=HOLIDAY_JOB_START id=" + params.getJobId());
        final android.content.Context ctx = getApplicationContext();
        new Thread(() -> {
            try {
                HolidaySync.runSync(ctx, "JOB id=" + params.getJobId());
            } catch (Throwable t) {
                LogBuffer.e("STAGE=HOLIDAY_JOB_FAIL id=" + params.getJobId(), t);
            } finally {
                jobFinished(params, false);
            }
        }, "holiday-sync").start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        LogBuffer.i("STAGE=HOLIDAY_JOB_STOP id=" + params.getJobId());
        return false;
    }
}
