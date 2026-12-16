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
    // 旧版 feishu_attendance 只允许打开页面，不能作为自动打卡授权。
    public static final String K_FEISHU_PUNCH = "feishu_punch";
    public static final String K_FEISHU_SWITCH = "feishu_switch";
    public static final String K_FEISHU_ACCOUNT = "feishu_account";
    private static final String ACCOUNT_LIST = "feishu_ordered_accounts";
    private static final String PUNCH_IDS = "feishu_punch_ids";
    private static final String PUNCH_CURRENT = "feishu_punch_current";
    public static final String K_DEFAULT_STAY = "default_stay";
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

    /** 只记录配置代次，恢复时无需复制账号名。变更后旧任务不得在新配置下补做。 */
    public static long actionRevision(Context c) {
        return sp(c).getLong("action_revision", 0L);
    }

    public static boolean feishuPunchEnabled(Context c) {
        return sp(c).getBoolean(K_FEISHU_PUNCH, false);
    }

    public static void setFeishuPunch(Context c, boolean enabled) {
        if (enabled != feishuPunchEnabled(c)) {
            sp(c).edit().putBoolean(K_FEISHU_PUNCH, enabled).putLong("action_revision", actionRevision(c) + 1).apply();
        }
    }

    public static boolean feishuSwitchEnabled(Context c) {
        return sp(c).getBoolean(K_FEISHU_SWITCH, false);
    }

    /** 本地 ID 用来关联打卡选择，不能当作飞书侧栏的身份凭据。 */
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

    /** 只在真正保存列表后启用顺序执行。列表损坏时禁止退回旧版“切到下一个”。 */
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

    public static Set<String> punchIds(Context c) {
        return new HashSet<>(sp(c).getStringSet(PUNCH_IDS, Collections.emptySet()));
    }

    /** 未开启切换和旧模式仍默认处理当前账号。此选项不改动列表中的勾选。 */
    public static boolean punchCurrent(Context c) {
        return sp(c).getBoolean(PUNCH_CURRENT, true);
    }

    public static void setPunchCurrent(Context c, boolean enabled) {
        if (enabled != punchCurrent(c)) {
            sp(c).edit().putBoolean(PUNCH_CURRENT, enabled).putLong("action_revision", actionRevision(c) + 1).apply();
        }
    }

    public static void disableSwitch(Context c) {
        if (feishuSwitchEnabled(c)) {
            sp(c).edit().putBoolean(K_FEISHU_SWITCH, false).putLong("action_revision", actionRevision(c) + 1).apply();
        }
    }

    /** 按录入顺序保存身份，独立保存打卡 ID 集合。一次写入避免删除后残留旧勾选。 */
    public static boolean saveIdentities(Context c, List<FeishuIdentity> accounts, Set<String> selected) {
        JSONArray array = new JSONArray();
        try {
            for (FeishuIdentity identity : accounts) {
                array.put(new JSONObject().put("id", identity.id).put("name", identity.name).put("profile", identity.profile));
            }
        } catch (JSONException e) {
            return false;
        }
        String raw = array.toString();
        if (feishuSwitchEnabled(c) && raw.equals(sp(c).getString(ACCOUNT_LIST, null)) && selected.equals(punchIds(c))) {
            return true;
        }
        return sp(c).edit().putString(ACCOUNT_LIST, raw).putStringSet(PUNCH_IDS, selected).putBoolean(K_FEISHU_SWITCH, true)
                .remove(K_FEISHU_ACCOUNT).putLong("action_revision", actionRevision(c) + 1).commit();
    }

    /** 空名称按侧栏顺序选下一项，名称不作为身份的唯一标识。 */
    public static String feishuAccount(Context c) {
        return sp(c).getString(K_FEISHU_ACCOUNT, "");
    }

    public static void setFeishuSwitch(Context c, boolean enabled, String account) {
        if (enabled != feishuSwitchEnabled(c) || !account.equals(feishuAccount(c))) {
            sp(c).edit().putBoolean(K_FEISHU_SWITCH, enabled).putString(K_FEISHU_ACCOUNT, account)
                    .putLong("action_revision", actionRevision(c) + 1).apply();
        }
    }

    /** 新增时间点时的默认停留分钟数。 */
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
