package com.demo.autoclick;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.KeyguardManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

/**
 * 唤醒执行的前台服务：
 * 1) 先拿带 ACQUIRE_CAUSES_WAKEUP 的 wakelock，把屏幕点亮（不依赖 Activity 能否前台）；
 * 2) 再拉起 LaunchActivity，由它 setTurnScreenOn/setShowWhenLocked + requestDismissKeyguard 完成上屏；
 * 3) 失败重试一次，并从系统侧记录状态，方便 logcat 判定卡在哪一环。
 *
 * 对外还暴露"当前是否正在执行"，供主页任务卡显示"正在执行"与倒计时。
 */
public class WakeupService extends Service {

    /** 每日任务唤醒后停留的分钟数，到时退出并熄屏。 */
    public static final String EXTRA_STAY_MIN = "stay_min";
    /** 每日任务 id，供首页标识正在执行的任务。 */
    public static final String EXTRA_DAILY_ID = "daily_id";
    /** 主页"立即结束并熄屏"用。 */
    public static final String ACTION_STOP_EARLY = "com.demo.autoclick.STOP_EARLY";

    private static final String CHANNEL_ID = "demo_alarm_channel";
    private static final int NOTIFICATION_ID = 101;

    public static volatile boolean launchActivityCalled = false;

    public static volatile boolean RUNNING = false;
    public static volatile long RUNNING_TASK_ID = -1L;
    public static volatile long RUNNING_SINCE = 0L;
    public static volatile int RUNNING_STAY_MIN = 0;

    private final Handler h = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wakeLock;
    private int stayMin = 0;

    public static boolean isRunning() {
        return RUNNING;
    }

    /** 主页按钮：提前结束当前执行并熄屏。 */
    public static void requestStopEarly(Context c) {
        if (!RUNNING) {
            LogBuffer.i("STAGE=STOP_EARLY_IGNORED reason=NOT_RUNNING");
            return;
        }
        try {
            Intent i = new Intent(c, WakeupService.class).setAction(ACTION_STOP_EARLY);
            if (Build.VERSION.SDK_INT >= 26) {
                c.startForegroundService(i);
            } else {
                c.startService(i);
            }
            LogBuffer.i("STAGE=STOP_EARLY_REQUESTED");
        } catch (Exception e) {
            LogBuffer.e("STAGE=STOP_EARLY_FAIL", e);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        startForegroundWithNotification();
    }

    private void startForegroundWithNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "定时唤醒任务",
                    NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("闹钟触发后的唤醒执行通知");
            nm.createNotificationChannel(ch);
        }
        Intent openApp = new Intent(this, MainActivity.class);
        PendingIntent contentPi = PendingIntent.getActivity(this, 11, openApp,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        // 全屏 Intent：闹钟类应用被系统允许直接在中介页上屏，锁屏上也显示，
        // 比"后台 startActivity + 悬浮窗豁免"更可靠，也不依赖厂商的"后台弹出界面"开关。
        Intent launch = new Intent(this, LaunchActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_NO_HISTORY);
        PendingIntent fullScreenPi = PendingIntent.getActivity(this, 12, launch,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        Notification n = b.setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("正在执行定时任务")
                .setContentText(stayMin > 0
                        ? "已打开目标应用，将停留 " + stayMin + " 分钟后自动熄屏"
                        : "正在点亮屏幕并打开目标应用")
                .setOngoing(true)
                .setContentIntent(contentPi)
                .setFullScreenIntent(fullScreenPi, true)
                .build();
        startForeground(NOTIFICATION_ID, n);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP_EARLY.equals(intent.getAction())) {
            LogBuffer.i("STAGE=STOP_EARLY_EXEC");
            autoExit();
            finishJob();
            return START_NOT_STICKY;
        }

        stayMin = intent == null ? 0 : intent.getIntExtra(EXTRA_STAY_MIN, 0);
        long dailyId = intent == null ? -1L : intent.getLongExtra(EXTRA_DAILY_ID, -1L);
        // 每日任务必须有有效的停留时间，缺失时结束服务，避免立即熄屏。
        if (stayMin <= 0) {
            finishJob();
            return START_NOT_STICKY;
        }
        // 连续多次触发时，上一轮留下的 autoExit / finishJob / 重试回调必须先清掉，
        // 否则旧定时器会把新的一轮提前退出，而旧的 wakeLock 对象也会因引用被覆盖而泄漏
        h.removeCallbacksAndMessages(null);
        ClickAccessibilityService.cancelJob();
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
            LogBuffer.i("STAGE=WAKE_WAKELOCK_PREV_RELEASED");
        }
        RUNNING = true;
        RUNNING_TASK_ID = dailyId;
        RUNNING_STAY_MIN = stayMin;
        RUNNING_SINCE = System.currentTimeMillis();
        LogBuffer.i("STAGE=SERVICE_START stayMin=" + stayMin + " dailyId=" + dailyId);
        // 取得每日任务的停留时间后更新前台通知。
        startForegroundWithNotification();
        launchActivityCalled = false;

        long stayMs = stayMin * 60000L;
        PowerManager pm = getSystemService(PowerManager.class);
        if (pm != null) {
            wakeLock = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                            | PowerManager.ACQUIRE_CAUSES_WAKEUP
                            | PowerManager.ON_AFTER_RELEASE,
                    "AlarmClickDemo:wakeup");
            wakeLock.setReferenceCounted(false);
            try {
                // 停留期间保持亮屏，否则屏幕超时会先熄灭，停留就没有意义了
                wakeLock.acquire(stayMs + 60000L);
                LogBuffer.i("STAGE=WAKE_WAKELOCK_ACQUIRED screenOnNow=" + pm.isInteractive());
            } catch (Exception e) {
                LogBuffer.e("STAGE=WAKE_WAKELOCK_FAIL", e);
            }
        }

        h.postDelayed(this::startLaunchActivity, 400);
        h.postDelayed(this::retryLaunchActivity, 2500);
        h.postDelayed(this::autoExit, stayMs);
        h.postDelayed(this::finishJob, stayMs + 5000L);
        return START_NOT_STICKY;
    }

    private void startLaunchActivity() {
        Intent i = new Intent(this, LaunchActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_NO_HISTORY);
        try {
            startActivity(i);
            LogBuffer.i("STAGE=LAUNCH_ACTIVITY_CALLED");
        } catch (Exception e) {
            // Android 14 后台启动限制被拦截时不一定抛异常，需结合 WindowManager 日志判断
            LogBuffer.e("STAGE=LAUNCH_ACTIVITY_THROW", e);
        }
    }

    private void retryLaunchActivity() {
        if (!launchActivityCalled) {
            // 走到这里说明中介页没被创建成功：把"是被谁拦的"所需证据一次性落进日志
            KeyguardManager km = getSystemService(KeyguardManager.class);
            boolean locked = km != null && km.isKeyguardLocked();
            boolean secure = km != null && km.isKeyguardSecure();
            PowerManager pm = getSystemService(PowerManager.class);
            LogBuffer.i("STAGE=LAUNCH_BLOCKED keyguardLocked=" + locked
                    + " keyguardSecure=" + secure
                    + " fsiGranted=" + MiuiCompat.isFullScreenIntentAllowed(this)
                    + " " + MiuiCompat.state(this)
                    + " screenOn=" + (pm != null && pm.isInteractive()));
            LogBuffer.i("STAGE=RETRY_LAUNCH_ACTIVITY");
            startLaunchActivity();
        } else {
            LogBuffer.i("STAGE=LAUNCH_ACTIVITY_CONFIRMED");
        }
    }

    /** 停留时间到：用无障碍全局动作退出并熄屏（不用 force-stop，避免需要系统权限）。 */
    private void autoExit() {
        // 两轮动作共用原停留时间，结束时先停止尚未完成的切换和点击，再退出熄屏。
        ClickAccessibilityService.cancelJob();
        boolean ok = ClickAccessibilityService.performAutoExit();
        LogBuffer.i("STAGE=AUTO_EXIT_TRIGGER stayMin=" + stayMin + " ok=" + ok);
        // 已经把熄屏指令交给系统，此时必须立刻松开亮屏锁，
        // 否则自己持有的 SCREEN_BRIGHT_WAKE_LOCK 会把刚熄掉的屏幕顶回来，出现"到点了屏幕又亮"
        releaseWakeLock("AFTER_AUTO_EXIT");
    }

    private void releaseWakeLock(String why) {
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
            LogBuffer.i("STAGE=WAKE_WAKELOCK_RELEASED reason=" + why);
        }
    }

    private void finishJob() {
        LogBuffer.i("STAGE=SERVICE_FINISH a11yDone=" + ClickAccessibilityService.hasFinishedSequence());
        RUNNING = false;
        RUNNING_TASK_ID = -1L;
        RUNNING_STAY_MIN = 0;
        RUNNING_SINCE = 0L;
        releaseWakeLock("FINISH");
        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        h.removeCallbacksAndMessages(null);
        ClickAccessibilityService.cancelJob();
        RUNNING = false;
        RUNNING_TASK_ID = -1L;
        RUNNING_STAY_MIN = 0;
        RUNNING_SINCE = 0L;
        releaseWakeLock("DESTROY");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
