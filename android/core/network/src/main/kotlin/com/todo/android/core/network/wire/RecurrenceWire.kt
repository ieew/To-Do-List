package com.todo.android.core.network.wire

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * 重演计划与设备身份（协议第十九章 19.5–19.7）。
 *
 * 服务端返回的字段全部照实声明：网络层 Json 配置为 `ignoreUnknownKeys = false`，
 * 少一个字段就会反序列化失败——这是故意的，避免静默丢掉控制字段。
 * 数值字段按服务端实际类型声明（`count_limit` 由 `state.number` 产出 float）。
 */

@Serializable
data class WireSchedulePreview(
    val timezone: String,
    val occurrences: List<String>,
)

@Serializable
data class WireRecurrencePlan(
    @SerialName("plan_id") val planId: String = "",
    @SerialName("workspace_id") val workspaceId: String = "",
    val name: String = "",
    @SerialName("source_kind") val sourceKind: String = "inline",
    @SerialName("source_id") val sourceId: String? = null,
    @SerialName("list_id") val listId: String = "",
    @SerialName("mount_task_id") val mountTaskId: String? = null,
    val trigger: String = "manual",
    val cron: String? = null,
    val timezone: String? = null,
    @SerialName("count_limit") val countLimit: Double = -1.0,
    @SerialName("until_at") val untilAt: String? = null,
    @SerialName("skip_if_running") val skipIfRunning: Boolean = false,
    val definition: JsonElement? = null,
    @SerialName("executor_kind") val executorKind: String = "server",
    @SerialName("executor_id") val executorId: String? = null,
    val revision: Int = 1,
)

/** 计划列表项：计划定义 + 控制记录派生的运行状态。 */
@Serializable
data class WirePlanEntry(
    val plan: WireRecurrencePlan = WireRecurrencePlan(),
    val status: String = "active",
    @SerialName("status_reason") val statusReason: String? = null,
    @SerialName("executor_kind") val executorKind: String = "server",
    @SerialName("executor_id") val executorId: String? = null,
    @SerialName("executor_epoch") val executorEpoch: Int = 1,
    @SerialName("next_due_ms") val nextDueMs: Long? = null,
    @SerialName("count_used") val countUsed: Int = 0,
    val runs: Int = 0,
    @SerialName("paused_at_ms") val pausedAtMs: Long? = null,
    @SerialName("resumed_at_ms") val resumedAtMs: Long? = null,
    @SerialName("pending_executor_kind") val pendingExecutorKind: String? = null,
    @SerialName("pending_executor_id") val pendingExecutorId: String? = null,
)

@Serializable
data class WirePlanListResponse(
    @SerialName("workspace_id") val workspaceId: String = "",
    val plans: List<WirePlanEntry> = emptyList(),
)

@Serializable
data class WirePlanRun(
    @SerialName("run_id") val runId: String = "",
    @SerialName("plan_id") val planId: String = "",
    @SerialName("trigger_kind") val triggerKind: String = "",
    @SerialName("trigger_key") val triggerKey: String = "",
    @SerialName("scheduled_at_ms") val scheduledAtMs: Long = 0,
    @SerialName("source_revision") val sourceRevision: Double = 0.0,
    @SerialName("root_task_id") val rootTaskId: String? = null,
    val status: String = "",
    @SerialName("submitted_at") val submittedAt: String? = null,
)

@Serializable
data class WirePlanRunsResponse(
    @SerialName("plan_id") val planId: String = "",
    val runs: List<WirePlanRun> = emptyList(),
)

@Serializable
data class WirePlanStatusRequest(
    @SerialName("workspace_id") val workspaceId: String,
    /** `pause` 或 `resume`。 */
    val action: String,
)

@Serializable
data class WirePlanStatusResponse(
    @SerialName("plan_id") val planId: String = "",
    val status: String = "",
    @SerialName("next_due_ms") val nextDueMs: Long? = null,
)

@Serializable
data class WirePlanQuotaRequest(
    @SerialName("workspace_id") val workspaceId: String,
    val extra: Int,
    val resume: Boolean = false,
)

@Serializable
data class WirePlanQuotaResponse(
    @SerialName("plan_id") val planId: String = "",
    @SerialName("count_limit") val countLimit: Int = 0,
    val status: String = "",
)

@Serializable
data class WirePlanExecutorRequest(
    @SerialName("workspace_id") val workspaceId: String,
    /** `request` / `confirm` / `abort`。 */
    val action: String,
    @SerialName("executor_kind") val executorKind: String = "server",
    @SerialName("executor_id") val executorId: String? = null,
)

@Serializable
data class WirePlanExecutorResponse(
    @SerialName("plan_id") val planId: String = "",
    val status: String = "",
    @SerialName("executor_kind") val executorKind: String? = null,
    @SerialName("executor_id") val executorId: String? = null,
    @SerialName("executor_epoch") val executorEpoch: Int? = null,
)

@Serializable
data class WirePlanRunRequest(
    @SerialName("workspace_id") val workspaceId: String,
    @SerialName("request_id") val requestId: String,
)

/** 设备提交一轮：`trigger_kind` 为 `manual` 或 `cron`。 */
@Serializable
data class WireDeviceRunRequest(
    @SerialName("workspace_id") val workspaceId: String,
    @SerialName("trigger_kind") val triggerKind: String,
    @SerialName("trigger_key") val triggerKey: String,
    /**
     * 设备本地展开的候选树（协议 19.7）。
     *
     * 为空表示让服务端按计划来源自行展开；指定后服务端会校验结构、来源修订与 `id_map`，
     * 并采纳候选里给出的任务/步骤 ID。
     */
    val candidates: JsonElement? = null,
    /** 生成候选时依据的来源修订（模板来源必传，其他来源可为空）。 */
    @SerialName("candidate_revision") val candidateRevision: Int? = null,
    /** 模板内 `node_id` → 本地任务/步骤 ID。 */
    @SerialName("id_map") val idMap: Map<String, String>? = null,
)

@Serializable
data class WirePlanRunResponse(
    @SerialName("plan_id") val planId: String = "",
    @SerialName("run_id") val runId: String = "",
    @SerialName("root_task_id") val rootTaskId: String? = null,
    /** 同一 `trigger_key` 重试时为 false，并返回原轮次。 */
    val created: Boolean = false,
    val status: String = "",
    @SerialName("count_used") val countUsed: Int? = null,
    @SerialName("next_due_ms") val nextDueMs: Long? = null,
    /**
     * 计划由**另一台设备**执行时的排队回执（协议 19.5）：
     * 服务端不生成轮次，只把请求排进队列，返回 `{queued: true, request_id, status: "pending"}`。
     * 正常提交轮次时该字段缺省为 false。
     */
    val queued: Boolean = false,
    @SerialName("request_id") val requestId: String? = null,
    /** 排队回执自带的说明（"执行方不在线时会等待处理"）。 */
    val message: String? = null,
)

/** 一条待处理的手动请求（`GET /v1/recurrence/plans/{id}/requests`）。 */
@Serializable
data class WirePlanRequestEntry(
    @SerialName("request_id") val requestId: String = "",
    @SerialName("plan_id") val planId: String = "",
    @SerialName("workspace_id") val workspaceId: String = "",
    /** 发起者**用户 ID**（不是设备 ID）。 */
    @SerialName("requested_by") val requestedBy: String = "",
    @SerialName("trigger_key") val triggerKey: String = "",
    val status: String = "",
    @SerialName("created_at_ms") val createdAtMs: Long = 0,
    @SerialName("handled_at_ms") val handledAtMs: Long? = null,
    /** 处理完成时对应的轮次；未处理时为空。 */
    @SerialName("run_id") val runId: String? = null,
)

@Serializable
data class WirePlanRequestsResponse(
    @SerialName("plan_id") val planId: String = "",
    val requests: List<WirePlanRequestEntry> = emptyList(),
)

/**
 * 整个工作区的手动请求（`GET /v1/recurrence/requests`），按计划 ID 分组。
 *
 * 计划列表用它一次取回所有计划的排队状态，替代「每个计划各发一次」的 N+1；
 * 逐计划端点仍然保留给计划详情页（那里只有一个计划）。
 * 每组里的条目与逐计划端点同构，直接复用 [WirePlanRequestEntry]。
 */
@Serializable
data class WireWorkspaceRequestsResponse(
    @SerialName("workspace_id") val workspaceId: String = "",
    /** `plan_id` → 该计划的请求；服务端没有请求的计划不会出现在这里。 */
    val requests: Map<String, List<WirePlanRequestEntry>> = emptyMap(),
)

@Serializable
data class WirePlanRequestCancelResponse(
    @SerialName("request_id") val requestId: String = "",
    val status: String = "",
    val cancelled: Boolean = false,
)

/**
 * 模板实例化的临时调整（协议 19.4，服务端 `InstanceOverrides`）。
 *
 * 服务端用 `extra="forbid"` 的严格模型：这里不要塞协议以外的字段。
 */
@Serializable
data class WireTemplateOverrides(
    val title: String? = null,
    val notes: String? = null,
    /** `high` / `mid` / `low`。 */
    val priority: String? = null,
    /** 本次不包含的节点（连同子树）。 */
    @SerialName("skip_node_ids") val skipNodeIds: List<String> = emptyList(),
    /** 本次关闭的分支（仍会生成，之后可启用）。 */
    @SerialName("deactivate_node_ids") val deactivateNodeIds: List<String> = emptyList(),
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("activate_node_ids") val activateNodeIds: List<String> = emptyList(),
)

@Serializable
data class WireTemplateInstantiateRequest(
    @SerialName("workspace_id") val workspaceId: String,
    @SerialName("list_id") val listId: String,
    /** 幂等键：同一 `command_id` 重试返回同一棵树。 */
    @SerialName("command_id") val commandId: String,
    /** 模板里相对时间的基准时刻；不传用服务端当前时间。 */
    @SerialName("reference_ms") val referenceMs: Long? = null,
    /** false 时整棵树的分支关闭（预览后再启用）。 */
    val activate: Boolean = true,
    val overrides: WireTemplateOverrides? = null,
)

/** 实例化结果：`root_task_id` 是生成的主任务，`task_count` 是本次写出的任务数。 */
@Serializable
data class WireTemplateInstantiateResponse(
    @SerialName("root_task_id") val rootTaskId: String = "",
    /** 同一 `command_id` 重试时为 false（返回已存在的树）。 */
    val created: Boolean = false,
    @SerialName("task_count") val taskCount: Int = 0,
    @SerialName("template_revision") val templateRevision: Int = 0,
)

@Serializable
data class WirePlanDeleteResponse(
    @SerialName("plan_id") val planId: String = "",
    val deleted: Boolean = false,
)

// ---- 设备身份 ----

@Serializable
data class WireDeviceKeyRequest(
    @SerialName("device_id") val deviceId: String,
    /** 32 字节 Ed25519 公钥的十六进制（64 位）。 */
    @SerialName("public_key") val publicKey: String,
)

@Serializable
data class WireDeviceKeyResponse(
    @SerialName("device_id") val deviceId: String = "",
    @SerialName("public_key") val publicKey: String = "",
    @SerialName("updated_at_ms") val updatedAtMs: Long = 0,
)

@Serializable
data class WireDeviceChallengeRequest(
    @SerialName("device_id") val deviceId: String,
)

@Serializable
data class WireDeviceChallengeResponse(
    @SerialName("device_id") val deviceId: String = "",
    val nonce: String = "",
    @SerialName("expires_at_ms") val expiresAtMs: Long = 0,
)

@Serializable
data class WireDeviceProveRequest(
    @SerialName("device_id") val deviceId: String,
    val nonce: String,
    /** 对 `"{device_id}:{nonce}"` 的 64 字节 Ed25519 签名，128 位十六进制。 */
    val signature: String,
)

@Serializable
data class WireDeviceProveResponse(
    @SerialName("device_id") val deviceId: String = "",
    @SerialName("proof_token") val proofToken: String = "",
    @SerialName("expires_at_ms") val expiresAtMs: Long = 0,
)

/** 模板列表项（协议 19.4）：模板来源的候选需要用 `definition` 与 `revision` 本地展开。 */
@Serializable
data class WireTemplateEntry(
    val id: String = "",
    /**
     * 服务端当前返回的是 `id`；`template_id` 是协议文档里的别名。
     * 两者都声明，避免服务端字段改名时客户端直接解码失败。
     */
    @SerialName("template_id") val templateId: String? = null,
    val name: String = "",
    /** 模板描述（服务端目前不返回；有则展示，没有则忽略）。 */
    val description: String? = null,
    val revision: Int = 1,
    val definition: JsonElement? = null,
) {
    /** 实际模板 ID：优先 `id`，回退到 `template_id`。 */
    val resolvedId: String get() = id.ifBlank { templateId.orEmpty() }
}

@Serializable
data class WireTemplateListResponse(
    @SerialName("workspace_id") val workspaceId: String = "",
    val templates: List<WireTemplateEntry> = emptyList(),
)

/**
 * 复制模板（协议 19.4 `POST /v1/templates/{template_id}/copy`）。
 *
 * 服务端只复制模板定义与名称，**不复制**引用它的重演计划。
 * `command_id` 是幂等键；`name` 缺省时服务端用「原名（副本）」。
 */
@Serializable
data class WireTemplateCopyRequest(
    @SerialName("workspace_id") val workspaceId: String,
    @SerialName("command_id") val commandId: String,
    val name: String? = null,
)

/** 复制结果：`template_id` 是新副本，`source_template_id` 是原始模板。 */
@Serializable
data class WireTemplateCopyResponse(
    @SerialName("template_id") val templateId: String = "",
    @SerialName("source_template_id") val sourceTemplateId: String = "",
    /** 同一 `command_id` 重试时为 false（返回已存在的副本）。 */
    val created: Boolean = false,
    val revision: Int = 1,
)
