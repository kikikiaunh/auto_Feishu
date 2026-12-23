package com.aunh.timedwake.data.config;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 目标应用、功能开关及同步时间，沿用原有 SharedPreferences 键。 */
public final class Config {

    public static final String PREFS = "demo_cfg";
    public static final String DEFAULT_TARGET_PKG = "com.ss.android.lark";
    public static final String K_TARGET_PKG = "target_pkg";
    public static final String K_TARGET_ACT = "target_act";
    /** 只记录首次一键引导是否走完，不能作为任何权限已开启的依据。 */
    public static final String K_PERMISSION_GUIDE_COMPLETED = "permission_guide_completed";
    // 旧版 feishu_attendance 只允许打开页面，不能作为自动打卡授权。
    public static final String K_FEISHU_PUNCH = "feishu_punch";
    public static final String K_FEISHU_SWITCH = "feishu_switch";
    public static final String K_FEISHU_ACCOUNT = "feishu_account";
    private static final String ACCOUNT_LIST = "feishu_ordered_accounts";
    public static final String K_DAILY_RANDOM_ENABLED = "daily_random_enabled";
    public static final String K_DAILY_RANDOM_MINUTES = "daily_random_minutes";
    public static final String K_DEFAULT_STAY = "default_stay";
    public static final int DEFAULT_STAY_MINUTES = 1;
    /** 上次尝试同步节假日数据的时间，用于判断启动时是否需要补同步。 */
    public static final String K_HOLIDAY_SYNC_AT = "holiday_sync_at";

    private Config() {
    }

    private static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static String targetPackage(Context c) {
        // 首次使用和旧版误选自身时默认打开飞书，保留用户手动选择的其他应用。
        String pkg = sp(c).getString(K_TARGET_PKG, "");
        if (pkg.isEmpty() || c.getPackageName().equals(pkg)) {
            return DEFAULT_TARGET_PKG;
        }
        return pkg;
    }

    public static String targetActivity(Context c) {
        // 默认目标走飞书的桌面入口，不能带入旧配置中其他包的 Activity。
        String pkg = sp(c).getString(K_TARGET_PKG, "");
        if (pkg.isEmpty() || c.getPackageName().equals(pkg)) {
            return "";
        }
        return sp(c).getString(K_TARGET_ACT, "");
    }

    public static void setTarget(Context c, String pkg, String act) {
        SharedPreferences.Editor edit = sp(c).edit().putString(K_TARGET_PKG, pkg).putString(K_TARGET_ACT, act);
        if (!pkg.equals(targetPackage(c)) || !act.equals(targetActivity(c))) {
            edit.putLong("action_revision", actionRevision(c) + 1);
        }
        edit.apply();
    }

    /** 只记录影响当前目标的动作配置代次，恢复时无需复制账号名。 */
    public static long actionRevision(Context c) {
        return sp(c).getLong("action_revision", 0L);
    }

    /** 全部目标应用共用。关闭时保留输入值，未填写或为零时按原定时分排程。 */
    public static int dailyRandomMinutes(Context c) {
        SharedPreferences prefs = sp(c);
        return prefs.getBoolean(K_DAILY_RANDOM_ENABLED, false) ? prefs.getInt(K_DAILY_RANDOM_MINUTES, 0) : 0;
    }

    public static boolean feishuPunchEnabled(Context c) {
        return sp(c).getBoolean(K_FEISHU_PUNCH, false);
    }

    public static void setFeishuPunch(Context c, boolean enabled) {
        if (enabled != feishuPunchEnabled(c)) {
            // 新版只使用全局开关，旧的逐账号选择不再读取。
            SharedPreferences.Editor edit = sp(c).edit().putBoolean(K_FEISHU_PUNCH, enabled)
                    .remove("feishu_punch_ids").remove("feishu_punch_current");
            // 非飞书任务不读取打卡或账号设置，保留其排队和恢复资格。
            if (DEFAULT_TARGET_PKG.equals(targetPackage(c))) {
                edit.putLong("action_revision", actionRevision(c) + 1);
            }
            edit.apply();
        }
    }

    public static boolean feishuSwitchEnabled(Context c) {
        return sp(c).getBoolean(K_FEISHU_SWITCH, false);
    }

    /** 本地 ID 用来关联本轮执行进度，不能当作飞书侧栏的身份凭据。 */
    public static final class FeishuIdentity {
        public final String id;
        public final String name;
        public final String profile;

        public FeishuIdentity(String id, String name, String profile) {
            this.id = id;
            this.name = name;
            this.profile = profile;
        }
    }

    public static boolean legacySwitch(Context c) {
        SharedPreferences prefs = sp(c);
        return !prefs.contains(ACCOUNT_LIST) && (prefs.contains(K_FEISHU_ACCOUNT) || prefs.getBoolean(K_FEISHU_SWITCH, false));
    }

    /** 只在保存列表后使用目标集合。列表损坏时禁止退回旧版“切到下一个”。 */
    public static List<FeishuIdentity> identities(Context c) {
        String raw = sp(c).getString(ACCOUNT_LIST, null);
        if (raw == null) {
            return Collections.emptyList();
        }
        try {
            JSONArray array = new JSONArray(raw);
            List<FeishuIdentity> result = new ArrayList<>();
            Set<String> ids = new HashSet<>();
            for (int i = 0; i < array.length(); i++) {
                JSONObject row = array.getJSONObject(i);
                String id = row.getString("id");
                String name = row.getString("name");
                if (id.isEmpty() || name.trim().isEmpty() || !ids.add(id)) {
                    return Collections.emptyList();
                }
                result.add(new FeishuIdentity(id, name, row.getString("profile")));
            }
            return result;
        } catch (JSONException e) {
            return Collections.emptyList();
        }
    }

    /** 空名称按侧栏顺序选下一项，名称不作为身份的唯一标识。 */
    public static String feishuAccount(Context c) {
        return sp(c).getString(K_FEISHU_ACCOUNT, "");
    }

    /** 启用时只提供旧目标或完整列表，关闭时保留原配置。三条路径共用一次提交，不改全局打卡开关。 */
    public static boolean setFeishuSwitch(Context c, boolean enabled, String legacyAccount, List<FeishuIdentity> accounts) {
        SharedPreferences prefs = sp(c);
        boolean previous = feishuSwitchEnabled(c);
        boolean changed = enabled != previous;
        SharedPreferences.Editor edit = prefs.edit();
        SharedPreferences.Editor rollback = prefs.edit();
        if (enabled && accounts != null) {
            JSONArray array = new JSONArray();
            try {
                for (FeishuIdentity identity : accounts) {
                    array.put(new JSONObject().put("id", identity.id).put("name", identity.name).put("profile", identity.profile));
                }
            } catch (JSONException e) {
                return false;
            }
            String raw = array.toString();
            String oldList = prefs.getString(ACCOUNT_LIST, null);
            changed |= !raw.equals(oldList);
            if (!changed && !prefs.contains("feishu_punch_ids") && !prefs.contains("feishu_punch_current")) {
                return true;
            }
            edit.putString(ACCOUNT_LIST, raw).remove(K_FEISHU_ACCOUNT).remove("feishu_punch_ids").remove("feishu_punch_current");
            rollback.putString(ACCOUNT_LIST, oldList).putStringSet("feishu_punch_ids", prefs.getStringSet("feishu_punch_ids", null));
            if (prefs.contains("feishu_punch_current")) {
                rollback.putBoolean("feishu_punch_current", prefs.getBoolean("feishu_punch_current", false));
            }
        } else if (enabled) {
            changed |= !legacyAccount.equals(feishuAccount(c));
            edit.putString(K_FEISHU_ACCOUNT, legacyAccount);
        }
        if (!changed && accounts == null) {
            return true;
        }

        // commit 失败时内存可能已被修改。只还原受影响的键，保留旧模式与“从未设置”的区别。
        if (enabled) {
            rollback.putString(K_FEISHU_ACCOUNT, prefs.getString(K_FEISHU_ACCOUNT, null));
        }
        if (changed) {
            edit.putBoolean(K_FEISHU_SWITCH, enabled);
            if (prefs.contains(K_FEISHU_SWITCH)) {
                rollback.putBoolean(K_FEISHU_SWITCH, previous);
            } else {
                rollback.remove(K_FEISHU_SWITCH);
            }
        }
        // 保存账号与使当前任务失效是两件事，只有飞书目标需要同步更新和回滚代次。
        if (changed && DEFAULT_TARGET_PKG.equals(targetPackage(c))) {
            long revision = actionRevision(c);
            edit.putLong("action_revision", revision + 1);
            if (prefs.contains("action_revision")) {
                rollback.putLong("action_revision", revision);
            } else {
                rollback.remove("action_revision");
            }
        }
        if (edit.commit()) {
            return true;
        }
        rollback.apply();
        return false;
    }

    /** 仅供缺少 stay 字段的旧任务读取其历史默认值。 */
    public static int defaultStay(Context c) {
        return sp(c).getInt(K_DEFAULT_STAY, 10);
    }

    public static long holidayLastSyncAt(Context c) {
        return sp(c).getLong(K_HOLIDAY_SYNC_AT, 0L);
    }

    public static void setHolidayLastSyncAt(Context c, long at) {
        sp(c).edit().putLong(K_HOLIDAY_SYNC_AT, at).apply();
    }
}
