package com.aunh.timedwake;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;

import com.aunh.timedwake.application.task.TaskHealthChecker;
import com.aunh.timedwake.feature.holiday.HolidaySync;
import com.aunh.timedwake.platform.permission.PermissionManager;
import com.aunh.timedwake.ui.home.HomeScreen;
import com.aunh.timedwake.ui.permission.PermissionPanel;
import com.aunh.timedwake.ui.settings.AdvancedSettings;

/** 保持桌面入口和系统组件名不变，界面各区域独立处理交互。 */
public class MainActivity extends Activity {

    private HomeScreen home;
    private PermissionManager permissions;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        PermissionPanel panel = new PermissionPanel(this, item -> permissions.request(item));
        permissions = new PermissionManager(this, savedInstanceState, panel::render);
        // 系统设置期间首页被回收时，返回后继续展示原来的权限表格。检测结果不会随界面恢复。
        if (savedInstanceState != null && savedInstanceState.getBoolean("permissionsExpanded")) {
            findViewById(R.id.ll_permission_panel).setVisibility(View.VISIBLE);
            findViewById(R.id.tv_permission_arrow).setRotation(90f);
        }
        AdvancedSettings.bind(this);
        home = new HomeScreen(this, permissions::refresh);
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
        outState.putBoolean("permissionsExpanded", findViewById(R.id.ll_permission_panel).getVisibility() == View.VISIBLE);
        permissions.saveState(outState);
    }

    @Override
    protected void onResume() {
        super.onResume();
        TaskHealthChecker.check(this, false);
        home.resume();
        permissions.resume();
    }

    @Override
    protected void onDestroy() {
        permissions.destroy();
        super.onDestroy();
    }

    @Override
    protected void onPause() {
        // 离开首页时结束分钟数编辑，复用失焦保存，避免页面重建丢失输入。
        findViewById(R.id.et_daily_random_minutes).clearFocus();
        permissions.pause();
        home.pause();
        super.onPause();
    }
}
