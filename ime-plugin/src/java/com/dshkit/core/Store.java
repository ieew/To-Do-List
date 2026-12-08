package com.dshkit.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 单文件键值存储（JSON），给游标 / 设备号 / 令牌 / 去重表用。
 *
 * - 原子写：先写 `.tmp`、fsync、再 rename，掉电不会留半个文件；
 * - 所有方法串行，调用方可以从任意线程用；
 * - 解析失败不抛异常（坏文件不能让输入法起不来），但**保留现场**：
 *   把坏文件改名成 `.corrupt-<ts>` 再当空表用，绝不静默抹掉用户数据。
 */
public final class Store {

    private final File file;
    private final Map<String, Object> data = new LinkedHashMap<String, Object>();
    private boolean dirty;
    /** 可选日志；{@code Store} 在 {@code Kit} 之前构造，需要事后注入。 */
    private Log log;

    public Store(File file) {
        this.file = file;
        load();
    }

    /** 注入日志器（可为 null）。 */
    public void setLog(Log log) {
        this.log = log;
    }

    private void load() {
        if (file == null || !file.exists()) return;
        try {
            InputStreamReader reader = new InputStreamReader(new FileInputStream(file), "UTF-8");
            try {
                StringBuilder sb = new StringBuilder();
                char[] buf = new char[4096];
                int n;
                while ((n = reader.read(buf)) > 0) sb.append(buf, 0, n);
                Object parsed = Json.parse(sb.toString());
                data.putAll(Json.asObject(parsed));
            } finally {
                reader.close();
            }
        } catch (Throwable t) {
            // 不能静默归零：游标、设备号、令牌都在这里，直接清空等于让用户「重新绑定设备」，
            // 而且事后没有任何线索。改名留档 + 记 ERROR，下一次 save 会写新的干净文件。
            data.clear();
            quarantine(t);
        }
    }

    /** 把损坏的存储文件改名留档，便于事后排查；失败也不影响启动。 */
    private void quarantine(Throwable cause) {
        String stamp = String.valueOf(System.currentTimeMillis());
        File bad = new File(file.getPath() + ".corrupt-" + stamp);
        boolean moved = false;
        try {
            moved = file.renameTo(bad);
        } catch (Throwable ignored) {
        }
        String detail = cause == null ? "unknown" : cause.getClass().getSimpleName()
                + (cause.getMessage() == null ? "" : ": " + cause.getMessage());
        if (log != null) {
            log.e("store", "配置损坏（" + detail + "），已" + (moved ? "另存为 " + bad.getName() : "尝试留档失败")
                    + "，按空配置继续");
        }
    }

    public synchronized String getString(String key, String def) {
        Object v = data.get(key);
        return v instanceof String ? (String) v : def;
    }

    public synchronized long getLong(String key, long def) {
        Object v = data.get(key);
        return v instanceof Number ? ((Number) v).longValue() : def;
    }

    public synchronized boolean getBool(String key, boolean def) {
        Object v = data.get(key);
        return v instanceof Boolean ? (Boolean) v : def;
    }

    public synchronized Map<String, Object> getObject(String key) {
        return Json.asObject(data.get(key));
    }

    public synchronized void put(String key, Object value) {
        if (value == null) {
            if (data.remove(key) != null) dirty = true;
            return;
        }
        if (!value.equals(data.get(key))) {
            data.put(key, value);
            dirty = true;
        }
    }

    public synchronized boolean isDirty() {
        return dirty;
    }

    /** 有变化才落盘；返回是否真的写了。 */
    public synchronized boolean saveIfDirty() {
        if (!dirty) return false;
        return save();
    }

    public synchronized boolean save() {
        if (file == null) return false;
        try {
            File dir = file.getParentFile();
            if (dir != null) dir.mkdirs();
            File tmp = new File(file.getPath() + ".tmp");
            String json = Json.write(data);
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                OutputStreamWriter writer = new OutputStreamWriter(out, "UTF-8");
                writer.write(json);
                writer.flush();
                // 只 flush 只到内核页缓存，掉电仍可能留空文件。rename 之前必须落盘。
                out.getFD().sync();
            } finally {
                out.close();
            }
            if (file.exists() && !file.delete()) {
                // 早先这里退化成「直接覆盖」—— 那恰恰会写出半个文件，把上一条好数据也毁掉。
                // 覆盖语义比 rename 弱，宁可这次保存失败，让调用方下次重试。
                if (log != null) log.w("store", "无法删除旧文件，放弃本次保存以保住原数据");
                tmp.delete();
                return false;
            }
            if (!tmp.renameTo(file)) {
                if (log != null) log.w("store", "rename 失败，放弃本次保存");
                tmp.delete();
                return false;
            }
            dirty = false;
            return true;
        } catch (Throwable t) {
            if (log != null) log.e("store", t);
            return false;
        }
    }

    public synchronized String path() {
        return file == null ? "-" : file.getAbsolutePath();
    }

    public synchronized Map<String, Object> snapshot() {
        return new LinkedHashMap<String, Object>(data);
    }
}
