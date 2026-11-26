package com.todo.android.core.reminder

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 提醒通知的唯一出口：准点提醒与补发提醒共用同一套构建逻辑，
 * 避免两个入口（闹钟广播 / 重排补偿）产生不同样式。
 */
@Singleton
class ReminderNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    fun notifyReminder(
        taskId: String,
        title: String,
        catchUp: Boolean = false,
        overdueLabel: String? = null,
    ) {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(ReminderReceiver.EXTRA_TASK_ID, taskId)
        }
        val contentIntent = launch?.let {
            PendingIntent.getActivity(
                context,
                taskId.hashCode(),
                it,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val text = if (overdueLabel != null) "$title · $overdueLabel" else title
        val notification = NotificationCompat.Builder(context, ReminderReceiver.CHANNEL_REMINDER)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(if (catchUp) "补发提醒" else "任务提醒")
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .addAction(0, "稍后 10 分钟", snoozeIntent(taskId, 10))
            .addAction(0, "稍后 1 小时", snoozeIntent(taskId, 60))
            .build()
        context.getSystemService(NotificationManager::class.java)
            ?.notify(taskId.hashCode(), notification)
    }

    /**
     * 通用通知（§6.3 A5）：dsh 通道上非 reminder 的消息也要能被看见。
     *
     * 之前这类消息到了 App 这边只进 SharedFlow，没人展示，等于「推送成功但用户永远看不到」。
     * 没有任务语义，所以不认领、不带稍后动作，点开就是 url（如果有）。
     */
    fun notifyGeneric(msgId: String, title: String, body: String, url: String?) {
        val contentIntent = url?.takeIf { it.isNotBlank() }?.let { link ->
            runCatching {
                PendingIntent.getActivity(
                    context,
                    msgId.hashCode(),
                    Intent(Intent.ACTION_VIEW, Uri.parse(link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }.getOrNull()
        }
        val notification = NotificationCompat.Builder(context, ReminderReceiver.CHANNEL_REMINDER)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title.ifBlank { "待办提醒" })
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .apply { if (contentIntent != null) setContentIntent(contentIntent) }
            .build()
        context.getSystemService(NotificationManager::class.java)?.notify(msgId.hashCode(), notification)
    }

    /** 通知上的「稍后提醒」：只推迟本地响铃，不改任务的 remind_at。 */
    private fun snoozeIntent(taskId: String, minutes: Int): PendingIntent {
        val intent = Intent(context, ReminderSnoozeReceiver::class.java).apply {
            data = Uri.parse("todo://reminder/snooze/$taskId/$minutes")
            putExtra(ReminderSnoozeReceiver.EXTRA_TASK_ID, taskId)
            putExtra(ReminderSnoozeReceiver.EXTRA_MINUTES, minutes)
        }
        return PendingIntent.getBroadcast(
            context,
            "$taskId#$minutes".hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** 把毫秒差格式化成「已逾期 X 分钟 / X 小时」。 */
    fun overdueLabel(lateByMs: Long): String? = when {
        lateByMs < 60_000L -> null
        lateByMs < 3_600_000L -> "已逾期 ${lateByMs / 60_000L} 分钟"
        lateByMs < 86_400_000L -> "已逾期 ${lateByMs / 3_600_000L} 小时"
        else -> "已逾期 ${lateByMs / 86_400_000L} 天"
    }
}
