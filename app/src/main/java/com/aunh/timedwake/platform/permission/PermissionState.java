package com.aunh.timedwake.platform.permission;

import android.content.Context;
import android.content.pm.PackageManager;

import com.aunh.timedwake.data.config.Config;
import com.aunh.timedwake.platform.compat.DeviceCompat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** 一次真实检测的结果。同一份结果用于表格、申请决策和完成提示，行号与文本均不参与判断。 */
public final class PermissionState {
    public enum Item {
        ALARM("闹钟和提醒"),
        APPS("读取全部已安装应用"),
        NOTIFICATIONS("执行与异常通知"),
        OVERLAY("悬浮窗（后台打开应用）"),
        BATTERY("忽略电池优化"),
        FULL_SCREEN("全屏通知"),
        ACCESSIBILITY("无障碍服务与熄屏"),
        AUTO_START("自启动"),
        POPUP("后台弹出界面"),
        LOCK_DISPLAY("锁屏显示"),
        BACKGROUND("后台运行"),
        PREVIEW("目标应用跳转"),
        LOCK("锁屏");

        public final String title;

        Item(String title) {
            this.title = title;
        }
    }

    public enum Status {
        ON, OFF, UNKNOWN, WAITING, READABLE, CONFIRMED, UNCONFIRMED, UNAVAILABLE, SECURE, CLEAR
    }

    public final Map<Item, Status> items;
    public final int required;
    public final int verified;
    public final List<String> confirmedItems;
    public final boolean denied;

    PermissionState(Context context, EnumMap<Item, Status> results) {
        items = Collections.unmodifiableMap(new EnumMap<>(results));
        int total = 0;
        int passed = 0;
        List<String> manual = new ArrayList<>();
        boolean blocked = false;
        for (Map.Entry<Item, Status> entry : items.entrySet()) {
            // 密码锁属于设备状态，单独提示，不引导用户移除安全锁。
            if (entry.getKey() == Item.LOCK) {
                continue;
            }
            total++;
            Status status = entry.getValue();
            if (status == Status.ON || status == Status.READABLE) {
                passed++;
            } else if (status == Status.CONFIRMED) {
                // 只列本次仍适用的手动确认项。厂商标题和目标名称均来自当前设备及配置。
                Item item = entry.getKey();
                String name = item.title;
                if (item == Item.BACKGROUND && DeviceCompat.current() != DeviceCompat.ANDROID) {
                    name = DeviceCompat.current().title;
                } else if (item == Item.PREVIEW) {
                    String pkg = Config.targetPackage(context);
                    PackageManager pm = context.getPackageManager();
                    try {
                        name += "（" + pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)) + "）";
                    } catch (PackageManager.NameNotFoundException | SecurityException e) {
                        name += "（" + pkg + "）";
                    }
                }
                manual.add(name);
            } else if (status == Status.OFF || status == Status.UNAVAILABLE) {
                blocked = true;
            }
        }
        required = total;
        verified = passed;
        confirmedItems = Collections.unmodifiableList(manual);
        denied = blocked;
    }

    static boolean unverified(Status status) {
        return status == Status.UNKNOWN || status == Status.UNCONFIRMED;
    }

    /** 首次才引导未知项；复查补齐只处理明确关闭或未读到应用的项目。 */
    boolean needsGuide(Item item, boolean firstGuide) {
        Status status = items.get(item);
        if (item == Item.LOCK) {
            return false;
        }
        return status == Status.OFF || (item == Item.APPS && status == Status.UNAVAILABLE)
                || (firstGuide && unverified(status));
    }

    public int pendingCount() {
        return required - verified - confirmedItems.size();
    }

    /** 手动核对项单独计数，不能把它们显示为系统已授权。 */
    public boolean complete() {
        return required > 0 && pendingCount() == 0;
    }
}
