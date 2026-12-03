package com.todo.android.core.network.wire

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
data class RecoveryRequest(
    val username: String,
    val password: String,
    @SerialName("expected_user_id") val expectedUserId: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("request_id") val requestId: String,
    @SerialName("base_seq") val baseSeq: Long?,
    val ops: List<WireOpOut>,
)

@Serializable
data class RecoveryChoice(val id: String, val version: String, val choice: String)

@Serializable
data class RecoveryResolveRequest(
    @SerialName("resolution_token") val resolutionToken: String,
    val choices: List<RecoveryChoice>,
)

@Serializable
data class RecoveryConflict(
    val id: String,
    val version: String,
    val reason: String,
    @SerialName("workspace_id") val workspaceId: String,
    @SerialName("entity_type") val entityType: String,
    @SerialName("entity_id") val entityId: String,
    @SerialName("entity_name") val entityName: String? = null,
    val field: String,
    @SerialName("op_ids") val opIds: List<String>,
    @SerialName("can_keep_local") val canKeepLocal: Boolean,
    @SerialName("base_value") val baseValue: JsonElement? = null,
    @SerialName("local_value") val localValue: JsonElement? = null,
    @SerialName("cloud_value") val cloudValue: JsonElement? = null,
)

@Serializable
data class RecoveryConflicts(
    val error: WireOpError,
    @SerialName("resolution_token") val resolutionToken: String,
    val conflicts: List<RecoveryConflict>,
)

@Serializable
data class RecoveryResult(
    @SerialName("op_id") val opId: String,
    val status: String,
    val seq: Long? = null,
    @SerialName("replacement_op_id") val replacementOpId: String? = null,
)

@Serializable
data class RecoveryResponse(
    val user: UserOut,
    val workspaces: List<WorkspaceOut>,
    val tokens: WireTokens,
    @SerialName("server_seq") val serverSeq: Long,
    @SerialName("server_hlc") val serverHlc: WireHlc,
    val results: List<RecoveryResult> = emptyList(),
)

@Serializable
data class RecoveryCloudRequest(
    val username: String,
    val password: String,
    @SerialName("expected_user_id") val expectedUserId: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("request_id") val requestId: String,
)

@Serializable
data class RecoveryCloudPageRequest(
    @SerialName("snapshot_token") val snapshotToken: String,
    @SerialName("after_seq") val afterSeq: Long,
)

@Serializable
data class RecoveryCloudActivation(
    @SerialName("snapshot_token") val snapshotToken: String,
)

@Serializable
data class RecoveryCloudPage(
    @SerialName("snapshot_token") val snapshotToken: String,
    @SerialName("server_seq") val serverSeq: Long,
    @SerialName("server_hlc") val serverHlc: WireHlc,
    val workspaces: List<WorkspaceOut>,
    val ops: List<WireOpIn>,
    @SerialName("next_after_seq") val nextAfterSeq: Long,
    @SerialName("has_more") val hasMore: Boolean,
)
