package com.aunh.timedwake.feature.feishu.attendance;

import android.view.accessibility.AccessibilityNodeInfo;

import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.task.TaskRepository;
import com.aunh.timedwake.data.task.TaskRun;
import com.aunh.timedwake.platform.accessibility.AppNavigator;

import java.util.ArrayList;
import java.util.List;

/** 一次任务只允许发送一次指定班次的打卡请求，后续窗口事件仅核实该班次的记录。 */
final class FeishuPunch {

    private final String shift;
    private final String buttonText;
    private final TaskRun run;

    FeishuPunch(TaskRepository.PunchType type, TaskRun run) {
        this.run = run;
        shift = type == TaskRepository.PunchType.CLOCK_IN ? "上班" : "下班";
        buttonText = shift + "打卡";
    }

    AppNavigator.Result advance(AccessibilityNodeInfo root) {
        AccessibilityNodeInfo page = FeishuAttendance.punchPage(root);
        if (page == null) {
            return AppNavigator.Result.WAITING;
        }

        // 小程序正文的虚拟节点没有稳定的资源 ID，按当前 WebView 中可见的标签识别，不缓存旧窗口节点。
        List<AccessibilityNodeInfo> labels = new ArrayList<>();
        collectLabels(page, false, labels);
        AccessibilityNodeInfo heading = null;
        AccessibilityNodeInfo button = null;
        for (AccessibilityNodeInfo label : labels) {
            String text = labelText(label);
            if (text.startsWith(shift) && !text.startsWith(buttonText)) {
                if (heading != null) {
                    return AppNavigator.Result.WAITING;
                }
                heading = label;
            }
            if (buttonText.equals(text)) {
                if (button != null) {
                    return AppNavigator.Result.WAITING;
                }
                button = label;
            }
        }
        if (heading == null) {
            return AppNavigator.Result.WAITING;
        }

        // 真机上标题行和记录行同属一个班次容器。只读该容器，不能用上班记录证明下班已打卡。
        AccessibilityNodeInfo titleRow = heading.getParent();
        AccessibilityNodeInfo record = titleRow == null ? null : titleRow.getParent();
        if (record == null || !"android.view.View".equals(record.getClassName())) {
            return AppNavigator.Result.WAITING;
        }
        List<AccessibilityNodeInfo> fields = new ArrayList<>();
        collectLabels(record, true, fields);
        boolean completed = false;
        boolean update = false;
        String other = "上班".equals(shift) ? "下班" : "上班";
        for (AccessibilityNodeInfo field : fields) {
            String text = labelText(field);
            if (text.startsWith(other)) {
                return AppNavigator.Result.WAITING;
            }
            if (text.contains("已打卡")) {
                completed = true;
            }
            if (text.contains("更新打卡") || text.contains("重新打卡")) {
                update = true;
            }
        }
        boolean submitted = run.phase() == TaskRun.Phase.PUNCH_SENT;
        if (completed) {
            if (!run.mark(TaskRun.Phase.PUNCH_DONE)) {
                return AppNavigator.Result.REJECTED;
            }
            LogBuffer.i(submitted ? "STAGE=PUNCH_CONFIRMED" : "STAGE=PUNCH_ALREADY_RECORDED");
            return AppNavigator.Result.COMPLETE;
        }
        if (submitted || update || button == null || !button.isEnabled()) {
            return AppNavigator.Result.WAITING;
        }

        // 只接受完整班次按钮或其直接可点击父控件，不使用屏幕坐标，不处理另行确认的弹窗。
        AccessibilityNodeInfo target = button.isClickable() ? button : button.getParent();
        if (target == null || !target.isVisibleToUser() || !target.isEnabled() || !target.isClickable()) {
            return AppNavigator.Result.WAITING;
        }
        String targetText = labelText(target);
        if (!targetText.isEmpty() && !buttonText.equals(targetText)) {
            return AppNavigator.Result.WAITING;
        }
        // 在触摸前落盘。即便刚写完进程就被终止，也只能核实记录，不能再次提交。
        if (run.phase() != TaskRun.Phase.ATTENDANCE || !run.mark(TaskRun.Phase.PUNCH_SENT)) {
            return AppNavigator.Result.REJECTED;
        }
        if (!target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            LogBuffer.i("STAGE=PUNCH_STOP reason=CLICK_REJECTED");
            return AppNavigator.Result.REJECTED;
        }
        LogBuffer.i("STAGE=PUNCH_REQUESTED");
        return AppNavigator.Result.WAITING;
    }

    private static String labelText(AccessibilityNodeInfo node) {
        CharSequence value = node.getText();
        if (value == null || value.length() == 0) {
            value = node.getContentDescription();
        }
        return value == null ? "" : value.toString().trim();
    }

    private static void collectLabels(AccessibilityNodeInfo node, boolean inWebView, List<AccessibilityNodeInfo> labels) {
        boolean web = inWebView || "android.webkit.WebView".equals(node.getClassName());
        if (web && node.isVisibleToUser() && !labelText(node).isEmpty()) {
            labels.add(node);
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                collectLabels(child, web, labels);
            }
        }
    }
}
