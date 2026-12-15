package com.demo.autoclick.common.log;

import android.util.Log;

/** 保留关键节点的 Logcat 输出，不在应用内缓存日志。 */
public final class LogBuffer {

    private static final String TAG = "AlarmClickDemo";

    private LogBuffer() {
    }

    public static void i(String msg) {
        Log.i(TAG, msg);
    }

    public static void e(String msg, Throwable t) {
        Log.e(TAG, msg, t);
    }
}
