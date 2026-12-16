package com.aunh.timedwake.feature.launcher;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;

/** 权限试打开与正式启动共用相同的目标入口，试打开不启动定时任务。 */
public final class AppLauncher {
    private AppLauncher() {
    }

    public static Intent intentFor(Context context, String pkg, String act) {
        Intent intent;
        if (act != null && !act.trim().isEmpty()) {
            intent = new Intent().setComponent(new ComponentName(pkg, act.trim()));
        } else {
            intent = context.getPackageManager().getLaunchIntentForPackage(pkg);
        }
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
        }
        return intent;
    }
}
