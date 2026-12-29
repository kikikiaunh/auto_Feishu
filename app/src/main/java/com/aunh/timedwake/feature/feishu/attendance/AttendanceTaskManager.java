package com.aunh.timedwake.feature.feishu.attendance;

import android.content.Context;
import android.os.Handler;
import android.view.accessibility.AccessibilityNodeInfo;

import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.data.task.TaskRepository;
import com.aunh.timedwake.data.task.TaskRun;
import com.aunh.timedwake.platform.accessibility.AppNavigator;
import com.aunh.timedwake.platform.accessibility.WindowAccess;

import org.json.JSONObject;

/** 每个实例只处理一个身份的考勤，不选择账号，不持有其他身份的打卡状态。 */
public final class AttendanceTaskManager {

    public static final String PACKAGE = FeishuAttendance.PACKAGE;

    private enum Phase {
        READY, OPENING, PUNCHING, FINISHED
    }

    private final FeishuPunch punch;
    private AppNavigator navigation;
    private Phase phase = Phase.READY;

    private AttendanceTaskManager(TaskRepository.PunchType type, TaskRun run) {
        // 仅打开假勤时不创建打卡执行器，避免将未指定班次误作下班打卡。
        punch = type == TaskRepository.PunchType.NONE ? null : new FeishuPunch(type, run);
    }

    /** 按本次闹钟 ID 读取任务，只有换号任务在未启用主动打卡时仍需打开假勤。 */
    public static AttendanceTaskManager forTask(Context context, TaskRun run) {
        if (!PACKAGE.equals(run.pkg) || run.phase() == TaskRun.Phase.PUNCH_DONE) {
            return null;
        }
        JSONObject item = TaskRepository.find(TaskRepository.dailyList(context), run.id);
        if (item == null || !item.optBoolean("on", true)) {
            return null;
        }
        // 总开关关闭时忽略保存的班次。已发出打卡请求的任务只能核实原班次，不能降为仅打开。
        TaskRepository.PunchType type = Config.feishuPunchEnabled(context) ? TaskRepository.punchType(item) : TaskRepository.PunchType.NONE;
        if (type == TaskRepository.PunchType.NONE && (!Config.feishuSwitchEnabled(context) || run.phase() == TaskRun.Phase.PUNCH_SENT)) {
            return null;
        }
        // 此时可能尚未绑定实际身份，已处理数量不代表配置行号。
        LogBuffer.i("STAGE=ATTENDANCE_CONFIGURED id=" + run.id + " type=" + type + " completed=" + run.accountIndex());
        return new AttendanceTaskManager(type, run);
    }

    public boolean openOnly() {
        return punch == null;
    }

    public boolean canStart(AccessibilityNodeInfo root) {
        return phase == Phase.READY && FeishuAttendance.canStart(root);
    }

    public void open() {
        if (phase == Phase.READY) {
            navigation = FeishuAttendance.open();
            phase = Phase.OPENING;
        }
    }

    /** 仅在打卡步骤报告识别原因，打开或退出假勤时仍按导航结果处理。 */
    public String punchProblem() {
        return phase == Phase.PUNCHING ? punch.problem : null;
    }

    public AppNavigator.Result advance(AccessibilityNodeInfo root, WindowAccess windows, Handler handler, Runnable signal) {
        if (root == null || root.getPackageName() == null || !PACKAGE.contentEquals(root.getPackageName())) {
            return AppNavigator.Result.WAITING;
        }
        if (navigation != null) {
            AppNavigator.Result result = navigation.advance(root);
            if (result != AppNavigator.Result.COMPLETE) {
                return result;
            }
            navigation = null;
            LogBuffer.i("STAGE=FEISHU_ATTENDANCE_OPENED");
            // 导航已确认假勤的打卡标签处于选中状态。仅打开时到此结束，不读取或提交打卡记录。
            if (openOnly()) {
                phase = Phase.FINISHED;
                return AppNavigator.Result.COMPLETE;
            }
            phase = Phase.PUNCHING;
        }
        if (phase != Phase.PUNCHING) {
            return AppNavigator.Result.WAITING;
        }
        AppNavigator.Result result = punch.advance(root, windows, handler, signal);
        if (result == AppNavigator.Result.COMPLETE) {
            phase = Phase.FINISHED;
        }
        return result;
    }
}
