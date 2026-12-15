package com.demo.autoclick;

import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

/** 全链路关键节点日志：同时写 logcat 与内存环形缓冲（供界面展示）。 */
public final class LogBuffer {

    public static final String TAG = "AlarmClickDemo";

    private static final int MAX = 200;
    private static final ArrayDeque<String> LINES = new ArrayDeque<>();
    private static final SimpleDateFormat FMT = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    private LogBuffer() {
    }

    public static void i(String msg) {
        String line = FMT.format(new Date()) + "  " + msg;
        Log.i(TAG, line);
        synchronized (LINES) {
            LINES.addFirst(line);
            while (LINES.size() > MAX) {
                LINES.removeLast();
            }
        }
    }

    public static void e(String msg, Throwable t) {
        String line = FMT.format(new Date()) + "  " + msg + (t == null ? "" : (" :: " + t));
        Log.e(TAG, line, t);
        synchronized (LINES) {
            LINES.addFirst(line);
            while (LINES.size() > MAX) {
                LINES.removeLast();
            }
        }
    }

    /** 最新的在最上面，便于界面直接展示。 */
    public static String get() {
        StringBuilder sb = new StringBuilder();
        synchronized (LINES) {
            for (String s : LINES) {
                sb.append(s).append('\n');
            }
        }
        return sb.toString();
    }
}
