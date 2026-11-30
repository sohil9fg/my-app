package com.hadafmand.app.data.local.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.sqlite.db.SupportSQLiteDatabase
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.data.local.dao.AssignmentDao
import com.hadafmand.app.data.local.dao.AttachmentDao
import com.hadafmand.app.data.local.dao.ClassSessionDao
import com.hadafmand.app.data.local.dao.ExamDao
import com.hadafmand.app.data.local.dao.ReminderDao
import com.hadafmand.app.data.local.dao.StudentProfileDao
import com.hadafmand.app.data.local.dao.StudyPlanDao
import com.hadafmand.app.data.local.dao.StudySessionDao
import com.hadafmand.app.data.local.dao.SubjectDao
import com.hadafmand.app.data.local.dao.SystemMetadataDao
import com.hadafmand.app.data.local.entity.AssignmentEntity
import com.hadafmand.app.data.local.entity.AttachmentEntity
import com.hadafmand.app.data.local.entity.ClassSessionEntity
import com.hadafmand.app.data.local.entity.ExamEntity
import com.hadafmand.app.data.local.entity.PlanItemEntity
import com.hadafmand.app.data.local.entity.ReminderEntity
import com.hadafmand.app.data.local.entity.StudentProfileEntity
import com.hadafmand.app.data.local.entity.StudyPlanEntity
import com.hadafmand.app.data.local.entity.StudySessionEntity
import com.hadafmand.app.data.local.entity.SubjectEntity
import com.hadafmand.app.data.local.entity.SystemMetadataEntity
import java.util.UUID

/**
 * Primary offline-first local SQLite database (`hadafmand.db`) for Hadafmand (Schema v1).
 *
 * Architectural guarantees:
 * - Exactly 11 core entities and 10 DAOs per v1.5 specification (Phase 2 Sub-phase E).
 * - `exportSchema = true` generating `app/schemas/com.hadafmand.app.data.local.db.HadafmandDatabase/1.json`.
 * - Write-Ahead Logging (`JournalMode.WRITE_AHEAD_LOGGING`) enabled by default.
 * - Strictly NO destructive migration fallback; future schema migrations are registered centrally
 *   in [HadafmandMigrations.ALL_MIGRATIONS] using the Safe Migration Protocol (Phase 2 Sub-phase G).
 * - Initial `system_metadata` singleton row (`id = 1`) seeded atomically via [Callback.onCreate].
 */
@Database(
    entities = [
        SystemMetadataEntity::class,
        StudentProfileEntity::class,
        SubjectEntity::class,
        ClassSessionEntity::class,
        AssignmentEntity::class,
        ExamEntity::class,
        StudyPlanEntity::class,
        PlanItemEntity::class,
        StudySessionEntity::class,
        ReminderEntity::class,
        AttachmentEntity::class
    ],
    version = 1,
    exportSchema = true
)
@TypeConverters(HadafmandTypeConverters::class)
abstract class HadafmandDatabase : RoomDatabase() {

    abstract fun systemMetadataDao(): SystemMetadataDao
    abstract fun studentProfileDao(): StudentProfileDao
    abstract fun subjectDao(): SubjectDao
    abstract fun classSessionDao(): ClassSessionDao
    abstract fun assignmentDao(): AssignmentDao
    abstract fun examDao(): ExamDao
    abstract fun studyPlanDao(): StudyPlanDao
    abstract fun studySessionDao(): StudySessionDao
    abstract fun reminderDao(): ReminderDao
    abstract fun attachmentDao(): AttachmentDao

    companion object {
        const val DATABASE_NAME: String = "hadafmand.db"
        const val SCHEMA_VERSION: Int = 1

        /**
         * Creates a configured persistent [HadafmandDatabase] instance backed by `hadafmand.db`.
         * Wires [HadafmandMigrations.ALL_MIGRATIONS] and deliberately omits any destructive
         * migration fallback so user academic history can never be silently wiped on schema mismatch.
         */
        fun create(
            context: Context,
            nowUtcMillisProvider: () -> Long = { System.currentTimeMillis() },
            generationIdProvider: () -> String = { UUID.randomUUID().toString() }
        ): HadafmandDatabase {
            HadafmandMigrations.validateMigrationRegistry(
                migrations = HadafmandMigrations.ALL_MIGRATIONS,
                currentSchemaVersion = SCHEMA_VERSION
            )
            return Room.databaseBuilder(
                context.applicationContext,
                HadafmandDatabase::class.java,
                DATABASE_NAME
            )
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .addMigrations(*HadafmandMigrations.ALL_MIGRATIONS)
                .addCallback(
                    createInitialSeedCallback(
                        nowUtcMillisProvider = nowUtcMillisProvider,
                        generationIdProvider = generationIdProvider
                    )
                )
                .build()
        }

        /**
         * Creates the [RoomDatabase.Callback] that:
         * 1. Seeds the fixed singleton `system_metadata` row (`id = 1`) when the database is created.
         * 2. Installs all SQLite Partial Unique Indexes and integrity triggers idempotently
         *    via [HadafmandDatabaseIntegrity.install] in both `onCreate` and `onOpen`.
         */
        fun createInitialSeedCallback(
            nowUtcMillisProvider: () -> Long = { System.currentTimeMillis() },
            generationIdProvider: () -> String = { UUID.randomUUID().toString() }
        ): Callback = object : Callback() {
            override fun onCreate(db: SupportSQLiteDatabase) {
                super.onCreate(db)
                HadafmandDatabaseIntegrity.install(db)
                val now = nowUtcMillisProvider()
                val generationId = generationIdProvider().ifBlank {
                    SystemMetadataEntity.DEFAULT_INITIAL_GENERATION_ID
                }
                db.execSQL(
                    """
                    INSERT OR IGNORE INTO system_metadata (
                        id,
                        activeAttachmentGenerationId,
                        schoolTimeZoneId,
                        activeHolidayPackVersion,
                        activeHolidayPackSha256,
                        leapCalendarSourceVersion,
                        leapCalendarSourceSha256,
                        schemaIntegrityVersion,
                        createdAtUtcMillis,
                        updatedAtUtcMillis
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """.trimIndent(),
                    arrayOf<Any?>(
                        SystemMetadataEntity.SINGLETON_ID,
                        generationId,
                        SchoolClock.DEFAULT_SCHOOL_TIMEZONE_ID,
                        null,
                        null,
                        JalaliCalendarEngine.DEFAULT_TABLE_VERSION,
                        null,
                        SystemMetadataEntity.CURRENT_SCHEMA_INTEGRITY_VERSION,
                        now,
                        now
                    )
                )
            }

            override fun onOpen(db: SupportSQLiteDatabase) {
                super.onOpen(db)
                if (!db.inTransaction()) {
                    db.setForeignKeyConstraintsEnabled(true)
                }
                HadafmandDatabaseIntegrity.install(db)
            }
        }
    }
}
