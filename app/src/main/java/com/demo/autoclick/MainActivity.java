package com.demo.autoclick;

import android.app.Activity;
import android.os.Bundle;

import com.demo.autoclick.application.schedule.ScheduleManager;
import com.demo.autoclick.feature.holiday.HolidaySync;
import com.demo.autoclick.ui.home.HomeScreen;
import com.demo.autoclick.ui.permission.PermissionPanel;
import com.demo.autoclick.ui.settings.AdvancedSettings;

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
        home = new HomeScreen(this, permissions);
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
        permissions.resume();
        home.resume();
    }

    @Override
    protected void onPause() {
        permissions.pause();
        home.pause();
        super.onPause();
    }
}
