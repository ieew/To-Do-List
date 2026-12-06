package com.dshkit.mod;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;

import com.dshkit.core.Fingerprint;
import com.dshkit.core.Log;

import java.util.List;

/**
 * 剪贴板监听（本机 → 对端）。
 *
 * 三条防线：
 * 1. **防回流**：对端写进来的内容记下指纹，本机监听器看到同一指纹就直接丢；
 * 2. **短时去重**：同一段文字 2 秒内重复触发只发一次（有些应用会连续 setPrimaryClip）；
 * 3. **白/黑名单与大小**：`ignore_apps` 命中的包不传；超过 32 KiB 的文本不传。
 *
 * 安全性：只传文本，不传图片；`ignore_apps` 用来跳过银行/密码类应用。
 */
public final class ClipSource {

    public interface Listener {
        void onLocalClip(String text, String fp);
    }

    public interface PackageProvider {
        String currentPackage();
    }

    public static final int MAX_BYTES = 32 * 1024;
    /** 同一内容在这个窗口内不重复上行（键盘反复触发 onStartInput 时去抖）。 */
    private static final long REPEAT_SUPPRESS_MS = 60_000L;

    private final Context ctx;
    private final Log log;
    private final List<String> ignoreApps;
    private final Listener listener;
    private final PackageProvider packageProvider;
    private ClipboardManager cm;
    private ClipboardManager.OnPrimaryClipChangedListener watcher;
    private volatile boolean started;
    private volatile String lastRemoteFp = "";
    private volatile String lastSentFp = "";
    private volatile long lastSentAt;

    /**
     * AI 桥接隔离会话是否进行中。
     *
     * 待办 App 打开 AI 页面时置位：当场把用户原剪贴板存进 {@link #aiOrigText} 并停掉监听，
     * 页面关闭时再还原。期间无论 onChanged 还是 pushNow 都不上行，
     * 让 AI 页面的复制粘贴留在本机、不污染用户原有剪贴板。
     */
    private volatile boolean aiSession;
    /** 进入隔离时用户原本的剪贴板文本；只放内存不落盘（剪贴板内容属隐私）。 */
    private volatile String aiOrigText = "";
    /** 原本是否在监听，退出时按这个恢复，避免把用户主动关掉的同步又打开。 */
    private volatile boolean aiPrevStarted;

    public ClipSource(Context ctx, Log log, List<String> ignoreApps, Listener listener,
                      PackageProvider packageProvider) {
        this.ctx = ctx;
        this.log = log;
        this.ignoreApps = ignoreApps;
        this.listener = listener;
        this.packageProvider = packageProvider;
    }

    public synchronized void start() {
        if (started) return;
        try {
            cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) {
                log.w("clip", "没有 ClipboardManager，剪贴板同步关闭");
                return;
            }
            watcher = new ClipboardManager.OnPrimaryClipChangedListener() {
                @Override
                public void onPrimaryClipChanged() {
                    log.i("clip", "剪贴板变化回调");
                    try {
                        onChanged();
                    } catch (Throwable t) {
                        log.e("clip/listener", t);
                    }
                }
            };
            cm.addPrimaryClipChangedListener(watcher);
            started = true;
            log.i("clip", "剪贴板监听已启动");
        } catch (Throwable t) {
            log.e("clip/start", t);
        }
    }

    public synchronized void stop() {
        if (!started || cm == null || watcher == null) {
            started = false;
            return;
        }
        try {
            cm.removePrimaryClipChangedListener(watcher);
        } catch (Throwable ignored) {
        }
        started = false;
        log.i("clip", "剪贴板监听已停止");
    }

    public boolean isStarted() {
        return started;
    }

    /* ---------------------- AI 桥接剪贴板隔离 ---------------------- */

    /**
     * 进入 AI 隔离：记住原剪贴板 → 停监听 → 清空。
     *
     * 幂等：已经在会话中就只刷新一次状态，绝不覆盖 {@link #aiOrigText}，
     * 否则第二次进入会把 AI 内容误当成「用户的原始剪贴板」。
     *
     * @return 原剪贴板是否为文本（false 表示非文本，退出时无法还原原文）
     */
    public synchronized boolean beginAiSession() {
        if (aiSession) return true;
        aiSession = true;
        aiPrevStarted = started;
        aiOrigText = currentText();
        if (started) stop();
        // 清空剪贴板：让 AI 页面从「空」开始，用户不会误粘贴旧内容，
        // 同时原件已存在 aiOrigText，退出时还原。
        try {
            ClipboardManager manager = cm != null ? cm
                    : (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (manager != null) {
                manager.setPrimaryClip(ClipData.newPlainText("", ""));
            }
        } catch (Throwable t) {
            log.e("clip/ai-clear", t);
        }
        log.i("clip", "AI 隔离开始：原剪贴板 " + aiOrigText.length() + " 字，监听已停");
        return !aiOrigText.isEmpty();
    }

    /** 退出 AI 隔离：还原原剪贴板 → 按原状恢复监听。 */
    public synchronized void endAiSession() {
        if (!aiSession) return;
        aiSession = false;
        String orig = aiOrigText;
        aiOrigText = "";
        try {
            ClipboardManager manager = cm != null ? cm
                    : (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (manager != null) {
                manager.setPrimaryClip(ClipData.newPlainText("", orig));
                // 还原动作本身会触发一次变化回调，记成「对端写入」直接抑制，
                // 免得刚恢复监听就把用户原内容当成新复制同步出去。
                lastRemoteFp = Fingerprint.of(orig);
            }
        } catch (Throwable t) {
            log.e("clip/ai-restore", t);
        }
        if (aiPrevStarted) start();
        aiPrevStarted = false;
        log.i("clip", "AI 隔离结束：已还原 " + orig.length() + " 字");
    }

    public boolean isAiSession() {
        return aiSession;
    }

    /** 对端写进来的内容：记住指纹，监听器再看到就丢（防回流）。 */
    public void rememberRemote(String text) {
        lastRemoteFp = Fingerprint.of(text);
    }

    /**
     * 主动读一次剪贴板上行（键盘弹出时由主题钩子调用）。
     *
     * 为什么需要它：Android 10+ 的后台读限制下，只有**当前焦点应用**或**活跃的默认 IME**
     * 能读剪贴板。键盘没弹出时 `getPrimaryClip()` 返回空，监听回调会触发却读不到内容
     * （日志里就是「剪贴板变了但读不到内容」）。所以借 `onStartInput` 这个 IME 活跃的
     * 时机补一次同步 —— 用户复制完通常都会点输入框去粘贴，这一下正好把内容带上去。
     */
    /** 发送失败时调用：忘掉「已发过」的指纹，让同样的内容还能再试一次。 */
    public void forgetLastSent() {
        lastSentFp = "";
        lastSentAt = 0L;
    }

    public void pushNow() {
        // AI 隔离期间（并且顺带补上既有缺陷：这里原本完全不看 ignore_apps）一律不上行。
        if (aiSession) {
            log.i("clip", "主动同步跳过：AI 隔离中");
            return;
        }
        String text = currentText();
        if (text.isEmpty()) {
            log.w("clip", "主动同步：仍读不到剪贴板（此时非活跃 IME）");
            return;
        }
        String pkg = currentPackageSafe();
        if (!pkg.isEmpty() && ignoreApps != null && ignoreApps.contains(pkg)) {
            log.i("clip", "主动同步命中 ignore_apps，跳过：" + pkg);
            return;
        }
        String fp = Fingerprint.of(text);
        if (fp.equals(lastRemoteFp)) return;
        // 只做短时去抖：键盘会反复触发 onStartInput，但同一条内容几分钟后仍允许重试，
        // 否则一旦某次发送失败，这段内容就永远上不去了。
        if (fp.equals(lastSentFp)
                && System.currentTimeMillis() - lastSentAt < REPEAT_SUPPRESS_MS) {
            return;
        }
        if (!Fingerprint.fits(text, MAX_BYTES)) {
            log.w("clip", "主动同步：文本超过 " + MAX_BYTES + " 字节");
            return;
        }
        lastSentFp = fp;
        lastSentAt = System.currentTimeMillis();
        log.i("clip", "主动同步上行 " + text.length() + " 字");
        if (listener != null) listener.onLocalClip(text, fp);
    }

    /** 当前剪贴板文本；没有就返回空串。 */
    public String currentText() {
        try {
            ClipboardManager manager = cm != null ? cm
                    : (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (manager == null || manager.getPrimaryClip() == null) return "";
            ClipData clip = manager.getPrimaryClip();
            if (clip.getItemCount() == 0) return "";
            CharSequence text = clip.getItemAt(0).coerceToText(ctx);
            return text == null ? "" : text.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 当前前台包名；宿主没提供或异常时返回空串（此时 ignore_apps 不生效）。 */
    public String currentPackageSafe() {
        try {
            String pkg = packageProvider == null ? "" : packageProvider.currentPackage();
            return pkg == null ? "" : pkg;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private void onChanged() {
        if (!started) {
            log.w("clip", "剪贴板回调但监听未启动（started=false）");
            return;
        }
        if (aiSession) {
            log.i("clip", "剪贴板变化但 AI 隔离中，不上行");
            return;
        }
        String text = currentText();
        if (text.isEmpty()) {
            // Android 10+ 的读限制：只有默认 IME 或当前焦点应用能读剪贴板。
            // 这里留一条日志，否则「回调了但读不到」和「根本没回调」在日志上长得一模一样。
            log.w("clip", "剪贴板变了但读不到内容（非焦点/非默认 IME 时会这样）");
            return;
        }
        String fp = Fingerprint.of(text);
        if (fp.equals(lastRemoteFp)) {
            log.i("clip", "对端写入的内容回环，跳过");
            return;
        }
        long now = System.currentTimeMillis();
        if (fp.equals(lastSentFp) && now - lastSentAt < 2000) {
            log.i("clip", "同内容 2 秒内重复，跳过");
            return;
        }
        if (!Fingerprint.fits(text, MAX_BYTES)) {
            log.w("clip", "文本超过 " + MAX_BYTES + " 字节，不传");
            return;
        }
        String pkg = currentPackageSafe();
        if (!pkg.isEmpty() && ignoreApps != null && ignoreApps.contains(pkg)) {
            log.i("clip", "命中 ignore_apps，跳过：" + pkg);
            return;
        }
        lastSentFp = fp;
        lastSentAt = now;
        if (listener == null) {
            log.w("clip", "没有 listener，剪贴板上行无处可去");
            return;
        }
        log.i("clip", "上行派发 " + text.length() + " 字 fp=" + fp);
        listener.onLocalClip(text, fp);
    }
}
