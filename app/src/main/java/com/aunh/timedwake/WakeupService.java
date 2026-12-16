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
    private static final String CHANNEL_ID = "demo_alarm_channel";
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
        b.setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("正在执行定时任务")
                .setContentText(execution == null ? "正在检查定时任务" :
                        "本轮停留 " + execution.context().stayMinutes + " 分钟，队列结束后自动熄屏")
                .setOngoing(true)
                .setContentIntent(contentPi);
        if (execution != null && execution.context().status() == TaskContext.Status.PENDING) {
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
        power.acquire(this, request.stayMinutes);
        execution.scheduleWakeup(this::startLaunchActivity, this::retryLaunchActivity, this::handoff);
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

    /** 严格停留到期再交接。下一轮开始前不执行锁屏，只有队列为空时才熄屏。 */
    private void handoff() {
        execution = null;
        if (startNext()) {
            return;
        }
        ClickAccessibilityService.performAutoExit();
        power.release("AFTER_AUTO_EXIT");
        shutdown.postDelayed(this::finishJob, 5000L);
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
