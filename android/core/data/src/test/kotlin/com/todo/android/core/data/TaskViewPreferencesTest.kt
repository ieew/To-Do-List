package com.todo.android.core.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.todo.android.core.data.db.TodoDatabase
import com.todo.android.core.data.settings.TaskViewModes
import com.todo.android.core.data.settings.TaskViewPreferences
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 视图偏好：优先级「上次使用 > 任务默认 > 个人全局默认」，且只存本机。
 *
 * 这些断言的意义在于保护一个边界：个人偏好绝不能写进共享的任务字段，
 * 否则一个用户切换视图会改掉别人的默认值。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TaskViewPreferencesTest {
    private lateinit var db: TodoDatabase
    private lateinit var preferences: TaskViewPreferences

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, TodoDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        preferences = TaskViewPreferences(db.localPrefDao())
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `解析顺序为上次使用优先于任务默认再优先于全局默认`() {
        assertEquals(
            TaskViewModes.GRAPH,
            preferences.resolve(TaskViewModes.GRAPH, TaskViewModes.LIST, TaskViewModes.LIST),
        )
        assertEquals(
            TaskViewModes.LIST,
            preferences.resolve(null, TaskViewModes.LIST, TaskViewModes.GRAPH),
        )
        assertEquals(
            TaskViewModes.GRAPH,
            preferences.resolve(null, null, TaskViewModes.GRAPH),
        )
        // 全都没设置（或全是脏数据）时回落到列表。
        assertEquals(TaskViewModes.LIST, preferences.resolve(null, null, null))
        assertEquals(TaskViewModes.LIST, preferences.resolve("timeline", "board", "unknown"))
    }

    @Test
    fun `上次使用与全局默认按账号工作区任务隔离`() = runBlocking {
        preferences.recordLastUsed("user-a", "ws-1", "task-1", TaskViewModes.GRAPH)
        preferences.setGlobalDefault("user-a", TaskViewModes.GRAPH)

        assertEquals(TaskViewModes.GRAPH, preferences.lastUsed("user-a", "ws-1", "task-1"))
        assertEquals(TaskViewModes.GRAPH, preferences.globalDefault("user-a"))
        // 同一任务换工作区、换账号都不共享。
        assertNull(preferences.lastUsed("user-a", "ws-2", "task-1"))
        assertNull(preferences.lastUsed("user-b", "ws-1", "task-1"))
        assertEquals(TaskViewModes.LIST, preferences.globalDefault("user-b"))
    }

    @Test
    fun `未知视图不写入偏好`() = runBlocking {
        preferences.recordLastUsed("user-a", "ws-1", "task-1", "board")
        preferences.setGlobalDefault("user-a", "board")

        assertNull(preferences.lastUsed("user-a", "ws-1", "task-1"))
        assertEquals(TaskViewModes.LIST, preferences.globalDefault("user-a"))
    }
}
