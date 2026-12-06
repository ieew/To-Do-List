package com.todo.android.core.dsh

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * 通道判活（§6.7）：App 主动问插件「你还活着吗」。
 *
 * 为什么不是插件定时心跳：插件上报要调 App 的 ContentProvider，而 provider 调用会把
 * 没运行的 App 进程拉起来 —— 主通道明明正常工作，却每 60 秒唤醒一次 App，和「省资源」
 * 直接冲突。反过来的方向则不会拉起任何人：插件进程死了就没人应答，超时即判定「不在」，
 * 正是我们要的信息。
 *
 * 广播双向限定：App 侧 setPackage 指明接收方，插件侧校验发送方 uid（见 Kit.fromTodoApp）。
 */
object ImeProbe {

    const val ACTION_CMD = "com.dshkit.CMD"
    const val IME_PACKAGE = DshContract.IME_HOST_PACKAGE

    /** 800ms：超过这个时间没应答就按「不在了」处理，App 立即接管。 */
    const val TIMEOUT_MS = 800L

    data class Result(
        /** 插件进程是否应答了（进程活着、receiver 还在）。 */
        val alive: Boolean = false,
        /** 插件自己说 MQTT 是连着的。alive 但没连，说明它在重连或卡住了。 */
        val connected: Boolean = false,
        val version: String = "",
        val protocol: Int = 0,
        val cursor: Long = 0,
        val lastPullAt: Long = 0,
    ) {
        /** 主通道可用：既要应答，也要真的连着。 */
        val healthy: Boolean get() = alive && connected
    }

    suspend fun probe(context: Context, timeoutMs: Long = TIMEOUT_MS): Result {
        val res = withTimeoutOrNull(timeoutMs) { await(context) }
        val out = res ?: Result(alive = false)
        // 判活是「静默失败」最容易发生的地方：没应答和「不该应答」看起来一样。
        // 这一行留给 logcat，出问题时能直接看到是没发出去还是发了没人回。
        android.util.Log.i(
            "dsh-probe",
            "alive=" + out.alive + " connected=" + out.connected + " version=" + out.version,
        )
        return out
    }

    private suspend fun await(context: Context): Result = suspendCancellableCoroutine { cont ->
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (!cont.isActive) return
                val code = resultCode
                // Kotlin 里 resultExtras 映射为方法，且要显式声明不需要修改
                val extras: Bundle? = getResultExtras(false)
                val json = extras?.getString("json").orEmpty()
                android.util.Log.i("dsh-probe", "raw=" + json.take(400))
                cont.resume(
                    if (code == Activity.RESULT_OK || code == 200) parse(json, alive = true)
                    else Result(alive = true, connected = false),
                )
            }
        }
        val intent = Intent(ACTION_CMD)
            .setPackage(IME_PACKAGE)
            .putExtra("op", "ping")
        val handler = Handler(Looper.getMainLooper())
        try {
            // 有序广播：插件的 onReceive 里 setResult(200, extras{"json": …})，我们把结果收回来
            context.sendOrderedBroadcast(
                intent,
                null,
                receiver,
                handler,
                Activity.RESULT_CANCELED,
                null,
                null,
            )
        } catch (_: Throwable) {
            if (cont.isActive) cont.resume(Result(alive = false))
        }
    }

    /**
     * AI 桥接剪贴板隔离开关。
     *
     * 交给插件执行：它有系统级剪贴板监听，本进程自己做不了「不上行」这件事。
     * App 只发信号并等回执，拿不到回执就说明插件没升级或没运行，隔离并未生效。
     *
     * @param on true 进入隔离（记住原剪贴板、停监听、清空），false 退出并还原
     * @return 插件是否确认执行；false 时调用方应提示用户隔离未生效
     */
    suspend fun setAiClipIsolation(
        context: Context,
        on: Boolean,
        timeoutMs: Long = TIMEOUT_MS,
    ): Boolean {
        val cmd = if (on) "clip.ai:on" else "clip.ai:off"
        val json = withTimeoutOrNull(timeoutMs) { sendCommand(context, cmd) } ?: run {
            android.util.Log.w("dsh-probe", "AI 隔离无回执：$cmd")
            return false
        }
        val ok = try {
            org.json.JSONObject(json).optBoolean("ok", false)
        } catch (_: Throwable) {
            // 收到应答但不是 JSON：旧插件不认识这个命令，按未生效处理。
            false
        }
        android.util.Log.i("dsh-probe", "AI 隔离 $cmd ok=$ok")
        return ok
    }

    /** 发一条带回执的命令广播；插件在 onReceive 里 setResult(200, extras{"json": …})。 */
    private suspend fun sendCommand(context: Context, action: String): String =
        suspendCancellableCoroutine { cont ->
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (!cont.isActive) return
                    val extras: Bundle? = getResultExtras(false)
                    cont.resume(extras?.getString("json").orEmpty())
                }
            }
            val intent = Intent(ACTION_CMD)
                .setPackage(IME_PACKAGE)
                .putExtra("action", action)
            try {
                context.sendOrderedBroadcast(
                    intent,
                    null,
                    receiver,
                    Handler(Looper.getMainLooper()),
                    Activity.RESULT_CANCELED,
                    null,
                    null,
                )
            } catch (_: Throwable) {
                if (cont.isActive) cont.resume("")
            }
        }

    /**
     * 插件 status() 的 JSON。解析失败但确实收到了应答，算「活着、状态未知」——
     * 旧插件不带 version/protocol 字段，不能因此判它不在。
     */
    private fun parse(json: String, alive: Boolean): Result {        if (json.isBlank()) return Result(alive = alive, connected = false)
        return try {
            val obj = org.json.JSONObject(json)
            // 老版本插件只有 `state`（"online"/"offline"/"stopped"/"revoked"），没有 `connected`。
            // 只读 connected 会把「在线」误判成「没连上」，于是 App 永远不让出主通道。
            val state = obj.optString("state", "")
            Result(
                alive = alive,
                connected = obj.optBoolean("connected", state == "online"),
                version = obj.optString("version", ""),
                protocol = obj.optInt("protocol", 0),
                cursor = obj.optLong("cursor", 0L),
                lastPullAt = obj.optLong("last_pull_at", 0L),
            )
        } catch (_: Throwable) {
            Result(alive = alive, connected = false)
        }
    }
}
