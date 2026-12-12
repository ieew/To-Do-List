package com.todo.android.core.sync.di

import com.todo.android.core.data.repository.SyncTrigger
import com.todo.android.core.sync.AndroidKeystoreDeviceSigner
import com.todo.android.core.sync.DevicePlanGateway
import com.todo.android.core.sync.DeviceSigner
import com.todo.android.core.sync.RecurrenceManager
import com.todo.android.core.sync.RecurrenceTemplateSource
import com.todo.android.core.sync.TemplateSource
import com.todo.android.core.sync.SyncNotifier
import com.todo.android.core.sync.SyncNotifierImpl
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class SyncBindings {
    @Binds
    @Singleton
    abstract fun bindSyncNotifier(impl: SyncNotifierImpl): SyncNotifier

    @Binds
    @Singleton
    abstract fun bindSyncTrigger(impl: SyncNotifierImpl): SyncTrigger

    /** 设备执行签名器：生产用 AndroidKeyStore，单测用 fake。 */
    @Binds
    @Singleton
    abstract fun bindDeviceSigner(impl: AndroidKeystoreDeviceSigner): DeviceSigner

    /** 定时调度读计划/提轮次的端口：由重演计划仓库直接承担。 */
    @Binds
    @Singleton
    abstract fun bindDevicePlanGateway(impl: RecurrenceManager): DevicePlanGateway

    /** 模板来源端口：设备本地展开模板来源的候选时取定义与当前修订。 */
    @Binds
    @Singleton
    abstract fun bindTemplateSource(impl: RecurrenceTemplateSource): TemplateSource
}
