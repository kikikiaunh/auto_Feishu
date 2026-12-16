package com.aunh.timedwake.ui.settings;

import android.app.Activity;
import android.view.View;
import android.widget.EditText;
import android.widget.Switch;
import android.widget.Toast;

import com.aunh.timedwake.R;
import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.feature.feishu.account.FeishuAccountManager;

/** 飞书打卡与身份切换分开保存，不在开关变更时提交尚未编辑完成的名称。 */
public final class AdvancedSettings {
    private AdvancedSettings() {
    }

    public static void bind(Activity activity) {
        Switch swFeishuPunch = activity.findViewById(R.id.sw_feishu_punch);
        Switch swFeishuSwitch = activity.findViewById(R.id.sw_feishu_switch);
        EditText etFeishuAccount = activity.findViewById(R.id.et_feishu_account);
        swFeishuPunch.setChecked(Config.feishuPunchEnabled(activity));
        swFeishuSwitch.setChecked(Config.feishuSwitchEnabled(activity));
        etFeishuAccount.setText(Config.feishuAccount(activity));
        activity.findViewById(R.id.ll_feishu_account).setVisibility(swFeishuSwitch.isChecked() ? View.VISIBLE : View.GONE);
        swFeishuPunch.setOnCheckedChangeListener((button, checked) -> Config.setFeishuPunch(activity, checked));
        // 关闭立即生效并保留上次保存的名称，开启时等用户保存，防止输入过程中误用空名称。
        swFeishuSwitch.setOnCheckedChangeListener((button, checked) -> {
            activity.findViewById(R.id.ll_feishu_account).setVisibility(checked ? View.VISIBLE : View.GONE);
            if (!checked) {
                Config.setFeishuSwitch(activity, false, Config.feishuAccount(activity));
                etFeishuAccount.setText(Config.feishuAccount(activity));
            }
        });
        activity.findViewById(R.id.btn_save_feishu_account).setOnClickListener(v -> {
            String account = etFeishuAccount.getText().toString().trim();
            Config.setFeishuSwitch(activity, swFeishuSwitch.isChecked(), account);
            etFeishuAccount.setText(account);
            etFeishuAccount.clearFocus();
            if (!FeishuAccountManager.PACKAGE.equals(Config.targetPackage(activity))) {
                Toast.makeText(activity, "已保存，仅在目标应用为飞书时生效", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(activity, account.isEmpty() ? "已保存，切换到下一个账号" : "已保存，按目标名称切换", Toast.LENGTH_SHORT).show();
            }
        });
    }
}
