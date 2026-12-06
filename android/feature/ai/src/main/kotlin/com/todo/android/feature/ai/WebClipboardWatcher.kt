package com.todo.android.feature.ai

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import com.todo.android.core.ai.ClipboardCandidate
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.coroutines.coroutineContext

/** 轮询节奏：抖一下手指的延迟内也能读到新内容，又不会明显耗电。 */
private const val POLL_INTERVAL_MS = 900L

/**
 * 网页通道的剪贴板监听。
 *
 * 只在用户主动发起一次桥接会话时开启（点了「复制提示词」之后），离开网页标签页就关掉，
 * 不会在后台长期读剪贴板。
 *
 * 这里只做「按节奏读剪贴板」这一件 Android 专属的事；
 * 什么内容算候选、同一条会不会重复触发，全部由 [ClipboardCandidate] 判定——
 * 那是纯业务规则，放在 core:ai，按 `安卓端设计文档.md` 不得下沉到 feature 层。
 *
 * @param armed 是否处于「等 AI 回复」状态；false 时完全不读剪贴板
 * @param onCandidate 读到疑似意图 JSON 时回调（原始文本）
 */
@Composable
internal fun rememberWebClipboardWatcher(
    armed: Boolean,
    onCandidate: (String) -> Unit,
    clipboard: ClipboardManager = LocalClipboardManager.current,
) {
    // 用 rememberUpdatedState 而不是把 onCandidate 放进 LaunchedEffect 的 key：
    // 换 key 会重启轮询、丢掉「上次处理的签名」，而直接捕获又会拿到陈旧的 lambda。
    val handler by rememberUpdatedState(onCandidate)
    val lastSignature = remember { intArrayOf(Int.MIN_VALUE) }

    LaunchedEffect(armed) {
        if (!armed) return@LaunchedEffect
        while (coroutineContext.isActive) {
            delay(POLL_INTERVAL_MS)
            val text = runCatching { clipboard.getText()?.text }.getOrNull()
            if (!ClipboardCandidate.isCandidate(text, lastSignature[0].takeIf { it != Int.MIN_VALUE })) {
                continue
            }
            val clean = text!!.trim()
            lastSignature[0] = ClipboardCandidate.signature(clean)
            handler(clean)
            // 一次会话只消费一条回复，交给 UI 决定是否重新 arm。
            break
        }
    }
}

/** 复制文本到剪贴板；失败返回 false（部分输入法会占用剪贴板权限）。 */
internal fun ClipboardManager.copyText(text: String): Boolean = runCatching {
    setText(AnnotatedString(text))
    true
}.getOrElse { false }
