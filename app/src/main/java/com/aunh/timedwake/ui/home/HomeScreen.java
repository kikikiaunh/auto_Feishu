package com.aunh.timedwake.ui.home;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.aunh.timedwake.ClickAccessibilityService;
import com.aunh.timedwake.R;
import com.aunh.timedwake.WakeupService;
import com.aunh.timedwake.application.schedule.DailySchedule;
import com.aunh.timedwake.application.task.TaskContext;
import com.aunh.timedwake.application.task.TaskExecutor;
import com.aunh.timedwake.application.task.TaskManager;
import com.aunh.timedwake.application.task.TaskScheduler;
import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.data.task.TaskRepository;
import com.aunh.timedwake.platform.alarm.AlarmScheduler;
import com.aunh.timedwake.platform.compat.MiuiCompat;
import com.aunh.timedwake.ui.permission.PermissionPanel;
import com.aunh.timedwake.ui.task.TaskEditor;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** 渲染首页和倒计时，所有修改任务的操作使用同一个任务管理器。 */
public final class HomeScreen {
    private final Activity activity;
    private final TaskManager tasks;
    private final TaskEditor editor;
    private final PermissionPanel permissions;
    private static final int ACT_NONE = 0;
    private static final int ACT_EXACT = 1;
    private static final int ACT_OVERLAY = 2;
    private static final int ACT_A11Y = 3;
    private static final int ACT_STOP = 4;
    private static final int ACT_MIUI = 5;

    private TextView tvStatusHeadline;
    private TextView tvStatusDetail;
    private TextView tvAppName;
    private ImageView ivAppIcon;
    private LinearLayout llDaily;
    private LinearLayout llAdvanced;
    private Button btnStatusAction;
    private View btnToggleAdvanced;

    private int currentAction = ACT_NONE;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<TaskRow> rows = new ArrayList<>();

    private static class TaskRow {
        JSONObject item;
        LinearLayout card;
        TextView time;
        TextView chip;
        TextView rule;
        Switch sw;
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            refreshTaskStates();
            refreshStatusCard();
            ui.postDelayed(this, 1000);
        }
    };

    public HomeScreen(Activity activity, PermissionPanel permissions) {
        this.activity = activity;
        this.permissions = permissions;
        tasks = new TaskManager(activity);
        editor = new TaskEditor(activity, tasks, this::rebuildDaily);
        tvStatusHeadline = activity.findViewById(R.id.tv_status_headline);
        tvStatusDetail = activity.findViewById(R.id.tv_status_detail);
        tvAppName = activity.findViewById(R.id.tv_app_name);
        ivAppIcon = activity.findViewById(R.id.iv_app_icon);
        llDaily = activity.findViewById(R.id.ll_daily);
        llAdvanced = activity.findViewById(R.id.ll_advanced);
        btnStatusAction = activity.findViewById(R.id.btn_status_action);
        btnToggleAdvanced = activity.findViewById(R.id.btn_toggle_advanced);
        refreshTargetApp();
        rebuildDaily();
        bindActions();
    }

    public void resume() {
        refreshTargetApp();
        rebuildDaily();
        ui.post(tick);
    }

    public void pause() {
        ui.removeCallbacks(tick);
    }

    private void bindActions() {
        activity.findViewById(R.id.btn_pick).setOnClickListener(v -> pickApp());
        activity.findViewById(R.id.btn_add_daily).setOnClickListener(v -> editor.show(null));

        activity.findViewById(R.id.btn_about).setOnClickListener(v -> {
            // 读取安装包的版本名，后续发版只需更新 Gradle 中的 versionName。
            String versionName;
            try {
                versionName = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0).versionName;
            } catch (PackageManager.NameNotFoundException e) {
                LogBuffer.e("STAGE=ABOUT_VERSION_READ_FAILED", e);
                versionName = activity.getString(R.string.about_version_unknown);
            }
            new AlertDialog.Builder(activity)
                    .setTitle(activity.getString(R.string.about_title, activity.getString(R.string.app_name)))
                    .setMessage(activity.getString(R.string.about_message, versionName, activity.getString(R.string.about_email)))
                    .setPositiveButton("确定", null)
                    .show();
        });

        // 权限明细和高级设置仍可在首页下方分别展开。
        ScrollView home = activity.findViewById(R.id.scroll_home);
        View settings = activity.findViewById(R.id.settings_group);
        View permissionPanel = activity.findViewById(R.id.ll_permission_panel);
        activity.findViewById(R.id.btn_toggle_permissions).setOnClickListener(v -> {
            boolean showing = permissionPanel.getVisibility() == View.VISIBLE;
            permissionPanel.setVisibility(showing ? View.GONE : View.VISIBLE);
            activity.findViewById(R.id.tv_permission_arrow).setRotation(showing ? 0f : 90f);
            if (!showing) {
                home.post(() -> home.smoothScrollTo(0, settings.getTop() - dp(8)));
            }
        });
        btnToggleAdvanced.setOnClickListener(v -> {
            boolean showing = llAdvanced.getVisibility() == View.VISIBLE;
            llAdvanced.setVisibility(showing ? View.GONE : View.VISIBLE);
            activity.findViewById(R.id.tv_advanced_arrow).setRotation(showing ? 0f : 90f);
            if (!showing) {
                home.post(() -> home.smoothScrollTo(0, settings.getTop() + v.getTop() - dp(8)));
            }
        });

        btnStatusAction.setOnClickListener(v -> {
            switch (currentAction) {
                case ACT_EXACT:
                    permissions.openExactAlarmSettings();
                    break;
                case ACT_OVERLAY:
                    permissions.openOverlaySettings();
                    break;
                case ACT_A11Y:
                    permissions.openAccessibilitySettings();
                    break;
                case ACT_STOP:
                    WakeupService.requestStopEarly();
                    ui.postDelayed(this::refreshStatusCard, 600);
                    break;
                case ACT_MIUI:
                    MiuiCompat.openPermissionEditor(activity);
                    break;
                default:
                    break;
            }
        });
    }

    // ---------------- 状态卡 ----------------

    private void refreshStatusCard() {
        if (tvStatusHeadline == null) {
            return;
        }
        TaskContext running = TaskExecutor.runningTask();
        if (running != null) {
            long id = running.taskId;
            JSONObject item = id > 0 ? TaskRepository.find(activity, id) : null;
            String time = item == null ? ""
                    : String.format(Locale.CHINA, "%02d:%02d", item.optInt("h"), item.optInt("m"));
            setHeadline("正在执行");
            long left = running.expiresAtUptimeMs - SystemClock.uptimeMillis();
            boolean queued = TaskScheduler.hasPending();
            String suffix = queued ? "后结束本轮" : "后熄屏";
            setDetail((time.isEmpty() ? "自动任务" : time + " 的任务") + " · " + human(left) + suffix);
            setAction(queued ? "结束当前任务" : "立即结束并熄屏", ACT_STOP);
            return;
        }

        if (!AlarmScheduler.canScheduleExact(activity)) {
            setHeadline("需要开启精确闹钟");
            setDetail("请允许「闹钟和提醒」，以便准时执行。");
            setAction("去开启", ACT_EXACT);
            return;
        }
        if (!Settings.canDrawOverlays(activity)) {
            setHeadline("需要开启悬浮窗");
            setDetail("用于熄屏时从后台打开应用。");
            setAction("去开启", ACT_OVERLAY);
            return;
        }
        // MIUI 额外的两道闸：实测这两项为 ignore 时，解锁且亮屏也起不来中介页，
        // 现象就是"只亮屏、停在锁屏、没有后续"。系统会定期把这两项重置。
        if (MiuiCompat.isBgPopupBlocked(activity) || MiuiCompat.isShowOnLockBlocked(activity)) {
            setHeadline("需要允许后台启动");
            setDetail("请允许后台弹出界面和锁屏显示。");
            setAction("去开启", ACT_MIUI);
            return;
        }
        if (!ClickAccessibilityService.isEnabled(activity)) {
            setHeadline("需要开启无障碍服务");
            setDetail("用于飞书假勤打卡、账号切换和定时熄屏。");
            setAction("去开启", ACT_A11Y);
            return;
        }

        int enabled = 0;
        long best = Long.MAX_VALUE;
        JSONArray arr = TaskRepository.dailyList(activity);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null || !o.optBoolean("on", true)) {
                continue;
            }
            enabled++;
            long next = DailySchedule.nextOccurrence(activity, o);
            if (next > 0 && next < best) {
                best = next;
            }
        }
        // 添加只保留在任务列表标题旁，正常状态下不显示第二个操作按钮。
        setAction("", ACT_NONE);
        if (enabled == 0) {
            setHeadline(arr.length() == 0 ? "尚未设置执行时间" : "全部任务已停用");
            setDetail("");
            return;
        }
        if (best == Long.MAX_VALUE) {
            setHeadline("没有匹配的执行日期");
            setDetail("请点任务修改重复规则。");
            return;
        }
        setHeadline("下次执行  " + whenLabel(best));
        setDetail("");
    }

    private void setHeadline(String text) {
        if (!text.contentEquals(tvStatusHeadline.getText())) {
            tvStatusHeadline.setText(text);
        }
    }

    private void setDetail(String text) {
        if (!text.contentEquals(tvStatusDetail.getText())) {
            tvStatusDetail.setText(text);
            tvStatusDetail.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
        }
    }

    private void setAction(String text, int action) {
        currentAction = action;
        if (!text.contentEquals(btnStatusAction.getText())) {
            btnStatusAction.setText(text);
        }
        btnStatusAction.setVisibility(action == ACT_NONE ? View.GONE : View.VISIBLE);
    }

    /** 把绝对时刻说成人话：今天/明天/具体日期。 */
    private String whenLabel(long at) {
        Calendar target = Calendar.getInstance();
        target.setTimeInMillis(at);
        Calendar today = Calendar.getInstance();
        if (sameDay(today, target)) {
            return String.format(Locale.CHINA, "今天 %02d:%02d",
                    target.get(Calendar.HOUR_OF_DAY), target.get(Calendar.MINUTE));
        }
        today.add(Calendar.DAY_OF_YEAR, 1);
        if (sameDay(today, target)) {
            return String.format(Locale.CHINA, "明天 %02d:%02d",
                    target.get(Calendar.HOUR_OF_DAY), target.get(Calendar.MINUTE));
        }
        return new SimpleDateFormat("M 月 d 日 HH:mm", Locale.CHINA).format(new Date(at));
    }

    private boolean sameDay(Calendar a, Calendar b) {
        return a.get(Calendar.YEAR) == b.get(Calendar.YEAR)
                && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR);
    }

    private String human(long ms) {
        if (ms <= 0) {
            return "马上";
        }
        long sec = ms / 1000;
        long d = sec / 86400;
        long h = (sec % 86400) / 3600;
        long m = (sec % 3600) / 60;
        long s = sec % 60;
        if (d > 0) {
            return d + " 天 " + h + " 小时";
        }
        if (h > 0) {
            return h + " 小时 " + m + " 分";
        }
        if (m > 0) {
            return m + " 分 " + s + " 秒";
        }
        return s + " 秒";
    }

    // ---------------- 每日任务列表 ----------------

    private void rebuildDaily() {
        if (llDaily == null) {
            return;
        }
        llDaily.removeAllViews();
        rows.clear();

        JSONArray arr = TaskRepository.dailyList(activity);
        List<JSONObject> list = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null) {
                list.add(o);
            }
        }
        // 按时间升序展示，读起来像闹钟列表
        Collections.sort(list, new Comparator<JSONObject>() {
            @Override
            public int compare(JSONObject a, JSONObject b) {
                int ha = a.optInt("h"), hb = b.optInt("h");
                if (ha != hb) {
                    return ha - hb;
                }
                return a.optInt("m") - b.optInt("m");
            }
        });

        if (list.isEmpty()) {
            TextView empty = new TextView(activity);
            empty.setText("点「＋ 添加」设置第一个任务");
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(12), dp(24), dp(12), dp(24));
            empty.setTextSize(13);
            empty.setTextColor(activity.getColor(R.color.text_secondary));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            llDaily.addView(empty, lp);
        }

        for (JSONObject item : list) {
            LinearLayout card = (LinearLayout) activity.getLayoutInflater().inflate(
                    R.layout.item_daily_task, llDaily, false);
            TaskRow r = new TaskRow();
            r.item = item;
            r.card = card;
            r.time = card.findViewById(R.id.tv_task_time);
            r.chip = card.findViewById(R.id.tv_task_chip);
            r.rule = card.findViewById(R.id.tv_task_rule);
            r.sw = card.findViewById(R.id.sw_task);

            r.time.setText(String.format(Locale.CHINA, "%02d:%02d",
                    item.optInt("h"), item.optInt("m")));
            // 按保存的规则显示预设名称，自定义任务保留实际星期；完整节假日规则可在编辑页核对。
            int rep = DailySchedule.rep(item);
            String rule = DailySchedule.ruleSummary(rep, false, false);
            int preset = DailySchedule.presetOf(rep, DailySchedule.skipHoliday(item), DailySchedule.includeMakeup(item));
            if (preset == DailySchedule.PRESET_WEEKDAY) {
                rule = "工作日";
            } else if (preset == DailySchedule.PRESET_WEEKEND) {
                rule = "周末";
            }
            int stay = item.optInt("stay", Config.defaultStay(activity));
            r.rule.setText(rule + " · 停留 " + stay + " 分钟");
            r.rule.setContentDescription(DailySchedule.ruleSummary(item) + " · 停留 " + stay + " 分钟");
            r.sw.setContentDescription(r.time.getText() + " 任务");
            r.sw.setOnCheckedChangeListener(null);
            r.sw.setChecked(item.optBoolean("on", true));
            r.sw.setOnCheckedChangeListener((button, checked) -> setTaskEnabled(r, checked));
            r.card.setOnClickListener(v -> editor.show(r.item));

            llDaily.addView(card, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            rows.add(r);
        }

        refreshTaskStates();
        refreshStatusCard();
    }

    /** 普通任务只显示时间、规则和开关。剩余时间统一在顶部显示。 */
    private void refreshTaskStates() {
        TaskContext running = TaskExecutor.runningTask();
        for (TaskRow r : rows) {
            boolean on = r.item.optBoolean("on", true);
            boolean executing = running != null && running.taskId == r.item.optLong("id");
            r.card.setAlpha(on || executing ? 1f : 0.62f);
            if (executing) {
                chip(r, "正在执行", R.drawable.bg_chip_run, 0xFFB91C1C);
            } else if (on && DailySchedule.nextOccurrence(activity, r.item) <= 0) {
                chip(r, "无匹配日期", R.drawable.bg_chip_off, 0xFFB45309);
            } else {
                r.chip.setVisibility(View.GONE);
            }
        }
    }

    private void chip(TaskRow r, String text, int bgRes, int color) {
        r.chip.setVisibility(View.VISIBLE);
        if (!text.contentEquals(r.chip.getText())) {
            r.chip.setText(text);
        }
        r.chip.setBackgroundResource(bgRes);
        r.chip.setTextColor(color);
    }

    private void setTaskEnabled(TaskRow r, boolean on) {
        String error = tasks.setEnabled(r.item, on);
        if (error != null) {
            toast(error);
        }
        rebuildDaily();
    }

    // ---------------- 目标应用 ----------------

    private void refreshTargetApp() {
        if (tvAppName == null) {
            return;
        }
        String pkg = Config.targetPackage(activity);
        if (pkg.isEmpty()) {
            tvAppName.setText("请选择应用");
            ivAppIcon.setImageDrawable(activity.getPackageManager().getDefaultActivityIcon());
            return;
        }
        try {
            ApplicationInfo ai = activity.getPackageManager().getApplicationInfo(pkg, 0);
            tvAppName.setText(activity.getPackageManager().getApplicationLabel(ai));
            ivAppIcon.setImageDrawable(activity.getPackageManager().getApplicationIcon(ai));
        } catch (Exception e) {
            tvAppName.setText("请重新选择应用");
            ivAppIcon.setImageDrawable(activity.getPackageManager().getDefaultActivityIcon());
        }
    }

    private void pickApp() {
        toast("读取应用列表…");
        new Thread(() -> {
            PackageManager pm = activity.getPackageManager();
            Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> list = pm.queryIntentActivities(launcher, 0);
            final List<String> labels = new ArrayList<>();
            final List<String> pkgs = new ArrayList<>();
            for (ResolveInfo ri : list) {
                if (ri.activityInfo == null) {
                    continue;
                }
                String p = ri.activityInfo.packageName;
                if (activity.getPackageName().equals(p) || pkgs.contains(p)) {
                    continue;
                }
                pkgs.add(p);
                labels.add(pm.getApplicationLabel(ri.activityInfo.applicationInfo) + "\n" + p);
            }
            activity.runOnUiThread(() -> showAppDialog(labels, pkgs));
        }).start();
    }

    private void showAppDialog(List<String> labels, List<String> pkgs) {
        if (labels.isEmpty()) {
            toast("未读到可启动应用");
            return;
        }
        new AlertDialog.Builder(activity)
                .setTitle("选择要打开的应用")
                .setItems(labels.toArray(new String[0]), (d, which) -> {
                    String pkg = pkgs.get(which);
                    Config.setTarget(activity, pkg, "");
                    refreshTargetApp();
                    LogBuffer.i("STAGE=TARGET_SELECTED pkg=" + pkg);
                })
                .show();
    }

    private void toast(String msg) {
        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show();
    }

    private int dp(int v) {
        return (int) (v * activity.getResources().getDisplayMetrics().density);
    }
}
