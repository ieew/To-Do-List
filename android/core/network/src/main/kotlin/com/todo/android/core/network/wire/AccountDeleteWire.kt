package com.todo.android.core.network.wire

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 账号永久删除的线协议（服务端 `features/account`）。
 *
 * 三步：preflight 预览 → prepare 用密码换一次性令牌 → delete 用令牌执行。
 * 密码只在 prepare 里出现一次，最终那次不可挽回的请求里不带密码。
 */
@Serializable
data class DeleteBlockedWorkspace(
    @SerialName("workspace_id") val workspaceId: String,
    val name: String,
    @SerialName("member_count") val memberCount: Int,
)

@Serializable
data class DeleteCounts(
    val tasks: Int = 0,
    val lists: Int = 0,
    val tags: Int = 0,
)

@Serializable
data class DeletePreflightResponse(
    @SerialName("can_delete") val canDelete: Boolean,
    val blocked: List<DeleteBlockedWorkspace> = emptyList(),
    /** 自己是唯一管理员：删了面板就没人能进，服务端会拒绝。 */
    @SerialName("last_admin") val lastAdmin: Boolean = false,
    val counts: DeleteCounts = DeleteCounts(),
    @SerialName("owned_workspaces") val ownedWorkspaces: Int = 0,
    @SerialName("shared_workspaces") val sharedWorkspaces: Int = 0,
)

@Serializable
data class DeletePrepareRequest(val password: String)

@Serializable
data class DeletePrepareResponse(
    val token: String,
    @SerialName("expires_at") val expiresAt: Long,
    val summary: DeletePreflightResponse,
)

@Serializable
data class DeleteConfirmRequest(val token: String)

@Serializable
data class DeleteResultResponse(
    @SerialName("owned_workspaces") val ownedWorkspaces: Int = 0,
    @SerialName("left_workspaces") val leftWorkspaces: Int = 0,
    @SerialName("deleted_ops") val deletedOps: Int = 0,
    @SerialName("revoked_tokens") val revokedTokens: Int = 0,
    @SerialName("revoked_devices") val revokedDevices: Int = 0,
    @SerialName("revoked_apps") val revokedApps: Int = 0,
)
