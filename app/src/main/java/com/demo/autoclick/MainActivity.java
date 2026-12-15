package com.demo.autoclick;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.text.method.ScrollingMovementMethod;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.NumberPicker;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.ToggleButton;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** 首页集中展示目标应用、下一次执行和任务列表。权限明细及高级设置按需展开。 */
public class MainActivity extends Activity {

    private static final int ACT_NONE = 0;
    private static final int ACT_EXACT = 1;
    private static final int ACT_OVERLAY = 2;
    private static final int ACT_A11Y = 3;
    private static final int ACT_STOP = 4;
    private static final int ACT_MIUI = 5;

    private EditText etDelay;
    private EditText etPkg;
    private EditText etAct;
    private EditText etStepValue;
    private EditText etX;
    private EditText etY;
    private EditText etWait;
    private EditText etDefaultStay;
    private Spinner spMode;
    private Spinner spStepType;
    private TextView tvSteps;
    private TextView tvLog;
    private TextView tvPermissionSummary;
    private TextView tvStatusHeadline;
    private TextView tvStatusDetail;
    private TextView tvAppName;
    private ImageView ivAppIcon;
    private TextView tvHolidayStatus;
    private TextView tvHolidaySub;
    private Button btnHolidaySync;
    private LinearLayout llDaily;
    private LinearLayout llPerms;
    private LinearLayout llAdvanced;
    private Button btnStatusAction;
    private View btnToggleAdvanced;

    private int currentAction = ACT_NONE;

    // -1 表示仅刷新状态。只有用户点击一键申请后，才逐项推进本轮授权。
    private int nextPermission = -1;
    private boolean waitingForNotification;
    // ColorOS 耗电管理没有可读取的授权结果，离开首页后需等用户返回并明确确认。
    private PermRow fullBackgroundRow;
    private boolean waitingForBackgroundCheck;
    private AlertDialog backgroundCheckDialog;
    private boolean activityResumed;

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
            if (tvLog != null) {
                tvLog.setText(LogBuffer.get());
            }
            refreshTaskStates();
            refreshStatusCard();
            ui.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        bindViews();
        setupSpinners();
        buildPermRows();
        // 离开首页操作系统开关时，Activity 可能被回收。只恢复本轮进度，权限状态始终重新读取。
        if (savedInstanceState != null) {
            nextPermission = savedInstanceState.getInt("nextPermission", -1);
            waitingForNotification = savedInstanceState.getBoolean("waitingForNotification");
            waitingForBackgroundCheck = savedInstanceState.getBoolean("waitingForBackgroundCheck");
        }
        loadConfig();
        bindActions();
        // 有网时自动更新节假日数据：每天一次 + 开机一次 + 30 天兜底
        HolidaySync.ensurePeriodic(this);
        HolidaySync.maybeSyncIfStale(this);
        refreshHolidayStatus();
    }

    private void bindViews() {
        etDelay = findViewById(R.id.et_delay);
        etPkg = findViewById(R.id.et_pkg);
        etAct = findViewById(R.id.et_act);
        etStepValue = findViewById(R.id.et_step_value);
        etX = findViewById(R.id.et_x);
        etY = findViewById(R.id.et_y);
        etWait = findViewById(R.id.et_wait);
        etDefaultStay = findViewById(R.id.et_default_stay);
        spMode = findViewById(R.id.sp_mode);
        spStepType = findViewById(R.id.sp_step_type);
        tvSteps = findViewById(R.id.tv_steps);
        tvLog = findViewById(R.id.tv_log);
        tvPermissionSummary = findViewById(R.id.tv_permission_summary);
        tvStatusHeadline = findViewById(R.id.tv_status_headline);
        tvStatusDetail = findViewById(R.id.tv_status_detail);
        tvAppName = findViewById(R.id.tv_app_name);
        ivAppIcon = findViewById(R.id.iv_app_icon);
        tvHolidayStatus = findViewById(R.id.tv_holiday_status);
        tvHolidaySub = findViewById(R.id.tv_holiday_sub);
        btnHolidaySync = findViewById(R.id.btn_holiday_sync);
        llDaily = findViewById(R.id.ll_daily);
        llPerms = findViewById(R.id.ll_perms);
        llAdvanced = findViewById(R.id.ll_advanced);
        btnStatusAction = findViewById(R.id.btn_status_action);
        btnToggleAdvanced = findViewById(R.id.btn_toggle_advanced);
        tvLog.setMovementMethod(new ScrollingMovementMethod());
    }

    private void setupSpinners() {
        ArrayAdapter<String> modeAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item,
                new String[]{"闹钟方式（推荐）", "精确唤醒方式（对照）"});
        modeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spMode.setAdapter(modeAdapter);

        ArrayAdapter<String> typeAdapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item,
                new String[]{"按文字找", "按控件 id 找", "按坐标点（兜底）"});
        typeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spStepType.setAdapter(typeAdapter);
    }

    private void loadConfig() {
        etDelay.setText(String.valueOf(Config.delaySeconds(this)));
        spMode.setSelection(Config.alarmMode(this));
        etPkg.setText(Config.targetPackage(this));
        etAct.setText(Config.targetActivity(this));
        etDefaultStay.setText(String.valueOf(Config.defaultStay(this)));
        renderSteps();
        refreshTargetApp();
        rebuildDaily();
    }

    private void bindActions() {
        findViewById(R.id.btn_request_all_permissions).setOnClickListener(v -> {
            if (nextPermission < 0) {
                nextPermission = 0;
                refreshPerms();
            }
        });
        findViewById(R.id.btn_pick).setOnClickListener(v -> pickApp());
        findViewById(R.id.btn_add_step).setOnClickListener(v -> appendStep());
        findViewById(R.id.btn_clear_steps).setOnClickListener(v -> {
            Config.setStepsJson(this, "[]");
            renderSteps();
            LogBuffer.i("STAGE=STEPS_CLEARED");
        });
        findViewById(R.id.btn_schedule).setOnClickListener(v -> doSchedule());
        findViewById(R.id.btn_immediate).setOnClickListener(v -> runNow());
        findViewById(R.id.btn_cancel).setOnClickListener(v -> {
            AlarmScheduler.cancel(this);
            toast("已取消单次闹钟");
        });

        findViewById(R.id.btn_add_daily).setOnClickListener(v -> showTaskDialog(null));
        findViewById(R.id.btn_daily_apply).setOnClickListener(v -> {
            if (!AlarmScheduler.canScheduleExact(this)) {
                toast("还没开「闹钟和提醒」权限，先开启");
                openExactAlarmSettings();
                return;
            }
            int n = DailySchedule.scheduleAll(this);
            rebuildDaily();
            toast(n == 0 ? "没有启用中的任务" : "已重新安排 " + n + " 个任务");
        });
        findViewById(R.id.btn_apply_stay).setOnClickListener(v -> applyStayToAll());

        btnHolidaySync.setOnClickListener(v -> manualSyncHolidays());

        // 任务较多时，顶部入口直接定位到设置区，权限明细和高级设置可分别展开。
        ScrollView home = findViewById(R.id.scroll_home);
        View settings = findViewById(R.id.settings_group);
        findViewById(R.id.btn_settings).setOnClickListener(v -> {
            llAdvanced.setVisibility(View.VISIBLE);
            findViewById(R.id.tv_advanced_arrow).setRotation(90f);
            home.post(() -> home.smoothScrollTo(0, settings.getTop() - dp(8)));
        });
        View permissions = findViewById(R.id.ll_permission_panel);
        findViewById(R.id.btn_toggle_permissions).setOnClickListener(v -> {
            boolean showing = permissions.getVisibility() == View.VISIBLE;
            permissions.setVisibility(showing ? View.GONE : View.VISIBLE);
            findViewById(R.id.tv_permission_arrow).setRotation(showing ? 0f : 90f);
            if (!showing) {
                home.post(() -> home.smoothScrollTo(0, settings.getTop() - dp(8)));
            }
        });
        btnToggleAdvanced.setOnClickListener(v -> {
            boolean showing = llAdvanced.getVisibility() == View.VISIBLE;
            llAdvanced.setVisibility(showing ? View.GONE : View.VISIBLE);
            findViewById(R.id.tv_advanced_arrow).setRotation(showing ? 0f : 90f);
            if (!showing) {
                home.post(() -> home.smoothScrollTo(0, settings.getTop() + v.getTop() - dp(8)));
            }
        });

        btnStatusAction.setOnClickListener(v -> {
            switch (currentAction) {
                case ACT_EXACT:
                    openExactAlarmSettings();
                    break;
                case ACT_OVERLAY:
                    openOverlaySettings();
                    break;
                case ACT_A11Y:
                    openAccessibilitySettings();
                    break;
                case ACT_STOP:
                    WakeupService.requestStopEarly(this);
                    ui.postDelayed(this::refreshStatusCard, 600);
                    break;
                case ACT_MIUI:
                    MiuiCompat.openPermissionEditor(this);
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
        long now = System.currentTimeMillis();

        if (WakeupService.isRunning()) {
            long id = WakeupService.RUNNING_TASK_ID;
            JSONObject item = id > 0 ? DailySchedule.find(this, id) : null;
            String time = item == null ? ""
                    : String.format(Locale.CHINA, "%02d:%02d", item.optInt("h"), item.optInt("m"));
            setHeadline("正在执行");
            if (WakeupService.RUNNING_STAY_MIN <= 0) {
                setDetail("手动测试将在约 20 秒后结束");
                setAction("结束本次执行", ACT_STOP);
            } else {
                long left = WakeupService.RUNNING_STAY_MIN * 60000L
                        - (now - WakeupService.RUNNING_SINCE);
                setDetail((time.isEmpty() ? "自动任务" : time + " 的任务") + " · " + human(left) + "后熄屏");
                setAction("立即结束并熄屏", ACT_STOP);
            }
            return;
        }

        if (!AlarmScheduler.canScheduleExact(this)) {
            setHeadline("需要开启精确闹钟");
            setDetail("请允许「闹钟和提醒」，以便准时执行。");
            setAction("去开启", ACT_EXACT);
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            setHeadline("需要开启悬浮窗");
            setDetail("用于熄屏时从后台打开应用。");
            setAction("去开启", ACT_OVERLAY);
            return;
        }
        // MIUI 额外的两道闸：实测这两项为 ignore 时，解锁且亮屏也起不来中介页，
        // 现象就是"只亮屏、停在锁屏、没有后续"。系统会定期把这两项重置。
        if (MiuiCompat.isBgPopupBlocked(this) || MiuiCompat.isShowOnLockBlocked(this)) {
            setHeadline("需要允许后台启动");
            setDetail("请允许后台弹出界面和锁屏显示。");
            setAction("去开启", ACT_MIUI);
            return;
        }
        if (!ClickAccessibilityService.isEnabled(this)) {
            setHeadline("需要开启无障碍服务");
            setDetail("用于自动点击和定时熄屏。");
            setAction("去开启", ACT_A11Y);
            return;
        }

        int enabled = 0;
        long best = Long.MAX_VALUE;
        JSONArray arr = Config.dailyList(this);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null || !o.optBoolean("on", true)) {
                continue;
            }
            enabled++;
            long next = DailySchedule.nextOccurrence(this, o);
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
        setDetail(missingHolidayTail());
    }

    /** 缺某年数据时在状态卡里明确说一句，避免用户误以为节假日规则仍然生效。 */
    private String missingHolidayTail() {
        List<Integer> missing = HolidayRepo.missingYears(this, 400);
        if (missing.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("缺少 ");
        boolean first = true;
        for (Integer y : missing) {
            if (!first) {
                sb.append("、");
            }
            first = false;
            sb.append(y);
        }
        sb.append(" 年节假日数据，该年按星期规则");
        return sb.toString();
    }

    // ---------------- 节假日数据 ----------------

    private void refreshHolidayStatus() {
        if (tvHolidayStatus == null) {
            return;
        }
        tvHolidayStatus.setText(HolidaySync.dataStatus(this));
        long at = Config.holidayLastSyncAt(this);
        if (at <= 0) {
            tvHolidaySub.setText("上次同步：还没有 · 有网时自动更新，也可点右侧手动更新");
        } else {
            String when = new SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(new Date(at));
            tvHolidaySub.setText("上次同步 " + when + " · " + Config.holidayLastSyncResult(this)
                    + "\n有网时每天自动更新，排程只读本地数据");
        }
    }

    /** 手动兜底：立即跑一次同步，结果直接回显到卡片上。 */
    private void manualSyncHolidays() {
        btnHolidaySync.setEnabled(false);
        btnHolidaySync.setText("更新中…");
        toast("正在更新节假日数据…");
        new Thread(() -> {
            HolidaySync.Result r;
            try {
                r = HolidaySync.runSync(this, "MANUAL");
            } catch (Throwable t) {
                LogBuffer.e("STAGE=HOLIDAY_MANUAL_FAIL", t);
                r = new HolidaySync.Result();
                r.message = "失败 · 已保留本地数据";
            }
            final HolidaySync.Result fr = r;
            runOnUiThread(() -> {
                btnHolidaySync.setEnabled(true);
                btnHolidaySync.setText("更新数据");
                refreshHolidayStatus();
                rebuildDaily();
                toast(fr.message);
            });
        }, "holiday-manual-sync").start();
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

        JSONArray arr = Config.dailyList(this);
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
            TextView empty = new TextView(this);
            empty.setText("点「＋ 添加」设置第一个任务");
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(12), dp(24), dp(12), dp(24));
            empty.setTextSize(13);
            empty.setTextColor(getColor(R.color.text_secondary));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            llDaily.addView(empty, lp);
        }

        for (JSONObject item : list) {
            LinearLayout card = (LinearLayout) getLayoutInflater().inflate(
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
            String rule = DailySchedule.ruleSummary(DailySchedule.rep(item), false, false);
            int preset = DailySchedule.presetOf(item);
            if (preset == DailySchedule.PRESET_WEEKDAY) {
                rule = "工作日";
            } else if (preset == DailySchedule.PRESET_WEEKEND) {
                rule = "周末";
            }
            int stay = item.optInt("stay", Config.defaultStay(this));
            r.rule.setText(rule + " · 停留 " + stay + " 分钟");
            r.rule.setContentDescription(DailySchedule.ruleSummary(item) + " · 停留 " + stay + " 分钟");
            r.sw.setContentDescription(r.time.getText() + " 任务");
            r.sw.setOnCheckedChangeListener(null);
            r.sw.setChecked(item.optBoolean("on", true));
            r.sw.setOnCheckedChangeListener((button, checked) -> setTaskEnabled(r, checked));
            r.card.setOnClickListener(v -> showTaskDialog(r.item));

            llDaily.addView(card, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            rows.add(r);
        }

        refreshTaskStates();
        refreshStatusCard();
    }

    /** 普通任务只显示时间、规则和开关。剩余时间统一在顶部显示。 */
    private void refreshTaskStates() {
        boolean running = WakeupService.isRunning();
        for (TaskRow r : rows) {
            boolean on = r.item.optBoolean("on", true);
            boolean executing = running && WakeupService.RUNNING_TASK_ID == r.item.optLong("id");
            r.card.setAlpha(on || executing ? 1f : 0.62f);
            if (executing) {
                chip(r, "正在执行", R.drawable.bg_chip_run, 0xFFB91C1C);
            } else if (on && DailySchedule.nextOccurrence(this, r.item) <= 0) {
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
        try {
            r.item.put("on", on);
        } catch (JSONException e) {
            LogBuffer.e("STAGE=DAILY_TOGGLE_FAIL", e);
            return;
        }
        persistItem(r.item);
        if (on) {
            String res = AlarmScheduler.scheduleDaily(this, r.item);
            LogBuffer.i("STAGE=DAILY_ENABLED id=" + r.item.optLong("id") + " " + res);
            if (res.startsWith("失败")) {
                toast("开启失败：" + res);
            }
        } else {
            AlarmScheduler.cancelDaily(this, r.item.optLong("id"));
            LogBuffer.i("STAGE=DAILY_DISABLED id=" + r.item.optLong("id"));
        }
        rebuildDaily();
    }

    /** 添加/编辑任务：滚轮选时 + 4 个预设 / 7 天多选 + 节假日两个独立开关。 */
    private void showTaskDialog(final JSONObject existing) {
        View content = getLayoutInflater().inflate(R.layout.dialog_time_picker, null);
        NumberPicker npHour = content.findViewById(R.id.np_hour);
        NumberPicker npMinute = content.findViewById(R.id.np_minute);
        NumberPicker npStay = content.findViewById(R.id.np_stay);
        Switch swEnabled = content.findViewById(R.id.sw_enabled);
        Switch swSkip = content.findViewById(R.id.sw_skip_holiday);
        Switch swMakeup = content.findViewById(R.id.sw_include_makeup);
        TextView tvPreview = content.findViewById(R.id.tv_rule_preview);
        TextView stayValue = content.findViewById(R.id.tv_stay_value);
        ToggleButton[] dayBtns = {
                content.findViewById(R.id.tg_day_mon), content.findViewById(R.id.tg_day_tue),
                content.findViewById(R.id.tg_day_wed), content.findViewById(R.id.tg_day_thu),
                content.findViewById(R.id.tg_day_fri), content.findViewById(R.id.tg_day_sat),
                content.findViewById(R.id.tg_day_sun)
        };
        TextView[] presetChips = {
                content.findViewById(R.id.tv_preset_daily),
                content.findViewById(R.id.tv_preset_weekday),
                content.findViewById(R.id.tv_preset_weekend),
                content.findViewById(R.id.tv_preset_custom)
        };

        npHour.setMinValue(0);
        npHour.setMaxValue(23);
        npHour.setFormatter(v -> String.format(Locale.US, "%02d", v));

        // 滚轮值直接表示实际分钟，回显、预览和保存使用同一取值。
        npMinute.setMinValue(0);
        npMinute.setMaxValue(59);
        npMinute.setFormatter(v -> String.format(Locale.US, "%02d", v));

        npStay.setMinValue(1);
        npStay.setMaxValue(120);
        npStay.setFormatter(v -> String.valueOf(v));

        int h = existing != null ? existing.optInt("h", 8) : 8;
        int m = existing != null ? existing.optInt("m", 0) : 0;
        int stay = existing != null ? existing.optInt("stay", Config.defaultStay(this))
                : Config.defaultStay(this);
        boolean on = existing == null || existing.optBoolean("on", true);

        // 新任务默认「每天」预设（含跳过节假日 + 含调休）；老任务没有规则字段时保持原有每天行为
        int initRep = existing != null ? DailySchedule.rep(existing) : DailySchedule.REP_ALL;
        boolean initSkip = existing != null && DailySchedule.skipHoliday(existing);
        boolean initMakeup = existing != null && DailySchedule.includeMakeup(existing);
        if (existing == null) {
            initSkip = true;
            initMakeup = true;
        }

        npHour.setValue(clamp(h, 0, 23));
        npMinute.setValue(clamp(m, 0, 59));
        npStay.setValue(clamp(stay, 1, 120));
        swEnabled.setChecked(on);

        // 停留时长只在展开时显示滚轮，收起不改变当前选择。
        stayValue.setText(npStay.getValue() + " 分钟");
        npStay.setOnValueChangedListener((picker, oldValue, newValue) -> stayValue.setText(newValue + " 分钟"));
        content.findViewById(R.id.btn_toggle_stay).setOnClickListener(v -> {
            boolean showing = npStay.getVisibility() == View.VISIBLE;
            npStay.clearFocus();
            npStay.setVisibility(showing ? View.GONE : View.VISIBLE);
            content.findViewById(R.id.tv_stay_arrow).setRotation(showing ? 0f : 90f);
            stayValue.setText(npStay.getValue() + " 分钟");
            if (!showing) {
                npStay.post(() -> ((ScrollView) content).smoothScrollTo(0, npStay.getBottom()));
            }
        });

        final boolean[] updating = {false};
        updating[0] = true;
        applyRep(dayBtns, initRep);
        swSkip.setChecked(initSkip);
        swMakeup.setChecked(initMakeup);
        updating[0] = false;

        Runnable refreshPreview = () -> {
            if (updating[0]) {
                return;
            }
            int rep = readRep(dayBtns);
            highlightPreset(presetChips, detectPreset(rep, swSkip.isChecked(), swMakeup.isChecked()));
            updateDialogPreview(tvPreview, rep, swSkip.isChecked(), swMakeup.isChecked(),
                    npHour.getValue(), npMinute.getValue());
        };

        npHour.setOnValueChangedListener((picker, oldValue, newValue) -> refreshPreview.run());
        npMinute.setOnValueChangedListener((picker, oldValue, newValue) -> refreshPreview.run());
        for (ToggleButton b : dayBtns) {
            b.setOnCheckedChangeListener((button, checked) -> refreshPreview.run());
        }
        swSkip.setOnCheckedChangeListener((button, checked) -> refreshPreview.run());
        swMakeup.setOnCheckedChangeListener((button, checked) -> refreshPreview.run());

        // 预设 = 一次性套用一组常用配置，之后的微调会显示为「自定义」
        final int[] presetReps = {DailySchedule.REP_ALL, DailySchedule.REP_WEEKDAY,
                DailySchedule.REP_WEEKEND, initRep};
        final boolean[] presetSkip = {true, true, true, initSkip};
        final boolean[] presetMakeup = {true, true, false, initMakeup};
        for (int i = 0; i < presetChips.length; i++) {
            final int idx = i;
            presetChips[i].setOnClickListener(v -> {
                if (idx == DailySchedule.PRESET_CUSTOM) {
                    highlightPreset(presetChips, DailySchedule.PRESET_CUSTOM);
                    return;
                }
                updating[0] = true;
                applyRep(dayBtns, presetReps[idx]);
                swSkip.setChecked(presetSkip[idx]);
                swMakeup.setChecked(presetMakeup[idx]);
                updating[0] = false;
                refreshPreview.run();
            });
        }

        highlightPreset(presetChips, detectPreset(initRep, initSkip, initMakeup));
        updateDialogPreview(tvPreview, initRep, initSkip, initMakeup,
                npHour.getValue(), npMinute.getValue());

        // 在编辑页顶部完成保存和取消，删除入口仅对已有任务显示。
        AlertDialog dlg = new AlertDialog.Builder(this).setView(content).create();
        TextView title = content.findViewById(R.id.tv_editor_title);
        title.setText(existing == null ? "添加任务" : "编辑任务");
        content.findViewById(R.id.btn_cancel_task).setOnClickListener(v -> dlg.dismiss());
        if (existing != null) {
            View delete = content.findViewById(R.id.btn_delete_task);
            delete.setVisibility(View.VISIBLE);
            delete.setOnClickListener(v -> {
                deleteDaily(existing.optLong("id"));
                dlg.dismiss();
            });
        }
        content.findViewById(R.id.btn_save_task).setOnClickListener(v -> {
            // 先提交滚轮输入框中尚在编辑的数字，再读取实际选值。
            npHour.clearFocus();
            npMinute.clearFocus();
            npStay.clearFocus();
            int rep = readRep(dayBtns);
            if (rep == 0) {
                toast("请至少选择一天");
                return;
            }
            saveDaily(existing, npHour.getValue(), npMinute.getValue(),
                    npStay.getValue(), swEnabled.isChecked(), rep,
                    swSkip.isChecked(), swMakeup.isChecked());
            dlg.dismiss();
        });
        dlg.show();
    }

    private int readRep(ToggleButton[] dayBtns) {
        int rep = 0;
        for (int i = 0; i < dayBtns.length; i++) {
            if (dayBtns[i].isChecked()) {
                rep |= 1 << i;
            }
        }
        return rep;
    }

    private void applyRep(ToggleButton[] dayBtns, int rep) {
        for (int i = 0; i < dayBtns.length; i++) {
            dayBtns[i].setChecked((rep & (1 << i)) != 0);
        }
    }

    private int detectPreset(int rep, boolean skip, boolean makeup) {
        if (rep == DailySchedule.REP_ALL && skip && makeup) {
            return DailySchedule.PRESET_DAILY;
        }
        if (rep == DailySchedule.REP_WEEKDAY && skip && makeup) {
            return DailySchedule.PRESET_WEEKDAY;
        }
        if (rep == DailySchedule.REP_WEEKEND && skip && !makeup) {
            return DailySchedule.PRESET_WEEKEND;
        }
        return DailySchedule.PRESET_CUSTOM;
    }

    private void highlightPreset(TextView[] chips, int preset) {
        for (int i = 0; i < chips.length; i++) {
            chips[i].setSelected(i == preset);
        }
    }

    private void updateDialogPreview(TextView tv, int rep, boolean skip, boolean makeup, int h, int m) {
        if (rep == 0) {
            tv.setText("请至少选择一天");
            return;
        }
        long next = DailySchedule.nextOccurrenceFrom(this, rep, skip, makeup, h, m,
                System.currentTimeMillis());
        tv.setText(next > 0 ? "下次执行  " + DailySchedule.formatDay(next) : "未来一年内没有匹配日期");
    }

    private int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private void saveDaily(JSONObject existing, int h, int m, int stay, boolean on,
                           int rep, boolean skipHoliday, boolean includeMakeup) {
        long id = existing != null ? existing.optLong("id") : System.currentTimeMillis();
        long oldNext = existing != null ? DailySchedule.nextOccurrence(this, existing) : -1;
        String oldRule = existing != null ? DailySchedule.ruleSummary(existing) : "";
        String time = String.format(Locale.CHINA, "%02d:%02d", h, m);
        try {
            JSONObject item = new JSONObject()
                    .put("id", id).put("h", h).put("m", m)
                    .put("stay", stay).put("on", on)
                    .put("rep", rep)
                    .put("skipHoliday", skipHoliday)
                    .put("includeMakeup", includeMakeup);
            persistItem(item);
            String rule = DailySchedule.ruleSummary(item);
            long next = DailySchedule.nextOccurrence(this, item);
            if (on) {
                String res = AlarmScheduler.scheduleDaily(this, item);
                LogBuffer.i("STAGE=DAILY_SAVED id=" + id + " at=" + time
                        + " stayMin=" + stay + " on=true rep=" + rep
                        + " skipHoliday=" + skipHoliday + " includeMakeup=" + includeMakeup
                        + " rule=" + rule
                        + " next=" + (next > 0 ? DailySchedule.formatDay(next) : "NONE"));
                if (existing != null && (!oldRule.equals(rule) || oldNext != next)) {
                    LogBuffer.i("STAGE=DAILY_RULE_CHANGED id=" + id
                            + " oldRule=" + oldRule
                            + " newRule=" + rule
                            + " oldNext=" + (oldNext > 0 ? DailySchedule.formatDay(oldNext) : "NONE")
                            + " newNext=" + (next > 0 ? DailySchedule.formatDay(next) : "NONE")
                            + " action=RESCHEDULE result=" + res);
                }
                if (res.startsWith("失败")) {
                    toast("保存了，但排程失败：" + res);
                } else if (next <= 0) {
                    toast("已保存，但规则在未来一年内没有匹配日期");
                } else {
                    toast("已保存 · 下次 " + DailySchedule.formatDay(next));
                }
            } else {
                AlarmScheduler.cancelDaily(this, id);
                LogBuffer.i("STAGE=DAILY_SAVED id=" + id + " at=" + time
                        + " stayMin=" + stay + " on=false rule=" + rule + " action=CANCEL");
                toast("已保存（当前停用）");
            }
        } catch (JSONException e) {
            LogBuffer.e("STAGE=DAILY_SAVE_FAIL", e);
            toast("保存失败");
            return;
        }
        rebuildDaily();
    }

    /** 用 id 覆盖或追加一条，保证列表里不会出现重复 id。 */
    private void persistItem(JSONObject item) {
        long id = item.optLong("id");
        JSONArray old = Config.dailyList(this);
        JSONArray out = new JSONArray();
        boolean replaced = false;
        for (int i = 0; i < old.length(); i++) {
            JSONObject o = old.optJSONObject(i);
            if (o == null) {
                continue;
            }
            if (o.optLong("id") == id) {
                out.put(item);
                replaced = true;
            } else {
                out.put(o);
            }
        }
        if (!replaced) {
            out.put(item);
        }
        Config.setDailyList(this, out);
    }

    private void deleteDaily(long id) {
        JSONArray old = Config.dailyList(this);
        JSONArray out = new JSONArray();
        for (int i = 0; i < old.length(); i++) {
            JSONObject o = old.optJSONObject(i);
            if (o != null && o.optLong("id") != id) {
                out.put(o);
            }
        }
        Config.setDailyList(this, out);
        AlarmScheduler.cancelDaily(this, id);
        LogBuffer.i("STAGE=DAILY_DELETED id=" + id);
        rebuildDaily();
        toast("已删除");
    }

    private void applyStayToAll() {
        int stay = parseInt(etDefaultStay, -1);
        if (stay < 1) {
            toast("停留分钟数不合法");
            return;
        }
        Config.setDefaultStay(this, stay);
        JSONArray arr = Config.dailyList(this);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null) {
                try {
                    o.put("stay", stay);
                } catch (JSONException ignored) {
                }
            }
        }
        Config.setDailyList(this, arr);
        int n = DailySchedule.scheduleAll(this);
        rebuildDaily();
        toast("已把全部任务停留设为 " + stay + " 分钟，重排 " + n + " 个");
    }

    // ---------------- 目标应用 ----------------

    private void refreshTargetApp() {
        if (tvAppName == null) {
            return;
        }
        String pkg = Config.targetPackage(this);
        try {
            ApplicationInfo ai = getPackageManager().getApplicationInfo(pkg, 0);
            tvAppName.setText(getPackageManager().getApplicationLabel(ai));
            ivAppIcon.setImageDrawable(getPackageManager().getApplicationIcon(ai));
        } catch (Exception e) {
            tvAppName.setText("请重新选择应用");
            ivAppIcon.setImageDrawable(getPackageManager().getDefaultActivityIcon());
        }
    }

    private void pickApp() {
        toast("读取应用列表…");
        new Thread(() -> {
            PackageManager pm = getPackageManager();
            Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> list = pm.queryIntentActivities(launcher, 0);
            final List<String> labels = new ArrayList<>();
            final List<String> pkgs = new ArrayList<>();
            for (ResolveInfo ri : list) {
                if (ri.activityInfo == null) {
                    continue;
                }
                String p = ri.activityInfo.packageName;
                if (pkgs.contains(p)) {
                    continue;
                }
                pkgs.add(p);
                labels.add(pm.getApplicationLabel(ri.activityInfo.applicationInfo) + "\n" + p);
            }
            runOnUiThread(() -> showAppDialog(labels, pkgs));
        }).start();
    }

    private void showAppDialog(List<String> labels, List<String> pkgs) {
        if (labels.isEmpty()) {
            toast("未读到可启动应用");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("选择要打开的应用")
                .setItems(labels.toArray(new String[0]), (d, which) -> {
                    String pkg = pkgs.get(which);
                    String act = pkg.equals(getPackageName()) ? Config.DEFAULT_ACT : "";
                    etPkg.setText(pkg);
                    etAct.setText(act);
                    Config.setTarget(this, pkg, act);
                    refreshTargetApp();
                    LogBuffer.i("STAGE=TARGET_SELECTED pkg=" + pkg);
                })
                .show();
    }

    // ---------------- 点击动作 ----------------

    private void appendStep() {
        try {
            JSONObject o = new JSONObject();
            int pos = spStepType.getSelectedItemPosition();
            o.put("type", pos == 0 ? "text" : (pos == 1 ? "id" : "xy"));
            o.put("value", etStepValue.getText().toString().trim());
            o.put("x", parseInt(etX, -1));
            o.put("y", parseInt(etY, -1));
            o.put("wait", parseInt(etWait, 1000));
            JSONArray arr = Config.steps(this);
            arr.put(o);
            Config.setStepsJson(this, arr.toString());
            renderSteps();
            LogBuffer.i("STAGE=STEP_ADDED " + o);
        } catch (JSONException e) {
            LogBuffer.e("STAGE=STEP_ADD_FAIL", e);
        }
    }

    private void renderSteps() {
        JSONArray arr = Config.steps(this);
        StringBuilder sb = new StringBuilder();
        if (arr.length() == 0) {
            sb.append("（还没有动作，不会自动点击）");
        }
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) {
                continue;
            }
            sb.append(i + 1).append(". ");
            String type = o.optString("type");
            if ("xy".equals(type)) {
                sb.append("点坐标 (").append(o.optInt("x")).append(",")
                        .append(o.optInt("y")).append(")");
            } else {
                sb.append(type.equals("id") ? "按 id " : "点文字「").append(o.optString("value"))
                        .append(type.equals("id") ? "" : "」");
            }
            sb.append("，等 ").append(o.optInt("wait", 1000)).append("ms");
            sb.append('\n');
        }
        tvSteps.setText(sb.toString());
    }

    private int parseInt(EditText et, int def) {
        try {
            String s = et.getText().toString().trim();
            return s.isEmpty() ? def : Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    // ---------------- 单次测试 ----------------

    private void doSchedule() {
        if (!AlarmScheduler.canScheduleExact(this)) {
            LogBuffer.i("STAGE=BLOCKED reason=NO_EXACT_ALARM_PERMISSION");
            toast("还没开「闹钟和提醒」权限，先开启");
            openExactAlarmSettings();
            return;
        }
        int delay = parseDelay();
        if (delay <= 0) {
            toast("秒数要大于 0");
            return;
        }
        saveConfig();
        int mode = spMode.getSelectedItemPosition() == 0
                ? Config.MODE_ALARM_CLOCK : Config.MODE_EXACT_IDLE;
        String result = AlarmScheduler.schedule(this, mode, delay);
        toast(result.startsWith("失败") ? result : delay + " 秒后会自动执行一次");
        refreshPerms();
    }

    private void runNow() {
        saveConfig();
        LogBuffer.i("STAGE=MANUAL_TRIGGER");
        try {
            Intent svc = new Intent(this, WakeupService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                startForegroundService(svc);
            } else {
                startService(svc);
            }
            toast("已开始执行");
        } catch (Exception e) {
            LogBuffer.e("STAGE=MANUAL_TRIGGER_FAIL", e);
            toast("启动失败：" + e.getMessage());
        }
    }

    private int parseDelay() {
        try {
            return Integer.parseInt(etDelay.getText().toString().trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private void saveConfig() {
        Config.setDelaySeconds(this, Math.max(1, parseDelay()));
        Config.setAlarmMode(this, spMode.getSelectedItemPosition());
        Config.setTarget(this, etPkg.getText().toString().trim(), etAct.getText().toString().trim());
        refreshTargetApp();
    }

    // ---------------- 权限 ----------------

    private static class PermRow {
        View dot;
        TextView state;
        LinearLayout row;
    }

    private final List<PermRow> permRows = new ArrayList<>();

    private void buildPermRows() {
        if (permRows.size() > 0) {
            return;
        }
        addPermRow("定时触发", v -> openExactAlarmSettings());
        addPermRow("后台打开应用", v -> openOverlaySettings());
        addPermRow("自动点击与熄屏", v -> openAccessibilitySettings());
        addPermRow("忽略电池优化", v -> openBatterySettings());
        addPermRow("执行通知", v -> requestNotificationPermission());
        addPermRow("锁屏", v -> toast("请到 设置 → 锁屏，把锁屏方式改成「无」"));
        if (Build.VERSION.SDK_INT >= 34) {
            addPermRow("全屏通知", v -> safeStart(new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                    Uri.parse("package:" + getPackageName())), "无法打开全屏通知设置"));
        }
        if ("OnePlus".equalsIgnoreCase(Build.MANUFACTURER) || "OPPO".equalsIgnoreCase(Build.MANUFACTURER)) {
            // 本机的耗电行为控制页未对普通应用导出，从本应用详情进入「耗电管理」。
            addPermRow("允许完全后台行为", v -> {
                if (waitingForBackgroundCheck) {
                    return;
                }
                try {
                    Toast.makeText(this, "请点「耗电管理」，开启「允许完全后台行为」后返回", Toast.LENGTH_LONG).show();
                    startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + getPackageName())));
                    waitingForBackgroundCheck = true;
                } catch (ActivityNotFoundException | SecurityException e) {
                    LogBuffer.e("STAGE=OPEN_BACKGROUND_SETTINGS_FAILED", e);
                    toast("无法打开应用详情，请在系统设置中核对耗电管理");
                    // 批量申请已推进到下一项，启动失败时不会收到返回事件。
                    if (nextPermission >= 0) {
                        refreshPerms();
                    }
                }
            });
            fullBackgroundRow = permRows.get(permRows.size() - 1);

            // 系统撤销跳转许可后，可直接重试当前目标，不重复发起前面的授权。
            addPermRow("目标应用跳转", v -> {
                if (nextPermission < 0) {
                    nextPermission = 8;
                    refreshPerms();
                }
            });
            PermRow preview = permRows.get(permRows.size() - 1);
            preview.dot.setBackgroundResource(R.drawable.bg_dot_info);
            preview.state.setText("重新试打开");
            preview.state.setTextColor(getColor(R.color.brand));
        }
    }

    private void addPermRow(String name, View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(13), dp(16), dp(13));
        row.setClickable(true);
        int[] attrs = {android.R.attr.selectableItemBackground};
        android.content.res.TypedArray ta = obtainStyledAttributes(attrs);
        row.setBackgroundResource(ta.getResourceId(0, 0));
        ta.recycle();
        row.setOnClickListener(onClick);

        View dot = new View(this);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dotLp.rightMargin = dp(10);
        row.addView(dot, dotLp);

        TextView tv = new TextView(this);
        tv.setText(name);
        tv.setTextSize(14);
        tv.setTextColor(getColor(R.color.text_primary));
        row.addView(tv, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView state = new TextView(this);
        state.setTextSize(13);
        row.addView(state);

        TextView arrow = new TextView(this);
        arrow.setText("›");
        arrow.setTextSize(18);
        arrow.setTextColor(getColor(R.color.text_hint));
        LinearLayout.LayoutParams arrowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        arrowLp.leftMargin = dp(6);
        row.addView(arrow, arrowLp);

        PermRow pr = new PermRow();
        pr.dot = dot;
        pr.state = state;
        pr.row = row;
        permRows.add(pr);
        llPerms.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void refreshPerms() {
        if (permRows.isEmpty()) {
            return;
        }
        boolean exact = AlarmScheduler.canScheduleExact(this);
        boolean overlay = Settings.canDrawOverlays(this);
        boolean a11y = ClickAccessibilityService.isEnabled(this);
        PowerManager pm = getSystemService(PowerManager.class);
        boolean battery = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        // Android 13 以下也可能在设置里关闭应用通知，不能只判断运行时权限。
        NotificationManager nm = getSystemService(NotificationManager.class);
        boolean notif = nm != null && nm.areNotificationsEnabled();
        if (Build.VERSION.SDK_INT >= 33) {
            notif = notif && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    == PackageManager.PERMISSION_GRANTED;
        }
        boolean fullScreen = MiuiCompat.isFullScreenIntentAllowed(this);
        KeyguardManager km = getSystemService(KeyguardManager.class);
        boolean secure = km != null && km.isKeyguardSecure();

        setPermState(permRows.get(0), exact);
        setPermState(permRows.get(1), overlay);
        setPermState(permRows.get(2), a11y);
        setPermState(permRows.get(3), battery);
        setPermState(permRows.get(4), notif);

        PermRow lock = permRows.get(5);
        lock.dot.setBackgroundResource(secure ? R.drawable.bg_dot_off : R.drawable.bg_dot_on);
        lock.state.setText(secure ? "有密码锁，需改为「无」" : "无安全锁");
        lock.state.setTextColor(secure ? 0xFFD97706 : 0xFF059669);
        if (Build.VERSION.SDK_INT >= 34) {
            setPermState(permRows.get(6), fullScreen);
        }

        // 本地记录仅代表用户确认过，和 Android 电池优化白名单、目标应用跳转记录相互独立。
        boolean backgroundConfirmed = false;
        if (fullBackgroundRow != null) {
            backgroundConfirmed = getSharedPreferences(Config.PREFS, MODE_PRIVATE).getBoolean("confirmed_full_background", false);
            fullBackgroundRow.dot.setBackgroundResource(backgroundConfirmed ? R.drawable.bg_dot_on : R.drawable.bg_dot_off);
            fullBackgroundRow.state.setText(backgroundConfirmed ? "已确认" : "待确认");
            fullBackgroundRow.state.setTextColor(backgroundConfirmed ? getColor(R.color.ok) : 0xFFB45309);
        }

        // 收起时概括已检测的系统权限。厂商跳转许可仍需用户在实际跳转时核对。
        boolean xiaomi = "Xiaomi".equalsIgnoreCase(Build.MANUFACTURER)
                || "Redmi".equalsIgnoreCase(Build.BRAND) || "POCO".equalsIgnoreCase(Build.BRAND);
        boolean popupBlocked = xiaomi && MiuiCompat.isBgPopupBlocked(this);
        boolean lockBlocked = xiaomi && MiuiCompat.isShowOnLockBlocked(this);
        findViewById(R.id.tv_miui_hint).setVisibility(xiaomi ? View.VISIBLE : View.GONE);
        if (!exact || !overlay || !a11y || !battery || !notif || !fullScreen || popupBlocked || lockBlocked) {
            tvPermissionSummary.setText("待授权");
            tvPermissionSummary.setTextColor(0xFFB45309);
        } else if (fullBackgroundRow != null && !backgroundConfirmed) {
            tvPermissionSummary.setText("待确认");
            tvPermissionSummary.setTextColor(0xFFB45309);
        } else if (secure) {
            tvPermissionSummary.setText("有安全锁");
            tvPermissionSummary.setTextColor(0xFFB45309);
        } else {
            tvPermissionSummary.setText(fullBackgroundRow == null ? "已开启" : "已确认");
            tvPermissionSummary.setTextColor(getColor(R.color.ok));
        }

        // 单独核对和一键申请共用确认框。返回首页本身不代表开启，弹窗关闭后才继续本轮。
        if (waitingForBackgroundCheck) {
            if (activityResumed && backgroundCheckDialog == null) {
                backgroundCheckDialog = new AlertDialog.Builder(this)
                        .setTitle("确认后台运行设置")
                        .setMessage("「耗电管理」中的「允许完全后台行为」是否已开启？\n\n"
                                + "确认后，一键申请将跳过此项。系统设置变更后，可在权限管理中重新核对。")
                        .setPositiveButton("已开启", (dialog, which) -> getSharedPreferences(Config.PREFS, MODE_PRIVATE)
                                .edit().putBoolean("confirmed_full_background", true).apply())
                        .setNegativeButton("暂未开启", (dialog, which) -> getSharedPreferences(Config.PREFS, MODE_PRIVATE)
                                .edit().remove("confirmed_full_background").apply())
                        .setOnDismissListener(dialog -> {
                            backgroundCheckDialog = null;
                            waitingForBackgroundCheck = false;
                            refreshPerms();
                        })
                        .show();
            }
            return;
        }

        // 系统可能先回调通知结果，也可能先恢复首页。两个条件都满足时才打开下一页。
        if (nextPermission < 0 || !activityResumed || waitingForNotification) {
            return;
        }

        // 跳转前记录下一项。返回后即使拒绝或取消，也不会再次弹出同一项。
        if (nextPermission == 0 && !notif) {
            nextPermission = 1;
            requestNotificationPermission();
            return;
        }
        if (nextPermission <= 1 && !exact) {
            nextPermission = 2;
            openExactAlarmSettings();
            return;
        }
        if (nextPermission <= 2 && !overlay) {
            nextPermission = 3;
            openOverlaySettings();
            return;
        }
        if (nextPermission <= 3 && !battery) {
            nextPermission = 4;
            openBatterySettings();
            return;
        }
        if (nextPermission <= 4 && !fullScreen) {
            nextPermission = 5;
            permRows.get(6).row.callOnClick();
            return;
        }
        if (nextPermission <= 5 && !a11y) {
            nextPermission = 6;
            openAccessibilitySettings();
            return;
        }

        // 小米的私有开关只能识别部分明确拒绝的情况。查询不到时保留手动核对提示。
        if (nextPermission <= 6 && (popupBlocked || lockBlocked)) {
            nextPermission = 7;
            if (MiuiCompat.openPermissionEditor(this)) {
                return;
            }
            toast("无法打开小米权限设置，请手动核对");
        }

        // 在系统权限之后、试打开目标之前核对。先推进进度，未开启或取消时本轮不再重复跳转。
        if (nextPermission <= 6 && fullBackgroundRow != null && !backgroundConfirmed) {
            nextPermission = 7;
            fullBackgroundRow.row.callOnClick();
            return;
        }

        // 一加和 OPPO 的跨应用确认由系统在实际跳转时决定，不能从普通权限列表判断。
        List<String> missing = new ArrayList<>();
        String previewMessage = "";
        String pendingPreviewKey = null;
        if ("OnePlus".equalsIgnoreCase(Build.MANUFACTURER) || "OPPO".equalsIgnoreCase(Build.MANUFACTURER)) {
            String pkg = Config.targetPackage(this);
            String act = Config.targetActivity(this);
            // 只记住用户确认过的包名和启动入口。第 8 步由手动重试进入，直接重新试打开。
            String previewKey = "confirmed_preview:" + pkg + "/" + act;
            if (nextPermission == 9) {
                // 取消、单次打开和始终允许都会返回首页，只有用户明确确认后才能跳过以后的试打开。
                pendingPreviewKey = previewKey;
                previewMessage = "如果「" + tvAppName.getText() + "」已直接打开或你已选「始终允许打开」，点「确定」记住此目标。"
                        + "如果取消了跳转或只选了「打开」，请点「暂不记住」。";
            } else if (pkg.isEmpty() || getPackageName().equals(pkg)) {
                previewMessage = "请先在首页点「更换」选择外部应用，再点「一键申请全部权限」。";
            } else if (nextPermission < 8 && getSharedPreferences(Config.PREFS, MODE_PRIVATE).getBoolean(previewKey, false)) {
                previewMessage = "已跳过你确认过的「" + tvAppName.getText() + "」。如需重试，请点「目标应用跳转」。";
            } else if (WakeupService.isRunning()) {
                missing.add("目标应用跳转");
                previewMessage = "当前任务正在执行，已跳过试打开。请在任务结束后重新申请。";
            } else {
                // 与正式执行使用相同的已保存目标和启动参数，直接打开，不启动唤醒服务或提交无障碍点击任务。
                try {
                    Intent intent;
                    if (act != null && !act.trim().isEmpty()) {
                        intent = new Intent().setComponent(new ComponentName(pkg, act.trim()));
                    } else {
                        intent = getPackageManager().getLaunchIntentForPackage(pkg);
                    }
                    if (intent == null) {
                        missing.add("目标应用跳转");
                        previewMessage = "找不到目标应用的桌面入口，请确认应用已安装并重新选择。";
                    } else {
                        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
                        // 离开首页前推进进度，复用已有的状态保存机制，防止返回或重建时重复打开。
                        nextPermission = 9;
                        toast("如弹出跳转确认，请选「始终允许打开」，再返回本应用");
                        startActivity(intent);
                        LogBuffer.i("STAGE=TARGET_PREVIEW_REQUESTED pkg=" + pkg);
                        return;
                    }
                } catch (ActivityNotFoundException | SecurityException e) {
                    LogBuffer.e("STAGE=TARGET_PREVIEW_FAILED pkg=" + pkg, e);
                    missing.add("目标应用跳转");
                    previewMessage = "无法试打开目标应用，请检查应用入口和系统启动限制。";
                }
            }
        }

        // 完成本轮后先退出引导，后续单独点权限行或切回首页只更新显示。
        nextPermission = -1;
        if (!notif) {
            missing.add("执行通知");
        }
        if (!exact) {
            missing.add("精确闹钟");
        }
        if (!overlay) {
            missing.add("悬浮窗");
        }
        if (!battery) {
            missing.add("忽略电池优化");
        }
        if (fullBackgroundRow != null && !backgroundConfirmed) {
            missing.add("允许完全后台行为");
        }
        if (!fullScreen) {
            missing.add("全屏通知");
        }
        if (!a11y) {
            missing.add("无障碍服务");
        }
        if (popupBlocked) {
            missing.add("后台弹出界面");
        }
        if (lockBlocked) {
            missing.add("锁屏显示");
        }
        String message = "可检测的权限均已开启。";
        if (!missing.isEmpty()) {
            message = "尚未确认开启的权限\n" + android.text.TextUtils.join("、", missing)
                    + "\n\n可在「权限管理」中逐项设置。";
        }
        if (xiaomi) {
            message += "\n\n请在小米权限管理中核对自启动、后台弹出界面、锁屏显示，并在系统设置中搜索「链式启动管理」允许本应用。";
        }
        if (!previewMessage.isEmpty()) {
            message += "\n\n" + previewMessage;
        }
        // 本轮只显示一次结果，试打开的确认也在这个对话框中完成。
        AlertDialog.Builder result = new AlertDialog.Builder(this)
                .setTitle(missing.isEmpty() ? "授权完成" : "仍有未完成的授权")
                .setMessage(message);
        if (pendingPreviewKey != null) {
            String key = pendingPreviewKey;
            result.setPositiveButton("确定", (dialog, which) ->
                    getSharedPreferences(Config.PREFS, MODE_PRIVATE).edit().putBoolean(key, true).apply());
            result.setNegativeButton("暂不记住", (dialog, which) ->
                    getSharedPreferences(Config.PREFS, MODE_PRIVATE).edit().remove(key).apply());
        } else {
            result.setPositiveButton("确定", null);
        }
        if (xiaomi) {
            result.setNegativeButton("小米权限", (dialog, which) -> MiuiCompat.openPermissionEditor(this));
        }
        // 多次拒绝后系统可能不再显示通知弹窗，保留由用户主动打开设置的入口。
        if (!notif && Build.VERSION.SDK_INT >= 33) {
            result.setNeutralButton("通知设置", (dialog, which) -> safeStart(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()), "无法打开通知设置"));
        }
        result.show();
    }

    private void setPermState(PermRow row, boolean ok) {
        row.dot.setBackgroundResource(ok ? R.drawable.bg_dot_on : R.drawable.bg_dot_off);
        row.state.setText(ok ? "已开启" : "未开启");
        row.state.setTextColor(ok ? 0xFF059669 : 0xFFD97706);
    }

    private void openExactAlarmSettings() {
        Intent i;
        if (Build.VERSION.SDK_INT >= 31) {
            i = new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                    Uri.parse("package:" + getPackageName()));
        } else {
            i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName()));
        }
        safeStart(i, "无法打开精确闹钟设置");
    }

    private void openOverlaySettings() {
        Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + getPackageName()));
        safeStart(i, "无法打开悬浮窗设置");
    }

    private void openAccessibilitySettings() {
        safeStart(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), "无法打开无障碍设置");
    }

    private void openBatterySettings() {
        if (Build.VERSION.SDK_INT >= 23) {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            try {
                startActivity(i);
                return;
            } catch (ActivityNotFoundException | SecurityException ignored) {
            }
            safeStart(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                    "无法打开电池优化设置");
        }
    }

    private void requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            waitingForNotification = true;
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 20);
            return;
        }

        // 已授予运行时权限或无需该权限时，检查应用通知总开关。
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && nm.areNotificationsEnabled()) {
            toast("通知权限已开启");
            if (nextPermission >= 0) {
                refreshPerms();
            }
            return;
        }
        if (Build.VERSION.SDK_INT >= 26) {
            safeStart(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()), "无法打开通知设置");
        } else {
            safeStart(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())), "无法打开应用详情");
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 20) {
            waitingForNotification = false;
        }
        refreshPerms();
    }

    private void safeStart(Intent i, String errMsg) {
        try {
            startActivity(i);
        } catch (Exception e) {
            LogBuffer.e("STAGE=OPEN_SETTINGS_FAIL " + i.getAction(), e);
            toast(errMsg);
            // 页面启动失败时没有返回事件，继续本轮剩余项目，最后统一列出未开启项。
            if (nextPermission >= 0) {
                refreshPerms();
            }
        }
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt("nextPermission", nextPermission);
        outState.putBoolean("waitingForNotification", waitingForNotification);
        outState.putBoolean("waitingForBackgroundCheck", waitingForBackgroundCheck);
    }

    @Override
    protected void onResume() {
        super.onResume();
        activityResumed = true;
        refreshPerms();
        renderSteps();
        refreshTargetApp();
        refreshHolidayStatus();
        rebuildDaily();
        ui.post(tick);
    }

    @Override
    protected void onPause() {
        activityResumed = false;
        ui.removeCallbacks(tick);
        super.onPause();
    }
}
