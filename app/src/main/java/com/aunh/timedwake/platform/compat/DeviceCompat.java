package com.aunh.timedwake.platform.compat;

import android.os.Build;

import java.util.Locale;

/** 品牌只决定核对内容，不将厂商名称或用户确认记录视作系统授权。 */
public enum DeviceCompat {
    XIAOMI("小米后台运行", "允许自启动、后台弹出界面及锁屏显示，省电策略选「无限制」。如有链式启动管理，请允许准点。"),
    COLOR_OS("允许完全后台行为", "在耗电管理中允许完全后台行为，核对自启动、关联启动，并取消准点的应用速冻。"),
    REALME("realme 后台运行", "在电池与应用管理中允许后台运行、自启动和关联启动，核对应用速冻。"),
    VIVO("vivo 后台运行", "在 i 管家或设置中允许自启动、关联启动和后台高耗电，核对睡眠模式和后台任务锁定。"),
    HONOR("荣耀应用启动管理", "在应用启动管理中为准点选择手动管理，允许自启动、关联启动和后台活动。"),
    HUAWEI("华为应用启动管理", "在应用启动管理中允许自启动、关联启动和后台活动，核对电池优化。"),
    SAMSUNG("三星后台使用限制", "在电池设置的后台使用限制中移出休眠和深度休眠列表，允许应用后台活动。"),
    ANDROID("", "");

    public final String title;
    public final String guidance;

    DeviceCompat(String title, String guidance) {
        this.title = title;
        this.guidance = guidance;
    }

    public static DeviceCompat current() {
        // 子品牌可能共用制造商字段，优先识别实际品牌。
        for (String value : new String[]{Build.BRAND, Build.MANUFACTURER}) {
            switch (value.toLowerCase(Locale.ROOT)) {
                case "xiaomi": case "redmi": case "poco": return XIAOMI;
                case "oneplus": case "oppo": return COLOR_OS;
                case "realme": return REALME;
                case "vivo": case "iqoo": return VIVO;
                case "honor": return HONOR;
                case "huawei": return HUAWEI;
                case "samsung": return SAMSUNG;
            }
        }
        return ANDROID;
    }

    public String confirmationKey() {
        // 系统大版本更新后重新核对厂商选项，不能用旧版单项确认代替整组确认。
        return "background_checked:" + name() + ":" + Build.VERSION.SDK_INT;
    }
}
