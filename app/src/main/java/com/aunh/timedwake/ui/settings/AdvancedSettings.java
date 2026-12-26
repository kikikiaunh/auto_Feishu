package com.aunh.timedwake.ui.settings;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.aunh.timedwake.R;
import com.aunh.timedwake.application.schedule.ScheduleManager;
import com.aunh.timedwake.data.config.Config;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 打卡开关即时生效。飞书账号和所有目标共用的随机范围分别手动保存，关闭时立即停用。 */
public final class AdvancedSettings {
    private final Activity activity;
    private final Switch switching;
    private final LinearLayout order;
    private final List<Row> rows = new ArrayList<>();
    private boolean legacy;

    public static void bind(Activity activity) {
        new AdvancedSettings(activity);
    }

    private AdvancedSettings(Activity activity) {
        this.activity = activity;
        Switch punch = activity.findViewById(R.id.sw_feishu_punch);
        switching = activity.findViewById(R.id.sw_feishu_switch);
        order = activity.findViewById(R.id.ll_account_order);
        punch.setChecked(Config.feishuPunchEnabled(activity));
        switching.setChecked(Config.feishuSwitchEnabled(activity));
        legacy = Config.legacySwitch(activity);
        for (Config.FeishuIdentity account : Config.identities(activity)) {
            rows.add(new Row(account));
        }
        if (rows.isEmpty()) {
            Row first = new Row(null);
            if (legacy) {
                first.name.setText(Config.feishuAccount(activity));
            }
            rows.add(first);
        }
        renderRows();
        updateVisibility();
        punch.setOnCheckedChangeListener((button, checked) -> Config.setFeishuPunch(activity, checked));
        switching.setOnCheckedChangeListener((button, checked) -> {
            // 关闭立即生效，保留账号顺序。重新启用需点保存。
            if (!checked && !Config.setFeishuSwitch(activity, false, null, null)) {
                switching.setChecked(true);
                Toast.makeText(activity, "关闭账号切换失败，已保留原设置", Toast.LENGTH_SHORT).show();
            }
            updateVisibility();
        });
        activity.findViewById(R.id.btn_add_account).setOnClickListener(v -> {
            legacy = false;
            rows.add(new Row(null));
            updateVisibility();
            renderRows();
            rows.get(rows.size() - 1).name.requestFocus();
        });
        activity.findViewById(R.id.btn_save_feishu_account).setOnClickListener(v -> save());

        // 页面重建时只回填已保存的开关和分钟数，避免把编辑中的内容当作生效配置。
        SharedPreferences prefs = activity.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE);
        Switch random = activity.findViewById(R.id.sw_daily_random);
        View rangeRow = activity.findViewById(R.id.ll_daily_random_range);
        EditText minutes = activity.findViewById(R.id.et_daily_random_minutes);
        Button saveRangeButton = activity.findViewById(R.id.btn_save_daily_random);
        random.setChecked(prefs.getBoolean(Config.K_DAILY_RANDOM_ENABLED, false));
        if (prefs.contains(Config.K_DAILY_RANDOM_MINUTES)) {
            minutes.setText(String.valueOf(prefs.getInt(Config.K_DAILY_RANDOM_MINUTES, 0)));
        }
        rangeRow.setVisibility(random.isChecked() ? View.VISIBLE : View.GONE);
        saveRangeButton.setVisibility(rangeRow.getVisibility());
        random.setOnCheckedChangeListener((button, checked) -> {
            // 开启只展开编辑区。仅在关闭已生效的范围时写入，取消未保存的开启不触发排程。
            if (!checked && prefs.getBoolean(Config.K_DAILY_RANDOM_ENABLED, false)) {
                saveRandomRange(minutes, random);
            }
            // 关闭失败时开关已恢复，输入行和按钮都按最终状态显示。
            rangeRow.setVisibility(random.isChecked() ? View.VISIBLE : View.GONE);
            saveRangeButton.setVisibility(rangeRow.getVisibility());
        });
        saveRangeButton.setOnClickListener(v -> saveRandomRange(minutes, random));
    }

    /** 点击保存时校验完整输入，关闭时保留上次保存的分钟数。 */
    private void saveRandomRange(EditText minutes, Switch random) {
        SharedPreferences prefs = activity.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE);
        Integer saved = prefs.contains(Config.K_DAILY_RANDOM_MINUTES) ? prefs.getInt(Config.K_DAILY_RANDOM_MINUTES, 0) : null;
        boolean enabled = random.isChecked();
        String text = minutes.getText().toString();
        Integer value = null;
        if (!enabled) {
            // 未提交的输入不参与关闭操作，保留已保存的空值和 0 的区别。
            value = saved;
        } else if (!text.isEmpty()) {
            try {
                value = Integer.valueOf(text);
            } catch (NumberFormatException e) {
                // 超长数字也按非法输入处理，不能截取一个合法前缀。
                value = -1;
            }
            if (value < 0 || value > 60) {
                minutes.setText(saved == null ? "" : saved.toString());
                Toast.makeText(activity, "请输入 0 至 60 的整数，已保留原数值", Toast.LENGTH_SHORT).show();
                return;
            }
        }
        if (!ScheduleManager.setRandomRange(activity, enabled, value)) {
            random.setChecked(prefs.getBoolean(Config.K_DAILY_RANDOM_ENABLED, false));
            minutes.setText(saved == null ? "" : saved.toString());
            Toast.makeText(activity, "随机范围保存失败，已保留原设置", Toast.LENGTH_SHORT).show();
        }
    }

    private void updateVisibility() {
        activity.findViewById(R.id.ll_feishu_account).setVisibility(switching.isChecked() ? View.VISIBLE : View.GONE);
        TextView hint = activity.findViewById(R.id.tv_account_hint);
        hint.setText(legacy ? "旧配置先处理当前账号，留空切到下一个。添加账号或填写个人显示名后改用目标列表。"
                : "优先处理当前匹配的账号。同名账号请填写个人显示名。");
    }

    /** 界面和保存都沿用添加顺序。 */
    private void renderRows() {
        order.removeAllViews();
        for (Row row : rows) {
            order.addView(row.line);
        }
    }

    private void save() {
        if (!switching.isChecked()) {
            return;
        }
        // 旧配置只改侧栏名称时保留旧语义，填写个人显示名或添加账号并保存后使用目标列表。
        String legacyAccount = null;
        List<Config.FeishuIdentity> accounts = null;
        if (legacy && rows.size() == 1 && rows.get(0).profile.getText().toString().trim().isEmpty()) {
            legacyAccount = rows.get(0).name.getText().toString().trim();
        } else {
            if (rows.isEmpty()) {
                Toast.makeText(activity, "请至少添加一个账号", Toast.LENGTH_SHORT).show();
                return;
            }
            accounts = new ArrayList<>();
            for (Row row : rows) {
                String name = row.name.getText().toString().trim();
                String profile = row.profile.getText().toString().trim();
                if (name.isEmpty()) {
                    row.name.setError("请填写侧栏名称");
                    row.name.requestFocus();
                    return;
                }
                for (int i = 0; i < accounts.size(); i++) {
                    Config.FeishuIdentity previous = accounts.get(i);
                    if (!previous.name.equals(name)) {
                        continue;
                    }
                    if (previous.profile.isEmpty() || profile.isEmpty() || previous.profile.equals(profile)) {
                        // 前一行漏填时定位到那一行，两行填写相同时定位到后填的行。
                        EditText invalid = previous.profile.isEmpty() ? rows.get(i).profile : row.profile;
                        invalid.setError("同名账号请分别填写不同的个人显示名");
                        invalid.requestFocus();
                        return;
                    }
                }
                accounts.add(new Config.FeishuIdentity(row.id, name, profile));
            }
        }
        if (!Config.setFeishuSwitch(activity, true, legacyAccount, accounts)) {
            switching.setChecked(Config.feishuSwitchEnabled(activity));
            Toast.makeText(activity, "保存账号配置失败，已保留原设置", Toast.LENGTH_SHORT).show();
            return;
        }
        legacy = legacyAccount != null;
        updateVisibility();
    }

    private final class Row {
        final LinearLayout line = new LinearLayout(activity);
        final EditText name = new EditText(activity);
        final EditText profile = new EditText(activity);
        final String id;

        Row(Config.FeishuIdentity account) {
            id = account == null ? UUID.randomUUID().toString() : account.id;
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setGravity(Gravity.CENTER_VERTICAL);
            int height = Math.round(48 * activity.getResources().getDisplayMetrics().density);
            for (EditText input : new EditText[]{name, profile}) {
                input.setSingleLine(true);
                input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
                input.setMinHeight(height);
                input.setTextSize(14);
            }
            name.setHint("账号");
            profile.setHint("个人显示名");
            if (account != null) {
                name.setText(account.name);
                profile.setText(account.profile);
            }
            // 括号仅用于展示，两项分别保存，账号名称本身含括号也不影响匹配。
            TextView left = new TextView(activity);
            left.setText("（");
            TextView right = new TextView(activity);
            right.setText("）");
            line.addView(name, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            line.addView(left);
            line.addView(profile, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            line.addView(right);
            Button remove = new Button(activity, null, android.R.attr.borderlessButtonStyle);
            remove.setText("删除");
            remove.setPadding(0, 0, 0, 0);
            remove.setSingleLine(true);
            remove.setOnClickListener(v -> {
                rows.remove(this);
                legacy = false;
                updateVisibility();
                renderRows();
            });
            line.addView(remove, height, height);
        }
    }
}
