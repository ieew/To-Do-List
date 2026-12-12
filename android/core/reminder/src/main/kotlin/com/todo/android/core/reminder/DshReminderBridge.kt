package com.todo.android.core.reminder

import com.todo.android.core.data.ProjectionHolder
import com.todo.android.core.data.db.DshInboxDao
import com.todo.android.core.data.db.DshInboxEntity
import com.todo.android.core.data.db.TaskLocalDao
import com.todo.android.core.data.db.TaskLocalEntity
import com.todo.android.core.data.settings.SettingsStore
import com.todo.android.core.dsh.DshManager
import java.time.OffsetDateTime
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * dsh 降级通道的展示器（§6.1–6.3）。
 *
 * 数据来源是 `dsh_inbox` 表，不是内存里的消息流——这一条是 at-least-once 的关键：
 * 消息在 ack 之前就已经落库，进程在任何时刻被杀，下次启动 `flushPending()` 还能补上。
 * 内存流的角色降级成「有新消息了，去表里看看」的提示。
 *
 * 展示前仍要认领（`dsh_claim`）：两条通道可能同时收到同一条提醒（§8.1 允许短暂双连）。
 */
@Singleton
class DshReminderBridge @Inject constructor(
    private val dsh: DshManager,
    private val notifier: ReminderNotifier,
    private val settingsStore: SettingsStore,
    private val projectionHolder: ProjectionHolder,
    private val taskLocalDao: TaskLocalDao,
    private val inboxDao: DshInboxDao,
    private val json: Json,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun start() {
        scope.launch {
            dsh.messages.collect { flushPending() }
        }
        // 进程刚起来时先补一次：上次可能死在「已落库、未展示」之间。
        scope.launch { runCatching { flushPending() } }
    }

    /** 给没有协程作用域的入口（前台服务、provider）用：后台补一次，不等结果。 */
    fun kick() {
        scope.launch { runCatching { flushPending() } }
    }

    /** 把表里所有「未展示且没过期」的记录处理掉。可重入，重复调用不会重复弹。 */
    suspend fun flushPending() {
        val now = System.currentTimeMillis()
        val rows = runCatching { inboxDao.pending(now, 50) }.getOrNull() ?: return
        for (row in rows) {
            // 补显窗口：进程死久了再开机，不该把几小时前的通知一股脑弹出来。
            // 只记为 skipped（已处理、未展示），避免下次启动再试。
            if (now - row.receivedAt > CATCHUP_WINDOW_MS) {
                runCatching { inboxDao.markDisplayed(row.msgId, now, "skipped") }
                continue
            }
            val result = runCatching { display(row) }.getOrElse { "failed" }
            // 失败也记录：attempts 会 +1，但 displayed_at 不设，下次启动还会再试。
            if (result != "failed") {
                runCatching { inboxDao.markDisplayed(row.msgId, System.currentTimeMillis(), result) }
            }
        }
    }

    /** @return shown / skipped / failed */
    private suspend fun display(row: DshInboxEntity): String {
        if (row.kind != "notify") return "skipped"
        val payload = runCatching {
            json.parseToJsonElement(row.payload) as? JsonObject
        }.getOrNull() ?: return "skipped"

        return if (payload["type"]?.jsonPrimitive?.content == "reminder") {
            displayReminder(row, payload)
        } else {
            displayGeneric(row, payload)
        }
    }

    private suspend fun displayReminder(row: DshInboxEntity, payload: JsonObject): String {
        val taskId = payload["task_id"]?.jsonPrimitive?.content.orEmpty()
        val workspaceId = payload["workspace_id"]?.jsonPrimitive?.content.orEmpty()
        val rawRemindAt = payload["remind_at"]?.jsonPrimitive?.content.orEmpty()
        val remindAt = parseRfc3339(rawRemindAt) ?: 0L
        if (taskId.isEmpty()) return "skipped"

        val settings = settingsStore.current()
        val now = System.currentTimeMillis()
        val inDnd = settings.dndEnabled &&
            ReminderScheduler.isInDnd(now, settings.dndStart, settings.dndEnd)
        val projection = projectionHolder.projection.value
        val task = projection.tasks.firstOrNull { it.id == taskId }
        val title = payload["title"]?.jsonPrimitive?.content
            ?.takeIf { it.isNotBlank() }
            ?: task?.title
            ?: return "skipped"
        if (task?.done == true) return "skipped"
        // 分支关闭（自身或任一祖先）：降级通道同样不弹，也不写本地「已触发」记录。
        if (task != null && !task.effectiveEnabled) return "skipped"

        if (dsh.isImeModeActive()) delay(PRIMARY_GRACE_MS)
        val claimed = if (remindAt > 0) {
            dsh.claimReminder(workspaceId, taskId, remindAt, "app")
        } else {
            true
        }
        if (!claimed) return "skipped"

        // 免打扰 / 关闭通知时只记账，保证下次不重复补发。
        if (settings.notifications && !inDnd) {
            notifier.notifyReminder(taskId = taskId, title = title, catchUp = true)
        }
        if (remindAt > 0) {
            val current = taskLocalDao.get(taskId) ?: TaskLocalEntity(taskId)
            taskLocalDao.put(
                current.copy(
                    lastFiredAt = remindAt,
                    snoozeUntil = null,
                    firedSource = "server",
                    firedAt = now,
                ),
            )
        }
        return "shown"
    }

    /**
     * 通用通知（A5）：`kind=notify` 但不带任务语义的消息。
     *
     * 以前这里不认领，理由是「没有 key 可认」——那是错的：msg_id 就是 key。
     * 两条通道同时在线时（插件刚连上、App 还没来得及让出），同一条通知会弹两次；
     * 实测确实弹了两次。所以展示前用 `msg|msg_id` 走一次跨端认领（§8.1）。
     */
    private suspend fun displayGeneric(row: DshInboxEntity, payload: JsonObject): String {
        val settings = settingsStore.current()
        if (!settings.notifications) return "skipped"
        val now = System.currentTimeMillis()
        if (settings.dndEnabled && ReminderScheduler.isInDnd(now, settings.dndStart, settings.dndEnd)) {
            return "skipped"
        }
        val title = payload["title"]?.jsonPrimitive?.content.orEmpty()
        val body = payload["body"]?.jsonPrimitive?.content
            ?: payload["text"]?.jsonPrimitive?.content
            ?: payload["message"]?.jsonPrimitive?.content
            ?: ""
        if (title.isBlank() && body.isBlank()) return "skipped"
        // 主通道在时先让它认领：两条通道都收到同一条消息，认领是先到先得，
        // App 抢到就会变成「App 弹、插件不弹」，与用户预期相反。
        // 只等一小会儿——插件真不在时 App 照常兜底，宁可晚 2 秒也不漏。
        if (dsh.isImeModeActive()) delay(PRIMARY_GRACE_MS)
        // 认领失败（另一端已经弹过）就记账不弹；认领本身不可用时照常展示。
        if (!dsh.claimMessage(row.msgId, "app")) return "skipped"
        val url = payload["url"]?.jsonPrimitive?.content
        notifier.notifyGeneric(row.msgId, title, body, url)
        return "shown"
    }

    private companion object {
        /** 超过这么久还没展示的，开机时只记账不弹（§6.2）。 */
        const val CATCHUP_WINDOW_MS = 10L * 60_000L
        /** 主通道在线时，App 认领前先等这么久，把认领优先权让给插件。 */
        const val PRIMARY_GRACE_MS = 2_000L
    }

    private fun parseRfc3339(raw: String): Long? = runCatching {
        OffsetDateTime.parse(raw).toInstant().toEpochMilli()
    }.getOrNull()
}
