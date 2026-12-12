package com.todo.android.core.data.di

import android.content.Context
import androidx.room.Room
import com.todo.android.core.data.ProjectionHolder
import com.todo.android.core.data.db.DshClaimDao
import com.todo.android.core.data.db.DshInboxDao
import com.todo.android.core.data.db.LocalHlcDao
import com.todo.android.core.data.db.LocalPrefDao
import com.todo.android.core.data.db.MetaDao
import com.todo.android.core.data.db.OpLogDao
import com.todo.android.core.data.db.PreferenceDao
import com.todo.android.core.data.db.RecurrenceCheckpointDao
import com.todo.android.core.data.db.TaskLocalDao
import com.todo.android.core.data.db.TodoDatabase
import com.todo.android.core.data.repository.DeviceIdentity
import com.todo.android.core.data.repository.OpRepositoryDeviceIdentity
import com.todo.android.core.data.repository.OpRepository
import com.todo.android.core.data.repository.OpRepositoryImpl
import com.todo.android.core.data.repository.WallClock
import com.todo.android.core.data.schedule.LocalScheduleStateStore
import com.todo.android.core.data.schedule.LocalPrefRecurrenceCandidateStore
import com.todo.android.core.data.schedule.RecurrenceCandidateStore
import com.todo.android.core.data.schedule.RecurrenceCheckpointStore
import com.todo.android.core.data.schedule.RoomRecurrenceCheckpointStore
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Qualifier
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class AppScope

@Module
@InstallIn(SingletonComponent::class)
object DataModule {
    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): TodoDatabase =
        Room.databaseBuilder(context, TodoDatabase::class.java, TodoDatabase.NAME)
            .addMigrations(TodoDatabase.MIGRATION_1_2, TodoDatabase.MIGRATION_2_3)
            .build()

    @Provides
    fun provideOpLogDao(db: TodoDatabase): OpLogDao = db.opLogDao()

    @Provides
    fun provideMetaDao(db: TodoDatabase): MetaDao = db.metaDao()

    @Provides
    fun providePreferenceDao(db: TodoDatabase): PreferenceDao = db.preferenceDao()

    @Provides
    fun provideLocalPrefDao(db: TodoDatabase): LocalPrefDao = db.localPrefDao()

    @Provides
    fun provideTaskLocalDao(db: TodoDatabase): TaskLocalDao = db.taskLocalDao()

    @Provides
    fun provideLocalHlcDao(db: TodoDatabase): LocalHlcDao = db.localHlcDao()

    @Provides
    fun provideDshClaimDao(db: TodoDatabase): DshClaimDao = db.dshClaimDao()

    @Provides
    fun provideDshInboxDao(db: TodoDatabase): DshInboxDao = db.dshInboxDao()

    /** 设备本地调度的检查点（协议 19.7 的幂等键去重与时钟水位）。 */
    @Provides
    fun provideRecurrenceCheckpointDao(db: TodoDatabase): RecurrenceCheckpointDao =
        db.recurrenceCheckpointDao()

    @Provides
    @Singleton
    fun provideWallClock(): WallClock = WallClock { System.currentTimeMillis() }

    @Provides
    @Singleton
    @AppScope
    fun provideAppScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
}

@Module
@InstallIn(SingletonComponent::class)
abstract class DataBindings {
    @Binds
    @Singleton
    abstract fun bindOpRepository(impl: OpRepositoryImpl): OpRepository

    /** 检查点端口：生产实现落 Room，测试可用内存 fake。 */
    @Binds
    @Singleton
    abstract fun bindRecurrenceCheckpointStore(
        impl: RoomRecurrenceCheckpointStore,
    ): RecurrenceCheckpointStore

    /** 设备身份端口：设备执行的判定输入，测试可用 fake。 */
    @Binds
    @Singleton
    abstract fun bindDeviceIdentity(impl: OpRepositoryDeviceIdentity): DeviceIdentity

    /** 离线候选结果端口：生产实现落 local_prefs（含冲突草稿），测试可用内存 fake。 */
    @Binds
    @Singleton
    abstract fun bindRecurrenceCandidateStore(
        impl: LocalPrefRecurrenceCandidateStore,
    ): RecurrenceCandidateStore
}
