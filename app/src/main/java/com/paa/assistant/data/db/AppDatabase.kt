package com.paa.assistant.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import com.paa.assistant.data.models.FileIndexEntity
import com.paa.assistant.data.models.MemoryFactEntity
import com.paa.assistant.data.models.TaskEntity
import com.paa.assistant.data.models.TaskFeedbackEntity

/**
 * PAA local Room database.
 * Contains three tables:
 *  - tasks:        All user tasks, reminders and scheduled items
 *  - memory_facts: Long-term personal context injected into AI prompts
 *  - file_index:   SAF URI references for voice-accessible files
 */
@Database(
    entities = [TaskEntity::class, MemoryFactEntity::class, FileIndexEntity::class, TaskFeedbackEntity::class, com.paa.assistant.data.models.ChatLineEntity::class,
        com.paa.assistant.data.models.ContactRuleEntity::class, com.paa.assistant.data.models.AuditEntryEntity::class,
        com.paa.assistant.data.models.TransactionEntity::class, com.paa.assistant.data.models.MerchantRuleEntity::class,
        com.paa.assistant.data.models.LedgerEntryEntity::class, com.paa.assistant.data.models.SavedOrderEntity::class],
    version = 9,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {

    abstract fun taskDao(): TaskDao
    abstract fun memoryDao(): MemoryDao
    abstract fun fileIndexDao(): FileIndexDao
    abstract fun feedbackDao(): FeedbackDao
    abstract fun chatHistoryDao(): ChatHistoryDao
    abstract fun contactRuleDao(): ContactRuleDao
    abstract fun auditDao(): AuditDao
    abstract fun moneyDao(): MoneyDao
    abstract fun savedOrderDao(): SavedOrderDao

    companion object {
        const val DATABASE_NAME = "paa_database"

        /** v3: source message + AI reason on tasks, and the feedback table. Keeps existing tasks. */
        private val MIGRATION_2_3 = object : androidx.room.migration.Migration(2, 3) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tasks ADD COLUMN sourceMessage TEXT")
                db.execSQL("ALTER TABLE tasks ADD COLUMN aiReason TEXT")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `task_feedback` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `message` TEXT NOT NULL, " +
                        "`title` TEXT NOT NULL, `isTask` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL)"
                )
            }
        }

        /** v4: saved chat history (the model reads conversations across restarts). */
        private val MIGRATION_3_4 = object : androidx.room.migration.Migration(3, 4) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `chat_history` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`chatKey` TEXT NOT NULL, `line` TEXT NOT NULL, `createdAt` INTEGER NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_chat_history_chatKey` ON `chat_history` (`chatKey`)")
            }
        }

        /** v5: chat lines remember whether their burst was read (recovery after the app is killed). */
        private val MIGRATION_4_5 = object : androidx.room.migration.Migration(4, 5) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `chat_history` ADD COLUMN `pending` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `chat_history` ADD COLUMN `isGroup` INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** v6: per-contact rules for outward actions, and the action audit log. */
        private val MIGRATION_5_6 = object : androidx.room.migration.Migration(5, 6) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `contact_rules` (`contactKey` TEXT NOT NULL, `outward` TEXT NOT NULL, " +
                        "`autoReplyDuringCall` INTEGER NOT NULL, `messagedBefore` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, PRIMARY KEY(`contactKey`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `audit_log` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`at` INTEGER NOT NULL, `actionType` TEXT NOT NULL, `tier` TEXT NOT NULL, `source` TEXT NOT NULL, " +
                        "`summary` TEXT NOT NULL, `verdict` TEXT NOT NULL, `ok` INTEGER NOT NULL, `resultMessage` TEXT NOT NULL)"
                )
            }
        }

        /** v7: money — transactions (bank SMS / UPI notifications), the owner's category rules, who-owes-whom. */
        private val MIGRATION_6_7 = object : androidx.room.migration.Migration(6, 7) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `transactions` (`id` TEXT NOT NULL, `at` INTEGER NOT NULL, `amountPaise` INTEGER NOT NULL, " +
                        "`direction` TEXT NOT NULL, `channel` TEXT NOT NULL, `counterparty` TEXT, `refId` TEXT, `balancePaise` INTEGER, " +
                        "`bank` TEXT NOT NULL, `category` TEXT, `note` TEXT, `source` TEXT NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_transactions_at` ON `transactions` (`at`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `merchant_rules` (`counterpartyKey` TEXT NOT NULL, `category` TEXT NOT NULL, " +
                        "PRIMARY KEY(`counterpartyKey`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `ledger` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `person` TEXT NOT NULL, " +
                        "`amountPaise` INTEGER NOT NULL, `direction` TEXT NOT NULL, `reason` TEXT, `sourceChat` TEXT, " +
                        "`createdAt` INTEGER NOT NULL, `settledAt` INTEGER)"
                )
            }
        }

        /** v8: "my usual X" saved orders (P3-T6). Keeps everything else. */
        val MIGRATION_7_8 = object : androidx.room.migration.Migration(7, 8) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `saved_orders` (`label` TEXT NOT NULL, `app` TEXT NOT NULL, " +
                        "`cartSummary` TEXT NOT NULL, `amountPaise` INTEGER NOT NULL, `upiApp` TEXT, " +
                        "`savedAt` INTEGER NOT NULL, `timesUsed` INTEGER NOT NULL, PRIMARY KEY(`label`))"
                )
            }
        }

        /** v9: payments keep the bank SMS / notification text (searchable by PA). Keeps everything else. */
        val MIGRATION_8_9 = object : androidx.room.migration.Migration(8, 9) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `transactions` ADD COLUMN `smsText` TEXT")
            }
        }

        @Volatile
        private var INSTANCE: AppDatabase? = null

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE?.let { return it }
                val appContext = context.applicationContext

                // Encrypted at rest with SQLCipher; the passphrase is protected by Android Keystore
                System.loadLibrary("sqlcipher")
                val passphrase = DatabaseEncryption.getPassphrase(appContext)
                DatabaseEncryption.migratePlaintextIfNeeded(appContext, DATABASE_NAME, passphrase)

                Room.databaseBuilder(
                    appContext,
                    AppDatabase::class.java,
                    DATABASE_NAME
                )
                    .openHelperFactory(SupportOpenHelperFactory(passphrase.toByteArray()))
                    .addMigrations(MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9)
                    .fallbackToDestructiveMigration()
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
