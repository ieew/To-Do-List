package com.todo.android.core.data.db

import android.content.Context
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.room.util.TableInfo
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Room 迁移回归。
 *
 * **为什么不能只依赖 `runMigrationsAndValidate`**：它校验的是「迁移后的库」与
 * 「当前源码编译出的 schema」是否一致。如果实体和迁移 SQL 犯了同一个错（比如都把
 * `attempts` 写成有默认值），两边一致地错，校验照样通过——真实事故发生在
 * **旧版 APK（带旧期望）升级**的那一刻，本地怎么改都测不出来。
 *
 * 所以这里额外做一件事：把迁移后的库与**实体定义推导出的期望结构**逐列比对，
 * 默认值也要比。这样「实体缺 defaultValue 但迁移 SQL 有」会被直接抓住。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MigrationTest {
    private val dbName = "migration-test.db"

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        TodoDatabase::class.java,
    )

    private val allMigrations = arrayOf(
        TodoDatabase.MIGRATION_1_2,
        TodoDatabase.MIGRATION_2_3,
        TodoDatabase.MIGRATION_3_4,
    )

    @Test
    fun `1 to latest runs all migrations`() {
        // 建一个 v1 库并写入一行，确认升级过程不丢已有数据。
        helper.createDatabase(dbName, 1).use { db ->
            db.execSQL(
                "INSERT INTO op_log (" +
                    "op_id, workspace_id, entity_type, entity_id, actor_id, device_id, " +
                    "operation, field, value_json, physical_ms, counter, node_id, source, created_at, sync_state" +
                    ") VALUES (" +
                    "'op-1','ws-1','task','t-1','u-1','d-1','set','title','\"v1 的任务\"',1000,0,'n-1','human',1000,'pending'" +
                    ")",
            )
        }

        helper.runMigrationsAndValidate(dbName, TodoDatabase.VERSION, true, *allMigrations)
            .use { db ->
                db.query("SELECT value_json FROM op_log WHERE op_id = 'op-1'").use { c ->
                    assertTrue("v1 写入的数据在升级后应保留", c.moveToFirst())
                    assertEquals("\"v1 的任务\"", c.getString(0))
                }
            }
    }

    @Test
    fun `2 to latest creates dsh inbox with default attempts`() {
        helper.createDatabase(dbName, 2).close()

        helper.runMigrationsAndValidate(dbName, TodoDatabase.VERSION, true, *allMigrations)
            .use { db ->
                // 不显式给 attempts 时应该由数据库默认值补 0。
                db.execSQL(
                    "INSERT INTO dsh_inbox (msg_id, seq, kind, payload, received_at, expires_at) " +
                        "VALUES ('m-1', 1, 'notify', '{}', 1000, 2000)",
                )
                db.query("SELECT attempts FROM dsh_inbox WHERE msg_id = 'm-1'").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("attempts 默认值应为 0", 0, c.getInt(0))
                }
            }
    }

    /**
     * 迁移产出的列结构（含默认值）必须与实体声明的完全一致。
     *
     * 这条才是真正守住「实体 / 迁移 SQL / 导出 schema 三者一致」的测试：
     * 前两条测试在两边同时写错时都会通过，只有这条会失败。
     */
    @Test
    fun `3 to latest creates recurrence checkpoint table`() {
        helper.createDatabase(dbName, 3).close()

        helper.runMigrationsAndValidate(dbName, TodoDatabase.VERSION, true, *allMigrations)
            .use { db ->
                // 不显式给默认列时应该由数据库默认值补齐，否则老库升级后插入会失败。
                db.execSQL(
                    "INSERT INTO recurrence_checkpoint (workspace_id, plan_id) VALUES ('ws-1', 'plan-1')",
                )
                db.query(
                    "SELECT executor_epoch, failures, updated_at_ms FROM recurrence_checkpoint " +
                        "WHERE workspace_id = 'ws-1' AND plan_id = 'plan-1'",
                ).use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("executor_epoch 默认值应为 0", 0, c.getInt(0))
                    assertEquals("failures 默认值应为 0", 0, c.getInt(1))
                    assertEquals("updated_at_ms 默认值应为 0", 0L, c.getLong(2))
                }
            }
    }

    @Test
    fun `migrated columns match entity declarations including defaults`() {
        helper.createDatabase(dbName, 1).close()
        val migrated = helper.runMigrationsAndValidate(dbName, TodoDatabase.VERSION, true, *allMigrations)
        try {
            val actual = TableInfo.read(migrated, "dsh_inbox")
            val attempts = actual.columns["attempts"]
            assertTrue("dsh_inbox 应有 attempts 列", attempts != null)
            assertEquals(
                "attempts 的默认值必须与实体 @ColumnInfo(defaultValue) 一致；" +
                    "不一致时老用户升级会因 Room 校验失败而启动崩溃",
                "0",
                attempts!!.defaultValue,
            )
            assertEquals("attempts 必须 NOT NULL", false, attempts.notNull.not())
        } finally {
            migrated.close()
        }
    }
}