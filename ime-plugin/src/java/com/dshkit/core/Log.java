package com.dshkit.core;

import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * L2 日志：滚动写入 `<dir>/logs/kit-YYYYMMDD.log`。**零 Android 依赖**。
 *
 * - 单文件上限 512KB，超出后改名 .1 覆盖；
 * - 只记元信息，不记正文（剪贴板/消息内容一律不落日志）；
 * - 任何 IO 异常都吞掉，日志本身不能影响输入法。
 */
public class Log {

    private static final long MAX_BYTES = 512L * 1024L;
    /** §7.4：非错误日志攒 200ms 刷一次，避免每条 open/write/close。 */
    /**
     * 每行都 flush。§7.4 曾改成攒 200ms 再刷，实测代价是**排查时的灾难**：
     * 事件发生后没有后续日志，缓冲区就一直不落盘，看起来像「代码根本没执行」。
     * FileWriter.flush 只是把用户态缓冲交给内核，不是 fsync，成本可忽略。
     */
    private static final long FLUSH_MS = 0L;

    public static final int LEVEL_DEBUG = 0;
    public static final int LEVEL_INFO = 1;
    public static final int LEVEL_WARN = 2;
    public static final int LEVEL_ERROR = 3;

    private final File dir;
    private volatile int level = LEVEL_INFO;
    private FileWriter out;
    private String outPath;
    private long lastFlush;
    private final SimpleDateFormat day = new SimpleDateFormat("yyyyMMdd", Locale.US);
    private final SimpleDateFormat ts = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);

    public Log(File base) {
        this.dir = new File(base, "logs");
        try {
            dir.mkdirs();
        } catch (Throwable ignored) {
        }
    }

    private File file() {
        return new File(dir, "kit-" + day.format(new Date()) + ".log");
    }

    /** config.json 的 log_level：debug/info/warn/error。默认 info（debug 不落盘）。 */
    public void setLevel(String name) {
        if (name == null) return;
        String v = name.trim().toLowerCase();
        if ("debug".equals(v)) level = LEVEL_DEBUG;
        else if ("warn".equals(v) || "warning".equals(v)) level = LEVEL_WARN;
        else if ("error".equals(v)) level = LEVEL_ERROR;
        else level = LEVEL_INFO;
    }

    public int level() {
        return level;
    }

    public void d(String tag, String msg) {
        if (level > LEVEL_DEBUG) return;
        write("D", tag, msg);
    }

    public void i(String tag, String msg) {
        if (level > LEVEL_INFO) return;
        write("I", tag, msg);
    }

    public void w(String tag, String msg) {
        write("W", tag, msg);
    }

    public void e(String tag, String msg) {
        write("E", tag, msg);
    }

    public void e(String tag, Throwable t) {
        StringBuilder sb = new StringBuilder();
        sb.append(t.getClass().getSimpleName()).append(": ").append(t.getMessage());
        StackTraceElement[] st = t.getStackTrace();
        for (int i = 0; i < st.length && i < 6; i++) {
            sb.append(" | ").append(st[i].getClassName()).append('.').append(st[i].getMethodName());
        }
        write("E", tag, sb.toString());
    }

    /**
     * 打开（或复用）当天的日志文件。§7.4 的改动点：以前每写一行都 open/close 一次，
     * 高频日志时 IO 次数是行数的两倍；现在一直持有 writer。
     */
    private FileWriter writer() throws Exception {
        File f = file();
        String path = f.getAbsolutePath();
        if (out != null && path.equals(outPath)) {
            // 复用的 writer 也要查大小，否则写满 512KB 后再也不轮转
            if (f.length() <= MAX_BYTES) return out;
            closeWriter();
        }
        dir.mkdirs();
        if (f.length() > MAX_BYTES) rotate(f);
        out = new FileWriter(f, true);
        outPath = path;
        return out;
    }

    /** 保留当前 + 两份历史，总上限 1.5MB（§7.4）。 */
    private void rotate(File f) {
        File second = new File(dir, f.getName() + ".2");
        if (second.exists()) second.delete();
        File first = new File(dir, f.getName() + ".1");
        if (first.exists()) first.renameTo(second);
        f.renameTo(first);
    }

    private void closeWriter() {
        if (out == null) return;
        try {
            out.flush();
        } catch (Throwable ignored) {
        }
        try {
            out.close();
        } catch (Throwable ignored) {
        }
        out = null;
        outPath = null;
    }

    private synchronized void write(String levelName, String tag, String msg) {
        try {
            FileWriter w = writer();
            w.write(ts.format(new Date()));
            w.write(' ');
            w.write(levelName);
            w.write('/');
            w.write(tag);
            w.write(' ');
            w.write(msg == null ? "" : msg);
            w.write('\n');
            long now = System.currentTimeMillis();
            // 错误立即落盘（崩溃现场最重要），其余攒到 200ms 再刷
            if ("E".equals(levelName) || now - lastFlush >= FLUSH_MS) {
                w.flush();
                lastFlush = now;
            }
        } catch (Throwable ignored) {
        }
    }

    /** 面板/退出前把缓冲刷进文件。 */
    public synchronized void flush() {
        if (out == null) return;
        try {
            out.flush();
        } catch (Throwable ignored) {
        }
        lastFlush = System.currentTimeMillis();
    }

    public String path() {
        return file().getAbsolutePath();
    }

    /** 删掉本目录下所有 kit-*.log（面板「清空日志」用）。返回删了几个文件。 */
    public synchronized int clear() {
        closeWriter();
        int removed = 0;
        try {
            File[] files = dir.listFiles();
            if (files == null) return 0;
            for (File f : files) {
                String name = f.getName();
                if (name.startsWith("kit-") && (name.endsWith(".log")
                        || name.endsWith(".log.1") || name.endsWith(".log.2"))) {
                    if (f.delete()) removed++;
                }
            }
        } catch (Throwable ignored) {
        }
        return removed;
    }
}
