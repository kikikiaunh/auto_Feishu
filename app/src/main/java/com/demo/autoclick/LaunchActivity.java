package com.demo.autoclick;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.view.WindowManager;

/**
 * 亮屏中介页：闹钟把本页拉到前台，由本页完成
 * 1) setTurnScreenOn + setShowWhenLocked（屏幕亮起、锁屏上显示）；
 * 2) requestDismissKeyguard（仅对"无密码"锁屏有效；安全锁屏无法绕过，这是系统设计）；
 * 3) 先把定时任务交给无障碍服务，再通过前台 Activity 拉起目标应用。
 */
public class LaunchActivity extends Activity {

    private final Handler h = new Handler(Looper.getMainLooper());
    /** 全屏 Intent 与 Service 直启可能同时到达，避免重复执行一次点击序列。 */
    private static volatile long lastTargetLaunchAt = 0L;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_launch);

        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        KeyguardManager km = getSystemService(KeyguardManager.class);
        PowerManager pm = getSystemService(PowerManager.class);
        boolean keyguardLocked = km != null && km.isKeyguardLocked();
        boolean keyguardSecure = km != null && km.isKeyguardSecure();
        LogBuffer.i("STAGE=LAUNCH_ACTIVITY_ONCREATE keyguardLocked=" + keyguardLocked
                + " keyguardSecure=" + keyguardSecure
                + " screenOn=" + (pm != null && pm.isInteractive()));
        WakeupService.launchActivityCalled = true;

        if (keyguardLocked && !keyguardSecure && Build.VERSION.SDK_INT >= 26) {
            km.requestDismissKeyguard(this, null);
            LogBuffer.i("STAGE=KEYGUARD_DISMISS_REQUESTED");
        } else if (keyguardSecure) {
            LogBuffer.i("STAGE=KEYGUARD_SECURE_SKIPPED reason=secure_lock_cannot_be_bypassed");
        }

        h.postDelayed(this::launchTargetApp, 800);
    }

    private void launchTargetApp() {
        if (System.currentTimeMillis() - lastTargetLaunchAt < 3000L) {
            LogBuffer.i("STAGE=TARGET_LAUNCH_SKIPPED reason=DUPLICATE_WITHIN_3S");
            finish();
            return;
        }
        lastTargetLaunchAt = System.currentTimeMillis();
        String pkg = Config.targetPackage(this);
        String act = Config.targetActivity(this);
        Intent intent;
        if (act != null && !act.trim().isEmpty()) {
            intent = new Intent().setComponent(new ComponentName(pkg, act.trim()));
        } else {
            // 显式指定包名 + 桌面入口，等价于"显式 Intent"且无需知道 Activity 类名
            intent = getPackageManager().getLaunchIntentForPackage(pkg);
        }
        if (intent == null) {
            LogBuffer.i("STAGE=TARGET_LAUNCH_FAIL reason=no_launch_intent pkg=" + pkg);
            finish();
            return;
        }
        // 中介页此刻仍在前台，直接压栈比 NEW_TASK 的跨任务切换更可靠（MIUI 上后者会被丢弃）。
        // 从"真正后台"启动目标应用的场景由本页自身被服务拉起时已经过悬浮窗豁免，详见 README 说明。
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);

        // 全屏通知和服务直启共用本进程的运行任务 ID。服务启动失败时由接收器在 Intent 中携带 ID。
        long taskId = getIntent().getLongExtra(WakeupService.EXTRA_DAILY_ID, WakeupService.RUNNING_TASK_ID);
        ClickAccessibilityService.beginJob(Config.steps(this), pkg, taskId);
        try {
            startActivity(intent);
            LogBuffer.i("STAGE=TARGET_LAUNCHED pkg=" + pkg + " act=" + act);
        } catch (Exception e) {
            ClickAccessibilityService.cancelJob();
            LogBuffer.e("STAGE=TARGET_LAUNCH_THROW pkg=" + pkg, e);
        }
        // 实测：startActivity 后立刻 finish() 会把目标页的启动事务一起丢掉，
        // 这里延迟收尾，保证目标应用真正上屏后再退出。
        h.postDelayed(this::finish, 1500);
    }
}
