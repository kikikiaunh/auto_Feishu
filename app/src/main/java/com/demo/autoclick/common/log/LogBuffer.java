package com.demo.autoclick.common.log;

import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 保留关键节点的 Logcat 输出，不在应用内缓存日志。 */
public final class LogBuffer {

    public static final String TAG = "AlarmClickDemo";

    private static final SimpleDateFormat FMT = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    private LogBuffer() {
    }

    public static void i(String msg) {
        String line = FMT.format(new Date()) + "  " + msg;
        Log.i(TAG, line);
    }

    public static void e(String msg, Throwable t) {
        String line = FMT.format(new Date()) + "  " + msg + (t == null ? "" : (" :: " + t));
        Log.e(TAG, line, t);
    }
}
