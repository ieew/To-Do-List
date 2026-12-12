package com.todo.android.core.data.repository

import javax.inject.Inject
import javax.inject.Singleton

/**
 * 本机设备身份与当前工作区。
 *
 * 抽成小端口是因为设备执行判定只关心这两件事，而 [OpRepository] 太大：
 * 让调度用例依赖它会让单测被迫实现一整套无关方法。
 */
interface DeviceIdentity {
    /** 本机已登记的设备 ID；未登记时为空串。 */
    suspend fun deviceId(): String

    /** 当前账号的活动工作区；未登录/未选择时为空。 */
    suspend fun activeWorkspaceId(): String?
}

@Singleton
class OpRepositoryDeviceIdentity @Inject constructor(
    private val repository: OpRepository,
) : DeviceIdentity {
    override suspend fun deviceId(): String = repository.deviceId()

    override suspend fun activeWorkspaceId(): String? = repository.activeWorkspaceId()
}
