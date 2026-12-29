package com.aunh.timedwake.data.task;

import android.content.Context;
import android.content.SharedPreferences;

import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.platform.notification.TaskAlerts;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 每个任务保留最近一次执行。主线程串行写，敏感动作只有在核验标志落盘后才能发出。 */
public final class TaskRun {
    /** 从实际出队算起，包含启动、所有账号、回切和等待重连。 */
    public static final long EXECUTION_LIMIT_MS = 5 * 60000L;
    // 只给没有命中配置的起始身份使用。与列表内的 UUID 分开，不写回用户的账号设置。
    public static final String ORIGINAL_ACCOUNT_ID = "round-original";

    public enum Phase {
        WAITING, LAUNCHING, ACCOUNT_CONFIRMED, ATTENDANCE, PUNCH_SENT, PUNCH_DONE, SWITCH_SENT,
        RESTORING, RESTORE_SENT, RESTORED, SUCCESS, FAILED, CANCELLED, EXPIRED
    }

    public final long id;
    public final long at;
    public final long order;
    public final String pkg;
    private final Context app;
    private final SharedPreferences prefs;
    private JSONObject record;
    private String savedRecord;
    private boolean storageFailed;
    private Phase phase;
    // 仅保留本轮普通换号前的同名候选行号和列表长度，不保存节点、坐标或账号明文。
    private List<Integer> probeRows;
    private int probeRowCount;
    // 仅当身份已确认但无法定位时启用。重建 TaskRun 后不从持久化记录推断待复核动作。
    private String deferredIdentity;
    private int deferredRank;

    private TaskRun(Context c, long id, JSONObject data) throws JSONException {
        app = c.getApplicationContext();
        prefs = app.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE);
        this.id = id;
        record = data;
        savedRecord = data.toString();
        at = data.getLong("at");
        order = data.getLong("order");
        pkg = data.getString("pkg");
        phase = Phase.valueOf(data.getString("phase"));
    }

    /** 消费标记、排队顺序和首个恢复点在同一次提交中写入，不能先清计划再单独入队。 */
    public static TaskRun consume(Context c, long id, long at, int plannedDay) {
        SharedPreferences prefs = c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE);
        try {
            long order = prefs.getLong("run_order", 0) + 1;
            JSONObject data = new JSONObject().put("at", at).put("order", order).put("pkg", Config.targetPackage(c))
                    .put("revision", Config.actionRevision(c)).put("phase", Phase.WAITING.name());
            TaskRun run = new TaskRun(c, id, data);
            // 消费失败不能清空上一轮记录，也不能留下尚未保存的消费标记或队列顺序。
            SharedPreferences.Editor rollback = prefs.edit().putString("run:" + id, prefs.getString("run:" + id, null))
                    .putLong("run_order", order - 1);
            TaskRepository.backupConsumed(prefs, id, rollback);
            // 消费日期沿用调度器核对过的原计划日，不能按实际唤醒时间重新取值。
            SharedPreferences.Editor edit = prefs.edit().putLong("consumed:" + id, at)
                    .putInt("consumedDay:" + id, plannedDay)
                    .putLong("run_order", order).putString("run:" + id, run.savedRecord);
            TaskRepository.clearPlan(prefs, id, edit, rollback);
            if (edit.commit()) {
                return run;
            }
            rollback.apply();
        } catch (JSONException e) {
            LogBuffer.e("STAGE=TASK_RECORD_CREATE_FAIL id=" + id, e);
        }
        TaskAlerts.show(c, id, at, "STORAGE");
        return null;
    }

    public static TaskRun read(Context c, long id) {
        String data = c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE).getString("run:" + id, null);
        if (data == null) {
            return null;
        }
        try {
            return new TaskRun(c, id, new JSONObject(data));
        } catch (JSONException | IllegalArgumentException e) {
            // 解析异常可能携带原始记录，不输出内容。
            LogBuffer.i("STAGE=TASK_RECORD_INVALID id=" + id);
            TaskAlerts.show(c, id, 0, "STORAGE");
            return null;
        }
    }

    public Phase phase() {
        return phase;
    }

    public boolean terminal() {
        return phase == Phase.SUCCESS || phase == Phase.FAILED || phase == Phase.CANCELLED || phase == Phase.EXPIRED;
    }

    /** 返回当前阶段的绝对截止时刻。旧版已开始的轮次沿用原有 until，终态不能退回业务执行。 */
    public long deadlineAt() {
        if (phase == Phase.WAITING || phase == Phase.CANCELLED || phase == Phase.EXPIRED) {
            return 0;
        }
        long legacy = record.optLong("until", 0);
        if (terminal()) {
            return record.optLong("stayUntil", phase == Phase.SUCCESS ? legacy : 0);
        }
        return record.optLong("executionUntil", legacy);
    }

    public boolean matches() {
        return prefs.contains("run:" + id) && TaskRepository.consumedAt(app, id) == at
                && record.optLong("revision", -1) == Config.actionRevision(app) && pkg.equals(Config.targetPackage(app));
    }

    public boolean start() {
        // 已开始的新轮次及恢复中的停留只读取原截止时间，不从恢复时重新起算。
        if (terminal() || record.has("executionUntil")) {
            return matches();
        }
        try {
            long limit = System.currentTimeMillis() + EXECUTION_LIMIT_MS;
            if (phase != Phase.WAITING) {
                // 旧版中断记录没有独立执行时限。首次恢复时取较早截止点，并保留旧总时限供收尾。
                limit = Math.min(limit, deadlineAt());
            }
            record.put("executionUntil", limit);
            return mark(phase == Phase.WAITING ? Phase.LAUNCHING : phase);
        } catch (JSONException e) {
            return false;
        }
    }

    /** 业务结果与停留期限一次提交。零停留、取消、严重失败均不留下可恢复的停留。 */
    public boolean finish(Phase result, int stayMinutes) {
        probeRows = null;
        deferredIdentity = null;
        try {
            long legacy = record.optLong("until", 0);
            record.remove("until");
            record.remove("executionUntil");
            if (stayMinutes > 0) {
                long until = System.currentTimeMillis() + stayMinutes * 60000L;
                record.put("stayUntil", legacy > 0 ? Math.min(legacy, until) : until);
            }
            return mark(result);
        } catch (JSONException e) {
            return false;
        }
    }

    public boolean mark(Phase next) {
        // 所有字段与阶段一起提交。回滚必须还原嵌套的账号结果列表，不能只改回 phase。
        try {
            if (matches()) {
                record.put("phase", next.name());
                String updated = record.toString();
                if (prefs.edit().putString("run:" + id, updated).commit()) {
                    savedRecord = updated;
                    phase = next;
                    return true;
                }
                // commit 返回失败时 SharedPreferences 的内存值也可能已变，恢复上次成功保存的记录。
                prefs.edit().putString("run:" + id, savedRecord).apply();
                storageFailed = true;
            }
            record = new JSONObject(savedRecord);
        } catch (JSONException e) {
            storageFailed = true;
        }
        // 调用方根据当前阶段报告一次异常。配置失效时仅取消，不覆盖用户刚保存的设置。
        return false;
    }

    /** 已处理项数只表示本轮进度，也用于隔离迟到的手势回调，不能当作配置行号。 */
    public int accountIndex() {
        JSONArray results = record.optJSONArray("accountResults");
        return results == null ? 0 : results.length();
    }

    public String accountId() {
        return record.optString("accountId", "");
    }

    /** 同一次遍历核对配置 ID 和身份摘要，未提供的字段不参与。试切不写入正式结果列表。 */
    public boolean accountDone(String id, String identity) {
        JSONArray results = record.optJSONArray("accountResults");
        if (results != null) {
            for (int i = 0; i < results.length(); i++) {
                JSONObject result = results.optJSONObject(i);
                if (result != null && (result.optString("id").equals(id) || result.optString("identity").equals(identity))) {
                    return true;
                }
            }
        }
        return false;
    }

    public boolean accountFailed() {
        return record.optBoolean("accountFailed", false);
    }

    public boolean verifiedAccount() {
        return record.has("verifiedIdentity");
    }

    public String originalNameDigest() {
        return record.optString("originalNameDigest", "");
    }

    public String originalIdentityDigest() {
        return record.optString("originalIdentityDigest", "");
    }

    /** 只把已复核的起点放入首笔动作的待提交记录，由调用方一次提交。中途恢复不得改写起点。 */
    private boolean rememberOriginal(String nameDigest, String identityDigest, List<String> order, int prefix) throws JSONException {
        if (phase != Phase.LAUNCHING || accountIndex() != 0 || record.has("originalNameDigest") || record.has("originalIdentityDigest")) {
            return false;
        }
        if (nameDigest == null || identityDigest == null || order == null) {
            return false;
        }
        // 选中行上方有缺口时只确认身份。真正离开前再登记位置，不能把可见第一行当成组首。
        if (prefix == 0 ? !order.isEmpty() : !order.contains(identityDigest)) {
            return false;
        }
        record.put("originalNameDigest", nameDigest).put("originalIdentityDigest", identityDigest);
        record.put("order:" + nameDigest, new JSONArray(order));
        record.put("orderPrefix:" + nameDigest, prefix);
        return true;
    }

    public boolean restoring() {
        return phase == Phase.RESTORING || phase == Phase.RESTORE_SENT;
    }

    /** 业务失败后即使已回到原身份也应报告原错误。旧轮次及正常回切没有这个字段。 */
    public String switchFailure() {
        return record.optString("switchFailure", "");
    }

    /** 普通试切未读回时仅保留原同名组内的选行提示，不能当作已经发出的回切动作。 */
    public int interruptedRank() {
        return record.optInt("interruptedRank", -1);
    }

    /** 业务停止和待回切必须一起提交，断开重连时保留真实进度及执行期限，不能继续普通换号。 */
    public boolean beginFailureRestore(String reason) {
        // 失败回切只能使用原有的已提交证据，不补推上一笔未定位的排序。
        probeRows = null;
        deferredIdentity = null;
        // 普通选行预登记写入失败时，窗口可能只报告动作被拒绝。存储错误仍优先终止。
        if (storageFailed) {
            return false;
        }
        try {
            record.put("switchFailure", reason);
            if (phase == Phase.SWITCH_SENT && pendingRank() >= 0 && originalNameDigest().equals(probeGroup())) {
                record.put("interruptedRank", pendingRank());
            }
            // 保留原身份、同名顺序及已完成结果。清除业务核验和试切上下文，回切只使用自己的派发记录。
            record.remove("accountId");
            record.remove("verifiedIdentity");
            record.remove("probeGroup");
            record.remove("probeSources");
            record.remove("probeLimit");
            record.remove("probeKnown");
            record.remove("probeRank");
            return mark(Phase.RESTORING);
        } catch (JSONException e) {
            return false;
        }
    }

    /** prefix 为从顶部连续读到的行数，-1 表示全表，0 表示不能确定组内位置。旧记录按全表处理。 */
    public List<String> candidateOrder(String group, List<Integer> eligible, int rowCount, int prefix, int currentRank, String currentIdentity) {
        int count = eligible.size();
        JSONArray saved = record.optJSONArray("order:" + group);
        int previous = record.optInt("orderPrefix:" + group, -1);
        boolean keep = saved != null && previous != 0 && prefix != 0;
        // 上一次只确认了身份。下一次选行必须从新窗口看清同一身份，且同名组的位置和数量仍与手势前一致。
        boolean reconcile = false;
        if (deferredIdentity != null && (phase == Phase.LAUNCHING || phase == Phase.RESTORING)) {
            boolean sameIdentity = group.equals(originalNameDigest()) && deferredIdentity.equals(currentIdentity);
            boolean sameRows = rowCount == probeRowCount && eligible.equals(probeRows) && saved != null && saved.length() == count;
            boolean knownMove = currentRank == 0 || currentRank == deferredRank;
            reconcile = previous == 0 && prefix != 0 && sameIdentity && sameRows && knownMove && switchFailure().isEmpty();
            if (reconcile) {
                keep = true;
            } else {
                // 本次有效观察已与预登记不符，后续窗口不能重新启用这份提示。
                deferredIdentity = null;
                probeRows = null;
                LogBuffer.i("STAGE=FEISHU_LIST_ORDER id=" + id + " phase=" + phase + " reason=DEFERRED_DISCARDED"
                        + " currentRank=" + currentRank + " eligibleCount=" + count + " prefix=" + prefix);
            }
        }
        int size = count;
        if (keep && count < saved.length()) {
            // 本次只看到组首时保留历史尾部供手势读回更新。全表确认成员减少才作废旧位置。
            keep = prefix > 0;
            if (keep) {
                size = saved.length();
            }
        } else if (keep && count > saved.length()) {
            // 只有原来没读完、这次确实读得更远，才可在已知顺序之后补入未知项。
            keep = previous > 0 && (prefix < 0 || prefix > previous);
        }
        List<String> order = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            order.add(keep && i < saved.length() ? saved.optString(i, "") : "");
        }
        if (reconcile) {
            // 只按已登记的那一行修正顺序。已知身份冲突、原身份缺失或不唯一时，仍返回未知顺序。
            String original = originalIdentityDigest();
            int originalRank = order.indexOf(original);
            String hint = order.get(deferredRank);
            boolean uniqueOriginal = originalRank >= 0 && originalRank == order.lastIndexOf(original) && originalRank != deferredRank;
            boolean compatible = hint.isEmpty() && !order.contains(currentIdentity);
            if (hint.equals(currentIdentity)) {
                compatible = order.indexOf(currentIdentity) == order.lastIndexOf(currentIdentity);
            }
            if (uniqueOriginal && compatible) {
                order.remove(deferredRank);
                order.add(currentRank, currentIdentity);
                // 只修正本次返回的候选提示，真正选行时仍由 beforeProbe 连同手势一次提交。
                LogBuffer.i("STAGE=FEISHU_LIST_ORDER id=" + id + " phase=" + phase + " reason=DEFERRED_APPLIED"
                        + " currentRank=" + currentRank + " pendingRank=" + deferredRank + " eligibleCount=" + count + " prefix=" + prefix);
            } else {
                Collections.fill(order, "");
                deferredIdentity = null;
                probeRows = null;
                LogBuffer.i("STAGE=FEISHU_LIST_ORDER id=" + id + " phase=" + phase + " reason=DEFERRED_CONFLICT currentRank=" + currentRank);
            }
        }
        return order;
    }

    /** 试切只锁定候选所在的同名组，组内任意尚未完成的真实身份均可命中。 */
    public String probeGroup() {
        return record.optString("probeGroup", "");
    }

    /** 只记录本次查找已经离开的身份，不作为正式执行结果。 */
    public List<String> probeSources() {
        JSONArray saved = record.optJSONArray("probeSources");
        List<String> sources = new ArrayList<>();
        if (saved != null) {
            for (int i = 0; i < saved.length(); i++) {
                sources.add(saved.optString(i));
            }
        }
        return sources;
    }

    public int probeLimit(int knownCount) {
        // 仅局部起步的试切可以扩大范围。按历史已知成员数的增量扩展，同一批行反复出现不增加机会。
        int limit = record.optInt("probeLimit", 0);
        int known = record.optInt("probeKnown", -1);
        return known < 0 ? limit : limit + Math.max(0, knownCount - known);
    }

    public int pendingRank() {
        return record.optInt("probeRank", -1);
    }

    /** 在发出手势前同时保存排序、来源、已读范围和发送阶段。重连不重置本次已用次数。 */
    public boolean beforeProbe(String group, List<String> order, int rank, String source, int limit, List<Integer> eligible, int rowCount, int prefix,
                               String initialGroup, List<String> initialOrder) {
        if ((phase != Phase.LAUNCHING && phase != Phase.RESTORING) || verifiedAccount()) {
            return false;
        }
        try {
            // 首次试切可能跨同名组，原账号组的顺序独立于目标组。只有预登记提交成功才可触摸。
            boolean capture = originalIdentityDigest().isEmpty();
            if (capture && !rememberOriginal(initialGroup, source, initialOrder, prefix)) {
                return false;
            }
            // 首项直接命中时可能只记录了身份。跨组离开前补上原组的位置，同组则由下面的选行顺序统一写入。
            boolean leavingOriginal = !capture && source.equals(originalIdentityDigest()) && !group.equals(initialGroup);
            if (leavingOriginal && record.optInt("orderPrefix:" + initialGroup, -1) == 0) {
                record.put("order:" + initialGroup, new JSONArray(initialOrder));
                record.put("orderPrefix:" + initialGroup, prefix);
            }
            int knownCount = eligible.size();
            List<String> sources = probeSources();
            if (prefix < 0) {
                record.remove("probeKnown");
            } else if (sources.isEmpty() || record.has("probeKnown")) {
                record.put("probeKnown", Math.max(knownCount, record.optInt("probeKnown", 0)));
            }
            sources.add(source);
            record.put("order:" + group, new JSONArray(order));
            record.put("orderPrefix:" + group, prefix);
            record.put("probeGroup", group);
            record.put("probeSources", new JSONArray(sources)).put("probeRank", rank).put("probeLimit", limit);
            boolean saved = mark(restoring() ? Phase.RESTORE_SENT : Phase.SWITCH_SENT);
            // 新动作替换上一笔依据。局部读表保留的历史尾部和跨组换号都不能用于延后修正。
            deferredIdentity = null;
            probeRows = null;
            if (saved && phase == Phase.SWITCH_SENT && group.equals(originalNameDigest()) && prefix != 0 && knownCount == order.size()) {
                probeRows = new ArrayList<>(eligible);
                probeRowCount = rowCount;
            }
            if (saved && capture) {
                LogBuffer.i("STAGE=FEISHU_ORIGINAL_SAVED id=" + id + " phase=" + phase);
            }
            return saved;
        } catch (JSONException e) {
            storageFailed = true;
            return false;
        }
    }

    /** 仅处理未命中的试切和独立回切。普通命中由 confirmAccount 连同身份一次写入。 */
    public boolean finishProbe(String group, List<String> order, int prefix, boolean matched) {
        if (phase != Phase.SWITCH_SENT && phase != Phase.RESTORE_SENT) {
            return false;
        }
        try {
            // 选中行之前有缺口时不能推算移动后的排序。保留原表，标记不可用于再次选行。
            if (prefix != 0) {
                record.put("order:" + group, new JSONArray(order));
            }
            record.put("orderPrefix:" + group, prefix);
            record.remove("probeRank");
            if (matched) {
                return mark(phase);
            }
            return mark(restoring() ? Phase.RESTORING : Phase.LAUNCHING);
        } catch (JSONException e) {
            storageFailed = true;
            return false;
        }
    }

    /** 旧版单目标仍按原顺序预登记。无序列表在读到实际身份后才绑定 ID，试切中断只读回已发送的动作。 */
    public boolean beginAccount(String accountId) {
        // 升级前已切换或已核实的轮次没有可靠起点，禁止把当前账号当作原始账号。
        if ((accountIndex() > 0 || phase != Phase.LAUNCHING) && (originalNameDigest().isEmpty() || originalIdentityDigest().isEmpty())) {
            return false;
        }
        if (record.has("accountId")) {
            // 已进入考勤的中断记录还必须携带原来的身份摘要，只能复核该身份。
            if ((phase == Phase.ACCOUNT_CONFIRMED || phase == Phase.ATTENDANCE || phase == Phase.PUNCH_SENT || phase == Phase.PUNCH_DONE)
                    && !verifiedAccount()) {
                return false;
            }
            return accountId.equals(record.optString("accountId")) && matches();
        }
        if (accountId.isEmpty()) {
            return !verifiedAccount() && (phase == Phase.LAUNCHING || (phase == Phase.SWITCH_SENT && !probeGroup().isEmpty()));
        }
        if (phase != Phase.LAUNCHING) {
            return false;
        }
        try {
            record.put("accountId", accountId);
            return mark(Phase.LAUNCHING);
        } catch (JSONException e) {
            return false;
        }
    }

    public boolean confirmAccount(String matchedId, String identity, String group, List<String> order, String currentIdentity, int prefix) {
        if (verifiedAccount()) {
            // 新记录按实际资料复核。兼容旧版仅填名称时记录的配置摘要，仍须命中原配置 ID。
            String savedIdentity = record.optString("verifiedIdentity");
            return matchedId.equals(accountId()) && (currentIdentity.equals(savedIdentity) || identity.equals(savedIdentity)) && matches();
        }
        if ((phase != Phase.LAUNCHING && phase != Phase.SWITCH_SENT) || accountDone(matchedId, currentIdentity)) {
            return false;
        }
        try {
            // 当前账号直接命中时，完整起点和正式身份一起提交。配置未填显示名时，两种摘要的含义不同。
            boolean capture = originalIdentityDigest().isEmpty();
            if (capture && !rememberOriginal(group, currentIdentity, order, prefix)) {
                return false;
            }
            // 试切命中时，排序、候选位置清理和正式身份必须同一次落盘。中断只会读到发送前后的完整阶段。
            int sentRank = pendingRank();
            if (sentRank >= 0) {
                if (phase != Phase.SWITCH_SENT || group == null || order == null) {
                    return false;
                }
                // 已确认身份仍可提交，但不能以窗口内的相对行号覆盖本轮同名顺序。
                if (prefix != 0) {
                    record.put("order:" + group, new JSONArray(order));
                }
                record.put("orderPrefix:" + group, prefix);
                record.remove("probeRank");
            }
            // 未填显示名时配置摘要缺少个人资料，防重和中断恢复仍要使用本次看到的真实身份。
            record.put("accountId", matchedId).put("verifiedIdentity", currentIdentity);
            boolean saved = mark(Phase.ACCOUNT_CONFIRMED);
            // 身份仍正常落盘，原顺序继续标记为不可用。只为本轮下一次选行保留待复核的已确认身份和手势序号。
            deferredIdentity = null;
            if (saved && prefix == 0 && sentRank >= 0 && probeRows != null && identity.equals(currentIdentity)) {
                deferredIdentity = currentIdentity;
                deferredRank = sentRank;
            } else {
                probeRows = null;
            }
            if (saved && capture) {
                LogBuffer.i("STAGE=FEISHU_ORIGINAL_SAVED id=" + id + " phase=" + phase);
            }
            return saved;
        } catch (JSONException e) {
            storageFailed = true;
            return false;
        }
    }

    /** 实际匹配项的结果和下一阶段一次提交，后续账号绝不能复用本项打卡阶段。 */
    public boolean finishAccount(String accountId, String outcome, String reason, boolean last) {
        if (!verifiedAccount() || !accountId.equals(record.optString("accountId"))) {
            return false;
        }
        try {
            JSONArray results = record.optJSONArray("accountResults");
            if (results == null) {
                results = new JSONArray();
            }
            results.put(new JSONObject().put("id", accountId).put("identity", record.getString("verifiedIdentity"))
                    .put("outcome", outcome).put("reason", reason));
            record.put("accountResults", results);
            if ("FAILED".equals(outcome)) {
                record.put("accountFailed", true);
                deferredIdentity = null;
                probeRows = null;
            }
            record.remove("accountId");
            record.remove("verifiedIdentity");
            // 下一个目标（包括回切）重新计算试切限额，本轮已核实的顺序提示继续保留。
            record.remove("probeGroup");
            record.remove("probeSources");
            record.remove("probeLimit");
            record.remove("probeKnown");
            record.remove("probeRank");
            // 末项和待回切状态同时落盘，即使此刻进程结束也不会重做末项考勤。
            return mark(last ? Phase.RESTORING : Phase.LAUNCHING);
        } catch (JSONException e) {
            return false;
        }
    }

    /** 只保留目标名称的摘要及位置证据，恢复验证无法消除同名歧义时必须停止。 */
    public boolean beforeSwitch(String digest, boolean sameName, int from, int to) {
        try {
            record.put("target", digest).put("same", sameName).put("from", from).put("to", to);
            return mark(Phase.SWITCH_SENT);
        } catch (JSONException e) {
            return false;
        }
    }

    public boolean switched(String digest, int current) {
        if (!digest.equals(record.optString("target"))) {
            return false;
        }
        return !record.optBoolean("same", true) || (current == record.optInt("to", -1) && current != record.optInt("from", -1));
    }

    public String failure(String reason) {
        if (storageFailed || "STORAGE".equals(reason)) {
            return "STORAGE";
        }
        // 回切阶段单独传给通知和日志，不能覆盖登录、列表、网络等具体失败原因。
        if ("IDENTITY".equals(reason) || "ACCOUNT_RECOVERY".equals(reason) || "PROBE_EXHAUSTED".equals(reason)
                || "ACCOUNT_LIST".equals(reason) || "LOGIN".equals(reason)
                || "ACCOUNT".equals(reason) || "UPDATE".equals(reason) || "NETWORK".equals(reason)) {
            return reason;
        }
        return phase == Phase.PUNCH_SENT || phase == Phase.SWITCH_SENT ? phase.name() : reason;
    }

    public void expire() {
        deferredIdentity = null;
        probeRows = null;
        if (matches() && !terminal()) {
            String restorePhase = restoring() ? phase.name() : null;
            String reason = failure(phase == Phase.WAITING ? "EXPIRED" : "TIMEOUT");
            record.remove("until");
            record.remove("executionUntil");
            if (!mark(Phase.EXPIRED)) {
                reason = "STORAGE";
            }
            TaskAlerts.show(app, id, at, reason, 0, restorePhase);
        }
    }

    /** 离开本轮后保留结果防重，不再恢复已主动结束的停留。 */
    public void release() {
        if (!terminal() || !matches() || deadlineAt() == 0) {
            return;
        }
        boolean reported = storageFailed;
        record.remove("until");
        record.remove("stayUntil");
        if (!mark(phase) && !reported) {
            TaskAlerts.show(app, id, at, "STORAGE");
        }
    }
}
