package com.aunh.timedwake.ui.home;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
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
import com.aunh.timedwake.feature.launcher.AppLauncher;
import com.aunh.timedwake.platform.alarm.AlarmScheduler;
import com.aunh.timedwake.platform.compat.DeviceCompat;
import com.aunh.timedwake.platform.compat.MiuiCompat;
import com.aunh.timedwake.ui.task.TaskEditor;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.Collator;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 渲染首页和倒计时，所有修改任务的操作使用同一个任务管理器。 */
public final class HomeScreen {
    private final Activity activity;
    private final Runnable refreshPermissions;
    private final TaskManager tasks;
    private final TaskEditor editor;

    private TextView tvStatusHeadline;
    private TextView tvStatusDetail;
    private TextView tvAppName;
    private ImageView ivAppIcon;
    private LinearLayout llDaily;
    private LinearLayout llAdvanced;
    private Button btnStatusAction;
    private View btnToggleAdvanced;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<TaskRow> rows = new ArrayList<>();
    private boolean taskListUnreadable;

    private static class TaskRow {
        JSONObject item;
        long plannedAt;
        boolean noMatch;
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
            ui.postDelayed(this, 1000);
        }
    };

    public HomeScreen(Activity activity, Runnable refreshPermissions) {
        this.activity = activity;
        this.refreshPermissions = refreshPermissions;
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
        bindActions();
    }

    public void resume() {
        refreshTargetApp();
        rebuildDaily();
        ui.postDelayed(tick, 1000);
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
                refreshPermissions.run();
                home.post(() -> home.smoothScrollTo(0, settings.getTop() - dp(8)));
            }
        });
        btnToggleAdvanced.setOnClickListener(v -> {
            boolean showing = llAdvanced.getVisibility() == View.VISIBLE;
            if (showing) {
                activity.findViewById(R.id.et_daily_random_minutes).clearFocus();
            }
            llAdvanced.setVisibility(showing ? View.GONE : View.VISIBLE);
            activity.findViewById(R.id.tv_advanced_arrow).setRotation(showing ? 0f : 90f);
            if (!showing) {
                home.post(() -> home.smoothScrollTo(0, settings.getTop() + v.getTop() - dp(8)));
            }
        });

        btnStatusAction.setOnClickListener(v -> {
            WakeupService.requestStopEarly();
            refreshTaskStates();
        });
    }

    // ---------------- 状态卡 ----------------

    private void refreshStatusCard(TaskContext running, String stateText) {
        if (tvStatusHeadline == null) {
            return;
        }
        // 业务结束后仍可提前结束剩余停留，按钮一直保留到本轮交接。
        btnStatusAction.setVisibility(running == null ? View.GONE : View.VISIBLE);
        if (running != null) {
            // 显示本轮实际登记的时间，续排的下一轮和卡片原始时分都不能代替它。
            String time = new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date(running.scheduledAt));
            setHeadline(stateText);
            long left = running.remainingMs();
            boolean queued = TaskScheduler.hasPending();
            String stopText;
            if (running.staying()) {
                String suffix = queued ? "后交接下一项" : "后自动熄屏";
                setDetail(time + " · " + human(left) + suffix);
                stopText = queued ? "结束停留并交接" : "立即结束并熄屏";
            } else {
                // 执行上限是异常保护，不能作为熄屏倒计时。账号进度只统计已完成处理的正式目标。
                String progress = "";
                int total = running.totalAccounts();
                if (total > 0) {
                    int completed = running.completedAccounts();
                    progress = completed == total ? "正在恢复原账号 · " : "已处理 " + completed + " 个账号，共 " + total + " 个 · ";
                }
                setDetail(time + " · " + progress + "执行剩余 " + human(left));
                stopText = "结束当前任务";
            }
            if (!stopText.contentEquals(btnStatusAction.getText())) {
                btnStatusAction.setText(stopText);
            }
            return;
        }

        // 倒计时刷新沿用最近一次读取结果，损坏的列表不能提示为尚未添加任务。
        if (taskListUnreadable) {
            setHeadline("任务列表读取失败");
            setDetail("已保留原数据");
            return;
        }
        if (!AlarmScheduler.canScheduleExact(activity)) {
            setHeadline("需要开启闹钟和提醒");
            setDetail("请允许「闹钟和提醒」，以便准时执行。");
            return;
        }
        if (!Settings.canDrawOverlays(activity)) {
            setHeadline("需要开启悬浮窗");
            setDetail("用于熄屏时从后台打开应用。");
            return;
        }
        // 与一键申请的设备范围一致，避免在其他品牌手机上提示小米专属权限。
        boolean xiaomi = DeviceCompat.current() == DeviceCompat.XIAOMI;
        if (xiaomi && (MiuiCompat.isBgPopupBlocked(activity) || MiuiCompat.isShowOnLockBlocked(activity))) {
            setHeadline("需要允许后台启动");
            setDetail("请允许后台弹出界面和锁屏显示。");
            return;
        }
        if (!ClickAccessibilityService.isEnabled(activity)) {
            setHeadline("需要开启无障碍服务");
            setDetail("用于飞书假勤打卡、账号切换和定时熄屏。");
            return;
        }

        if (!ClickAccessibilityService.isConnected()) {
            setHeadline("无障碍服务等待连接");
            setDetail("开关已开启，正在等待系统连接。");
            return;
        }

        int enabled = 0;
        int unplanned = 0;
        boolean due = false;
        long now = System.currentTimeMillis();
        long best = Long.MAX_VALUE;
        // 只展示登记成功的未来计划。任务开关保留用户意图，不能证明闹钟已登记。
        for (TaskRow row : rows) {
            if (!row.item.optBoolean("on", true)) {
                continue;
            }
            enabled++;
            if (row.noMatch) {
                continue;
            }
            if (row.plannedAt <= 0) {
                unplanned++;
            } else if (row.plannedAt <= now) {
                due = true;
            } else {
                best = Math.min(best, row.plannedAt);
            }
        }
        if (enabled == 0) {
            setHeadline(rows.isEmpty() ? "尚未设置执行时间" : "全部任务已停用");
            setDetail("");
            return;
        }
        if (due) {
            setHeadline("已到计划时间");
        } else if (best != Long.MAX_VALUE) {
            setHeadline("下次执行  " + whenLabel(best));
        } else if (unplanned > 0) {
            setHeadline("任务尚未排程");
            setDetail("请检查权限并重新保存任务。");
            return;
        } else {
            setHeadline("没有匹配的执行日期");
            setDetail("请点任务修改重复规则。");
            return;
        }
        setDetail(unplanned > 0 ? "另有 " + unplanned + " 个任务未排程" : "");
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
        taskListUnreadable = arr == null;
        List<JSONObject> list = new ArrayList<>();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                list.add(arr.optJSONObject(i));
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
            empty.setText(taskListUnreadable ? "暂时无法显示任务" : "点「＋ 添加」设置第一个任务");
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
            String after = stay == 0 ? "完成后不额外停留" : "完成后停留 " + stay + " 分钟";
            r.rule.setText(rule + " · " + after);
            r.rule.setContentDescription(DailySchedule.ruleSummary(item) + " · " + after);
            r.sw.setContentDescription(r.time.getText() + " 任务");
            r.sw.setChecked(item.optBoolean("on", true));
            r.sw.setOnCheckedChangeListener((button, checked) -> setTaskEnabled(r, checked));
            r.card.setOnClickListener(v -> editor.show(r.item));

            llDaily.addView(card, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            rows.add(r);
        }

        refreshTaskStates();
    }

    /** 顶部与对应任务行共用本轮结果。执行器仍持有前台时，业务可能已经结束。 */
    private void refreshTaskStates() {
        TaskContext running = TaskExecutor.runningTask();
        String stateText = "";
        if (running != null) {
            stateText = switch (running.status()) {
                case PENDING -> "等待启动";
                case RUNNING -> "正在执行";
                case SUCCESS -> "执行成功";
                case FAILED -> running.staying() ? "部分未完成" : "执行失败";
                case TIMEOUT -> "执行超时";
                case CANCELLED -> "已取消";
            };
        }
        long now = System.currentTimeMillis();
        for (TaskRow r : rows) {
            boolean on = r.item.optBoolean("on", true);
            long id = r.item.optLong("id");
            boolean current = running != null && running.taskId == id;
            long planned = on ? TaskRepository.plannedAt(activity, id) : 0;
            // 只更新显示。过期记录仍留给广播消费或同步重排，首页不修改排程。
            if (planned > 0 && now - planned > TaskRepository.delayMinutes(r.item) * 60000L) {
                planned = -1L;
            }
            // 新建行或登记状态改变时才区分无匹配日期和登记失败，倒计时刷新无需逐秒推算日期。
            if (r.plannedAt != planned) {
                r.plannedAt = planned;
                r.noMatch = on && planned <= 0 && DailySchedule.nextOccurrence(activity, r.item) <= 0;
            }
            r.card.setAlpha(on || current ? 1f : 0.62f);
            if (current) {
                if (running.status() == TaskContext.Status.SUCCESS) {
                    chip(r, stateText, R.drawable.bg_chip_wait, activity.getColor(R.color.ok));
                } else if (running.status() == TaskContext.Status.FAILED || running.status() == TaskContext.Status.TIMEOUT) {
                    chip(r, stateText, R.drawable.bg_chip_run, 0xFFB91C1C);
                } else {
                    chip(r, stateText, R.drawable.bg_chip_off, activity.getColor(R.color.brand_dark));
                }
            } else if (on && planned <= 0) {
                chip(r, r.noMatch ? "无匹配日期" : "未排程", R.drawable.bg_chip_off, 0xFFB45309);
            } else {
                r.chip.setVisibility(View.GONE);
            }
        }
        refreshStatusCard(running, stateText);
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
        try {
            ApplicationInfo ai = activity.getPackageManager().getApplicationInfo(pkg, 0);
            tvAppName.setText(activity.getPackageManager().getApplicationLabel(ai));
            ivAppIcon.setImageDrawable(activity.getPackageManager().getApplicationIcon(ai));
        } catch (Exception e) {
            tvAppName.setText(Config.DEFAULT_TARGET_PKG.equals(pkg) ? "飞书未安装或不可用" : "请重新选择应用");
            ivAppIcon.setImageDrawable(activity.getPackageManager().getDefaultActivityIcon());
        }
    }

    private void pickApp() {
        View button = activity.findViewById(R.id.btn_pick);
        button.setEnabled(false);
        toast("读取应用列表…");
        new Thread(() -> {
            PackageManager pm = activity.getPackageManager();
            Map<String, String> labels = new HashMap<>();
            List<String> installed = new ArrayList<>();
            Set<String> selectable = new HashSet<>();
            try {
                // 批量查找两类前台入口，避免对数百个只有后台服务的包逐一发起启动查询。
                Set<String> entries = new HashSet<>();
                for (String category : new String[]{Intent.CATEGORY_INFO, Intent.CATEGORY_LAUNCHER}) {
                    Intent main = new Intent(Intent.ACTION_MAIN).addCategory(category);
                    for (ResolveInfo match : pm.queryIntentActivities(main, 0)) {
                        if (match.activityInfo != null && match.activityInfo.exported) {
                            entries.add(match.activityInfo.packageName);
                        }
                    }
                }
                // 全部应用按当前用户的安装包枚举，保留系统应用、无启动入口的组件和准点自身。
                for (ApplicationInfo info : pm.getInstalledApplications(0)) {
                    String pkg = info.packageName;
                    installed.add(pkg);
                    labels.put(pkg, pkg);
                    try {
                        labels.put(pkg, pm.getApplicationLabel(info).toString());
                        if (activity.getPackageName().equals(pkg) || !entries.contains(pkg)) {
                            continue;
                        }
                        if (!info.enabled || (info.flags & ApplicationInfo.FLAG_SUSPENDED) != 0) {
                            continue;
                        }
                        // 和正式任务使用相同的启动入口，确保默认入口可由准点访问。
                        Intent launch = AppLauncher.intentFor(activity, pkg, "");
                        ResolveInfo entry = launch == null ? null : pm.resolveActivity(launch, 0);
                        if (entry == null || entry.activityInfo == null || !entry.activityInfo.exported) {
                            continue;
                        }
                        String permission = entry.activityInfo.permission;
                        if (permission == null || activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) {
                            selectable.add(pkg);
                        }
                    } catch (SecurityException e) {
                        // 单个包的详情被系统限制时保留包名，禁止选择该项。
                        continue;
                    }
                }
                Collator collator = Collator.getInstance(Locale.getDefault());
                installed.sort((a, b) -> {
                    int order = collator.compare(labels.get(a), labels.get(b));
                    return order == 0 ? a.compareTo(b) : order;
                });
            } catch (RuntimeException e) {
                // 查询被限制时不把读取到一半的清单展示为完整结果。
                installed.clear();
                LogBuffer.i("STAGE=APP_LIST_FAILED reason=" + e.getClass().getSimpleName());
            }
            activity.runOnUiThread(() -> {
                if (activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                button.setEnabled(true);
                showAppDialog(installed, labels, selectable);
            });
        }).start();
    }

    private void showAppDialog(List<String> installed, Map<String, String> labels, Set<String> selectable) {
        if (installed.isEmpty() || (installed.size() == 1 && installed.contains(activity.getPackageName()))) {
            toast("未读到其他应用，请在权限管理中核对读取应用列表权限");
            return;
        }
        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        LinearLayout tabs = new LinearLayout(activity);
        tabs.setPadding(dp(16), dp(12), dp(16), dp(8));
        TextView available = new TextView(activity);
        TextView all = new TextView(activity);
        available.setText("可启动应用 " + selectable.size());
        all.setText("全部应用 " + installed.size());
        for (TextView tab : new TextView[]{available, all}) {
            tab.setGravity(Gravity.CENTER);
            tab.setTextSize(14);
            tab.setTextColor(activity.getColorStateList(R.color.preset_chip_text));
            tab.setBackgroundResource(R.drawable.bg_preset_chip);
            tab.setFocusable(true);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), 1f);
            lp.setMargins(dp(4), 0, dp(4), 0);
            tabs.addView(tab, lp);
        }
        content.addView(tabs);
        TextView empty = new TextView(activity);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(dp(16), dp(24), dp(16), dp(24));
        empty.setText("没有可启动的其他应用");
        content.addView(empty);
        ListView list = new ListView(activity);
        content.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        list.setEmptyView(empty);

        // 两页共用一份内存快照，包名是唯一选择依据，应用同名或切换标签都不会选错。
        List<String> visible = new ArrayList<>();
        BaseAdapter adapter = new BaseAdapter() {
            @Override
            public int getCount() {
                return visible.size();
            }

            @Override
            public String getItem(int position) {
                return visible.get(position);
            }

            @Override
            public long getItemId(int position) {
                return position;
            }

            @Override
            public boolean areAllItemsEnabled() {
                return false;
            }

            @Override
            public boolean isEnabled(int position) {
                return selectable.contains(getItem(position));
            }

            @Override
            public View getView(int position, View row, ViewGroup parent) {
                if (row == null) {
                    row = activity.getLayoutInflater().inflate(android.R.layout.simple_list_item_2, parent, false);
                }
                String pkg = getItem(position);
                boolean enabled = isEnabled(position);
                TextView name = row.findViewById(android.R.id.text1);
                TextView detail = row.findViewById(android.R.id.text2);
                name.setText(labels.get(pkg));
                detail.setText(pkg);
                row.setEnabled(enabled);
                row.setAlpha(enabled ? 1f : 0.45f);
                return row;
            }
        };
        list.setAdapter(adapter);
        View.OnClickListener changeTab = tab -> {
            available.setSelected(tab == available);
            all.setSelected(tab == all);
            visible.clear();
            for (String pkg : installed) {
                if (tab == all || selectable.contains(pkg)) {
                    visible.add(pkg);
                }
            }
            adapter.notifyDataSetChanged();
            list.setSelection(0);
        };
        available.setOnClickListener(changeTab);
        all.setOnClickListener(changeTab);
        changeTab.onClick(available);
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("选择目标应用")
                .setView(content)
                .setNegativeButton("取消", null)
                .create();
        list.setOnItemClickListener((parent, view, position, id) -> {
            String pkg = visible.get(position);
            if (!selectable.contains(pkg)) {
                return;
            }
            // 列表显示期间应用可能被停用或卸载，保存前重新确认启动入口。
            try {
                Intent launch = AppLauncher.intentFor(activity, pkg, "");
                ResolveInfo entry = launch == null ? null : activity.getPackageManager().resolveActivity(launch, 0);
                if (entry == null || entry.activityInfo == null || !entry.activityInfo.exported) {
                    toast("应用已不可用，请重新读取列表");
                    return;
                }
                ApplicationInfo app = entry.activityInfo.applicationInfo;
                String permission = entry.activityInfo.permission;
                if (!app.enabled || (app.flags & ApplicationInfo.FLAG_SUSPENDED) != 0
                        || (permission != null && activity.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED)) {
                    toast("该应用当前不可启动");
                    return;
                }
            } catch (SecurityException e) {
                toast("无法访问该应用，请核对应用列表权限");
                return;
            }
            Config.setTarget(activity, pkg, "");
            refreshTargetApp();
            refreshPermissions.run();
            dialog.dismiss();
            LogBuffer.i("STAGE=TARGET_SELECTED pkg=" + pkg);
        });
        dialog.show();
    }

    private void toast(String msg) {
        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show();
    }

    private int dp(int v) {
        return (int) (v * activity.getResources().getDisplayMetrics().density);
    }
}
