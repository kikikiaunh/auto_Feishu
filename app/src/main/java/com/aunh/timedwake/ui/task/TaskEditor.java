package com.aunh.timedwake.ui.task;

import android.app.Activity;
import android.app.AlertDialog;
import android.view.View;
import android.widget.NumberPicker;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.ToggleButton;

import com.aunh.timedwake.R;
import com.aunh.timedwake.application.schedule.DailySchedule;
import com.aunh.timedwake.application.task.TaskManager;
import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.data.task.TaskRepository;
import com.aunh.timedwake.data.task.TaskRun;
import com.aunh.timedwake.feature.feishu.account.FeishuAccountManager;

import org.json.JSONObject;

import java.util.Locale;

/** 编辑器只处理输入、规则预览和结果显示，保存和取消闹钟由任务管理器统一处理。 */
public final class TaskEditor {
    private final Activity activity;
    private final TaskManager tasks;
    private final Runnable changed;

    public TaskEditor(Activity activity, TaskManager tasks, Runnable changed) {
        this.activity = activity;
        this.tasks = tasks;
        this.changed = changed;
    }

    /** 添加/编辑任务：滚轮选时 + 4 个预设 / 7 天多选 + 节假日两个独立开关。 */
    public void show(final JSONObject existing) {
        View content = activity.getLayoutInflater().inflate(R.layout.dialog_time_picker, null);
        NumberPicker npHour = content.findViewById(R.id.np_hour);
        NumberPicker npMinute = content.findViewById(R.id.np_minute);
        NumberPicker npStay = content.findViewById(R.id.np_stay);
        // 即使整组隐藏也先回填原选择，修改时间或重复规则不会清空打卡类型。
        RadioGroup punchGroup = content.findViewById(R.id.rg_punch_type);
        TaskRepository.PunchType savedPunch = TaskRepository.punchType(existing);
        int checkedPunch = R.id.rb_punch_none;
        if (savedPunch == TaskRepository.PunchType.CLOCK_IN) {
            checkedPunch = R.id.rb_clock_in;
        } else if (savedPunch == TaskRepository.PunchType.CLOCK_OUT) {
            checkedPunch = R.id.rb_clock_out;
        }
        punchGroup.check(checkedPunch);
        content.findViewById(R.id.ll_punch_type).setVisibility(Config.feishuPunchEnabled(activity) ? View.VISIBLE : View.GONE);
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

        npStay.setMinValue(0);
        npStay.setMaxValue(120);
        npStay.setFormatter(v -> String.valueOf(v));

        int h = existing != null ? existing.optInt("h", 8) : 8;
        int m = existing != null ? existing.optInt("m", 0) : 0;
        int stay = existing != null ? existing.optInt("stay", Config.defaultStay(activity))
                : Config.DEFAULT_STAY_MINUTES;
        boolean on = existing == null || existing.optBoolean("on", true);

        // 新任务默认「每天」预设（含跳过节假日 + 含调休）；老任务没有规则字段时保持原有每天行为
        int initRep = DailySchedule.rep(existing);
        boolean initSkip = existing == null || DailySchedule.skipHoliday(existing);
        boolean initMakeup = existing == null || DailySchedule.includeMakeup(existing);

        npHour.setValue(clamp(h, 0, 23));
        npMinute.setValue(clamp(m, 0, 59));
        npStay.setValue(clamp(stay, 0, 120));
        swEnabled.setChecked(on);

        // 零分钟只省略完成后的等待，不会停用任务。
        stayValue.setText(npStay.getValue() == 0 ? "不额外停留" : npStay.getValue() + " 分钟");
        npStay.setOnValueChangedListener((picker, oldValue, newValue) ->
                stayValue.setText(newValue == 0 ? "不额外停留" : newValue + " 分钟"));
        content.findViewById(R.id.btn_toggle_stay).setOnClickListener(v -> {
            boolean showing = npStay.getVisibility() == View.VISIBLE;
            npStay.clearFocus();
            npStay.setVisibility(showing ? View.GONE : View.VISIBLE);
            content.findViewById(R.id.tv_stay_arrow).setRotation(showing ? 0f : 90f);
            stayValue.setText(npStay.getValue() == 0 ? "不额外停留" : npStay.getValue() + " 分钟");
            if (!showing) {
                npStay.post(() -> ((ScrollView) content).smoothScrollTo(0, npStay.getBottom()));
            }
        });

        // 允许延迟从原计划时间计算，与执行上限和完成后停留分别计算。
        NumberPicker delay = content.findViewById(R.id.np_delay);
        TextView delayLabel = content.findViewById(R.id.btn_toggle_delay);
        delay.setMinValue(1);
        delay.setMaxValue(60);
        delay.setValue(TaskRepository.delayMinutes(existing));
        delayLabel.setText("允许延迟　" + delay.getValue() + " 分钟　›");
        delay.setOnValueChangedListener((picker, oldValue, value) -> delayLabel.setText("允许延迟　" + value + " 分钟　›"));
        delayLabel.setOnClickListener(v -> {
            delay.clearFocus();
            boolean expand = delay.getVisibility() == View.GONE;
            delay.setVisibility(expand ? View.VISIBLE : View.GONE);
            delayLabel.setText("允许延迟　" + delay.getValue() + " 分钟　›");
            if (expand) {
                delay.post(() -> ((ScrollView) content).smoothScrollTo(0, delay.getBottom()));
            }
        });
        applyRep(dayBtns, initRep);
        swSkip.setChecked(initSkip);
        swMakeup.setChecked(initMakeup);

        final boolean[] updating = {false};
        Runnable refreshPreview = () -> {
            if (updating[0]) {
                return;
            }
            int rep = readRep(dayBtns);
            highlightPreset(presetChips, DailySchedule.presetOf(rep, swSkip.isChecked(), swMakeup.isChecked()));
            updateDialogPreview(tvPreview, rep, swSkip.isChecked(), swMakeup.isChecked(),
                    npHour.getValue(), npMinute.getValue(), existing);
        };

        npHour.setOnValueChangedListener((picker, oldValue, newValue) -> refreshPreview.run());
        npMinute.setOnValueChangedListener((picker, oldValue, newValue) -> refreshPreview.run());
        for (ToggleButton b : dayBtns) {
            b.setOnCheckedChangeListener((button, checked) -> refreshPreview.run());
        }
        swSkip.setOnCheckedChangeListener((button, checked) -> refreshPreview.run());
        swMakeup.setOnCheckedChangeListener((button, checked) -> refreshPreview.run());

        // 预设 = 一次性套用一组常用配置，之后的微调会显示为「自定义」
        final int[] presetReps = {DailySchedule.REP_ALL, DailySchedule.REP_WEEKDAY, DailySchedule.REP_WEEKEND};
        for (int i = 0; i < presetChips.length; i++) {
            final int idx = i;
            presetChips[i].setOnClickListener(v -> {
                if (idx == DailySchedule.PRESET_CUSTOM) {
                    highlightPreset(presetChips, DailySchedule.PRESET_CUSTOM);
                    return;
                }
                updating[0] = true;
                applyRep(dayBtns, presetReps[idx]);
                swSkip.setChecked(true);
                swMakeup.setChecked(idx != DailySchedule.PRESET_WEEKEND);
                updating[0] = false;
                refreshPreview.run();
            });
        }

        refreshPreview.run();

        // 在编辑页顶部完成保存和取消，删除入口仅对已有任务显示。
        AlertDialog dlg = new AlertDialog.Builder(activity).setView(content).create();
        TextView title = content.findViewById(R.id.tv_editor_title);
        title.setText(existing == null ? "添加任务" : "编辑任务");
        content.findViewById(R.id.btn_cancel_task).setOnClickListener(v -> dlg.dismiss());
        if (existing != null) {
            View delete = content.findViewById(R.id.btn_delete_task);
            delete.setVisibility(View.VISIBLE);
            delete.setOnClickListener(v -> {
                if (!tasks.deleteDaily(existing.optLong("id"))) {
                    toast("无法读写任务列表，未删除任务");
                    return;
                }
                changed.run();
                toast("已删除");
                dlg.dismiss();
            });
        }
        content.findViewById(R.id.btn_save_task).setOnClickListener(v -> {
            // 打开编辑框后任务也可能到点。保存前再检查，避免覆盖本轮的等待、执行或停留记录。
            if (existing != null && swEnabled.isChecked() && tasks.hasActiveRun(existing)) {
                toast("本轮任务尚未结束，请结束后再保存。仍可停用或删除任务。");
                return;
            }
            // 先提交滚轮输入框中尚在编辑的数字，再读取实际选值。
            npHour.clearFocus();
            npMinute.clearFocus();
            npStay.clearFocus();
            delay.clearFocus();
            int rep = readRep(dayBtns);
            if (rep == 0) {
                toast("请至少选择一天");
                return;
            }
            TaskRepository.PunchType punch = TaskRepository.PunchType.NONE;
            int selected = punchGroup.getCheckedRadioButtonId();
            if (selected == R.id.rb_clock_in) {
                punch = TaskRepository.PunchType.CLOCK_IN;
            } else if (selected == R.id.rb_clock_out) {
                punch = TaskRepository.PunchType.CLOCK_OUT;
            }
            String message = tasks.saveDaily(existing, npHour.getValue(), npMinute.getValue(),
                    npStay.getValue(), delay.getValue(), swEnabled.isChecked(), rep,
                    swSkip.isChecked(), swMakeup.isChecked(), punch);
            if (message == null) {
                toast("无法读写任务列表，任务未保存");
                return;
            }
            // 账号切换与回切占用业务时间，与完成后的停留配置无关。
            if (swEnabled.isChecked() && Config.feishuSwitchEnabled(activity)
                    && FeishuAccountManager.PACKAGE.equals(Config.targetPackage(activity))) {
                int count = Config.legacySwitch(activity) ? 1 : Config.identities(activity).size();
                int waitSeconds = (count + 1) * 10;
                if (count > 0 && waitSeconds * 1000L >= TaskRun.EXECUTION_LIMIT_MS) {
                    message += "\n若每个账号和回切各切换一次，仅等待就需 " + waitSeconds + " 秒，可能超过 5 分钟执行上限。";
                }
            }
            toast(message);
            changed.run();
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

    private void highlightPreset(TextView[] chips, int preset) {
        for (int i = 0; i < chips.length; i++) {
            chips[i].setSelected(i == preset);
        }
    }

    private void updateDialogPreview(TextView tv, int rep, boolean skip, boolean makeup, int h, int m, JSONObject existing) {
        if (rep == 0) {
            tv.setText("请至少选择一天");
            return;
        }
        int range = Config.dailyRandomMinutes(activity);
        long id = existing == null ? 0 : existing.optLong("id");
        // 固定模式显式改钟点后按新的时间预览，与保存时的消费记录处理一致。
        if (range == 0 && existing != null && (existing.optInt("h") != h || existing.optInt("m") != m)) {
            id = 0;
        }
        long next = DailySchedule.nextOccurrenceFrom(activity, rep, skip, makeup, h, m,
                System.currentTimeMillis(), id, true);
        if (range > 0 && next > 0) {
            // 滚轮只展示可用范围，正式登记时间由保存结果和首页顶部显示。
            int last = Math.min(23 * 60 + 59, h * 60 + m + range);
            tv.setText("随机范围  " + DailySchedule.formatDay(next) + String.format(Locale.CHINA, " 至 %02d:%02d", last / 60, last % 60));
            return;
        }
        tv.setText(next > 0 ? "下次执行  " + DailySchedule.formatDay(next) : "未来 400 天内没有匹配日期");
    }

    private int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private void toast(String msg) {
        Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show();
    }
}
