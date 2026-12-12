package com.todo.android.core.data.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        OpLogEntity::class,
        MetaEntity::class,
        PreferenceEntity::class,
        LocalPrefEntity::class,
        TaskLocalEntity::class,
        LocalHlcEntity::class,
        DshClaimEntity::class,
        DshInboxEntity::class,
        RecurrenceCheckpointEntity::class,
    ],
    version = TodoDatabase.VERSION,
    exportSchema = true,
)
abstract class TodoDatabase : RoomDatabase() {
    abstract fun opLogDao(): OpLogDao

    abstract fun metaDao(): MetaDao

    abstract fun preferenceDao(): PreferenceDao

    abstract fun localPrefDao(): LocalPrefDao

    abstract fun taskLocalDao(): TaskLocalDao

    abstract fun localHlcDao(): LocalHlcDao

    abstract fun dshClaimDao(): DshClaimDao

    abstract fun dshInboxDao(): DshInboxDao

    abstract fun recurrenceCheckpointDao(): RecurrenceCheckpointDao

    companion object {
        const val VERSION = 4
        const val NAME = "todo.db"

        /** v1 → v2：新增跨进程提醒认领表，并给 task_local 补「谁展示的 / 何时展示」。 */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `dsh_claim` (" +
                        "`dedupe_key` TEXT NOT NULL, " +
                        "`claimed_at` INTEGER NOT NULL, " +
                        "`source` TEXT NOT NULL, " +
                        "PRIMARY KEY(`dedupe_key`))",
                )
                db.execSQL("ALTER TABLE `task_local` ADD COLUMN `fired_source` TEXT")
                db.execSQL("ALTER TABLE `task_local` ADD COLUMN `fired_at` INTEGER")
            }
        }

        /**
         * v2 → v3：dsh 降级通道的本地投递队列（§6.1）。
         *
         * 注意**不能回退**：装回 v2 的旧 APK 会因为版本号不匹配直接崩，
         * 需要清数据或重装。这是本阶段唯一的破坏性变更。
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `dsh_inbox` (" +
                        "`msg_id` TEXT NOT NULL, " +
                        "`seq` INTEGER NOT NULL, " +
                        "`kind` TEXT NOT NULL, " +
                        "`payload` TEXT NOT NULL, " +
                        "`received_at` INTEGER NOT NULL, " +
                        "`displayed_at` INTEGER, " +
                        "`display_result` TEXT, " +
                        "`attempts` INTEGER NOT NULL DEFAULT 0, " +
                        "`expires_at` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`msg_id`))",
                )
            }
        }

        /**
         * v3 → v4：设备本地调度的检查点表。
         *
         * 只保存幂等键与时钟水位，丢数据不丢业务：丢了最多多重试一次，
         * 服务端按 `trigger_key` 幂等返回原轮次。因此这是可安全新建的附加表。
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `recurrence_checkpoint` (" +
                        "`workspace_id` TEXT NOT NULL, " +
                        "`plan_id` TEXT NOT NULL, " +
                        "`next_due_at_ms` INTEGER, " +
                        "`last_trigger_key` TEXT, " +
                        "`executor_epoch` INTEGER NOT NULL DEFAULT 0, " +
                        "`last_submitted_at_ms` INTEGER, " +
                        "`last_checked_at_ms` INTEGER, " +
                        "`last_result` TEXT, " +
                        "`last_error_code` TEXT, " +
                        "`failures` INTEGER NOT NULL DEFAULT 0, " +
                        "`updated_at_ms` INTEGER NOT NULL DEFAULT 0, " +
                        "PRIMARY KEY(`workspace_id`, `plan_id`))",
                )
            }
        }
    }
}
