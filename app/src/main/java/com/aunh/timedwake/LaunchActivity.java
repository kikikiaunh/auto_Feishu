package com.aunh.timedwake;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.view.WindowManager;

import com.aunh.timedwake.application.task.TaskExecutor;
import com.aunh.timedwake.common.log.LogBuffer;

/**
 * 亮屏中介页：闹钟把本页拉到前台，由本页完成
 * 1) setTurnScreenOn + setShowWhenLocked（屏幕亮起、锁屏上显示）；
 * 2) requestDismissKeyguard（仅对"无密码"锁屏有效；安全锁屏无法绕过，这是系统设计）；
 * 3) 将前台启动机会交给本轮执行器。
 */
public class LaunchActivity extends Activity {

    public static final String EXTRA_EXECUTION_ID = "execution_id";

    private final Handler h = new Handler(Looper.getMainLooper());

    private TaskExecutor execution;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_launch);
        bindExecution(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        bindExecution(intent);
    }

    private void bindExecution(Intent intent) {
        TaskExecutor active = TaskExecutor.current();
        String id = intent.getStringExtra(EXTRA_EXECUTION_ID);
        if (active == null || !active.accepts(id)) {
            if (execution == null || execution != active) {
                finish();
            }
            return;
        }
        if (execution == active) {
            return;
        }
        // singleTask 复用时先清除前一轮的延迟打开及延迟关闭回调。
        h.removeCallbacksAndMessages(null);
        execution = active;
        execution.onLaunchPage();

        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        KeyguardManager km = getSystemService(KeyguardManager.class);
        PowerManager pm = getSystemService(PowerManager.class);
        boolean keyguardLocked = km != null && km.isKeyguardLocked();
        boolean keyguardSecure = km != null && km.isKeyguardSecure();
        LogBuffer.i("STAGE=LAUNCH_ACTIVITY_BOUND keyguardLocked=" + keyguardLocked
                + " keyguardSecure=" + keyguardSecure
                + " screenOn=" + (pm != null && pm.isInteractive()));

        if (keyguardLocked && !keyguardSecure && Build.VERSION.SDK_INT >= 26) {
            km.requestDismissKeyguard(this, null);
            LogBuffer.i("STAGE=KEYGUARD_DISMISS_REQUESTED");
        } else if (keyguardLocked && keyguardSecure) {
            LogBuffer.i("STAGE=KEYGUARD_SECURE_SKIPPED reason=secure_lock_cannot_be_bypassed");
        }

        h.postDelayed(this::launchTargetApp, 800);
    }

    @Override
    protected void onDestroy() {
        h.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void launchTargetApp() {
        if (execution == null || execution != TaskExecutor.current()) {
            finish();
            return;
        }
        if (!execution.launch(this)) {
            finish();
            return;
        }
        // 实测：startActivity 后立刻 finish() 会把目标页的启动事务一起丢掉，
        // 这里延迟收尾，保证目标应用真正上屏后再退出。
        h.postDelayed(this::finish, 1500);
    }
}
