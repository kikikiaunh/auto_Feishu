package com.demo.autoclick.attendance;

import android.content.Context;
import android.view.accessibility.AccessibilityNodeInfo;

import com.demo.autoclick.AppNavigator;
import com.demo.autoclick.Config;
import com.demo.autoclick.DailySchedule;
import com.demo.autoclick.LogBuffer;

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

    private AttendanceTaskManager(Config.PunchType type) {
        punch = new FeishuPunch(type);
    }

    /** 只按本次闹钟 ID 读取任务，开关与类型均明确启用时才创建考勤流程。 */
    public static AttendanceTaskManager forTask(Context context, String pkg, long taskId) {
        if (!PACKAGE.equals(pkg) || taskId <= 0 || !Config.feishuPunchEnabled(context)) {
            return null;
        }
        JSONObject item = DailySchedule.find(context, taskId);
        if (item == null || !item.optBoolean("on", true)) {
            return null;
        }
        Config.PunchType type = Config.punchType(item);
        if (type == Config.PunchType.NONE) {
            return null;
        }
        LogBuffer.i("STAGE=ATTENDANCE_START type=" + type);
        return new AttendanceTaskManager(type);
    }

    public boolean canStart(AccessibilityNodeInfo root) {
        return phase == Phase.READY && FeishuAttendance.canStart(root);
    }

    public boolean isActive() {
        return phase == Phase.OPENING || phase == Phase.PUNCHING || phase == Phase.CLOSING;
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

    public AppNavigator.Result advance(AccessibilityNodeInfo root) {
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
        AppNavigator.Result result = punch.advance(root);
        if (result == AppNavigator.Result.COMPLETE) {
            phase = Phase.FINISHED;
        }
        return result;
    }
}
