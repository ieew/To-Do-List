package com.todo.android.feature.ai

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.todo.android.core.ai.AiClient
import com.todo.android.core.ai.AiIntentApplier
import com.todo.android.core.ai.AiIntentParser
import com.todo.android.core.ai.AiIntentPlan
import com.todo.android.core.ai.AiKeyStore
import com.todo.android.core.ai.AiPromptBuilder
import com.todo.android.core.ai.AiRawResult
import com.todo.android.core.data.ProjectionHolder
import com.todo.android.core.data.settings.AiChannels
import com.todo.android.core.data.settings.AppSettings
import com.todo.android.core.data.settings.SettingsStore
import com.todo.android.core.dsh.ImeProbe
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class AiUiState(
    val input: String = "",
    val generating: Boolean = false,
    val intent: AiIntentPlan? = null,
    val error: String? = null,
    val settings: AppSettings = AppSettings(),
    val keyConfigured: Boolean = false,
    val confirmPending: Boolean = false,
    val imageCount: Int = 0,
    val toast: String? = null,
    val pendingImages: Int = 0,
    /** 当前通道（[AiChannels]），由用户上次的选择持久化而来。 */
    val channel: String = AiChannels.API,
    /** 已复制提示词、正在等网页版 AI 回复（此时才监听剪贴板）。 */
    val clipboardArmed: Boolean = false,
    /** 网页通道自己的一句话输入（用于生成提示词与召回相关任务）。 */
    val webInput: String = "",
    /** 每次自增都让 WebView 重新加载。 */
    val webReloadToken: Int = 0,
)
@HiltViewModel
class AiViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val client: AiClient,
    private val applier: AiIntentApplier,
    private val keyStore: AiKeyStore,
    private val projectionHolder: ProjectionHolder,
    private val settingsStore: SettingsStore,
) : ViewModel() {
    private data class Local(
        val input: String = "",
        val generating: Boolean = false,
        val intent: AiIntentPlan? = null,
        val error: String? = null,
        val confirmPending: Boolean = false,
        val imageDataUrls: List<String> = emptyList(),
        val toast: String? = null,
        val clipboardArmed: Boolean = false,
        val webInput: String = "",
        val webReloadToken: Int = 0,
    )

    private val local = MutableStateFlow(Local())
    private val keyConfigured = MutableStateFlow(false)

    val state: StateFlow<AiUiState> = combine(
        local,
        settingsStore.observe(),
        keyConfigured,
    ) { localState, settings, configured ->
        AiUiState(
            input = localState.input,
            generating = localState.generating,
            intent = localState.intent,
            error = localState.error,
            settings = settings,
            keyConfigured = configured,
            confirmPending = localState.confirmPending,
            imageCount = localState.imageDataUrls.size,
            toast = localState.toast,
            pendingImages = localState.imageDataUrls.size,
            channel = AiChannels.normalize(settings.aiChannel),
            clipboardArmed = localState.clipboardArmed,
            webInput = localState.webInput,
            webReloadToken = localState.webReloadToken,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AiUiState())

    init {
        viewModelScope.launch { keyConfigured.value = keyStore.hasKey() }
    }

    fun refreshKeyState() {
        viewModelScope.launch { keyConfigured.value = keyStore.hasKey() }
    }

    /* ----------------------- 剪贴板隔离 ----------------------- */

    private var isolationActive = false

    /**
     * 进入 AI 页面：请插件把剪贴板切到隔离空间。
     *
     * 插件会记住用户原剪贴板、停掉上行监听并清空剪贴板，退出时还原。
     * 拿不到插件回执说明隔离没生效（插件未升级/未运行），用 Toast 提示即可，
     * 不阻断使用——用户仍可手动复制，只是那份内容可能被同步出去。
     */
    fun enterAiPage() {
        if (isolationActive) return
        isolationActive = true
        viewModelScope.launch {
            val ok = runCatching {
                ImeProbe.setAiClipIsolation(context, on = true)
            }.getOrDefault(false)
            if (!ok) local.value = local.value.copy(toast = "剪贴板隔离未生效")
        }
    }

    /** 离开 AI 页面：请插件还原原剪贴板并恢复上行监听。 */
    fun leaveAiPage() {
        if (!isolationActive) return
        isolationActive = false
        viewModelScope.launch {
            runCatching { ImeProbe.setAiClipIsolation(context, on = false) }
        }
    }

    fun onInputChange(value: String) {
        local.value = local.value.copy(input = value)
    }

    fun onWebInputChange(value: String) {
        local.value = local.value.copy(webInput = value)
    }

    /* --------------------------- 通道切换 --------------------------- */

    /** 切换通道并立刻持久化，下次打开 AI 助手直接落到该页。 */
    fun setChannel(channel: String) {
        val normalized = AiChannels.normalize(channel)
        if (AiChannels.normalize(currentSettings().aiChannel) == normalized) return
        // 离开网页通道即停止等待回复，避免后台继续读剪贴板。
        if (normalized != AiChannels.WEB) {
            local.value = local.value.copy(clipboardArmed = false)
        }
        viewModelScope.launch { settingsStore.update { it.copy(aiChannel = normalized) } }
    }

    fun reloadWebPage() {
        local.value = local.value.copy(webReloadToken = local.value.webReloadToken + 1)
    }

    /* --------------------------- 网页桥接 --------------------------- */

    /**
     * 生成网页桥接用的提示词交给调用方写剪贴板。
     *
     * 返回 null 表示前置条件不足（已通过 toast 提示），UI 不必再复制。
     * 走 [AiChannels.WEB]：提示词里只有清单/标签与用户输入，**不含任何任务内容**——
     * 网页通道只用于新建任务，不需要读取用户的历史待办。
     */
    fun buildWebPrompt(): String? {
        val input = local.value.webInput.trim()
        if (input.isEmpty()) {
            local.value = local.value.copy(toast = "请先描述要做什么")
            return null
        }
        if (!currentSettings().aiEnabled) {
            local.value = local.value.copy(toast = "AI 助手已在设置中关闭")
            return null
        }
        val projection = projectionHolder.projection.value
        val built = AiPromptBuilder.build(
            projection = projection,
            nowMs = System.currentTimeMillis(),
            query = input,
            maxOperations = AiIntentParser.MAX_OPERATIONS,
            recallLimit = currentSettings().aiRecallLimit,
            channel = AiChannels.WEB,
        )
        return built.prompt
    }

    /** 「复制提示词」成功后调用：进入等待回复状态，开始监听剪贴板。 */
    fun onPromptCopied() {
        local.value = local.value.copy(clipboardArmed = true, toast = "提示词已复制，粘贴到下方输入框发送")
    }

    /**
     * 剪贴板里出现了疑似 AI 回复：本地解析后进入预览。
     *
     * @param manual 用户主动点「从剪贴板导入」时为 true：识别不到任务必须给出提示，
     *   否则用户不知道自己失败在哪。自动监听传 false，保持静默——
     *   避免用户复制任何带 "operations" 字眼的普通文本都被打扰。
     */
    fun importFromClipboard(text: String, manual: Boolean = false) {
        val clean = text.trim()
        if (clean.isEmpty()) {
            local.value = local.value.copy(
                clipboardArmed = false,
                toast = if (manual) "剪贴板是空的，请先复制 AI 返回的 JSON" else local.value.toast,
            )
            return
        }
        val projection = projectionHolder.projection.value
        val now = System.currentTimeMillis()
        val plan = AiIntentParser.parse(clean, projection, now, channel = AiChannels.WEB)
        if (plan.operations.isEmpty()) {
            local.value = local.value.copy(
                clipboardArmed = false,
                // 自动监听静默；手动触发要说清楚，否则用户会以为功能坏了。
                toast = if (manual) "没能识别出任务：请确认复制的是 AI 返回的 JSON（含 operations）" else local.value.toast,
            )
            return
        }
        local.value = local.value.copy(
            intent = plan,
            error = null,
            confirmPending = false,
            clipboardArmed = false,
            toast = "已导入 ${plan.operations.size} 条操作，确认后写入",
        )
    }

    fun disarmClipboard() {
        local.value = local.value.copy(clipboardArmed = false)
    }

    /* --------------------------- API 直连 --------------------------- */

    fun addImage(uri: Uri) {
        viewModelScope.launch {
            if (local.value.imageDataUrls.size >= ImageCompressor.MAX_IMAGES) {
                local.value = local.value.copy(toast = "最多添加 ${ImageCompressor.MAX_IMAGES} 张图片")
                return@launch
            }
            val dataUrl = withContext(Dispatchers.IO) { ImageCompressor.encode(context, uri) }
            if (dataUrl == null) {
                local.value = local.value.copy(toast = "图片读取失败或压缩后仍超过 5MB")
            } else {
                local.value = local.value.copy(imageDataUrls = local.value.imageDataUrls + dataUrl)
            }
        }
    }

    fun removeImages() {
        local.value = local.value.copy(imageDataUrls = emptyList())
    }

    fun generate() {
        val input = local.value.input.trim()
        if (input.isEmpty()) {
            local.value = local.value.copy(toast = "请先描述要做什么")
            return
        }
        val settings = settingsStore.currentSync()
        if (!settings.aiEnabled) {
            local.value = local.value.copy(toast = "AI 助手已在设置中关闭")
            return
        }
        viewModelScope.launch {
            if (!keyStore.hasKey()) {
                keyConfigured.value = false
                local.value = local.value.copy(error = "请先在「设置 → AI」配置 API 密钥")
                return@launch
            }
            local.value = local.value.copy(generating = true, error = null)
            val projection = projectionHolder.projection.value
            val now = System.currentTimeMillis()
            val built = AiPromptBuilder.build(
                projection = projection,
                nowMs = now,
                query = input,
                maxOperations = AiIntentParser.MAX_OPERATIONS,
                recallLimit = settings.aiRecallLimit,
                // API 直连要支持增删改，需要任务快照提供 task_id。
                channel = AiChannels.API,
            )
            when (
                val result = client.generateIntent(
                    endpoint = settings.aiEndpoint,
                    model = settings.aiModel,
                    systemPrompt = built.prompt,
                    userPrompt = input,
                    imageDataUrls = local.value.imageDataUrls,
                )
            ) {
                is AiRawResult.Success -> {
                    val intent = AiIntentParser.parse(result.content, projection, now, channel = AiChannels.API)
                    local.value = local.value.copy(generating = false, intent = intent, error = null)
                }

                is AiRawResult.Failure -> {
                    local.value = local.value.copy(generating = false, error = result.message)
                }
            }
        }
    }

    fun requestWrite() {
        val intent = local.value.intent ?: return
        // 危险操作必须先被设置项放行，与 Windows 的 ai_destructive_disabled 一致。
        // 只靠二次确认不够：开关默认关闭时，用户不该被「确认一下」推着删除任务。
        if (intent.hasDangerous && !currentSettings().aiAllowDestructive) {
            local.value = local.value.copy(
                error = "已关闭 AI 修改完成状态/删除任务，请在设置里开启后再试",
            )
            return
        }
        val threshold = settingsThreshold()
        // 危险操作（删除 / 标记完成）无论多少条都需两步确认，其余按阈值。
        val needConfirm = intent.hasDangerous || intent.operations.size >= threshold
        if (needConfirm && !local.value.confirmPending) {
            local.value = local.value.copy(confirmPending = true)
            return
        }
        writeNow()
    }

    fun cancelPlan() {
        local.value = local.value.copy(intent = null, error = null, confirmPending = false)
    }

    fun showToast(message: String?) {
        local.value = local.value.copy(toast = message)
    }

    private fun writeNow() {
        val intent = local.value.intent ?: return
        val projection = projectionHolder.projection.value
        val workspaceId = projection.activeWorkspaceId
        if (workspaceId.isEmpty()) {
            local.value = local.value.copy(toast = "当前没有可用工作区")
            return
        }
        viewModelScope.launch {
            val settings = currentSettings()
            // 网页通道的 op 记 deepseek-web，API 通道记设置里的模型名（与 docs/ai-local-integration.md 一致）。
            val model = if (intent.channel == AiChannels.WEB) {
                AiIntentPlan.WEB_SOURCE_MODEL
            } else {
                settings.aiModel
            }
            val result = applier.apply(
                workspaceId = workspaceId,
                operations = intent.operations,
                model = model,
                projection = projection,
            )
            val message = buildString {
                append("已执行 ").append(result.applied).append(" 条操作")
                if (result.warnings.isNotEmpty()) {
                    append("，").append(result.warnings.size).append(" 条被跳过")
                }
                append("；可在任务历史里逐条撤销")
            }
            local.value = local.value.copy(intent = null, toast = message, confirmPending = false)
        }
    }

    private fun settingsThreshold(): Int = currentSettings().aiConfirmThreshold.takeIf { it >= 1 } ?: 10

    private fun currentSettings(): AppSettings = settingsStore.currentSync()
}
