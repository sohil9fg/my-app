package com.hadafmand.app.data

import com.hadafmand.app.RoomTestIoRule
import org.junit.Rule
import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.data.local.db.DatabaseMigrationIntegrityException
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.db.HadafmandDatabaseIntegrity
import com.hadafmand.app.data.local.db.HadafmandMigrations
import com.hadafmand.app.data.local.entity.AttachmentLifecycleState
import com.hadafmand.app.data.local.entity.PlanItemStatus
import com.hadafmand.app.data.local.entity.StudyPlanStatus
import com.hadafmand.app.data.local.entity.StudyPlanType
import com.hadafmand.app.data.local.entity.SystemMetadataEntity
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.AttachmentRepository
import com.hadafmand.app.data.repository.MetadataRepository
import com.hadafmand.app.data.repository.PlanItemDraft
import com.hadafmand.app.data.repository.ReminderRepository
import com.hadafmand.app.data.repository.StudyPlanRepository
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

/**
 * Phase 2 Sub-phase G comprehensive Schema v1, Safe Migration Protocol, Rollback, and SQLite
 * Integrity test suite executing against real SQLite via Robolectric and Room.
 *
 * Covers all 14 mandatory scenarios:
 * 1. Fresh DB creation with exact 11 baseline tables.
 * 2. Initial `system_metadata` seed & `Asia/Tehran` default timezone.
 * 3. All Foreign Keys, standard Room indexes, and special Partial Unique Indexes.
 * 4. All 18 SQLite triggers (12 core + 6 BEFORE DELETE) and 2 Partial Unique Indexes.
 * 5. `PRAGMA foreign_key_check` == 0 violations (empty, populated, and negative violation check).
 * 6. Persistent file-backed DB close & reopen preserving all 11 tables' data.
 * 7. Idempotent re-installation of triggers & indexes (standalone and inside transaction).
 * 8. Isolated test-only v1 -> v2 migration (adding `lastMigrationUtcMillis` + safe table rebuild)
 *    preserving all data & links without polluting production `ALL_MIGRATIONS`.
 * 9. Controlled mid-migration error injection proving full atomic rollback (standalone, savepoint,
 *    and table-rebuild row-loss abort).
 * 10. Preservation of historical `StudyPlan` versions & `PlanItem` records across migration.
 * 11. Preservation of `ACTIVE`, `MISSING_FILE`, and `PENDING_DELETE` attachments across migration.
 * 12. Preservation of `pendingWorkCancel` and `workRequestName` reminders across migration.
 * 13. Full 1-to-1 verification of exported `1.json` schema materialized on real SQLite and opened via Room.
 * 14. Verification of zero destructive migrations / zero `fallbackToDestructiveMigration()`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class DatabaseSchemaAndMigrationTest {
    @get:Rule
    val roomTestIoRule = RoomTestIoRule()

    private lateinit var context: Context
    private val dbFilesToCleanup = mutableListOf<String>()
    private val validSha1 = "a1b2c3d4e5f60718".repeat(4)
    private val validSha2 = "1122334455667788".repeat(4)
    private val validSha3 = "99aabbccddeeff00".repeat(4)

    private data class SeededDatasetIds(
        val subjectMathId: Long,
        val subjectPhysicsId: Long,
        val classSessionId: Long,
        val assignmentActiveId: Long,
        val assignmentDeletedForOrphansId: Long,
        val examId: Long,
        val baselinePlanId: Long,
        val supersededPlanId: Long,
        val activePlanId: Long,
        val draftPlanId: Long,
        val activePlanItemId: Long,
        val studySessionId: Long,
        val attachmentActiveId: Long,
        val attachmentMissingFileId: Long,
        val attachmentPendingDeleteId: Long,
        val reminderActiveId: Long,
        val reminderOrphanPendingCancelId: Long
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        for (dbName in dbFilesToCleanup) {
            context.deleteDatabase(dbName)
        }
        dbFilesToCleanup.clear()
    }

    private fun openPersistentV1Db(
        dbName: String = "hadafmand_subphase_g_${UUID.randomUUID()}.db",
        nowUtcMillis: Long = 1_760_000_000_000L,
        generationId: String = "gen-subphase-g-v1"
    ): HadafmandDatabase {
        if (dbName !in dbFilesToCleanup) {
            dbFilesToCleanup += dbName
        }
        return Room.databaseBuilder(context, HadafmandDatabase::class.java, dbName)
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .addMigrations(*HadafmandMigrations.ALL_MIGRATIONS)
            .addCallback(
                HadafmandDatabase.createInitialSeedCallback(
                    nowUtcMillisProvider = { nowUtcMillis },
                    generationIdProvider = { generationId }
                )
            )
            .build()
    }

    private suspend fun populateComprehensiveDataset(
        db: HadafmandDatabase,
        nowUtcMillis: Long = 1_760_000_000_000L
    ): SeededDatasetIds {
        var fakeNow = nowUtcMillis
        val engine = JalaliCalendarEngine()
        val clock = SchoolClock(calendarEngine = engine, nowUtcMillisProvider = { fakeNow })

        val metadataRepo = MetadataRepository(
            database = db,
            systemMetadataDao = db.systemMetadataDao(),
            studentProfileDao = db.studentProfileDao(),
            schoolClock = clock
        )
        val academicRepo = AcademicRepository(
            database = db,
            subjectDao = db.subjectDao(),
            classSessionDao = db.classSessionDao(),
            assignmentDao = db.assignmentDao(),
            examDao = db.examDao(),
            studySessionDao = db.studySessionDao(),
            calendarEngine = engine,
            schoolClock = clock
        )
        val studyPlanRepo = StudyPlanRepository(
            database = db,
            studyPlanDao = db.studyPlanDao(),
            studySessionDao = db.studySessionDao(),
            calendarEngine = engine,
            schoolClock = clock
        )
        val attachmentRepo = AttachmentRepository(
            database = db,
            attachmentDao = db.attachmentDao(),
            systemMetadataDao = db.systemMetadataDao(),
            schoolClock = clock
        )
        val reminderRepo = ReminderRepository(
            database = db,
            reminderDao = db.reminderDao(),
            calendarEngine = engine,
            schoolClock = clock
        )

        metadataRepo.saveStudentProfile(
            displayName = "سهیل فتحی",
            gradeLevel = 12,
            educationStage = "متوسطه دوم",
            studyField = "ریاضی فیزیک",
            academicYearJalali = 1404,
            dailyStudyTargetMinutes = 300
        )

        val subjectMath = academicRepo.createSubject(title = "حسابان ۲", colorHex = "#1E88E5")
        val subjectPhysics = academicRepo.createSubject(title = "فیزیک ۳", colorHex = "#E53935")
        val classSession = academicRepo.createClassSession(
            subjectId = subjectMath.id,
            weekdayIndex = 0,
            startMinuteOfDay = 480,
            endMinuteOfDay = 570,
            locationOrRoom = "کلاس ۲۰۱"
        )
        val assignmentActive = academicRepo.createAssignment(
            subjectId = subjectMath.id,
            title = "تمرین حد و پیوستگی",
            dueDateJalali = 14040815,
            estimatedMinutes = 60
        )
        val assignmentToDelete = academicRepo.createAssignment(
            subjectId = subjectPhysics.id,
            title = "تکلیف موقت برای یتیم‌سازی",
            dueDateJalali = 14040816
        )
        val exam = academicRepo.createExam(
            subjectId = subjectPhysics.id,
            title = "آزمون حرکت‌شناسی",
            examDateJalali = 14040825,
            scoreObtained = 19.0,
            maxScore = 20.0
        )

        // Create historical StudyPlan versions on 14040815:
        // v1 INITIAL_BASELINE -> becomes ARCHIVED_BASELINE
        // v2 RESCHEDULED_ADAPTIVE -> becomes SUPERSEDED
        // v3 MANUAL_EDIT -> stays ACTIVE
        // v4 RESCHEDULED_ADAPTIVE -> stays DRAFT
        fakeNow += 1_000L
        val v1Baseline = studyPlanRepo.createPlanVersion(
            planDateJalali = 14040815,
            planType = StudyPlanType.INITIAL_BASELINE,
            items = listOf(
                PlanItemDraft(
                    titleSnapshot = "مرور فصل ۱ حسابان",
                    startMinuteOfDay = 900,
                    durationMinutes = 60,
                    itemOrder = 0,
                    subjectId = subjectMath.id,
                    assignmentId = assignmentActive.id
                )
            ),
            generationReason = "برنامه پایه اولیه",
            activateImmediately = true
        )
        fakeNow += 1_000L
        val v2Superseded = studyPlanRepo.createPlanVersion(
            planDateJalali = 14040815,
            planType = StudyPlanType.RESCHEDULED_ADAPTIVE,
            items = listOf(
                PlanItemDraft(
                    titleSnapshot = "تغییر برنامه میانی",
                    startMinuteOfDay = 930,
                    durationMinutes = 45,
                    itemOrder = 0,
                    subjectId = subjectPhysics.id,
                    examId = exam.id
                )
            ),
            generationReason = "بازبرنامه‌ریزی میانی",
            activateImmediately = true
        )
        fakeNow += 1_000L
        val v3Active = studyPlanRepo.createPlanVersion(
            planDateJalali = 14040815,
            planType = StudyPlanType.MANUAL_CUSTOM,
            items = listOf(
                PlanItemDraft(
                    titleSnapshot = "تست‌زنی حسابان",
                    startMinuteOfDay = 960,
                    durationMinutes = 75,
                    itemOrder = 0,
                    subjectId = subjectMath.id,
                    assignmentId = assignmentActive.id,
                    itemStatus = PlanItemStatus.DONE,
                    notes = "انجام‌شده با دقت"
                ),
                PlanItemDraft(
                    titleSnapshot = "خلاصه‌نویسی فیزیک",
                    startMinuteOfDay = 1050,
                    durationMinutes = 45,
                    itemOrder = 1,
                    subjectId = subjectPhysics.id,
                    examId = exam.id,
                    itemStatus = PlanItemStatus.PLANNED
                )
            ),
            generationReason = "ویرایش دستی نهایی",
            activateImmediately = true
        )
        fakeNow += 1_000L
        val v4Draft = studyPlanRepo.createPlanVersion(
            planDateJalali = 14040815,
            planType = StudyPlanType.RESCHEDULED_ADAPTIVE,
            items = listOf(
                PlanItemDraft(
                    titleSnapshot = "پیشنویس مرور شب",
                    startMinuteOfDay = 1140,
                    durationMinutes = 30,
                    itemOrder = 0,
                    subjectId = subjectMath.id
                )
            ),
            generationReason = "نسخه پیش‌نویس",
            activateImmediately = false
        )

        val activePlanItem = v3Active.orderedItems.first()
        val studySession = academicRepo.logStudySession(
            sessionDateJalali = 14040815,
            startedAtUtcMillis = fakeNow,
            endedAtUtcMillis = fakeNow + 45 * 60_000L,
            focusedMinutes = 45,
            subjectId = subjectMath.id,
            planItemId = activePlanItem.id,
            assignmentId = assignmentActive.id,
            selfFocusRating = 5,
            notes = "تمرکز عالی پیش از مهاجرت"
        )

        // Attachments covering all 3 lifecycle states: ACTIVE, MISSING_FILE, PENDING_DELETE
        val attActive = attachmentRepo.registerAttachment(
            relativeFilePath = "attachments/calculus_notes_v1.pdf",
            mimeType = "application/pdf",
            fileSizeBytes = 12_000L,
            sha256Hex = validSha1,
            assignmentId = assignmentActive.id,
            lifecycleState = AttachmentLifecycleState.ACTIVE
        )
        val attMissingFile = attachmentRepo.registerAttachment(
            relativeFilePath = "attachments/physics_diagram_v1.png",
            mimeType = "image/png",
            fileSizeBytes = 8_400L,
            sha256Hex = validSha2,
            examId = exam.id,
            lifecycleState = AttachmentLifecycleState.MISSING_FILE
        )
        val attPendingDelete = attachmentRepo.registerAttachment(
            relativeFilePath = "attachments/orphan_worksheet_v1.pdf",
            mimeType = "application/pdf",
            fileSizeBytes = 3_200L,
            sha256Hex = validSha3,
            assignmentId = assignmentToDelete.id,
            lifecycleState = AttachmentLifecycleState.ACTIVE
        )

        // Reminders covering both active-owned and orphaned pendingWorkCancel states
        val remActive = reminderRepo.createReminder(
            title = "یادآور آزمون فیزیک",
            triggerDateJalali = 14040825,
            triggerAtUtcMillis = fakeNow + 86_400_000L,
            workRequestName = "hadafmand_work_exam_active",
            examId = exam.id
        )
        val remOrphan = reminderRepo.createReminder(
            title = "یادآور تکلیف حذف‌شده",
            triggerDateJalali = 14040816,
            triggerAtUtcMillis = fakeNow + 43_200_000L,
            workRequestName = "hadafmand_work_orphan_cancel",
            assignmentId = assignmentToDelete.id
        )

        // Delete assignmentToDelete so triggers atomically transition attPendingDelete -> PENDING_DELETE
        // and remOrphan -> (isEnabled = false, pendingWorkCancel = true, workRequestName intact)
        assertTrue(academicRepo.deleteAssignment(assignmentToDelete.id))

        return SeededDatasetIds(
            subjectMathId = subjectMath.id,
            subjectPhysicsId = subjectPhysics.id,
            classSessionId = classSession.id,
            assignmentActiveId = assignmentActive.id,
            assignmentDeletedForOrphansId = assignmentToDelete.id,
            examId = exam.id,
            baselinePlanId = v1Baseline.plan.id,
            supersededPlanId = v2Superseded.plan.id,
            activePlanId = v3Active.plan.id,
            draftPlanId = v4Draft.plan.id,
            activePlanItemId = activePlanItem.id,
            studySessionId = studySession.id,
            attachmentActiveId = attActive.id,
            attachmentMissingFileId = attMissingFile.id,
            attachmentPendingDeleteId = attPendingDelete.id,
            reminderActiveId = remActive.id,
            reminderOrphanPendingCancelId = remOrphan.id
        )
    }

    // Scenarios 1, 2, 3, 4, 5: Fresh database structure, seed, FKs, indexes, 18 triggers, 2 partial indexes, FK check
    @Test
    fun freshDatabaseV1_hasExactElevenTablesSeededMetadataAllFksIndexesEighteenTriggersAndZeroFkViolations() = runBlocking {
        val db = openPersistentV1Db()
        try {
            val sqlite = db.openHelper.writableDatabase
            val status = HadafmandMigrations.inspectDatabaseStatus(sqlite)

            // Scenario 1: Exact 11 baseline tables, version 1, FK enabled, WAL mode
            assertEquals(1, status.userVersion)
            assertEquals("wal", status.journalMode)
            assertTrue("PRAGMA foreign_keys must be ON", status.foreignKeysEnabled)
            assertEquals(HadafmandMigrations.EXPECTED_V1_IDENTITY_HASH, status.roomIdentityHash)
            assertEquals(HadafmandMigrations.EXPECTED_V1_TABLES, status.userTables)
            assertTrue(status.missingBaselineTables.isEmpty())
            assertTrue("Fresh DB status must be completely healthy", status.isHealthy)

            // Scenario 2: Seeded system_metadata & Asia/Tehran default
            val metadata = db.systemMetadataDao().getMetadata()
            assertNotNull(metadata)
            assertEquals(SystemMetadataEntity.SINGLETON_ID, metadata!!.id)
            assertEquals(SchoolClock.DEFAULT_SCHOOL_TIMEZONE_ID, metadata.schoolTimeZoneId)
            assertEquals("Asia/Tehran", metadata.schoolTimeZoneId)
            assertEquals(1, metadata.schemaIntegrityVersion)
            assertEquals("gen-subphase-g-v1", metadata.activeAttachmentGenerationId)
            assertEquals(1, db.systemMetadataDao().countRows())

            // Scenario 4: All 18 triggers (12 core + 6 BEFORE DELETE) and 2 Partial Unique Indexes
            assertEquals(18, HadafmandDatabaseIntegrity.ALL_TRIGGER_NAMES.size)
            assertEquals(2, HadafmandDatabaseIntegrity.ALL_PARTIAL_INDEX_NAMES.size)
            assertEquals(HadafmandDatabaseIntegrity.ALL_TRIGGER_NAMES, status.installedTriggers)
            assertEquals(HadafmandDatabaseIntegrity.ALL_PARTIAL_INDEX_NAMES, status.installedPartialIndexes)
            assertTrue(status.missingIntegrityTriggers.isEmpty())
            assertTrue(status.missingIntegrityIndexes.isEmpty())

            // Scenario 3: Verify all standard Room indexes & FKs match exported 1.json
            val schemaJson = loadExportedV1SchemaJson()
            val expectedEntities = schemaJson.getJSONObject("database").getJSONArray("entities")
            val allLiveIndexes = queryMasterNames(sqlite, "SELECT name FROM sqlite_master WHERE type = 'index'")

            for (i in 0 until expectedEntities.length()) {
                val entityObj = expectedEntities.getJSONObject(i)
                val tableName = entityObj.getString("tableName")
                val indices = entityObj.optJSONArray("indices")
                if (indices != null) {
                    for (j in 0 until indices.length()) {
                        val idxName = indices.getJSONObject(j).getString("name")
                        assertTrue(
                            "Standard Room index '$idxName' on '$tableName' must exist in sqlite_master",
                            idxName in allLiveIndexes
                        )
                    }
                }

                val expectedFks = entityObj.optJSONArray("foreignKeys")
                val expectedFkCount = expectedFks?.length() ?: 0
                val actualFkCount = countForeignKeys(sqlite, tableName)
                assertEquals(
                    "Foreign key count on '$tableName' must match 1.json",
                    expectedFkCount,
                    actualFkCount
                )
            }

            // Scenario 5: PRAGMA foreign_key_check == 0 on both empty & populated DB
            assertTrue(HadafmandMigrations.runForeignKeyCheck(sqlite).isEmpty())
            HadafmandMigrations.verifyForeignKeyIntegrity(sqlite)

            populateComprehensiveDataset(db)
            assertTrue(HadafmandMigrations.runForeignKeyCheck(sqlite).isEmpty())
            HadafmandMigrations.verifyForeignKeyIntegrity(sqlite)
        } finally {
            db.close()
        }
    }

    // Scenario 5 (negative proof): Verify verifyForeignKeyIntegrity genuinely catches broken FKs
    @Test
    fun verifyForeignKeyIntegrity_detectsAndRejectsBrokenForeignKeyReference() {
        val dbName = "hadafmand_fk_negative_${UUID.randomUUID()}.db"
        dbFilesToCleanup += dbName
        val db = openPersistentV1Db(dbName = dbName)
        // Materialize the file-backed DB on disk before closing
        assertTrue(HadafmandMigrations.inspectDatabaseStatus(db.openHelper.writableDatabase).isHealthy)
        db.close()

        val dbFile = context.getDatabasePath(dbName)
        val rawDb = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            rawDb.execSQL("PRAGMA foreign_keys = OFF")
            rawDb.execSQL(
                """
                INSERT INTO class_sessions (
                    subjectId, weekdayIndex, startMinuteOfDay, endMinuteOfDay,
                    locationOrRoom, isRecurringWeekly, specificDateJalali, createdAtUtcMillis
                ) VALUES (999999, 0, 480, 540, NULL, 1, NULL, 1000)
                """.trimIndent()
            )
        } finally {
            rawDb.close()
        }

        val reopened = openPersistentV1Db(dbName = dbName)
        try {
            val sqlite = reopened.openHelper.writableDatabase
            val violations = HadafmandMigrations.runForeignKeyCheck(sqlite)
            assertEquals(1, violations.size)
            assertEquals("class_sessions", violations.first().table)
            assertEquals("subjects", violations.first().parentTable)

            val status = HadafmandMigrations.inspectDatabaseStatus(sqlite)
            assertFalse("Database with FK violation must not report healthy", status.isHealthy)

            try {
                HadafmandMigrations.verifyForeignKeyIntegrity(sqlite)
                fail("Expected DatabaseMigrationIntegrityException on broken FK")
            } catch (e: DatabaseMigrationIntegrityException) {
                assertEquals(1, e.violations.size)
            }
        } finally {
            reopened.close()
        }
    }

    // Scenarios 6 & 7: File-backed close/reopen persistence + idempotent integrity re-installation
    @Test
    fun fileBackedDatabase_preservesAllElevenTablesAcrossCloseReopen_andIdempotentIntegrityReinstall() = runBlocking {
        val dbName = "hadafmand_reopen_${UUID.randomUUID()}.db"
        val ids: SeededDatasetIds

        val db1 = openPersistentV1Db(dbName = dbName)
        try {
            ids = populateComprehensiveDataset(db1)
            val sqlite1 = db1.openHelper.writableDatabase
            // Scenario 7: Idempotent reinstall outside AND inside an active transaction
            HadafmandDatabaseIntegrity.install(sqlite1)
            sqlite1.beginTransaction()
            try {
                HadafmandDatabaseIntegrity.install(sqlite1)
                sqlite1.setTransactionSuccessful()
            } finally {
                sqlite1.endTransaction()
            }
            assertTrue(HadafmandMigrations.inspectDatabaseStatus(sqlite1).isHealthy)
        } finally {
            db1.close()
        }

        // Scenario 6: Reopen file-backed DB and verify every table's persisted records
        val db2 = openPersistentV1Db(dbName = dbName)
        try {
            val status = HadafmandMigrations.inspectDatabaseStatus(db2.openHelper.writableDatabase)
            assertTrue(status.isHealthy)
            assertEquals(1, status.userVersion)
            assertEquals(HadafmandMigrations.EXPECTED_V1_IDENTITY_HASH, status.roomIdentityHash)

            assertEquals("سهیل فتحی", db2.studentProfileDao().getProfile()?.displayName)
            assertEquals("حسابان ۲", db2.subjectDao().getSubjectById(ids.subjectMathId)?.title)
            assertEquals("کلاس ۲۰۱", db2.classSessionDao().getClassSessionById(ids.classSessionId)?.locationOrRoom)
            assertEquals("تمرین حد و پیوستگی", db2.assignmentDao().getAssignmentById(ids.assignmentActiveId)?.title)
            assertEquals(19.0, db2.examDao().getExamById(ids.examId)?.scoreObtained ?: 0.0, 0.001)
            assertEquals(4, db2.studyPlanDao().getPlansForDate(14040815).size)
            assertEquals(45, db2.studySessionDao().getStudySessionById(ids.studySessionId)?.focusedMinutes)
            assertEquals(AttachmentLifecycleState.ACTIVE, db2.attachmentDao().getAttachmentById(ids.attachmentActiveId)?.lifecycleState)
            assertEquals(AttachmentLifecycleState.MISSING_FILE, db2.attachmentDao().getAttachmentById(ids.attachmentMissingFileId)?.lifecycleState)
            assertEquals(AttachmentLifecycleState.PENDING_DELETE, db2.attachmentDao().getAttachmentById(ids.attachmentPendingDeleteId)?.lifecycleState)
            assertEquals("hadafmand_work_orphan_cancel", db2.reminderDao().getReminderById(ids.reminderOrphanPendingCancelId)?.workRequestName)
            assertTrue(db2.reminderDao().getReminderById(ids.reminderOrphanPendingCancelId)!!.pendingWorkCancel)
        } finally {
            db2.close()
        }
    }

    // Scenarios 8, 10, 11, 12: Isolated test-only v1 -> v2 migration using Safe Migration Protocol
    // preserving all 11 tables, StudyPlan history, Attachment states, Reminder cancel states,
    // recording lastMigrationUtcMillis, and keeping production ALL_MIGRATIONS clean.
    @Test
    fun isolatedTestMigration_preservesAllDataStudyPlanHistoryAttachmentsReminders_andRecordsTimestamp() = runBlocking {
        // Production registry must stay untouched (empty for schema v1)
        assertTrue(HadafmandMigrations.ALL_MIGRATIONS.isEmpty())

        val dbName = "hadafmand_isolated_mig_${UUID.randomUUID()}.db"
        val migrationTimestamp = 1_765_000_123_456L
        val ids: SeededDatasetIds

        val dbV1 = openPersistentV1Db(dbName = dbName)
        try {
            ids = populateComprehensiveDataset(dbV1)
            val preStatus = HadafmandMigrations.inspectDatabaseStatus(dbV1.openHelper.writableDatabase)
            assertTrue(preStatus.isHealthy)
            assertFalse(preStatus.hasLastMigrationUtcMillisColumn)
            assertNull(preStatus.lastMigrationUtcMillis)

            // Build an isolated test-only v1 -> v2 migration using the real Safe Migration Protocol:
            // 1. Adds `lastMigrationUtcMillis` to `system_metadata`
            // 2. Performs a real SQLite `rebuildTableSafely` on `study_sessions` (adding `sessionTag`)
            // 3. Automatically re-installs all 18 triggers + 2 partial unique indexes, runs
            //    `PRAGMA foreign_key_check`, and records `lastMigrationUtcMillis` strictly after pass.
            val isolatedMigration1To2: Migration = HadafmandMigrations.createSafeMigration(
                startVersion = 1,
                endVersion = 2,
                targetIntegrityVersion = 2,
                nowUtcMillisProvider = { migrationTimestamp }
            ) { sqlite ->
                sqlite.execSQL(
                    "ALTER TABLE system_metadata ADD COLUMN ${HadafmandMigrations.LAST_MIGRATION_UTC_MILLIS_COLUMN} INTEGER DEFAULT NULL"
                )
                HadafmandMigrations.rebuildTableSafely(
                    db = sqlite,
                    tableName = "study_sessions",
                    createTempTableSql = """
                        CREATE TABLE study_sessions_migration_new (
                            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            subjectId INTEGER,
                            planItemId INTEGER,
                            assignmentId INTEGER,
                            sessionDateJalali INTEGER NOT NULL,
                            subjectNameSnapshot TEXT NOT NULL,
                            startedAtUtcMillis INTEGER NOT NULL,
                            endedAtUtcMillis INTEGER NOT NULL,
                            focusedMinutes INTEGER NOT NULL,
                            selfFocusRating INTEGER,
                            notes TEXT,
                            sessionTag TEXT DEFAULT NULL,
                            FOREIGN KEY(subjectId) REFERENCES subjects(id) ON UPDATE NO ACTION ON DELETE SET NULL,
                            FOREIGN KEY(planItemId) REFERENCES plan_items(id) ON UPDATE NO ACTION ON DELETE SET NULL,
                            FOREIGN KEY(assignmentId) REFERENCES assignments(id) ON UPDATE NO ACTION ON DELETE SET NULL
                        )
                    """.trimIndent(),
                    copyDataSql = """
                        INSERT INTO study_sessions_migration_new (
                            id, subjectId, planItemId, assignmentId, sessionDateJalali,
                            subjectNameSnapshot, startedAtUtcMillis, endedAtUtcMillis,
                            focusedMinutes, selfFocusRating, notes, sessionTag
                        )
                        SELECT
                            id, subjectId, planItemId, assignmentId, sessionDateJalali,
                            subjectNameSnapshot, startedAtUtcMillis, endedAtUtcMillis,
                            focusedMinutes, selfFocusRating, notes, 'migrated_v2'
                        FROM study_sessions
                    """.trimIndent(),
                    recreateStandardIndexesSql = listOf(
                        "CREATE INDEX IF NOT EXISTS index_study_sessions_subjectId ON study_sessions (subjectId)",
                        "CREATE INDEX IF NOT EXISTS index_study_sessions_planItemId ON study_sessions (planItemId)",
                        "CREATE INDEX IF NOT EXISTS index_study_sessions_assignmentId ON study_sessions (assignmentId)",
                        "CREATE INDEX IF NOT EXISTS index_study_sessions_sessionDateJalali ON study_sessions (sessionDateJalali)"
                    )
                )
            }

            // Execute inside an outer transaction exactly like RoomDatabase.onUpgrade does
            val sqlite = dbV1.openHelper.writableDatabase
            sqlite.beginTransaction()
            try {
                isolatedMigration1To2.migrate(sqlite)
                sqlite.setTransactionSuccessful()
            } finally {
                sqlite.endTransaction()
            }

            // Verify post-migration health, timestamp, rebuilt column, and triggers/indexes
            val postStatus = HadafmandMigrations.inspectDatabaseStatus(sqlite)
            assertTrue("Post-migration database must remain completely healthy", postStatus.isHealthy)
            assertTrue(postStatus.hasLastMigrationUtcMillisColumn)
            assertEquals(migrationTimestamp, postStatus.lastMigrationUtcMillis)
            assertEquals(2, postStatus.schemaIntegrityVersion)
            assertEquals(HadafmandDatabaseIntegrity.ALL_TRIGGER_NAMES, postStatus.installedTriggers)
            assertEquals(HadafmandDatabaseIntegrity.ALL_PARTIAL_INDEX_NAMES, postStatus.installedPartialIndexes)
            assertTrue(postStatus.foreignKeyViolations.isEmpty())
            assertTrue(HadafmandMigrations.hasColumn(sqlite, "study_sessions", "sessionTag"))

            // Verify rebuilt study_sessions row preserved with new column populated
            sqlite.query(
                "SELECT focusedMinutes, notes, sessionTag FROM study_sessions WHERE id = ?",
                arrayOf(ids.studySessionId)
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(45, cursor.getInt(0))
                assertEquals("تمرکز عالی پیش از مهاجرت", cursor.getString(1))
                assertEquals("migrated_v2", cursor.getString(2))
            }

            // Scenario 10: Historical StudyPlan versions & PlanItems preserved intact
            val plansAfter = dbV1.studyPlanDao().getPlansForDate(14040815)
            assertEquals(4, plansAfter.size)
            assertEquals(StudyPlanStatus.ARCHIVED_BASELINE, plansAfter.first { it.plan.id == ids.baselinePlanId }.plan.planStatus)
            assertEquals(StudyPlanStatus.SUPERSEDED, plansAfter.first { it.plan.id == ids.supersededPlanId }.plan.planStatus)
            assertEquals(StudyPlanStatus.ACTIVE, plansAfter.first { it.plan.id == ids.activePlanId }.plan.planStatus)
            assertEquals(StudyPlanStatus.DRAFT, plansAfter.first { it.plan.id == ids.draftPlanId }.plan.planStatus)
            val activeItemsAfter = plansAfter.first { it.plan.id == ids.activePlanId }.orderedItems
            assertEquals(2, activeItemsAfter.size)
            assertEquals("تست‌زنی حسابان", activeItemsAfter[0].titleSnapshot)
            assertEquals(PlanItemStatus.DONE, activeItemsAfter[0].itemStatus)
            assertEquals("انجام‌شده با دقت", activeItemsAfter[0].notes)
            assertEquals("خلاصه‌نویسی فیزیک", activeItemsAfter[1].titleSnapshot)
            assertEquals(PlanItemStatus.PLANNED, activeItemsAfter[1].itemStatus)

            // Scenario 11: ACTIVE, MISSING_FILE, and PENDING_DELETE attachments preserved intact
            val attActive = dbV1.attachmentDao().getAttachmentById(ids.attachmentActiveId)!!
            val attMissing = dbV1.attachmentDao().getAttachmentById(ids.attachmentMissingFileId)!!
            val attPending = dbV1.attachmentDao().getAttachmentById(ids.attachmentPendingDeleteId)!!
            assertEquals(AttachmentLifecycleState.ACTIVE, attActive.lifecycleState)
            assertEquals(ids.assignmentActiveId, attActive.assignmentId)
            assertEquals(AttachmentLifecycleState.MISSING_FILE, attMissing.lifecycleState)
            assertEquals(ids.examId, attMissing.examId)
            assertEquals(AttachmentLifecycleState.PENDING_DELETE, attPending.lifecycleState)
            assertNull(attPending.assignmentId)
            assertEquals(1, dbV1.attachmentDao().countActiveReferencesForPath("attachments/calculus_notes_v1.pdf"))
            assertEquals(0, dbV1.attachmentDao().countActiveReferencesForPath("attachments/orphan_worksheet_v1.pdf"))

            // Scenario 12: Active & orphaned pendingWorkCancel reminders + workRequestName preserved intact
            val remActive = dbV1.reminderDao().getReminderById(ids.reminderActiveId)!!
            val remOrphan = dbV1.reminderDao().getReminderById(ids.reminderOrphanPendingCancelId)!!
            assertTrue(remActive.isEnabled)
            assertFalse(remActive.pendingWorkCancel)
            assertEquals("hadafmand_work_exam_active", remActive.workRequestName)
            assertEquals(ids.examId, remActive.examId)

            assertFalse(remOrphan.isEnabled)
            assertTrue(remOrphan.pendingWorkCancel)
            assertEquals("hadafmand_work_orphan_cancel", remOrphan.workRequestName)
            assertNull(remOrphan.assignmentId)
            assertNull(remOrphan.examId)
            assertNull(remOrphan.planItemId)

            // Integrity triggers remain actively enforced after migration (e.g., cannot re-enable orphan reminder)
            var reenableRejected = false
            try {
                sqlite.execSQL("UPDATE reminders SET isEnabled = 1 WHERE id = ${ids.reminderOrphanPendingCancelId}")
            } catch (_: SQLiteConstraintException) {
                reenableRejected = true
            }
            assertTrue("Orphaned reminder re-enable must remain blocked post-migration", reenableRejected)
        } finally {
            dbV1.close()
        }
    }

    // Scenario 9: Controlled mid-migration error injection proves complete atomic rollback
    // (standalone transaction, nested SAVEPOINT inside outer transaction, and rebuild row-loss guard)
    @Test
    fun midMigrationFailure_rollsBackCompletelyAndLeavesOriginalV1DatabaseReopenableAndIntact() = runBlocking {
        val dbName = "hadafmand_rollback_${UUID.randomUUID()}.db"
        val ids: SeededDatasetIds

        val db1 = openPersistentV1Db(dbName = dbName)
        try {
            ids = populateComprehensiveDataset(db1)
            val sqlite = db1.openHelper.writableDatabase
            val originalUpdatedAt = db1.systemMetadataDao().getMetadata()!!.updatedAtUtcMillis

            // Sub-case 9A: Standalone execution failing AFTER DDL + DML mutations
            val failingMigration = HadafmandMigrations.createSafeMigration(
                startVersion = 1,
                endVersion = 2,
                nowUtcMillisProvider = { originalUpdatedAt + 99_999L }
            ) { db ->
                db.execSQL(
                    "ALTER TABLE system_metadata ADD COLUMN ${HadafmandMigrations.LAST_MIGRATION_UTC_MILLIS_COLUMN} INTEGER DEFAULT NULL"
                )
                db.execSQL("UPDATE student_profile SET displayName = 'CORRUPTED_MID_MIGRATION' WHERE id = 1")
                db.execSQL("CREATE TABLE temp_leaked_table (id INTEGER PRIMARY KEY)")
                throw IllegalStateException("Injected mid-migration crash")
            }

            var caughtCrash = false
            try {
                failingMigration.migrate(sqlite)
            } catch (e: IllegalStateException) {
                assertTrue(e.message!!.contains("Injected mid-migration crash"))
                caughtCrash = true
            }
            assertTrue("Mid-migration exception must propagate and never be swallowed", caughtCrash)

            // Verify 100% rollback of DDL, DML, and metadata timestamp
            assertFalse(HadafmandMigrations.hasColumn(sqlite, "system_metadata", HadafmandMigrations.LAST_MIGRATION_UTC_MILLIS_COLUMN))
            assertFalse(HadafmandMigrations.hasTable(sqlite, "temp_leaked_table"))
            assertEquals("سهیل فتحی", db1.studentProfileDao().getProfile()?.displayName)
            assertEquals(originalUpdatedAt, db1.systemMetadataDao().getMetadata()?.updatedAtUtcMillis)
            assertTrue(HadafmandMigrations.inspectDatabaseStatus(sqlite).isHealthy)

            // Sub-case 9B: Failure inside an outer active transaction (SAVEPOINT rollback path)
            sqlite.beginTransaction()
            try {
                var savepointFailed = false
                try {
                    HadafmandMigrations.executeSafeMigration(
                        db = sqlite,
                        startVersion = 1,
                        endVersion = 2
                    ) { db ->
                        db.execSQL("UPDATE student_profile SET displayName = 'SAVEPOINT_DIRTY' WHERE id = 1")
                        throw RuntimeException("Injected savepoint crash")
                    }
                } catch (e: RuntimeException) {
                    assertTrue(e.message!!.contains("Injected savepoint crash"))
                    savepointFailed = true
                }
                assertTrue(savepointFailed)
                // Even within the outer transaction, SAVEPOINT rolled back the dirty write
                sqlite.query("SELECT displayName FROM student_profile WHERE id = 1").use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("سهیل فتحی", c.getString(0))
                }
                sqlite.setTransactionSuccessful()
            } finally {
                sqlite.endTransaction()
            }

            // Sub-case 9C: rebuildTableSafely aborts BEFORE dropping original table if row count drops
            var rowLossBlocked = false
            try {
                HadafmandMigrations.executeSafeMigration(
                    db = sqlite,
                    startVersion = 1,
                    endVersion = 2
                ) { db ->
                    HadafmandMigrations.rebuildTableSafely(
                        db = db,
                        tableName = "study_sessions",
                        createTempTableSql = """
                            CREATE TABLE study_sessions_migration_new (
                                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                subjectId INTEGER,
                                planItemId INTEGER,
                                assignmentId INTEGER,
                                sessionDateJalali INTEGER NOT NULL,
                                subjectNameSnapshot TEXT NOT NULL,
                                startedAtUtcMillis INTEGER NOT NULL,
                                endedAtUtcMillis INTEGER NOT NULL,
                                focusedMinutes INTEGER NOT NULL,
                                selfFocusRating INTEGER,
                                notes TEXT
                            )
                        """.trimIndent(),
                        // Intentionally copies 0 rows while original table has 1 row -> must abort!
                        copyDataSql = """
                            INSERT INTO study_sessions_migration_new
                            SELECT * FROM study_sessions WHERE 1 = 0
                        """.trimIndent()
                    )
                }
            } catch (_: DatabaseMigrationIntegrityException) {
                rowLossBlocked = true
            }
            assertTrue("Table rebuild losing rows must abort with DatabaseMigrationIntegrityException", rowLossBlocked)
            assertFalse(HadafmandMigrations.hasTable(sqlite, "study_sessions_migration_new"))
            assertNotNull(db1.studySessionDao().getStudySessionById(ids.studySessionId))
        } finally {
            db1.close()
        }

        // Database must still reopen cleanly with Room HadafmandDatabase v1 with all original data intact
        val reopened = openPersistentV1Db(dbName = dbName)
        try {
            val status = HadafmandMigrations.inspectDatabaseStatus(reopened.openHelper.writableDatabase)
            assertTrue(status.isHealthy)
            assertEquals(1, status.userVersion)
            assertEquals("سهیل فتحی", reopened.studentProfileDao().getProfile()?.displayName)
            assertEquals(4, reopened.studyPlanDao().getPlansForDate(14040815).size)
            assertEquals(AttachmentLifecycleState.PENDING_DELETE, reopened.attachmentDao().getAttachmentById(ids.attachmentPendingDeleteId)?.lifecycleState)
            assertTrue(reopened.reminderDao().getReminderById(ids.reminderOrphanPendingCancelId)!!.pendingWorkCancel)
        } finally {
            reopened.close()
        }
    }

    // Scenario 13: Exported Schema v1 JSON matches real Room entities 1-to-1 AND passes Room's
    // generated `onValidateSchema` when materialized directly from `1.json` DDL on real SQLite.
    // Note: `MigrationTestHelper` in `room-testing:2.7.0` reads from `Instrumentation.context.assets`
    // (designed for `androidTest`), which is not populated by `test.assets` under Robolectric JVM
    // tests; therefore this test materializes `1.json` directly into real SQLite and validates it
    // through Room's real `HadafmandDatabase` validator.
    @Test
    fun exportedSchemaV1Json_matchesRealEntitiesOneToOne_andPassesRoomOnValidateSchema() {
        val schemaJson = loadExportedV1SchemaJson()
        val dbObj = schemaJson.getJSONObject("database")
        assertEquals(1, dbObj.getInt("version"))
        assertEquals(HadafmandMigrations.EXPECTED_V1_IDENTITY_HASH, dbObj.getString("identityHash"))

        val entities = dbObj.getJSONArray("entities")
        assertEquals(11, entities.length())

        // Materialize a fresh file-backed SQLite database directly from exported `1.json` DDL
        val schemaDbName = "hadafmand_from_schema_json_v1_${UUID.randomUUID()}.db"
        dbFilesToCleanup += schemaDbName
        val dbFile = context.getDatabasePath(schemaDbName)
        dbFile.parentFile?.mkdirs()

        val rawDb = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            rawDb.setForeignKeyConstraintsEnabled(true)
            for (i in 0 until entities.length()) {
                val entityObj = entities.getJSONObject(i)
                val tableName = entityObj.getString("tableName")
                val createSql = entityObj.getString("createSql")
                    .replace("\${TABLE_NAME}", tableName)
                rawDb.execSQL(createSql)

                val indices = entityObj.optJSONArray("indices")
                if (indices != null) {
                    for (j in 0 until indices.length()) {
                        val idxSql = indices.getJSONObject(j).getString("createSql")
                            .replace("\${TABLE_NAME}", tableName)
                        rawDb.execSQL(idxSql)
                    }
                }
            }
            val setupQueries = dbObj.getJSONArray("setupQueries")
            for (k in 0 until setupQueries.length()) {
                rawDb.execSQL(setupQueries.getString(k))
            }
            rawDb.version = 1

            // Verify every table & column declared in 1.json matches PRAGMA table_info on live SQLite
            for (i in 0 until entities.length()) {
                val entityObj = entities.getJSONObject(i)
                val tableName = entityObj.getString("tableName")
                val fields = entityObj.getJSONArray("fields")
                val liveColumns = linkedMapOf<String, Boolean>()
                rawDb.rawQuery("PRAGMA table_info($tableName)", null).use { cursor ->
                    val nameIdx = cursor.getColumnIndexOrThrow("name")
                    val notNullIdx = cursor.getColumnIndexOrThrow("notnull")
                    while (cursor.moveToNext()) {
                        liveColumns[cursor.getString(nameIdx)] = cursor.getInt(notNullIdx) == 1
                    }
                }

                assertEquals(
                    "Column count mismatch on table '$tableName'",
                    fields.length(),
                    liveColumns.size
                )
                for (j in 0 until fields.length()) {
                    val field = fields.getJSONObject(j)
                    val colName = field.getString("columnName")
                    val notNull = field.optBoolean("notNull", false)
                    assertEquals(
                        "Nullability mismatch on $tableName.$colName",
                        notNull,
                        liveColumns[colName]
                    )
                }
            }
        } finally {
            rawDb.close()
        }

        // Reopen the 1.json-materialized DB via real Room HadafmandDatabase so Room's own generated
        // schema validator (`onOpen` + `room_master_table` identityHash check) and integrity installer
        // execute end-to-end with zero mismatch!
        val roomValidated = openPersistentV1Db(dbName = schemaDbName)
        try {
            val status = HadafmandMigrations.inspectDatabaseStatus(roomValidated.openHelper.writableDatabase)
            assertTrue("Room validation + integrity checks must pass on 1.json DB", status.isHealthy)
            assertEquals(1, status.userVersion)
            assertEquals(HadafmandMigrations.EXPECTED_V1_IDENTITY_HASH, status.roomIdentityHash)
            assertEquals(HadafmandMigrations.EXPECTED_V1_TABLES, status.userTables)
        } finally {
            roomValidated.close()
        }
    }

    // Scenario 14: No destructive migration fallback; registry validation rejects invalid configs;
    // real HadafmandDatabase.create refuses to wipe data on schema version mismatch.
    @Test
    fun productionDatabase_hasZeroDestructiveFallback_andValidatesMigrationRegistryStrictly() = runBlocking {
        // 1. Validate production registry at Schema v1
        assertEquals(1, HadafmandDatabase.SCHEMA_VERSION)
        assertTrue(HadafmandMigrations.ALL_MIGRATIONS.isEmpty())
        HadafmandMigrations.validateMigrationRegistry(
            migrations = HadafmandMigrations.ALL_MIGRATIONS,
            currentSchemaVersion = HadafmandDatabase.SCHEMA_VERSION
        )

        // 2. Registry validator rejects dummy v1 migrations, downgrades, duplicates, and broken chains
        val dummy1To2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) = Unit
        }
        val dummy2To3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) = Unit
        }
        val invalidDowngrade = object : Migration(2, 1) {
            override fun migrate(db: SupportSQLiteDatabase) = Unit
        }
        val gap1To3 = object : Migration(1, 3) {
            override fun migrate(db: SupportSQLiteDatabase) = Unit
        }

        // Valid chain for hypothetical v3 passes
        HadafmandMigrations.validateMigrationRegistry(arrayOf(dummy1To2, dummy2To3), currentSchemaVersion = 3)
        HadafmandMigrations.validateMigrationRegistry(arrayOf(gap1To3), currentSchemaVersion = 3)

        // Invalid registries must throw DatabaseMigrationIntegrityException
        assertThrowsMigrationIntegrity("Migration exceeding currentSchemaVersion=1") {
            HadafmandMigrations.validateMigrationRegistry(arrayOf(dummy1To2), currentSchemaVersion = 1)
        }
        assertThrowsMigrationIntegrity("Downgrade migration 2 -> 1") {
            HadafmandMigrations.validateMigrationRegistry(arrayOf(invalidDowngrade), currentSchemaVersion = 2)
        }
        assertThrowsMigrationIntegrity("Duplicate edge 1 -> 2") {
            HadafmandMigrations.validateMigrationRegistry(arrayOf(dummy1To2, dummy1To2), currentSchemaVersion = 2)
        }
        assertThrowsMigrationIntegrity("Unreachable v3 (only 1 -> 2 registered)") {
            HadafmandMigrations.validateMigrationRegistry(arrayOf(dummy1To2), currentSchemaVersion = 3)
        }

        // 3. Runtime proof that HadafmandDatabase.create() does NOT use fallbackToDestructiveMigration():
        // Seed real data in `hadafmand.db`, bump PRAGMA user_version to 99, reopen via HadafmandDatabase.create()
        // -> Room MUST throw IllegalStateException and NEVER wipe the student's existing records!
        dbFilesToCleanup += HadafmandDatabase.DATABASE_NAME
        context.deleteDatabase(HadafmandDatabase.DATABASE_NAME)

        val seededDb = HadafmandDatabase.create(context)
        val savedSubjectId: Long
        try {
            val engine = JalaliCalendarEngine()
            val clock = SchoolClock(calendarEngine = engine)
            val academicRepo = AcademicRepository(
                database = seededDb,
                subjectDao = seededDb.subjectDao(),
                classSessionDao = seededDb.classSessionDao(),
                assignmentDao = seededDb.assignmentDao(),
                examDao = seededDb.examDao(),
                studySessionDao = seededDb.studySessionDao(),
                calendarEngine = engine,
                schoolClock = clock
            )
            savedSubjectId = academicRepo.createSubject(title = "ادبیات فارسی ۳", colorHex = "#43A047").id
        } finally {
            seededDb.close()
        }

        val dbFile = context.getDatabasePath(HadafmandDatabase.DATABASE_NAME)
        val rawVersionBump = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            rawVersionBump.execSQL("PRAGMA user_version = 99")
        } finally {
            rawVersionBump.close()
        }

        val mismatchedDb = HadafmandDatabase.create(context)
        var refusedDestructiveMigration = false
        try {
            mismatchedDb.subjectDao().getSubjectById(savedSubjectId)
            fail("Expected IllegalStateException: production DB must NEVER destructively wipe on version mismatch")
        } catch (_: IllegalStateException) {
            refusedDestructiveMigration = true
        } finally {
            mismatchedDb.close()
        }
        assertTrue("Production HadafmandDatabase.create must fail fast without destructive fallback", refusedDestructiveMigration)

        // Confirm the student's subject row is still 100% intact on disk after the rejected open!
        val rawVerify = SQLiteDatabase.openDatabase(dbFile.path, null, SQLiteDatabase.OPEN_READONLY)
        try {
            rawVerify.rawQuery("SELECT title FROM subjects WHERE id = ?", arrayOf(savedSubjectId.toString())).use { c ->
                assertTrue("Existing user data must remain intact when migration is missing", c.moveToFirst())
                assertEquals("ادبیات فارسی ۳", c.getString(0))
            }
        } finally {
            rawVerify.close()
        }
    }

    private fun loadExportedV1SchemaJson(): JSONObject {
        val relativeSchemaPath = "com.hadafmand.app.data.local.db.HadafmandDatabase/1.json"
        val candidateFiles = listOf(
            File("schemas/$relativeSchemaPath"),
            File("app/schemas/$relativeSchemaPath")
        )
        val rawJson = candidateFiles.firstOrNull { it.isFile }?.readText()
            ?: context.assets.open(relativeSchemaPath).bufferedReader().use { it.readText() }
        return JSONObject(rawJson)
    }

    private fun queryMasterNames(db: SupportSQLiteDatabase, sql: String): Set<String> {
        val names = mutableSetOf<String>()
        db.query(sql).use { cursor ->
            while (cursor.moveToNext()) {
                names += cursor.getString(0)
            }
        }
        return names
    }

    private fun countForeignKeys(db: SupportSQLiteDatabase, tableName: String): Int {
        var count = 0
        db.query("PRAGMA foreign_key_list($tableName)").use { cursor ->
            while (cursor.moveToNext()) {
                count++
            }
        }
        return count
    }

    private fun assertThrowsMigrationIntegrity(label: String, block: () -> Unit) {
        try {
            block()
            fail("Expected DatabaseMigrationIntegrityException for: $label")
        } catch (_: DatabaseMigrationIntegrityException) {
            // Expected
        }
    }
}
