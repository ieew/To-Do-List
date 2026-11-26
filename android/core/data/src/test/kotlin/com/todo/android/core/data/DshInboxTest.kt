package com.todo.android.core.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.todo.android.core.data.db.DshInboxEntity
import com.todo.android.core.data.db.TodoDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * §6.1 的本地投递队列：落库在 ack 之前，所以「重复落库」必须是幂等的
 * ——服务端重投是正常现象，不是异常。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DshInboxTest {
    private lateinit var db: TodoDatabase

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, TodoDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun row(id: String, seq: Long, expiresAt: Long = Long.MAX_VALUE) = DshInboxEntity(
        msgId = id,
        seq = seq,
        kind = "notify",
        payload = """{"title":"t-"""+id+""""}""",
        receivedAt = 1_000L,
        expiresAt = expiresAt,
    )

    @Test
    fun `重复落库幂等 同一 msgId 只留一行`() = runBlocking {
        val dao = db.dshInboxDao()
        dao.insertIgnore(listOf(row("m1", 1), row("m2", 2)))
        dao.insertIgnore(listOf(row("m1", 1), row("m3", 3)))
        assertEquals(3, dao.pendingCount())
        val pending = dao.pending(2_000L)
        assertEquals(listOf("m1", "m2", "m3"), pending.map { it.msgId })
    }

    @Test
    fun `已展示与已过期的记录不再返回`() = runBlocking {
        val dao = db.dshInboxDao()
        dao.insertIgnore(
            listOf(
                row("fresh", 1),
                row("expired", 2, expiresAt = 500L),
                row("shown", 3),
            ),
        )
        dao.markDisplayed("shown", 2_000L, "shown")
        val pending = dao.pending(1_000L)
        assertEquals(listOf("fresh"), pending.map { it.msgId })
        // 展示失败的不设 displayed_at，下次启动还会被捞出来重试
        dao.markDisplayed("fresh", 2_000L, "failed")
        assertEquals(1, dao.pendingCount())
    }

    @Test
    fun `落库失败时不 ack 的场景可以重放`() = runBlocking {
        val dao = db.dshInboxDao()
        // 模拟「落库成功但进程在 ack 前被杀」：记录仍在，重启后仍能被捞出来展示
        dao.insertIgnore(listOf(row("m9", 9)))
        assertEquals(1, dao.pendingCount())
        val pending = dao.pending(System.currentTimeMillis())
        assertTrue(pending.first().displayedAt == null)
        assertTrue(pending.first().displayResult == null)
    }
}
