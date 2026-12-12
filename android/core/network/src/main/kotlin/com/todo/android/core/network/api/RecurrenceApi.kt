package com.todo.android.core.network.api

import com.todo.android.core.network.wire.WireDeviceChallengeRequest
import com.todo.android.core.network.wire.WireDeviceChallengeResponse
import com.todo.android.core.network.wire.WireDeviceKeyRequest
import com.todo.android.core.network.wire.WireDeviceKeyResponse
import com.todo.android.core.network.wire.WireDeviceProveRequest
import com.todo.android.core.network.wire.WireDeviceProveResponse
import com.todo.android.core.network.wire.WireDeviceRunRequest
import com.todo.android.core.network.wire.WirePlanDeleteResponse
import com.todo.android.core.network.wire.WirePlanExecutorRequest
import com.todo.android.core.network.wire.WirePlanExecutorResponse
import com.todo.android.core.network.wire.WirePlanListResponse
import com.todo.android.core.network.wire.WirePlanQuotaRequest
import com.todo.android.core.network.wire.WirePlanQuotaResponse
import com.todo.android.core.network.wire.WirePlanRequestCancelResponse
import com.todo.android.core.network.wire.WirePlanRequestsResponse
import com.todo.android.core.network.wire.WirePlanRunRequest
import com.todo.android.core.network.wire.WirePlanRunResponse
import com.todo.android.core.network.wire.WirePlanRunsResponse
import com.todo.android.core.network.wire.WirePlanStatusRequest
import com.todo.android.core.network.wire.WirePlanStatusResponse
import com.todo.android.core.network.wire.WireSchedulePreview
import com.todo.android.core.network.wire.WireWorkspaceRequestsResponse
import kotlinx.serialization.json.JsonObject
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query

/**
 * 重演计划管理（协议 19.5）。
 *
 * 计划与轮次是服务端控制实体：这里读写都不会落进 op_log，客户端只负责展示与发命令。
 */
interface RecurrenceApi {
    @GET("v1/recurrence/plans")
    suspend fun listPlans(@Query("workspace_id") workspaceId: String): WirePlanListResponse

    @POST("v1/recurrence/schedule-preview")
    suspend fun previewSchedule(@Body body: JsonObject): WireSchedulePreview

    @POST("v1/recurrence/plans")
    suspend fun createPlan(@Body body: JsonObject): JsonObject

    @PATCH("v1/recurrence/plans/{plan_id}")
    suspend fun updatePlan(@Path("plan_id") planId: String, @Body body: JsonObject): JsonObject

    @POST("v1/recurrence/plans/{plan_id}/status")
    suspend fun setStatus(
        @Path("plan_id") planId: String,
        @Body body: WirePlanStatusRequest,
    ): WirePlanStatusResponse

    @POST("v1/recurrence/plans/{plan_id}/quota")
    suspend fun addQuota(
        @Path("plan_id") planId: String,
        @Body body: WirePlanQuotaRequest,
    ): WirePlanQuotaResponse

    @POST("v1/recurrence/plans/{plan_id}/run")
    suspend fun requestRun(
        @Path("plan_id") planId: String,
        @Body body: WirePlanRunRequest,
    ): WirePlanRunResponse

    /**
     * 列出计划的手动请求（协议 19.5）。
     *
     * 执行方用它发现自己要处理的轮次；非执行方用它在界面上显示「已排队」。
     */
    @GET("v1/recurrence/plans/{plan_id}/requests")
    suspend fun listRequests(
        @Path("plan_id") planId: String,
        @Query("workspace_id") workspaceId: String,
        @Query("include_handled") includeHandled: Boolean = false,
    ): WirePlanRequestsResponse

    /**
     * 一次取回整个工作区的手动请求，按计划 ID 分组。
     *
     * 计划列表用它替代逐计划查询（原先每个计划一次请求，计划多时是 N+1）；
     * 计划详情页只有一个计划，继续用 [listRequests]。
     */
    @GET("v1/recurrence/requests")
    suspend fun listWorkspaceRequests(
        @Query("workspace_id") workspaceId: String,
        @Query("include_handled") includeHandled: Boolean = false,
    ): WireWorkspaceRequestsResponse

    /** 取消一条还在等待的手动请求（只有发起者或 owner/editor 能取消）。 */
    @DELETE("v1/recurrence/plans/{plan_id}/requests/{request_id}")
    suspend fun cancelRequest(
        @Path("plan_id") planId: String,
        @Path("request_id") requestId: String,
        @Query("workspace_id") workspaceId: String,
    ): WirePlanRequestCancelResponse

    @POST("v1/recurrence/plans/{plan_id}/executor")
    suspend fun setExecutor(
        @Path("plan_id") planId: String,
        @Body body: WirePlanExecutorRequest,
    ): WirePlanExecutorResponse

    @GET("v1/recurrence/plans/{plan_id}/runs")
    suspend fun listRuns(
        @Path("plan_id") planId: String,
        @Query("workspace_id") workspaceId: String,
        @Query("limit") limit: Int = 50,
    ): WirePlanRunsResponse

    @DELETE("v1/recurrence/plans/{plan_id}")
    suspend fun deletePlan(
        @Path("plan_id") planId: String,
        @Query("workspace_id") workspaceId: String,
    ): WirePlanDeleteResponse

    /**
     * 绑定设备提交一轮（协议 19.7）。
     *
     * `X-Device-Proof` 必须是本设备的持有证明：服务端会校验它与 access token
     * 属于同一账号，且设备正是计划当前的执行方。
     */
    @POST("v1/recurrence/plans/{plan_id}/runs")
    suspend fun submitDeviceRun(
        @Path("plan_id") planId: String,
        @Header("X-Device-Proof") proofToken: String,
        @Body body: WireDeviceRunRequest,
    ): WirePlanRunResponse
}

/** 设备身份（协议 19.6）：登记公钥 → 取挑战 → 提交签名换短期证明。 */
interface DeviceApi {
    @POST("v1/devices/key")
    suspend fun registerKey(@Body body: WireDeviceKeyRequest): WireDeviceKeyResponse

    @POST("v1/devices/challenge")
    suspend fun challenge(@Body body: WireDeviceChallengeRequest): WireDeviceChallengeResponse

    @POST("v1/devices/prove")
    suspend fun prove(@Body body: WireDeviceProveRequest): WireDeviceProveResponse
}
