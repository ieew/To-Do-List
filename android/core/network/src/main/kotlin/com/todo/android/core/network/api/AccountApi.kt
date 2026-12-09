package com.todo.android.core.network.api

import com.todo.android.core.network.wire.DeleteConfirmRequest
import com.todo.android.core.network.wire.DeletePrepareRequest
import com.todo.android.core.network.wire.DeletePrepareResponse
import com.todo.android.core.network.wire.DeletePreflightResponse
import com.todo.android.core.network.wire.DeleteResultResponse
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST

/** 账号永久删除。仅安卓端提供入口，但接口本身与客户端无关。 */
interface AccountApi {
    @GET("v1/account/delete/preflight")
    suspend fun preflight(): DeletePreflightResponse

    @POST("v1/account/delete/prepare")
    suspend fun prepare(@Body body: DeletePrepareRequest): DeletePrepareResponse

    @POST("v1/account/delete")
    suspend fun deleteAccount(@Body body: DeleteConfirmRequest): DeleteResultResponse
}
