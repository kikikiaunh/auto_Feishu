package com.aunh.timedwake.data.task;

import android.content.Context;
import android.content.SharedPreferences;

import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.platform.notification.TaskAlerts;

import org.json.JSONException;
import org.json.JSONObject;

/** 每个任务保留最近一次执行。主线程串行写，敏感动作只有在核验标志落盘后才能发出。 */
public final class TaskRun {
    public enum Phase {
        WAITING, LAUNCHING, ATTENDANCE, PUNCH_SENT, PUNCH_DONE, SWITCH_SENT, SUCCESS, FAILED, CANCELLED, EXPIRED
    }

    public final long id;
    public final long at;
    public final long order;
    public final String pkg;
    private final Context app;
    private final SharedPreferences prefs;
    private final JSONObject record;
    private Phase phase;

    private TaskRun(Context c, long id, JSONObject data) throws JSONException {
        app = c.getApplicationContext();
        prefs = app.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE);
        this.id = id;
        record = data;
        at = data.getLong("at");
        order = data.getLong("order");
        pkg = data.getString("pkg");
        phase = Phase.valueOf(data.getString("phase"));
    }

    /** 消费标记、排队顺序和首个恢复点在同一次提交中写入，不能先清计划再单独入队。 */
    public static TaskRun consume(Context c, long id, long at) {
        SharedPreferences prefs = c.getSharedPreferences(Config.PREFS, Context.MODE_PRIVATE);
        try {
            long order = prefs.getLong("run_order", 0) + 1;
            JSONObject data = new JSONObject().put("at", at).put("order", order).put("pkg", Config.targetPackage(c))
                    .put("revision", Config.actionRevision(c)).put("phase", Phase.WAITING.name());
            TaskRun run = new TaskRun(c, id, data);
            if (prefs.edit().remove("planned:" + id).putLong("consumed:" + id, at).putLong("run_order", order)
                    .putString("run:" + id, data.toString()).commit()) {
                return run;
            }
            prefs.edit().remove("run:" + id).apply();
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

    public long until() {
        return record.optLong("until", 0);
    }

    public boolean matches() {
        return prefs.contains("run:" + id) && TaskRepository.consumedAt(app, id) == at
                && record.optLong("revision", -1) == Config.actionRevision(app) && pkg.equals(Config.targetPackage(app));
    }

    public boolean start(int minutes) {
        if (phase != Phase.WAITING) {
            return matches();
        }
        try {
            record.put("until", System.currentTimeMillis() + minutes * 60000L);
            return mark(Phase.LAUNCHING);
        } catch (JSONException e) {
            return false;
        }
    }

    public boolean mark(Phase next) {
        if (!matches()) {
            return false;
        }
        try {
            record.put("phase", next.name());
            if (prefs.edit().putString("run:" + id, record.toString()).commit()) {
                phase = next;
                return true;
            }
        } catch (JSONException e) {
            LogBuffer.e("STAGE=TASK_RECORD_WRITE_FAIL id=" + id, e);
        }
        TaskAlerts.show(app, id, at, "STORAGE");
        return false;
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
        return phase == Phase.PUNCH_SENT || phase == Phase.SWITCH_SENT ? phase.name() : reason;
    }

    public void expire() {
        if (matches() && !terminal()) {
            String reason = failure(phase == Phase.WAITING ? "EXPIRED" : "TIMEOUT");
            record.remove("until");
            mark(Phase.EXPIRED);
            TaskAlerts.show(app, id, at, reason);
        }
    }

    /** 离开本轮后保留结果防重，不再恢复已主动结束的停留。 */
    public void release() {
        if (!matches() || until() == 0) {
            return;
        }
        record.remove("until");
        mark(phase);
    }
}
