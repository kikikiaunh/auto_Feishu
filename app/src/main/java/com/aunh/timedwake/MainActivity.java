package com.aunh.timedwake;

import android.app.Activity;
import android.os.Bundle;

import com.aunh.timedwake.application.schedule.ScheduleManager;
import com.aunh.timedwake.feature.holiday.HolidaySync;
import com.aunh.timedwake.ui.home.HomeScreen;
import com.aunh.timedwake.ui.permission.PermissionPanel;
import com.aunh.timedwake.ui.settings.AdvancedSettings;

/** 保持桌面入口和系统组件名不变，界面各区域独立处理交互。 */
public class MainActivity extends Activity {

    private HomeScreen home;
    private PermissionPanel permissions;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        ScheduleManager.migrateIfNeeded(this);
        permissions = new PermissionPanel(this, savedInstanceState);
        AdvancedSettings.bind(this);
        home = new HomeScreen(this);
        // 有网时自动更新节假日数据：每天一次 + 开机一次 + 30 天兜底
        HolidaySync.ensurePeriodic(this);
        HolidaySync.maybeSyncIfStale(this);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        this.permissions.onPermissionResult(requestCode);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        permissions.saveState(outState);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 恢复试打开确认框前，先让首页加载当前目标名称。
        home.resume();
        permissions.resume();
    }

    @Override
    protected void onPause() {
        permissions.pause();
        home.pause();
        super.onPause();
    }
}
