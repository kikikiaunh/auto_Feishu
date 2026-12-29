package com.aunh.timedwake.platform.notification;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import com.aunh.timedwake.MainActivity;
import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.config.Config;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 使用独立通知渠道，点击只打开准点，不重新启动任务或触发飞书操作。 */
public final class TaskAlerts {
    public static final String CHANNEL_ID = "task_problems";

    private TaskAlerts() {
    }

    public static void show(Context c, long id, long at, String reason) {
        show(c, id, at, reason, 0, null);
    }

    /** 按配置列表中的位置分别保留异常，后续告警不能覆盖前一项，也不展示身份资料。 */
    public static void show(Context c, long id, long at, String reason, int accountNumber, String restorePhase) {
        String message;
        switch (reason) {
            case "EXPIRED": message = "已超过允许延迟，本次已跳过。"; break;
            case "ACCESSIBILITY_NOT_ENABLED": message = "无障碍服务未开启，请在权限管理中核对。"; break;
            case "DISCONNECTED": message = "无障碍服务未连接，无法继续操作。"; break;
            case "NO_LAUNCH_INTENT": message = "目标应用不可用，请检查是否已安装并启用。"; break;
            case "LAUNCH_PAGE_FAILED": case "LAUNCH_FAILED": message = "无法打开应用，请检查后台启动和锁屏限制。"; break;
            case "TARGET_CHANGED": message = "目标应用已更换，已停止本轮任务。"; break;
            case "STEP_START_FAILED": message = "任务步骤启动失败，请检查目标应用和无障碍服务。"; break;
            case "WINDOW_OPERATION_FAILED": message = "读取或操作目标窗口时发生异常。"; break;
            case "ACTION_REJECTED": message = "当前页面无法完成指定操作，请核对目标应用。"; break;
            case "LOGIN": message = "飞书要求登录，请手动登录。"; break;
            case "UPDATE": message = "飞书要求更新，请手动处理。"; break;
            case "NETWORK": message = "飞书提示网络异常，请检查连接。"; break;
            case "ACCOUNT": message = "飞书身份异常或找不到目标账号，请核对。"; break;
            case "IDENTITY": message = "无法唯一确认飞书身份，已停止本轮。请核对侧栏名称、个人显示名及当前身份。"; break;
            case "PROBE_EXHAUSTED": message = "未能在可用账号中核实目标身份，已停止试切。请核对个人显示名和当前账号。"; break;
            case "ACCOUNT_LIST": message = "未能完整读取飞书账号列表，已停止本轮。请检查侧栏和当前账号。"; break;
            case "ORIGINAL_VERIFY": message = "原账号独立复核未通过，请核对飞书侧栏的选中身份和个人显示名。"; break;
            case "RESTORE_UNCONFIRMED": message = "回切后的首次页面核验超时，请在飞书侧栏核对选中身份。"; break;
            case "USB_BLOCKED": message = "USB 用途弹窗仍在前台，请检查弹窗和飞书当前账号。"; break;
            case "USB_BLOCKED_SWITCH_SENT": message = "USB 用途弹窗阻挡了账号切换结果的核验。请核对当前身份，本轮不会重复切换。"; break;
            case "USB_BLOCKED_PUNCH_SENT": message = "USB 用途弹窗阻挡了打卡结果的核验。请检查打卡记录，本轮不会重复提交。"; break;
            case "FEISHU_WINDOW_UNAVAILABLE": message = "未能确认飞书窗口恢复，请检查飞书是否可以正常使用。"; break;
            case "FEISHU_WINDOW_UNAVAILABLE_SWITCH_SENT": message = "未能确认飞书窗口恢复，切换结果未确认。请核对当前身份，本轮不会重复切换。"; break;
            case "FEISHU_WINDOW_UNAVAILABLE_PUNCH_SENT": message = "未能确认飞书窗口恢复，打卡结果未确认。请检查打卡记录，本轮不会重复提交。"; break;
            case "FEISHU_ANR": message = "系统报告飞书无响应，本轮已停止。请检查飞书。"; break;
            case "FEISHU_ANR_SWITCH_SENT": message = "系统报告飞书无响应，切换结果未确认。请核对当前身份，本轮不会重复切换。"; break;
            case "FEISHU_ANR_PUNCH_SENT": message = "系统报告飞书无响应，打卡结果未确认。请检查打卡记录，本轮不会重复提交。"; break;
            case "ORIGINAL_IDENTITY": message = "无法确认任务开始时的飞书账号，已停止本轮。请核对侧栏和个人显示名。"; break;
            case "ACCOUNT_RECOVERY": message = "无法核实中断前的飞书身份，已停止本轮。请核对当前身份及打卡记录。"; break;
            case "RESTORING": message = "未能恢复任务开始前的飞书账号，请手动核对当前身份。"; break;
            case "ACCOUNT_PARTIAL": message = "账号列表已处理完，部分账号考勤未完成，请核对对应通知。"; break;
            case "PAGE": message = "未识别预期的飞书页面，请核对页面和版本。"; break;
            case "PUNCH_SHIFT": message = "已打开假勤，无法唯一识别任务对应的上下班班次。"; break;
            case "PUNCH_BUTTON": message = "已找到对应班次，未找到唯一可用的打卡按钮。"; break;
            case "PUNCH_OUTSIDE": message = "飞书提示当前不在打卡范围内，本轮未提交。"; break;
            case "PUNCH_RANGE": message = "未能确认已进入打卡范围，请检查飞书定位状态。本轮未提交。"; break;
            case "PUNCH_SENT": message = "打卡结果未确认，请在飞书核实。本轮不会重复提交。"; break;
            case "SWITCH_SENT": message = "切换结果未确认，请在飞书核实当前身份。"; break;
            case "SWITCH_WINDOW": message = "换号后无法核验飞书窗口，请检查当前页面是否被遮挡。"; break;
            case "SWITCH_DRAWER": message = "换号后未能读取完整的飞书侧栏，请核对当前账号。"; break;
            case "SWITCH_SELECTION": message = "换号后未能确认侧栏的选中账号，请核对当前身份。"; break;
            case "SWITCH_PROFILE": message = "换号后未能读取选中账号的个人显示名，请核对当前身份。"; break;
            case "SWITCH_SOURCE": message = "换号后复核仍为切换前的账号，本轮未重复点击。请核对飞书当前身份。"; break;
            case "SWITCH_UNCONFIRMED": message = "换号后未能确认目标身份，本轮未重复点击。请核对飞书当前身份。"; break;
            case "SWITCH_CLOSE": message = "已确认换号后的身份，但未能确认侧栏收起。请核对本轮执行结果。"; break;
            case "STORAGE": message = "无法保存或读取执行状态，已停止本轮操作。"; break;
            case "TASK_LIST": message = "任务列表读取失败，已保留原数据，请检查任务配置。"; break;
            case "ALARM": message = "无法登记闹钟，请检查「闹钟和提醒」权限。"; break;
            case "TIMEOUT": message = "任务执行超时，请检查目标应用。"; break;
            default: message = "任务未完成，请检查权限和目标应用。";
        }
        String details = " id=" + id + " reason=" + reason + " accountNumber=" + accountNumber;
        if (restorePhase != null) {
            details += " restorePhase=" + restorePhase;
            if ("RESTORE_SENT".equals(restorePhase) && !"ORIGINAL_VERIFY".equals(reason)) {
                message = "切回原账号的结果未确认，本轮不会重复切换。" + message;
            } else if (!"RESTORING".equals(reason) && !"ORIGINAL_VERIFY".equals(reason)) {
                message = "未能恢复原账号，请核对当前身份。" + message;
            }
        }
        try {
            NotificationManager manager = c.getSystemService(NotificationManager.class);
            if (manager == null || !manager.areNotificationsEnabled()) {
                LogBuffer.i("STAGE=TASK_ALERT_SKIPPED" + details + " notification=" + (manager == null ? "UNAVAILABLE" : "DISABLED"));
                return;
            }
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel channel = manager.getNotificationChannel(CHANNEL_ID);
                if (channel == null) {
                    manager.createNotificationChannel(new NotificationChannel(CHANNEL_ID, "任务异常", NotificationManager.IMPORTANCE_DEFAULT));
                    channel = manager.getNotificationChannel(CHANNEL_ID);
                }
                if (channel == null || channel.getImportance() == NotificationManager.IMPORTANCE_NONE) {
                    String state = channel == null ? "CHANNEL_UNAVAILABLE" : "CHANNEL_DISABLED";
                    LogBuffer.i("STAGE=TASK_ALERT_SKIPPED" + details + " notification=" + state);
                    return;
                }
            }
            PendingIntent open = PendingIntent.getActivity(c, 0, new Intent(c, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
            String title = at > 0 ? new SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(new Date(at)) + " 任务异常" : "任务运行条件异常";
            if (accountNumber < 0) {
                title += " · 原账号";
            } else if (accountNumber > 0) {
                // 旧版单目标界面只有一个输入框，两个处理对象分别是原账号和切换后的账号。
                if (Config.legacySwitch(c)) {
                    title += accountNumber == 1 ? " · 原账号" : " · 目标账号";
                } else {
                    title += " · 账号列表第 " + accountNumber + " 项";
                }
            }
            Notification.Builder builder = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, CHANNEL_ID) : new Notification.Builder(c);
            Notification notification = builder.setSmallIcon(android.R.drawable.stat_notify_error)
                    .setContentTitle(title).setContentText(message).setStyle(new Notification.BigTextStyle().bigText(message))
                    .setVisibility(Notification.VISIBILITY_PRIVATE).setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(true).build();
            // 应用级闹钟异常和无障碍异常可以同时存在，不能互相覆盖。
            String tag = id == 0 ? "condition:" + reason : "task:" + id + ":" + at;
            manager.notify(accountNumber != 0 ? tag + ":" + accountNumber : tag, 102, notification);
            // 系统接受通知调用不代表用户已经看到通知。
            LogBuffer.i("STAGE=TASK_ALERT" + details + " notification=SUBMITTED");
        } catch (RuntimeException e) {
            LogBuffer.e("STAGE=TASK_ALERT_FAILED" + details, e);
        }
    }
}
