package com.aunh.timedwake.application.task;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;

import com.aunh.timedwake.ClickAccessibilityService;
import com.aunh.timedwake.application.schedule.ScheduleManager;
import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.task.TaskRepository;
import com.aunh.timedwake.platform.notification.TaskAlerts;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.TimeUnit;

/** 补救入口不要求联网。周期由系统决定，不能替代精确闹钟。 */
public final class TaskHealthChecker extends JobService {
    private static final int JOB_ID = 4210;

    public static void updateJob(Context c) {
        JSONArray tasks = TaskRepository.dailyList(c);
        if (tasks == null) {
            // 读取失败时保留原有定期检查，不按空列表取消。
            return;
        }
        boolean enabled = false;
        for (int i = 0; i < tasks.length(); i++) {
            JSONObject task = tasks.optJSONObject(i);
            if (task.optBoolean("on", true)) {
                enabled = true;
                break;
            }
        }
        JobScheduler jobs = c.getSystemService(JobScheduler.class);
        if (jobs == null) {
            return;
        }
        try {
            JobInfo existing = jobs.getPendingJob(JOB_ID);
            if (!enabled) {
                if (existing != null) {
                    jobs.cancel(JOB_ID);
                }
                return;
            }
            if (existing == null) {
                JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(c, TaskHealthChecker.class))
                        .setPersisted(true).setPeriodic(TimeUnit.MINUTES.toMillis(15)).build();
                if (jobs.schedule(job) != JobScheduler.RESULT_SUCCESS) {
                    LogBuffer.i("STAGE=HEALTH_JOB_REJECTED");
                }
            }
        } catch (RuntimeException e) {
            LogBuffer.e("STAGE=HEALTH_JOB_REGISTER_FAIL", e);
        }
    }

    public static int check(Context c, boolean rebuild) {
        updateJob(c);
        // 迁移本身就会重排全部任务，不再对同一批任务执行第二次登记。
        if (ScheduleManager.needsMigration(c)) {
            int scheduled = ScheduleManager.scheduleAll(c);
            TaskScheduler.dispatch(c);
            return scheduled;
        }
        return TaskRecovery.reconcile(c, rebuild, null);
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        if (!ClickAccessibilityService.isEnabled(this)) {
            TaskAlerts.show(this, 0, 0, "ACCESSIBILITY_NOT_ENABLED");
        } else if (!ClickAccessibilityService.isConnected()) {
            TaskAlerts.show(this, 0, 0, "DISCONNECTED");
        }
        TaskRecovery.reconcile(this, false, null);
        return false;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return false;
    }
}
