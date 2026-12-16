package com.aunh.timedwake.feature.feishu.attendance;

import android.graphics.Rect;
import android.os.Handler;
import android.view.accessibility.AccessibilityNodeInfo;

import com.aunh.timedwake.common.log.LogBuffer;
import com.aunh.timedwake.data.task.TaskRepository;
import com.aunh.timedwake.data.task.TaskRun;
import com.aunh.timedwake.platform.accessibility.AppNavigator;
import com.aunh.timedwake.platform.accessibility.WindowAccess;

import java.util.ArrayList;
import java.util.List;

/** 一次任务只允许发送一次指定班次的打卡请求，后续窗口事件仅核实该班次的记录。 */
final class FeishuPunch {

    private final String shift;
    private final String buttonText;
    private final TaskRun run;
    // 每次以当前窗口重新判断，供执行器在本步骤超时或拒绝时报告具体原因。
    String problem;

    FeishuPunch(TaskRepository.PunchType type, TaskRun run) {
        this.run = run;
        shift = type == TaskRepository.PunchType.CLOCK_IN ? "上班" : "下班";
        buttonText = shift + "打卡";
    }

    AppNavigator.Result advance(AccessibilityNodeInfo root, WindowAccess windows, Handler handler, Runnable signal) {
        problem = "PAGE";
        AccessibilityNodeInfo page = FeishuAttendance.punchPage(root);
        if (page == null) {
            return AppNavigator.Result.WAITING;
        }

        // 只比较标题开头的完整班次词，忽略后面的时间，避免把“上班打卡”“下班打卡”当成标题。
        problem = "PUNCH_SHIFT";
        List<AccessibilityNodeInfo> labels = new ArrayList<>();
        collectLabels(page, false, labels);
        AccessibilityNodeInfo heading = null;
        for (AccessibilityNodeInfo label : labels) {
            String text = labelText(label);
            int end = 0;
            while (end < text.length() && Character.isLetter(text.charAt(end))) {
                end++;
            }
            String keyword = text.substring(0, end);
            if (keyword.equals(shift) || keyword.equals("应" + shift)) {
                if (heading != null) {
                    return AppNavigator.Result.WAITING;
                }
                heading = label;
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
        // 按钮、范围和回执必须来自同一班次，禁止用上班的记录或定位状态证明下班可打卡。
        AccessibilityNodeInfo button = null;
        boolean duplicateButton = false;
        boolean completed = false;
        boolean update = false;
        boolean inRange = false;
        boolean outside = false;
        String other = "上班".equals(shift) ? "下班" : "上班";
        for (AccessibilityNodeInfo field : fields) {
            String text = labelText(field);
            if (text.startsWith(other) || text.startsWith("应" + other)) {
                return AppNavigator.Result.WAITING;
            }
            if (buttonText.equals(text)) {
                if (button != null) {
                    duplicateButton = true;
                }
                button = field;
            }
            if (text.startsWith("已打卡")) {
                completed = true;
            }
            if (text.contains("更新打卡") || text.contains("重新打卡")) {
                update = true;
            }
            if (text.equals("已进入打卡范围") || text.startsWith("已进入打卡范围:") || text.startsWith("已进入打卡范围：")) {
                inRange = true;
            } else if (text.contains("未进入打卡范围") || text.contains("不在打卡范围") || text.contains("打卡范围外")
                    || text.contains("超出打卡范围") || text.contains("已离开打卡范围")) {
                outside = true;
            }
        }
        boolean submitted = run.phase() == TaskRun.Phase.PUNCH_SENT;
        if (completed) {
            if (!run.mark(TaskRun.Phase.PUNCH_DONE)) {
                problem = "STORAGE";
                return AppNavigator.Result.REJECTED;
            }
            problem = null;
            LogBuffer.i(submitted ? "STAGE=PUNCH_CONFIRMED" : "STAGE=PUNCH_ALREADY_RECORDED");
            return AppNavigator.Result.COMPLETE;
        }
        // 触摸已发出或进程中断后恢复时，只等当前班次的已打卡记录，绝不重新提交。
        if (submitted) {
            problem = "PUNCH_SENT";
            return AppNavigator.Result.WAITING;
        }
        if (outside) {
            problem = "PUNCH_OUTSIDE";
            return AppNavigator.Result.REJECTED;
        }
        problem = "PUNCH_BUTTON";
        if (update || duplicateButton || button == null) {
            return AppNavigator.Result.WAITING;
        }
        if (!inRange) {
            // 定位加载时可能只有按钮。沿用步骤期限等待范围明确，不在状态未知时点击。
            problem = "PUNCH_RANGE";
            return AppNavigator.Result.WAITING;
        }
        if (!button.isEnabled()) {
            return AppNavigator.Result.WAITING;
        }

        // 优先使用按钮或直接父控件的点击动作。网页节点均不可点击时，只触摸目标文字中心。
        AccessibilityNodeInfo target = button.isClickable() ? button : button.getParent();
        if (target == null || !target.isVisibleToUser() || !target.isEnabled()) {
            return AppNavigator.Result.WAITING;
        }
        String targetText = labelText(target);
        if (!targetText.isEmpty() && !buttonText.equals(targetText)) {
            return AppNavigator.Result.WAITING;
        }
        Rect bounds = new Rect();
        if (!target.isClickable()) {
            // 仅限当前飞书打卡页，拒绝被裁剪、移位或已失效的节点，不使用固定屏幕坐标。
            AccessibilityNodeInfo current = windows.root(FeishuAttendance.PACKAGE);
            if (current == null || !page.equals(FeishuAttendance.punchPage(current))) {
                return AppNavigator.Result.WAITING;
            }
            button.getBoundsInScreen(bounds);
            Rect section = new Rect();
            Rect window = new Rect();
            record.getBoundsInScreen(section);
            current.getBoundsInScreen(window);
            if (bounds.isEmpty() || !section.contains(bounds) || !window.contains(bounds) || !button.refresh()) {
                return AppNavigator.Result.WAITING;
            }
            Rect latest = new Rect();
            button.getBoundsInScreen(latest);
            if (!bounds.equals(latest) || !button.isVisibleToUser() || !button.isEnabled() || !buttonText.equals(labelText(button))) {
                return AppNavigator.Result.WAITING;
            }
        }
        // 在触摸前落盘。即便刚写完进程就被终止，也只能核实记录，不能再次提交。
        if (run.phase() != TaskRun.Phase.ATTENDANCE || !run.mark(TaskRun.Phase.PUNCH_SENT)) {
            problem = "STORAGE";
            return AppNavigator.Result.REJECTED;
        }
        problem = "PUNCH_SENT";
        if (target.isClickable()) {
            if (!target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                LogBuffer.i("STAGE=PUNCH_STOP reason=CLICK_REJECTED");
                return AppNavigator.Result.REJECTED;
            }
            LogBuffer.i("STAGE=PUNCH_REQUESTED method=ACTION_CLICK");
        } else {
            // 同一轮可有多个账号，迟到的手势回调只允许触发原账号的读回，不能干扰下一项。
            int accountIndex = run.accountIndex();
            boolean accepted = windows.tap(bounds.centerX(), bounds.centerY(), handler, () -> {
                if (run.accountIndex() == accountIndex && run.phase() == TaskRun.Phase.PUNCH_SENT) {
                    signal.run();
                }
            }, () -> {
                if (run.accountIndex() == accountIndex && run.phase() == TaskRun.Phase.PUNCH_SENT) {
                    LogBuffer.i("STAGE=PUNCH_STOP reason=GESTURE_CANCELLED");
                    signal.run();
                }
            });
            if (accepted) {
                LogBuffer.i("STAGE=PUNCH_REQUESTED method=GESTURE");
            }
        }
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
