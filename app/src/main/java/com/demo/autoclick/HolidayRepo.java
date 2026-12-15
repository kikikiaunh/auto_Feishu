package com.demo.autoclick;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 中国大陆法定节假日 + 调休数据仓库。**排程判定任何时候只读这里，网络状态不参与判定。**
 *
 * 数据来源：NateScarlet/holiday-cn（MIT 许可，内容取自国务院办公厅公告）。
 * 加载优先级：内部存储 files/holidays/{year}.json（同步写入） > assets/holidays/{year}.json（随包内置）。
 *
 * 合法性校验：year 字段与文件名年份一致、days 非空、每条 date 是合法日期且属于该年、
 * isOffDay 必须存在。任何一条不满足就整年视为「无数据」，绝不把坏数据当成有效数据。
 */
public final class HolidayRepo {

    public static final String ASSET_DIR = "holidays";
    public static final String LOCAL_DIR = "holidays";
    private static final Object LOCK = new Object();
    private static volatile Snapshot snapshot;

    private HolidayRepo() {
    }

    public static final class Day {
        public final boolean offDay;
        public final String name;
        public final String year;

        Day(boolean offDay, String name, String year) {
            this.offDay = offDay;
            this.name = name == null ? "" : name;
            this.year = year;
        }

        /** 日志用：节假日/调休名称，没有就留空。 */
        public String label() {
            return name.isEmpty() ? (offDay ? "法定假日" : "调休上班日") : name;
        }
    }

    private static final class Snapshot {
        final Map<String, Day> days;
        final TreeMap<Integer, Integer> counts;
        final TreeSet<Integer> years;

        Snapshot(Map<String, Day> days, TreeMap<Integer, Integer> counts, TreeSet<Integer> years) {
            this.days = days;
            this.counts = counts;
            this.years = years;
        }
    }

    /** 同步写盘后必须调用，让新数据立即生效。 */
    public static void reload(Context c) {
        synchronized (LOCK) {
            snapshot = build(c);
        }
    }

    private static Snapshot ensure(Context c) {
        Snapshot s = snapshot;
        if (s != null) {
            return s;
        }
        synchronized (LOCK) {
            if (snapshot == null) {
                snapshot = build(c);
            }
            return snapshot;
        }
    }

    private static Snapshot build(Context c) {
        Map<String, Day> all = new HashMap<>();
        TreeMap<Integer, Integer> counts = new TreeMap<>();
        TreeSet<Integer> years = new TreeSet<>();

        // 1) 内部存储：自动/手动同步写入的数据，优先
        File dir = new File(c.getFilesDir(), LOCAL_DIR);
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                int y = yearOfFileName(f.getName());
                if (y <= 0) {
                    continue;
                }
                Map<String, Day> parsed = parse(readFile(f), y);
                if (parsed == null) {
                    LogBuffer.i("STAGE=HOLIDAY_FILE_INVALID source=local year=" + y + " action=ignore");
                    continue;
                }
                all.putAll(parsed);
                counts.put(y, parsed.size());
                years.add(y);
            }
        }

        // 2) 随包内置：当年首次安装即使完全没网也能正确判定
        try {
            String[] names = c.getAssets().list(ASSET_DIR);
            if (names != null) {
                for (String name : names) {
                    int y = yearOfFileName(name);
                    if (y <= 0 || years.contains(y)) {
                        continue;
                    }
                    Map<String, Day> parsed = parse(readAsset(c, ASSET_DIR + "/" + name), y);
                    if (parsed == null) {
                        LogBuffer.i("STAGE=HOLIDAY_FILE_INVALID source=asset year=" + y + " action=ignore");
                        continue;
                    }
                    all.putAll(parsed);
                    counts.put(y, parsed.size());
                    years.add(y);
                }
            }
        } catch (Exception e) {
            LogBuffer.e("STAGE=HOLIDAY_ASSET_FAIL", e);
        }

        Snapshot s = new Snapshot(all, counts, years);
        LogBuffer.i("STAGE=HOLIDAY_DATA_LOADED years=" + joinYears(years)
                + " days=" + all.size() + " source=local>asset");
        return s;
    }

    /** 日期归属查询；该年没有数据时返回 null（调用方据此降级为纯星期规则）。 */
    public static Day info(Context c, Calendar cal) {
        Snapshot s = ensure(c);
        return s.days.get(key(cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH)));
    }

    public static Day info(Context c, int year, int month1, int day) {
        return ensure(c).days.get(key(year, month1, day));
    }

    public static boolean hasYear(Context c, int year) {
        return ensure(c).years.contains(year);
    }

    public static int count(Context c, int year) {
        Integer n = ensure(c).counts.get(year);
        return n == null ? 0 : n;
    }

    public static String yearsText(Context c) {
        return joinYears(ensure(c).years);
    }

    public static int totalDays(Context c) {
        return ensure(c).days.size();
    }

    /**
     * 未来 daysAhead 天内会用到、但本地没有数据的年份。
     * 用于界面明确提示「该年按星期规则执行」，避免用户以为节假日规则还生效。
     */
    public static List<Integer> missingYears(Context c, int daysAhead) {
        Snapshot s = ensure(c);
        Calendar from = Calendar.getInstance();
        Calendar to = Calendar.getInstance();
        to.add(Calendar.DAY_OF_YEAR, Math.max(1, daysAhead));
        List<Integer> out = new ArrayList<>();
        for (int y = from.get(Calendar.YEAR); y <= to.get(Calendar.YEAR); y++) {
            if (!s.years.contains(y)) {
                out.add(y);
            }
        }
        return out;
    }

    /**
     * 解析并校验一份节假日 JSON。返回 null 表示这份数据不可用，调用方必须保留旧数据。
     * 只接受「年份正确 + days 非空 + 至少一条合法日期」的数据。
     */
    public static Map<String, Day> parse(String text, int expectYear) {
        if (text == null || text.trim().isEmpty()) {
            return null;
        }
        try {
            JSONObject root = new JSONObject(text);
            if (root.optInt("year", -1) != expectYear) {
                return null;
            }
            JSONArray arr = root.optJSONArray("days");
            if (arr == null || arr.length() == 0) {
                return null;
            }
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            f.setLenient(false);
            Map<String, Day> out = new HashMap<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null || !o.has("isOffDay")) {
                    continue;
                }
                String date = o.optString("date", "");
                if (date.length() != 10) {
                    continue;
                }
                Date d;
                try {
                    d = f.parse(date);
                } catch (Exception e) {
                    continue;
                }
                Calendar cal = Calendar.getInstance();
                cal.setTime(d);
                if (cal.get(Calendar.YEAR) != expectYear) {
                    continue;
                }
                out.put(date, new Day(o.optBoolean("isOffDay"),
                        o.optString("name", ""), String.valueOf(expectYear)));
            }
            return out.isEmpty() ? null : out;
        } catch (Exception e) {
            return null;
        }
    }

    // ---------------- 内部工具 ----------------

    private static String key(int year, int month1, int day) {
        return String.format(Locale.US, "%04d-%02d-%02d", year, month1, day);
    }

    private static String joinYears(TreeSet<Integer> years) {
        StringBuilder sb = new StringBuilder();
        for (Integer y : years) {
            if (sb.length() > 0) {
                sb.append("、");
            }
            sb.append(y);
        }
        return sb.length() == 0 ? "无" : sb.toString();
    }

    private static int yearOfFileName(String name) {
        if (name == null || !name.endsWith(".json")) {
            return -1;
        }
        String base = name.substring(0, name.length() - 5);
        if (base.length() != 4) {
            return -1;
        }
        try {
            int y = Integer.parseInt(base);
            return y >= 2000 && y <= 2100 ? y : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static String readAsset(Context c, String path) {
        try (InputStream in = c.getAssets().open(path)) {
            return readAll(in);
        } catch (Exception e) {
            return null;
        }
    }

    private static String readFile(File f) {
        try (InputStream in = new FileInputStream(f)) {
            return readAll(in);
        } catch (Exception e) {
            return null;
        }
    }

    private static String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        return new String(bos.toByteArray(), "UTF-8");
    }
}
