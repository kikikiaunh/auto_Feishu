package com.aunh.timedwake.ui.settings;

import android.app.Activity;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.aunh.timedwake.R;
import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.feature.feishu.account.FeishuAccountManager;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** 账号顺序和打卡选择分别编辑。只有保存后的列表能用于定时任务。 */
public final class AdvancedSettings {
    private final Activity activity;
    private final Switch punch;
    private final Switch switching;
    private final Switch current;
    private final EditText oldTarget;
    private final Button add;
    private final LinearLayout order;
    private final LinearLayout choices;
    private final List<Row> rows = new ArrayList<>();
    private boolean legacy;

    public static void bind(Activity activity) {
        new AdvancedSettings(activity);
    }

    private AdvancedSettings(Activity activity) {
        this.activity = activity;
        punch = activity.findViewById(R.id.sw_feishu_punch);
        switching = activity.findViewById(R.id.sw_feishu_switch);
        current = activity.findViewById(R.id.sw_punch_current);
        oldTarget = activity.findViewById(R.id.et_feishu_account);
        add = activity.findViewById(R.id.btn_add_account);
        order = activity.findViewById(R.id.ll_account_order);
        choices = activity.findViewById(R.id.ll_punch_choices);
        punch.setChecked(Config.feishuPunchEnabled(activity));
        switching.setChecked(Config.feishuSwitchEnabled(activity));
        current.setChecked(Config.punchCurrent(activity));
        legacy = Config.legacySwitch(activity);
        oldTarget.setText(Config.feishuAccount(activity));
        Set<String> selected = Config.punchIds(activity);
        for (Config.FeishuIdentity account : Config.identities(activity)) {
            rows.add(new Row(account, selected.contains(account.id)));
        }
        if (!legacy && rows.isEmpty()) {
            rows.add(new Row(null, false));
        }
        renderRows();
        updateVisibility();
        punch.setOnCheckedChangeListener((button, checked) -> {
            Config.setFeishuPunch(activity, checked);
            updateVisibility();
        });
        current.setOnCheckedChangeListener((button, checked) -> Config.setPunchCurrent(activity, checked));
        switching.setOnCheckedChangeListener((button, checked) -> {
            // 关闭立即生效，不删除已保存的顺序或考勤名单。重新启用需点保存。
            if (!checked) {
                Config.disableSwitch(activity);
            }
            updateVisibility();
        });
        add.setOnClickListener(v -> {
            if (legacy) {
                legacy = false;
                Row first = new Row(null, false);
                first.name.setText(oldTarget.getText().toString().trim());
                rows.add(first);
                updateVisibility();
            } else {
                rows.add(new Row(null, false));
            }
            renderRows();
            rows.get(rows.size() - 1).name.requestFocus();
        });
        activity.findViewById(R.id.btn_save_feishu_account).setOnClickListener(v -> save());
    }

    private void updateVisibility() {
        boolean list = switching.isChecked() && !legacy;
        activity.findViewById(R.id.ll_feishu_account).setVisibility(switching.isChecked() ? View.VISIBLE : View.GONE);
        oldTarget.setVisibility(legacy ? View.VISIBLE : View.GONE);
        current.setVisibility(punch.isChecked() && !list ? View.VISIBLE : View.GONE);
        activity.findViewById(R.id.ll_punch_accounts).setVisibility(punch.isChecked() && list ? View.VISIBLE : View.GONE);
        add.setText(legacy ? "改用顺序账号列表" : "＋ 添加账号");
        TextView hint = activity.findViewById(R.id.tv_account_hint);
        hint.setText(legacy ? "旧版模式：先处理当前账号，再切换一次。留空切到下一个，填写名称则选择首个其他匹配项。"
                : "每次从第一个账号开始，结束后保持最后一个。飞书侧栏有同名时，请填写资料区的个人显示名。无法唯一确认时停止。修改后请保存。");
    }

    /** 同一行的输入和开关始终随该行一起移动，同名账号也不会串用打卡选择。 */
    private void renderRows() {
        order.removeAllViews();
        choices.removeAllViews();
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            row.number = i + 1;
            row.name.setHint("账号 " + row.number + "（侧栏名称）");
            row.up.setEnabled(i > 0);
            row.updateLabel();
            order.addView(row.line);
            order.addView(row.profile);
            choices.addView(row.selected);
        }
    }

    private void save() {
        if (!switching.isChecked()) {
            return;
        }
        if (legacy) {
            Config.setFeishuSwitch(activity, true, oldTarget.getText().toString().trim());
        } else {
            if (rows.isEmpty()) {
                Toast.makeText(activity, "请至少添加一个账号", Toast.LENGTH_SHORT).show();
                return;
            }
            List<Config.FeishuIdentity> accounts = new ArrayList<>();
            Set<String> selected = new HashSet<>();
            for (Row row : rows) {
                String name = row.name.getText().toString().trim();
                String profile = row.profile.getText().toString().trim();
                if (name.isEmpty()) {
                    row.name.setError("请填写侧栏名称");
                    row.name.requestFocus();
                    return;
                }
                for (Config.FeishuIdentity previous : accounts) {
                    if (!previous.name.equals(name)) {
                        continue;
                    }
                    if (previous.profile.isEmpty() || profile.isEmpty() || previous.profile.equals(profile)) {
                        row.profile.setError("同名账号请分别填写不同的个人显示名");
                        row.profile.requestFocus();
                        return;
                    }
                }
                accounts.add(new Config.FeishuIdentity(row.id, name, profile));
                if (row.selected.isChecked()) {
                    selected.add(row.id);
                }
            }
            if (!Config.saveIdentities(activity, accounts, selected)) {
                Toast.makeText(activity, "保存账号配置失败", Toast.LENGTH_SHORT).show();
                return;
            }
        }
        String message = FeishuAccountManager.PACKAGE.equals(Config.targetPackage(activity))
                ? "已保存账号设置" : "已保存，仅在目标应用为飞书时生效";
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
    }

    private final class Row implements TextWatcher {
        final LinearLayout line = new LinearLayout(activity);
        final EditText name = new EditText(activity);
        final EditText profile = new EditText(activity);
        final Switch selected = new Switch(activity);
        final Button up = new Button(activity, null, android.R.attr.borderlessButtonStyle);
        final String id;
        int number;

        Row(Config.FeishuIdentity account, boolean checked) {
            id = account == null ? UUID.randomUUID().toString() : account.id;
            line.setGravity(Gravity.CENTER_VERTICAL);
            int height = Math.round(48 * activity.getResources().getDisplayMetrics().density);
            for (EditText input : new EditText[]{name, profile}) {
                input.setSingleLine(true);
                input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
                input.setMinHeight(height);
                input.setTextSize(14);
            }
            profile.setHint("个人显示名（同名必填）");
            if (account != null) {
                name.setText(account.name);
                profile.setText(account.profile);
            }
            selected.setMinHeight(height);
            selected.setChecked(checked);
            name.addTextChangedListener(this);
            profile.addTextChangedListener(this);
            line.addView(name, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            up.setText("上移");
            up.setOnClickListener(v -> {
                int index = rows.indexOf(this);
                if (index > 0) {
                    Collections.swap(rows, index - 1, index);
                    renderRows();
                }
            });
            Button remove = new Button(activity, null, android.R.attr.borderlessButtonStyle);
            remove.setText("删除");
            remove.setOnClickListener(v -> {
                rows.remove(this);
                renderRows();
            });
            int actionWidth = Math.round(64 * activity.getResources().getDisplayMetrics().density);
            line.addView(up, actionWidth, height);
            line.addView(remove, actionWidth, height);
        }

        void updateLabel() {
            String label = number + "　" + name.getText().toString().trim();
            String display = profile.getText().toString().trim();
            selected.setText(display.isEmpty() ? label : label + "（" + display + "）");
        }

        @Override
        public void afterTextChanged(Editable text) {
            // 修改身份后不能让新目标继承旧账号的打卡授权。
            if (selected.isChecked()) {
                selected.setChecked(false);
            }
            updateLabel();
        }

        @Override
        public void beforeTextChanged(CharSequence text, int start, int count, int after) {
        }

        @Override
        public void onTextChanged(CharSequence text, int start, int before, int count) {
        }
    }
}
