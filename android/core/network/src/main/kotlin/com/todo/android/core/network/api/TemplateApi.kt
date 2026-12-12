package com.todo.android.core.network.api

import com.todo.android.core.network.wire.WireTemplateListResponse
import com.todo.android.core.network.wire.WireTemplateCopyRequest
import com.todo.android.core.network.wire.WireTemplateCopyResponse
import com.todo.android.core.network.wire.WireTemplateInstantiateRequest
import com.todo.android.core.network.wire.WireTemplateInstantiateResponse
import kotlinx.serialization.json.JsonObject
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query

/**
 * 任务模板（协议 19.4）。
 *
 * 设备执行的重演计划要在本地展开候选：`template` 来源必须先从服务端取到模板的
 * `definition` 与当前 `revision`（模板会被其它设备更新，不能只信计划里的快照）。
 * 模板本身由服务端版本化保存。
 */
interface TemplateApi {
    @GET("v1/templates")
    suspend fun listTemplates(@Query("workspace_id") workspaceId: String): WireTemplateListResponse

    @POST("v1/templates")
    suspend fun save(@Body body: JsonObject): JsonObject

    /**
     * 把模板原子实例化成一棵任务树（协议 19.4）。
     *
     * 服务端在单个事务里写出整棵树并追加标准 op，随后由正常 pull 进本地投影。
     * `command_id` 是幂等键：网络失败后用同一个 ID 重试不会生成第二棵树。
     */
    @POST("v1/templates/{template_id}/instantiate")
    suspend fun instantiate(
        @Path("template_id") templateId: String,
        @Body body: WireTemplateInstantiateRequest,
    ): WireTemplateInstantiateResponse

    /**
     * 复制一份模板（协议 19.4）。
     *
     * 只复制模板定义与名称，**不复制**引用它的重演计划：副本没有任何计划指向它，
     * 不会凭空多出定时任务。`command_id` 是幂等键，重试返回同一个副本。
     */
    @POST("v1/templates/{template_id}/copy")
    suspend fun copy(
        @Path("template_id") templateId: String,
        @Body body: WireTemplateCopyRequest,
    ): WireTemplateCopyResponse
}
