package com.dshkit.mod;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

import com.dshkit.core.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

/**
 * 待办面板的数据出口：通过 ContentProvider 调待办 App（`com.todo.android`）。
 *
 * 契约见 `To-Do-List/docs/ime-push-client.md` 第十七节。这里只做三件事：
 * 查两类任务、快速添加、勾选完成；不碰删除/编辑/成员。
 *
 * 所有方法都可能抛异常：provider 不存在（App 未装）→ IllegalArgumentException；
 * 调用方被拒 → SecurityException。由面板层转成「待办不可用」。
 */
public final class TodoClient {

    public static final String AUTHORITY = "com.todo.android.ime";
    public static final Uri TASKS_URI = Uri.parse("content://" + AUTHORITY + "/tasks");

    public static final String SCOPE_WAITING = "waiting";
    public static final String SCOPE_UPCOMING = "upcoming";
    /** 已完成：App 只返回最近 3 个自然日完成的，按完成时间倒序。 */
    public static final String SCOPE_COMPLETED = "completed";
    public static final int DEFAULT_LIMIT = 20;
    /** 已完成默认展示 3 条；点一次「加载更多」多要 4 条（与 App 端契约一致）。 */
    public static final int COMPLETED_DEFAULT = 3;
    public static final int COMPLETED_STEP = 4;

    private static final String COL_TASK_ID = "task_id";
    private static final String COL_TITLE = "title";
    private static final String COL_START_AT = "start_at";
    private static final String COL_DUE_AT = "due_at";
    private static final String COL_LIST_NAME = "list_name";
    private static final String COL_OVERDUE = "overdue";
    /** 完成时间；未完成的任务是 0。只有 completed 列表会用到。 */
    private static final String COL_COMPLETED_AT = "completed_at";
    /** 已完成总条数，走 cursor extras（只有 completed 带）。 */
    private static final String EXTRA_TOTAL = "total";

    private final Context ctx;
    private final Log log;

    public TodoClient(Context ctx) {
        this.ctx = ctx;
        this.log = new Log(new java.io.File(ctx.getFilesDir(), "dsh-kit"));
    }

    public static final class Task {
        public final String id;
        public final String title;
        public final String listName;
        public final long startAt;
        public final long dueAt;
        public final boolean overdue;
        /** 完成时间；未完成的是 0。 */
        public final long completedAt;

        Task(String id, String title, String listName, long startAt, long dueAt,
             boolean overdue, long completedAt) {
            this.id = id;
            this.title = title;
            this.listName = listName;
            this.startAt = startAt;
            this.dueAt = dueAt;
            this.overdue = overdue;
            this.completedAt = completedAt;
        }
    }

    /** 一页查询结果。{@code total} 只有 completed 有值，其余为 -1。 */
    public static final class Page {
        public final List<Task> tasks;
        public final int total;

        Page(List<Task> tasks, int total) {
            this.tasks = tasks;
            this.total = total;
        }
    }

    public static final class Failure {
        /** 没问题（或还没调用过）。 */
        public static final String NONE = "NONE";
        /**
         * 系统里找不到这个 provider：App 没装、被系统冻结/停用，
         * 或者刚被杀掉、正在冷启动的竞态窗口里。
         */
        public static final String NO_PROVIDER = "NO_PROVIDER";
        /** binder 调用超时：App 冷启动太慢，或卡在初始化里。 */
        public static final String TIMEOUT = "TIMEOUT";
        /** 调用被拒：provider 在，但没放行我们（版本不匹配之类）。 */
        public static final String REJECTED = "REJECTED";
        /** App 明确说没授权输入法通道——这是业务状态，不是故障。 */
        public static final String UNAUTHORIZED = "UNAUTHORIZED";

        private Failure() {
        }
    }

    /** 最近一次带超时调用的失败原因；成功时为 NONE。 */
    private volatile String lastFailure = Failure.NONE;

    public String lastFailure() {
        return lastFailure;
    }

    /** 把失败码翻译成人话，面板和状态栏都用它。 */
    public static String describe(String failure) {
        if (Failure.NO_PROVIDER.equals(failure)) return "待办 App 未就绪（可能在启动或被系统停用）";
        if (Failure.TIMEOUT.equals(failure)) return "待办 App 响应超时";
        if (Failure.REJECTED.equals(failure)) return "待办 App 拒绝调用（版本不匹配？）";
        if (Failure.UNAUTHORIZED.equals(failure)) return "待办 App 未授权输入法通道";
        return "";
    }

    /** 这两种是「App 还没就绪」，值得再叫一次；其它重试也没用。 */
    public static boolean isWorthRetry(String failure) {
        return Failure.NO_PROVIDER.equals(failure) || Failure.TIMEOUT.equals(failure);
    }

    private String classify(Throwable t) {
        if (t instanceof SecurityException) return Failure.REJECTED;
        // AMS 找不到 provider 时抛的是 IllegalArgumentException("Unknown URL …")；
        // 进程刚死又马上被调用时也可能拿到 IllegalStateException / DeadObjectException。
        if (t instanceof IllegalArgumentException || t instanceof IllegalStateException
                || t instanceof android.os.RemoteException) {
            return Failure.NO_PROVIDER;
        }
        String msg = t.getMessage() == null ? "" : t.getMessage();
        if (msg.contains("Unknown URL") || msg.contains("provider")) return Failure.NO_PROVIDER;
        return Failure.REJECTED;
    }

    /**
     * 单次调用最多等这么久。
     *
     * App 没在跑时 ContentProvider 调用会触发它冷启动，binder 就一直挂着——
     * 不设上限的话，面板会永远转圈、Session 会一直等，用户只看到「卡住」。
     */
    private static final long CALL_TIMEOUT_MS = 2000L;
    /** 失败后隔一小会儿重试：第一次调用已经把 App 进程拉起来了，第二次通常立刻命中。 */
    private static final long RETRY_DELAY_MS = 350L;

    /**
     * 在守护线程里跑一次跨进程调用，最多等 {@code ms}。
     *
     * binder 调用没法真正取消，超时只是让我们不再等；线程是 daemon 的，不会拖住进程退出。
     */
    private <T> T withTimeout(final String what, long ms, final Callable<T> body) {
        final Object[] box = new Object[1];
        final Throwable[] err = new Throwable[1];
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    box[0] = body.call();
                } catch (Throwable t) {
                    err[0] = t;
                }
            }
        }, "dsh-" + what);
        worker.setDaemon(true);
        long start = System.currentTimeMillis();
        worker.start();
        try {
            worker.join(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            lastFailure = Failure.TIMEOUT;
            throw new IllegalStateException("待办调用被中断：" + what);
        }
        if (worker.isAlive()) {
            lastFailure = Failure.TIMEOUT;
            log.w("todo/" + what, "超时 " + (System.currentTimeMillis() - start) + "ms");
            throw new IllegalStateException("待办 App 响应超时");
        }
        if (err[0] != null) {
            lastFailure = classify(err[0]);
            throw err[0] instanceof RuntimeException ? (RuntimeException) err[0]
                    : new IllegalStateException(err[0]);
        }
        lastFailure = Failure.NONE;
        @SuppressWarnings("unchecked")
        T out = (T) box[0];
        return out;
    }

    private void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 读一类任务；scope 见 {@link #SCOPE_WAITING}/{@link #SCOPE_UPCOMING}/{@link #SCOPE_COMPLETED}。 */
    public List<Task> query(final String scope, final int limit) {
        return queryPage(scope, limit).tasks;
    }

    /** 同 {@link #query}，但还要拿到 completed 的总条数。 */
    public Page queryPage(final String scope, final int limit) {
        try {
            return queryOnce(scope, limit);
        } catch (RuntimeException e) {
            // 只有「App 还没就绪」才值得再叫一次。而且这一次重试本身也是一种唤醒：
            // ContentProvider 调用会触发 App 冷启动，第二次调用通常就直接命中。
            if (!isWorthRetry(lastFailure)) throw e;
            log.w("todo/query", "第一次没拿到（" + lastFailure + "），重试一次 scope=" + scope);
            sleepQuietly(RETRY_DELAY_MS);
            return queryOnce(scope, limit);
        }
    }

    private Page queryOnce(final String scope, final int limit) {
        final Uri uri = TASKS_URI.buildUpon()
                .appendQueryParameter("scope", scope)
                .appendQueryParameter("limit", String.valueOf(limit))
                .build();
        return withTimeout("query", CALL_TIMEOUT_MS, new Callable<Page>() {
            @Override
            public Page call() {
                List<Task> out = new ArrayList<Task>();
                Cursor c = null;
                try {
                    c = ctx.getContentResolver().query(uri, null, null, null, null);
                    if (c == null) throw new IllegalStateException("待办 App 没有返回数据");
                    int iId = c.getColumnIndex(COL_TASK_ID);
                    int iTitle = c.getColumnIndex(COL_TITLE);
                    int iStart = c.getColumnIndex(COL_START_AT);
                    int iDue = c.getColumnIndex(COL_DUE_AT);
                    int iList = c.getColumnIndex(COL_LIST_NAME);
                    int iOverdue = c.getColumnIndex(COL_OVERDUE);
                    int iDone = c.getColumnIndex(COL_COMPLETED_AT);
                    while (c.moveToNext()) {
                        out.add(new Task(
                                iId < 0 ? "" : c.getString(iId),
                                iTitle < 0 ? "" : c.getString(iTitle),
                                iList < 0 ? "" : c.getString(iList),
                                iStart < 0 ? 0L : c.getLong(iStart),
                                iDue < 0 ? 0L : c.getLong(iDue),
                                iOverdue >= 0 && c.getInt(iOverdue) == 1,
                                iDone < 0 ? 0L : c.getLong(iDone)));
                    }
                    // 总数是可选能力：老版本 App 不带 extras，这里保持 -1（面板就不显示分母）。
                    int total = -1;
                    Bundle extras = c.getExtras();
                    if (extras != null) total = extras.getInt(EXTRA_TOTAL, -1);
                    return new Page(out, total);
                } finally {
                    if (c != null) c.close();
                }
            }
        });
    }

    /** 快速添加；返回新任务 id（不需要时忽略）。 */
    public String add(final String title) {
        final ContentValues cv = new ContentValues();
        cv.put("title", title);
        Uri uri;
        try {
            // 写操作不自动重试：超时并不代表没写进去，重试可能插出两条。
            uri = withTimeout("add", CALL_TIMEOUT_MS, new Callable<Uri>() {
                @Override
                public Uri call() {
                    return ctx.getContentResolver().insert(TASKS_URI, cv);
                }
            });
        } catch (Throwable t) {
            // 以前这里什么都不记：写失败在插件侧完全静默，只能靠「列表没变」猜。
            log.e("todo/add", t);
            throw t instanceof RuntimeException ? (RuntimeException) t
                    : new IllegalStateException(t);
        }
        String id = uri == null ? null : uri.getLastPathSegment();
        if (id == null) log.w("todo/add", "provider 返回 null（未写入）title=" + title.length() + "字");
        else log.i("todo/add", "已添加 " + id);
        return id;
    }

    /** 勾选/取消完成。 */
    public boolean setDone(final String taskId, final boolean done) {
        final Bundle input = new Bundle();
        input.putBoolean("done", done);
        boolean ok;
        try {
            Bundle out = withTimeout("done", CALL_TIMEOUT_MS, new Callable<Bundle>() {
                @Override
                public Bundle call() {
                    return ctx.getContentResolver().call(TASKS_URI, "set_done", taskId, input);
                }
            });
            ok = out != null && out.getBoolean("ok", false);
        } catch (Throwable t) {
            log.e("todo/done", t);
            throw t instanceof RuntimeException ? (RuntimeException) t
                    : new IllegalStateException(t);
        }
        if (!ok) log.w("todo/done", "set_done 未成功 task=" + taskId + " done=" + done);
        return ok;
    }

    /** 删除任务（App 端写 `__deleted` 墓碑）。插件侧调用前必须二次确认。 */
    public boolean delete(final String taskId) {
        Bundle out = withTimeout("delete", CALL_TIMEOUT_MS, new Callable<Bundle>() {
            @Override
            public Bundle call() {
                return ctx.getContentResolver().call(TASKS_URI, "delete_task", taskId, new Bundle());
            }
        });
        return out != null && out.getBoolean("ok", false);
    }

    /** 探测 App 是否提供了这个 provider（供面板提示用）。 */
    public boolean available() {
        try {
            query(SCOPE_WAITING, 1);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------ dsh 数据通道

    /**
     * 取 App 授权信息。
     *
     * 不再返回 null：拿不到时返回只带 {@code _failure} 的 map。调用方据此区分
     * 「App 没响应」和「App 说没授权」——以前两种都只报「未授权」，用户看到的就是卡住。
     */
    public java.util.Map<String, Object> dshAuthorize() {
        java.util.Map<String, Object> map = new java.util.LinkedHashMap<String, Object>();
        Bundle out;
        try {
            out = dshCallWithTimeout("dsh_authorize", null, null, AUTH_TIMEOUT_MS);
        } catch (RuntimeException e) {
            log.w("todo/auth", "取授权失败：" + lastFailure + "：" + e.getMessage());
            map.put("_failure", lastFailure);
            return map;
        }
        if (out == null) {
            // provider 在、但没按契约给数据：按「未授权」算，别再猜成没就绪。
            log.w("todo/auth", "dsh_authorize 返回空 Bundle");
            map.put("_failure", Failure.UNAUTHORIZED);
            return map;
        }
        for (String key : out.keySet()) {
            map.put(key, out.get(key));
        }
        return map;
    }

    /** 续期后回写轮换后的凭证。 */
    public void dshUpdateCredential(String credential, long expiresAt) {
        Bundle input = new Bundle();
        input.putString("credential", credential);
        input.putLong("credential_expires_at", expiresAt);
        dshCall("dsh_credential_update", input);
    }

    /** 回写 MQTT 连接状态与版本（设置页展示 + §3.0.1 版本协商）。 */
    public void dshReport(boolean connected, String error, String version, int protocol) {
        Bundle input = new Bundle();
        input.putBoolean("connected", connected);
        input.putString("error", error == null ? "" : error);
        input.putString("version", version == null ? "" : version);
        input.putInt("protocol", protocol);
        dshCall("dsh_status", input);
    }

    /**
     * 通用消息认领（§8.1）：同一条 msg_id 只允许一端展示。
     * 返回 false 表示 App 已经展示过这条，插件应跳过。
     */
    public boolean dshClaimMessage(String msgId) {
        if (msgId == null || msgId.isEmpty()) return true;
        Bundle input = new Bundle();
        input.putString("msg_id", msgId);
        Bundle out = dshCall("dsh_claim_message", input);
        // 拿不到结果（provider 不可用/超时）就自己展示：宁可重复，也不要两边都不弹
        return out == null || out.getBoolean("claimed", true);
    }

    /** 收到 nudge 时唤醒 App 立即 pull。 */
    public void dshNudge() {
        dshCall("dsh_nudge", new Bundle());
    }

    /** 数据变更信号：把 seq 与受影响工作区转给 App，由它跑 op 同步。 */
    public void dshSync(long seq, String workspacesCsv) {
        Bundle input = new Bundle();
        input.putLong("sync_seq", seq);
        input.putString("sync_ws", workspacesCsv == null ? "" : workspacesCsv);
        dshCall("dsh_sync", input);
    }

    /** §8.1：主通道认领最多等这么久，超时就自己展示（宁可重复，不要都不弹）。 */
    private static final long CLAIM_TIMEOUT_MS = 800L;

    /**
     * 展示提醒前认领：返回 false 表示**明确被告知**另一方（App）已经弹过，插件应跳过。
     *
     * claim 是去重优化，不是正确性依赖（§8.1）。provider 不可用、超时、返回缺字段，
     * 一律当作「没抢到但也没人认领」→ 插件自己展示。把展示能力押在 App 进程能被拉起上，
     * 等于让主通道跟着最弱的一环走，这与 §3.0 的分级前提冲突。
     *
     * 这里额外加 800ms 超时：ContentResolver.call 会跨进程等 App 响应，而 App 可能正在冷启动，
     * 不设上限会把「立即弹」拖成「十几秒后才弹」。
     */
    public boolean dshClaimReminder(String taskId, String workspaceId, long remindAt) {
        final Bundle input = new Bundle();
        input.putString("task_id", taskId);
        input.putString("workspace_id", workspaceId);
        input.putLong("remind_at", remindAt);
        final Bundle[] box = new Bundle[1];
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                box[0] = dshCall("dsh_claim_reminder", input);
            }
        }, "dsh-claim");
        worker.setDaemon(true);
        long start = System.currentTimeMillis();
        worker.start();
        try {
            worker.join(CLAIM_TIMEOUT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return true;
        }
        Bundle out = box[0];
        if (out == null) {
            long waited = System.currentTimeMillis() - start;
            if (waited >= CLAIM_TIMEOUT_MS) {
                // 没有 log 就没法解释「为什么两边都弹了」，这条日志是后续排障的入口
                android.util.Log.i("dsh-kit", "claim 超时 " + waited + "ms，插件自行展示 task=" + taskId);
            }
            return true;
        }
        return out.getBoolean("claimed", true);
    }

    /** 取授权的超时：App 冷启动 + Room 打开，3 秒还不回来就按「没就绪」处理。 */
    private static final long AUTH_TIMEOUT_MS = 3000L;

    private Bundle dshCallWithTimeout(final String method, final String arg,
                                      final Bundle extras, long ms) {
        return withTimeout("dsh", ms, new Callable<Bundle>() {
            @Override
            public Bundle call() {
                return ctx.getContentResolver().call(TASKS_URI, method, arg, extras);
            }
        });
    }

    private Bundle dshCall(String method, Bundle extras) {
        try {
            return ctx.getContentResolver().call(TASKS_URI, method, null, extras);
        } catch (Throwable t) {
            return null;
        }
    }
}
