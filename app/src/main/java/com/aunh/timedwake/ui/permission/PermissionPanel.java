package com.aunh.timedwake.ui.permission;

import android.app.Activity;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.aunh.timedwake.R;
import com.aunh.timedwake.platform.compat.DeviceCompat;
import com.aunh.timedwake.platform.permission.PermissionState;
import com.aunh.timedwake.platform.permission.PermissionState.Item;
import com.aunh.timedwake.platform.permission.PermissionState.Status;

import java.util.EnumMap;
import java.util.Map;
import java.util.function.Consumer;

/** 权限面板只显示最新检测结果，用户点击时传递项目标识，不回读任何界面状态。 */
public final class PermissionPanel {
    private final Activity activity;
    private final TextView summary;
    private final TextView hint;
    private final LinearLayout llPerms;
    private final Consumer<Item> request;
    private final DeviceCompat device = DeviceCompat.current();
    private final EnumMap<Item, PermRow> rows = new EnumMap<>(Item.class);

    public PermissionPanel(Activity activity, Consumer<Item> request) {
        this.activity = activity;
        this.request = request;
        summary = activity.findViewById(R.id.tv_permission_summary);
        hint = activity.findViewById(R.id.tv_permission_hint);
        llPerms = activity.findViewById(R.id.ll_perms);
        activity.findViewById(R.id.tv_miui_hint).setVisibility(device == DeviceCompat.XIAOMI ? View.VISIBLE : View.GONE);
        activity.findViewById(R.id.btn_request_all_permissions).setOnClickListener(v -> request.accept(null));
    }

    public void render(PermissionState state) {
        if (!rows.keySet().equals(state.items.keySet())) {
            rows.clear();
            llPerms.removeAllViews();
            for (Item item : state.items.keySet()) {
                String title = item == Item.BACKGROUND && device != DeviceCompat.ANDROID ? device.title : item.title;
                rows.put(item, addPermRow(title, v -> request.accept(item)));
            }
        }
        for (Map.Entry<Item, Status> entry : state.items.entrySet()) {
            PermRow row = rows.get(entry.getKey());
            Status status = entry.getValue();
            String label;
            int color = 0xFFB45309;
            switch (status) {
                case ON:
                    label = "已开启";
                    color = activity.getColor(R.color.ok);
                    break;
                case OFF:
                    label = "未开启";
                    color = activity.getColor(R.color.run);
                    break;
                case READABLE:
                    label = "可读取";
                    color = activity.getColor(R.color.ok);
                    break;
                case CONFIRMED:
                    label = "已手动确认";
                    color = activity.getColor(R.color.ok);
                    break;
                case WAITING:
                    label = "等待连接";
                    break;
                case UNKNOWN:
                case UNCONFIRMED:
                    label = "无法自动核验";
                    break;
                case UNAVAILABLE:
                    label = entry.getKey() == Item.APPS ? "未读到应用" : "目标不可用";
                    color = activity.getColor(R.color.run);
                    break;
                case SECURE:
                    label = "有安全锁";
                    break;
                case CLEAR:
                    label = "无安全锁";
                    color = activity.getColor(R.color.ok);
                    break;
                default:
                    label = "无法确认";
            }
            row.dot.setBackgroundResource(R.drawable.bg_dot_on);
            row.dot.setBackgroundTintList(android.content.res.ColorStateList.valueOf(color));
            row.state.setText(label);
            row.state.setTextColor(color);
        }

        // 手动记录与实测分开提示，核对或撤销都从具体权限行进入。
        if (state.confirmedItems.isEmpty()) {
            hint.setText("返回后自动复查。无法自动核验的项目，可点击对应权限行手动核对。");
        } else {
            hint.setText("已手动确认：" + TextUtils.join("、", state.confirmedItems) + "\n点击对应权限行可核对或撤销确认。");
        }
        if (!state.complete()) {
            summary.setText("待处理 " + (state.required - state.verified - state.confirmedItems.size()) + " 项");
            summary.setTextColor(state.denied ? activity.getColor(R.color.run) : 0xFFB45309);
        } else if (state.items.get(Item.LOCK) == Status.SECURE) {
            summary.setText("有安全锁");
            summary.setTextColor(0xFFB45309);
        } else {
            boolean separate = !state.confirmedItems.isEmpty() || state.items.get(Item.APPS) == Status.READABLE;
            summary.setText(separate ? "已核对" : "全部已开启");
            summary.setTextColor(activity.getColor(R.color.ok));
        }
    }

    private static class PermRow {
        View dot;
        TextView state;
    }

    private PermRow addPermRow(String name, View.OnClickListener onClick) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(13), dp(16), dp(13));
        row.setClickable(true);
        int[] attrs = {android.R.attr.selectableItemBackground};
        android.content.res.TypedArray ta = activity.obtainStyledAttributes(attrs);
        row.setBackgroundResource(ta.getResourceId(0, 0));
        ta.recycle();
        row.setOnClickListener(onClick);

        View dot = new View(activity);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dotLp.rightMargin = dp(10);
        row.addView(dot, dotLp);

        TextView tv = new TextView(activity);
        tv.setText(name);
        tv.setTextSize(14);
        tv.setTextColor(activity.getColor(R.color.text_primary));
        row.addView(tv, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView state = new TextView(activity);
        state.setTextSize(13);
        row.addView(state);

        TextView arrow = new TextView(activity);
        arrow.setText("›");
        arrow.setTextSize(18);
        arrow.setTextColor(activity.getColor(R.color.text_hint));
        LinearLayout.LayoutParams arrowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        arrowLp.leftMargin = dp(6);
        row.addView(arrow, arrowLp);

        PermRow pr = new PermRow();
        pr.dot = dot;
        pr.state = state;
        llPerms.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return pr;
    }

    private int dp(int v) {
        return (int) (v * activity.getResources().getDisplayMetrics().density);
    }
}
