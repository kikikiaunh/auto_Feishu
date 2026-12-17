package com.aunh.timedwake;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import com.aunh.timedwake.application.task.TaskContext;
import com.aunh.timedwake.application.task.TaskExecutor;
import com.aunh.timedwake.application.task.TaskRequest;
import com.aunh.timedwake.application.task.TaskScheduler;
import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.platform.compat.MiuiCompat;
import com.aunh.timedwake.platform.power.WakeLockController;

/**
 * 唤醒执行的前台服务：
 * 1) 先拿带 ACQUIRE_CAUSES_WAKEUP 的 wakelock，把屏幕点亮（不依赖 Activity 能否前台）；
 * 2) 再拉起 LaunchActivity，由它 setTurnScreenOn/setShowWhenLocked + requestDismissKeyguard 完成上屏；
 * 3) 失败重试一次，并从系统侧记录状态，方便 logcat 判定卡在哪一环。
 * 运行状态及执行顺序由 TaskExecutor 维护，服务只持有对应的通知和唤醒锁。
 */
public class WakeupService extends Service {

    private final Handler shutdown = new Handler(Looper.getMainLooper());
    public static final String CHANNEL_ID = "demo_alarm_channel";
    private static final int NOTIFICATION_ID = 101;

    private TaskExecutor execution;
    private final WakeLockController power = new WakeLockController();

    /** 首页与执行器在同一主线程，提前结束只作用于点击时的当前轮次。 */
    public static void requestStopEarly() {
        TaskExecutor active = TaskExecutor.current();
        if (active != null) {
            active.stopEarly();
        }
    }

    private Intent launchIntent() {
        String executionId = execution.context().executionId;
        return new Intent(this, LaunchActivity.class)
                .setData(Uri.parse("autoclick://execution/" + executionId))
                .putExtra(LaunchActivity.EXTRA_EXECUTION_ID, executionId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_NO_HISTORY);
    }

    private void startForegroundWithNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, getString(R.string.app_name) + " · 定时任务",
                    NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("闹钟触发后的唤醒执行通知");
            nm.createNotificationChannel(ch);
        }
        Intent openApp = new Intent(this, MainActivity.class);
        PendingIntent contentPi = PendingIntent.getActivity(this, 11, openApp,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        TaskContext task = execution == null ? null : execution.context();
        if (task == null) {
            b.setContentTitle("正在检查定时任务");
        } else if (task.staying()) {
            // 停留阶段更新同一条通知，移除全屏入口，交给系统显示剩余时间。
            b.setContentTitle(task.status() == TaskContext.Status.SUCCESS ? "任务执行成功" : "部分账号考勤未完成")
                    .setContentText("完成后停留中，到期后执行下一项或熄屏")
                    .setWhen(System.currentTimeMillis() + task.remainingMs())
                    .setUsesChronometer(true).setChronometerCountDown(true).setOnlyAlertOnce(true);
        } else {
            String detail = task.stayMinutes == 0 ? "完成后立即执行下一项或熄屏" : "完成后停留 " + task.stayMinutes + " 分钟";
            b.setContentTitle("正在执行定时任务").setContentText(detail);
        }
        b.setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setOngoing(true)
                .setContentIntent(contentPi);
        if (task != null && task.status() == TaskContext.Status.PENDING) {
            PendingIntent fullScreen = PendingIntent.getActivity(this, 12, launchIntent(),
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            b.setFullScreenIntent(fullScreen, true);
        }
        startForeground(NOTIFICATION_ID, b.build());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // 服务请求可能先后到达。正在停留时不替换执行器，也不刷新整轮计时。
        if (execution == null && !startNext()) {
            startForegroundWithNotification();
            finishJob();
        }
        return START_NOT_STICKY;
    }

    private boolean startNext() {
        if (TaskExecutor.current() != null) {
            return false;
        }
        TaskRequest request = TaskScheduler.next(this);
        if (request == null) {
            return false;
        }
        shutdown.removeCallbacksAndMessages(null);
        execution = TaskExecutor.begin(this, request);
        startForegroundWithNotification();
        power.acquire(this, execution.context().wakeDurationMs());
        execution.scheduleWakeup(this::startLaunchActivity, this::retryLaunchActivity, this::startForegroundWithNotification, this::handoff);
        return true;
    }

    private void startLaunchActivity() {
        try {
            startActivity(launchIntent());
        } catch (Exception e) {
            // Android 14 后台启动限制被拦截时不一定抛异常，需结合 WindowManager 日志判断
            LogBuffer.e("STAGE=LAUNCH_ACTIVITY_THROW", e);
        }
    }

    private void retryLaunchActivity() {
        // 走到这里说明中介页没被创建成功：把"是被谁拦的"所需证据一次性落进日志
        KeyguardManager km = getSystemService(KeyguardManager.class);
        boolean locked = km != null && km.isKeyguardLocked();
        boolean secure = km != null && km.isKeyguardSecure();
        PowerManager pm = getSystemService(PowerManager.class);
        LogBuffer.i("STAGE=RETRY_LAUNCH_ACTIVITY reason=LAUNCH_PAGE_NOT_SEEN keyguardLocked=" + locked
                + " keyguardSecure=" + secure
                + " fsiGranted=" + MiuiCompat.isFullScreenIntentAllowed(this)
                + " " + MiuiCompat.state(this)
                + " screenOn=" + (pm != null && pm.isInteractive()));
        startLaunchActivity();
    }

    /** 停留到期或无需停留时交接。下一轮开始前不执行锁屏，只有队列为空时才熄屏。 */
    private void handoff() {
        execution = null;
        if (startNext()) {
            return;
        }
        ClickAccessibilityService.performAutoExit();
        power.release("AFTER_AUTO_EXIT");
        // 到期立即撤掉倒计时，保留原有服务退出缓冲，下一轮接管时会取消该回调。
        stopForeground(true);
        shutdown.postDelayed(() -> stopSelf(), 5000L);
    }

    private void finishJob() {
        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        shutdown.removeCallbacksAndMessages(null);
        if (execution != null) {
            execution.close();
            execution = null;
            TaskScheduler.clearPending();
        }
        power.release("DESTROY");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
