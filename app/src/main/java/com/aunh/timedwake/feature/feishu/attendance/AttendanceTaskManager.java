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

/** 一次定时任务只为原账号创建一个考勤流程，窗口事件和取消时机由无障碍服务提供。 */
public final class AttendanceTaskManager {

    public static final String PACKAGE = FeishuAttendance.PACKAGE;

    private enum Phase {
        READY, OPENING, PUNCHING, FINISHED, CLOSING, CLOSED
    }

    private final FeishuPunch punch;
    private AppNavigator navigation;
    private Phase phase = Phase.READY;

    private AttendanceTaskManager(TaskRepository.PunchType type, TaskRun run) {
        punch = new FeishuPunch(type, run);
        if (run.phase() == TaskRun.Phase.PUNCH_DONE) {
            phase = Phase.FINISHED;
        }
    }

    /** 只按本次闹钟 ID 读取任务，开关与类型均明确启用时才创建考勤流程。 */
    public static AttendanceTaskManager forTask(Context context, TaskRun run) {
        if (!PACKAGE.equals(run.pkg) || run.phase() == TaskRun.Phase.SWITCH_SENT || !Config.feishuPunchEnabled(context)) {
            return null;
        }
        JSONObject item = TaskRepository.find(context, run.id);
        if (item == null || !item.optBoolean("on", true)) {
            return null;
        }
        TaskRepository.PunchType type = TaskRepository.punchType(item);
        if (type == TaskRepository.PunchType.NONE) {
            return null;
        }
        LogBuffer.i("STAGE=ATTENDANCE_START type=" + type);
        return new AttendanceTaskManager(type, run);
    }

    public boolean canStart(AccessibilityNodeInfo root) {
        return (phase == Phase.READY || phase == Phase.FINISHED) && FeishuAttendance.canStart(root);
    }

    public void open() {
        if (phase == Phase.READY) {
            navigation = FeishuAttendance.open();
            phase = Phase.OPENING;
        }
    }

    /** 只有需要切换账号才退出假勤，结束后不再为第二个账号开启打卡流程。 */
    public void close() {
        if (phase == Phase.FINISHED) {
            navigation = FeishuAttendance.close();
            phase = Phase.CLOSING;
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
            if (phase == Phase.CLOSING) {
                phase = Phase.CLOSED;
                return AppNavigator.Result.COMPLETE;
            }
            LogBuffer.i("STAGE=FEISHU_ATTENDANCE_OPENED");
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
