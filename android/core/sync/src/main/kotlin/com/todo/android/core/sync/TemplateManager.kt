package com.todo.android.core.sync

import com.todo.android.core.domain.TemplateDefinitionParser
import com.todo.android.core.domain.TemplateErrorCodes
import com.todo.android.core.domain.TemplateNode
import com.todo.android.core.domain.TemplateOverrides
import com.todo.android.core.network.ApiFailure
import com.todo.android.core.network.ApiResult
import com.todo.android.core.network.api.TemplateApi
import com.todo.android.core.network.apiCall
import com.todo.android.core.network.wire.WireTemplateCopyRequest
import com.todo.android.core.network.wire.WireTemplateInstantiateRequest
import com.todo.android.core.network.wire.WireTemplateOverrides
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** 列表页展示用的模板快照：名称、修订与（可解析出的）节点结构。 */
data class TemplateSummary(
    val templateId: String,
    val name: String,
    val revision: Int,
    /** 本地解析出的节点；定义结构异常时为空列表（仍可直接实例化）。 */
    val nodes: List<TemplateNode> = emptyList(),
    /** 原始定义，实例化时不需要它（服务端自己读），只用于「预览」类展示。 */
    val definition: JsonObject? = null,
) {
    val nodeCount: Int get() = nodes.size
}

/** 实例化结果：主任务 ID 与本次写出的任务数。 */
data class TemplateInstantiateResult(
    val rootTaskId: String,
    val taskCount: Int,
    /** 同一 `command_id` 重试时为 false（返回已存在的树）。 */
    val created: Boolean,
    val templateRevision: Int,
)

/** 复制结果：副本 ID、来源模板 ID 与副本修订。 */
data class TemplateCopyResult(
    val templateId: String,
    val sourceTemplateId: String,
    /** 同一 `command_id` 重试时为 false（返回已存在的副本）。 */
    val created: Boolean,
    val revision: Int,
)

/**
 * 任务模板的仓库（协议 19.4）。
 *
 * 模板是服务端控制实体，客户端通过专用命令保存或实例化。
 * 实例化在服务端单个事务里写出整棵树并追加标准 op，之后由正常 pull 进本地投影，
 * 因此这里不做任何本地写入，调用方拿到 [TemplateInstantiateResult] 后触发一次同步。
 */
@Singleton
class TemplateManager @Inject constructor(
    private val api: TemplateApi,
    private val json: Json,
) {
    /** 列出工作区模板；服务端按修订倒序返回，这里保持原顺序（不重排）。 */
    suspend fun loadTemplates(workspaceId: String): ApiResult<List<TemplateSummary>> =
        when (val result = apiCall(json) { api.listTemplates(workspaceId) }) {
            is ApiResult.Success -> ApiResult.Success(
                result.value.templates.map { entry ->
                    val definition = entry.definition as? JsonObject
                    TemplateSummary(
                        templateId = entry.resolvedId,
                        name = entry.name.ifBlank { "未命名模板" },
                        revision = entry.revision,
                        nodes = TemplateDefinitionParser.parse(definition),
                        definition = definition,
                    )
                }.filter { it.templateId.isNotEmpty() },
            )

            is ApiResult.Failure -> result
        }

    suspend fun save(
        workspaceId: String,
        name: String,
        definition: JsonObject,
        commandId: String,
        templateId: String?,
        expectedRevision: Int?,
    ): ApiResult<JsonObject> = apiCall(json) {
        api.save(buildJsonObject {
            put("workspace_id", workspaceId)
            put("name", name)
            put("definition", definition)
            put("command_id", commandId)
            if (templateId != null) put("template_id", templateId)
            if (expectedRevision != null) put("expected_revision", expectedRevision)
        })
    }

    /**
     * 复制一份模板（协议 19.4 `POST /v1/templates/{template_id}/copy`）。
     *
     * 只复制模板定义与名称（`name` 为空时服务端用「原名（副本）」），
     * **不复制**引用它的重演计划：副本没有任何计划指向它，不会凭空多出定时任务。
     * 与 [save] 的区别是内容不用客户端往返：定义留在服务端，避免大模板来回传输。
     */
    suspend fun copyTemplate(
        workspaceId: String,
        templateId: String,
        name: String? = null,
        commandId: String = newCommandId(),
    ): ApiResult<TemplateCopyResult> {
        if (templateId.isBlank()) {
            return ApiResult.Failure(
                ApiFailure(
                    code = TemplateErrorCodes.TEMPLATE_NOT_FOUND,
                    message = "未选择模板",
                    retryable = false,
                ),
            )
        }
        val body = WireTemplateCopyRequest(
            workspaceId = workspaceId,
            commandId = commandId,
            name = name?.trim()?.takeIf { it.isNotEmpty() },
        )
        return when (val result = apiCall(json) { api.copy(templateId, body) }) {
            is ApiResult.Success -> ApiResult.Success(
                TemplateCopyResult(
                    templateId = result.value.templateId,
                    sourceTemplateId = result.value.sourceTemplateId,
                    created = result.value.created,
                    revision = result.value.revision,
                ),
            )

            is ApiResult.Failure -> result
        }
    }

    /**
     * 把模板实例化成一棵任务树。
     *
     * `commandId` 是幂等键：网络失败后用同一个 ID 重试不会生成第二棵树。
     * 覆盖项为空时不发送 `overrides`，避免给服务端塞空数组。
     */
    suspend fun instantiate(
        workspaceId: String,
        templateId: String,
        listId: String,
        overrides: TemplateOverrides = TemplateOverrides(),
        activate: Boolean = true,
        referenceMs: Long? = null,
        commandId: String = newCommandId(),
    ): ApiResult<TemplateInstantiateResult> {
        if (templateId.isBlank()) {
            return ApiResult.Failure(
                com.todo.android.core.network.ApiFailure(
                    code = com.todo.android.core.domain.TemplateErrorCodes.TEMPLATE_NOT_FOUND,
                    message = "未选择模板",
                    retryable = false,
                ),
            )
        }
        val body = WireTemplateInstantiateRequest(
            workspaceId = workspaceId,
            listId = listId,
            commandId = commandId,
            referenceMs = referenceMs,
            activate = activate,
            overrides = if (overrides.isEmpty) null else overrides.toWire(),
        )
        return when (val result = apiCall(json) { api.instantiate(templateId, body) }) {
            is ApiResult.Success -> ApiResult.Success(
                TemplateInstantiateResult(
                    rootTaskId = result.value.rootTaskId,
                    taskCount = result.value.taskCount,
                    created = result.value.created,
                    templateRevision = result.value.templateRevision,
                ),
            )

            is ApiResult.Failure -> result
        }
    }

    private fun TemplateOverrides.toWire(): WireTemplateOverrides = WireTemplateOverrides(
        title = title?.trim()?.takeIf { it.isNotEmpty() },
        notes = notes?.takeIf { it.isNotEmpty() },
        priority = priority?.takeIf { it.isNotBlank() },
        skipNodeIds = skipNodeIds.distinct(),
        deactivateNodeIds = deactivateNodeIds.distinct(),
        activateNodeIds = activateNodeIds.distinct(),
    )

    private fun newCommandId(): String = "tplcmd-" + UUID.randomUUID().toString().replace("-", "")
}
