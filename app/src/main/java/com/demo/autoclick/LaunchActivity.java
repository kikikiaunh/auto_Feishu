package com.demo.autoclick;

import android.app.Activity;
import android.app.KeyguardManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.view.WindowManager;

import com.demo.autoclick.application.task.TaskExecutor;
import com.demo.autoclick.common.log.LogBuffer;

/**
 * 亮屏中介页：闹钟把本页拉到前台，由本页完成
 * 1) setTurnScreenOn + setShowWhenLocked（屏幕亮起、锁屏上显示）；
 * 2) requestDismissKeyguard（仅对"无密码"锁屏有效；安全锁屏无法绕过，这是系统设计）；
 * 3) 将前台启动机会交给本轮执行器。
 */
public class LaunchActivity extends Activity {

    private final Handler h = new Handler(Looper.getMainLooper());

    private TaskExecutor execution;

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
        // 服务无法启动时由广播直接提供任务 ID。正常路径绑定当前执行器，延迟回调不能串到下一轮。
        long directId = getIntent().getLongExtra(WakeupService.EXTRA_DAILY_ID, -1L);
        execution = directId > 0 ? TaskExecutor.begin(directId, 0) : TaskExecutor.current();
        if (execution != null) {
            execution.onLaunchPage();
        }

        if (keyguardLocked && !keyguardSecure && Build.VERSION.SDK_INT >= 26) {
            km.requestDismissKeyguard(this, null);
            LogBuffer.i("STAGE=KEYGUARD_DISMISS_REQUESTED");
        } else if (keyguardSecure) {
            LogBuffer.i("STAGE=KEYGUARD_SECURE_SKIPPED reason=secure_lock_cannot_be_bypassed");
        }

        h.postDelayed(this::launchTargetApp, 800);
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
