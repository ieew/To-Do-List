package com.todo.android.core.sync

import com.todo.android.core.domain.RecurrenceErrorCodes
import com.todo.android.core.network.ApiFailure
import com.todo.android.core.network.ApiResult
import com.todo.android.core.network.api.TemplateApi
import com.todo.android.core.network.apiCall
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * 模板来源的只读快照。
 *
 * 设备本地展开候选时，`template` 来源必须用「当前」的模板定义与修订：
 * 计划里的 `definition` 可能是创建时的旧快照，而服务端会拿 `candidate_revision`
 * 与模板当前修订比对，过期直接 `revision_conflict`。
 */
data class TemplateSnapshot(
    val templateId: String,
    /** 模板当前修订，提交时作为 `candidate_revision`。 */
    val revision: Int,
    /** 模板定义；缺失时本地展开会返回可识别的领域错误。 */
    val definition: JsonObject?,
)

/** 取模板快照的端口：抽成接口便于同步层单测用 fake，不必起 HTTP。 */
interface TemplateSource {
    suspend fun loadTemplate(workspaceId: String, templateId: String): ApiResult<TemplateSnapshot>
}

@Singleton
class RecurrenceTemplateSource @Inject constructor(
    private val api: TemplateApi,
    private val json: Json,
) : TemplateSource {
    override suspend fun loadTemplate(
        workspaceId: String,
        templateId: String,
    ): ApiResult<TemplateSnapshot> =
        when (val result = apiCall(json) { api.listTemplates(workspaceId) }) {
            is ApiResult.Success -> {
                val entry = result.value.templates.firstOrNull { it.id == templateId }
                if (entry == null) {
                    // 模板被删除或移出工作区：计划来源不可用，重试同样的请求不会成功。
                    ApiResult.Failure(
                        ApiFailure(
                            code = RecurrenceErrorCodes.TEMPLATE_NOT_FOUND,
                            message = "计划引用的模板已不存在，无法在本机生成候选",
                            retryable = false,
                        ),
                    )
                } else {
                    ApiResult.Success(
                        TemplateSnapshot(
                            templateId = templateId,
                            revision = entry.revision,
                            definition = entry.definition as? JsonObject,
                        ),
                    )
                }
            }

            is ApiResult.Failure -> result
        }
}
