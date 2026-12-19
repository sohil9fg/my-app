package com.hadafmand.app.data

import com.hadafmand.app.RoomTestIoRule
import org.junit.Rule
import android.content.Context
import android.database.sqlite.SQLiteConstraintException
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
import com.hadafmand.app.data.local.entity.StudyPlanType
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.AttachmentRepository
import com.hadafmand.app.data.repository.MetadataRepository
import com.hadafmand.app.data.repository.PlanItemDraft
import com.hadafmand.app.data.repository.ReminderRepository
import com.hadafmand.app.data.repository.StudyPlanRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * Phase 3 Sub-phase A automated verification suite for:
 * 1. Exhaustive Migration Registry graph validation ([HadafmandMigrations.validateMigrationRegistry]).
 * 2. Real SQLite Foreign Key dependency inspection ([HadafmandMigrations.findIncomingForeignKeyReferences])
 *    and parent-table protection + leaf-table safety in [HadafmandMigrations.rebuildTableSafely].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class MigrationSafetyHardeningTest {
    @get:Rule
    val roomTestIoRule = RoomTestIoRule()

    private lateinit var context: Context
    private val dbFilesToCleanup = mutableListOf<String>()
    private val validSha1 = "a1b2c3d4e5f60718".repeat(4)
    private val validSha2 = "1122334455667788".repeat(4)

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
        dbName: String = "hadafmand_p3a_${UUID.randomUUID()}.db"
    ): HadafmandDatabase {
        if (dbName !in dbFilesToCleanup) {
            dbFilesToCleanup += dbName
        }
        return Room.databaseBuilder(context, HadafmandDatabase::class.java, dbName)
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .addMigrations(*HadafmandMigrations.ALL_MIGRATIONS)
            .addCallback(
                HadafmandDatabase.createInitialSeedCallback(
                    nowUtcMillisProvider = { 1_760_000_000_000L },
                    generationIdProvider = { "gen-p3a-v1" }
                )
            )
            .build()
    }

    private fun noopMigration(start: Int, end: Int): Migration = object : Migration(start, end) {
        override fun migrate(db: SupportSQLiteDatabase) = Unit
    }

    private fun assertRegistryRejected(
        expectedKeyword: String,
        migrations: Array<Migration>,
        currentSchemaVersion: Int,
        initialSchemaVersion: Int = 1
    ) {
        try {
            HadafmandMigrations.validateMigrationRegistry(
                migrations = migrations,
                currentSchemaVersion = currentSchemaVersion,
                initialSchemaVersion = initialSchemaVersion
            )
            fail("Expected DatabaseMigrationIntegrityException containing '$expectedKeyword'")
        } catch (e: DatabaseMigrationIntegrityException) {
            assertTrue(
                "Expected error message to mention '$expectedKeyword', but got: ${e.message}",
                e.message.orEmpty().contains(expectedKeyword, ignoreCase = true)
            )
        }
    }

    // region Part A: validateMigrationRegistry Hardening Tests

    @Test
    fun validateMigrationRegistry_emptyRegistryForVersion1To1_isValid() {
        assertEquals(1, HadafmandDatabase.SCHEMA_VERSION)
        assertTrue(HadafmandMigrations.ALL_MIGRATIONS.isEmpty())
        HadafmandMigrations.validateMigrationRegistry(
            migrations = emptyArray(),
            currentSchemaVersion = 1,
            initialSchemaVersion = 1
        )
    }

    @Test
    fun validateMigrationRegistry_singleUniqueChain_isValid() {
        // Multi-step linear chain: 1 -> 2 -> 3 -> 4
        HadafmandMigrations.validateMigrationRegistry(
            migrations = arrayOf(
                noopMigration(1, 2),
                noopMigration(2, 3),
                noopMigration(3, 4)
            ),
            currentSchemaVersion = 4
        )
        // Single direct jump chain: 1 -> 3
        HadafmandMigrations.validateMigrationRegistry(
            migrations = arrayOf(noopMigration(1, 3)),
            currentSchemaVersion = 3
        )
    }

    @Test
    fun validateMigrationRegistry_missingPathOrGap_isRejected() {
        // Empty registry when target > 1
        assertRegistryRejected(
            expectedKeyword = "No migrations registered",
            migrations = emptyArray(),
            currentSchemaVersion = 2
        )
        // Incomplete chain stopping at 2 when target is 3
        assertRegistryRejected(
            expectedKeyword = "No valid migration path",
            migrations = arrayOf(noopMigration(1, 2)),
            currentSchemaVersion = 3
        )
        // Gap between 2 and 3: [1 -> 2, 3 -> 4] for target 4
        assertRegistryRejected(
            expectedKeyword = "No valid migration path",
            migrations = arrayOf(noopMigration(1, 2), noopMigration(3, 4)),
            currentSchemaVersion = 4
        )
    }

    @Test
    fun validateMigrationRegistry_twoOrMoreValidPaths_isRejectedAsAmbiguous() {
        // Diamond graph: 1 -> 2 -> 4 AND 1 -> 3 -> 4
        assertRegistryRejected(
            expectedKeyword = "Ambiguous",
            migrations = arrayOf(
                noopMigration(1, 2),
                noopMigration(2, 4),
                noopMigration(1, 3),
                noopMigration(3, 4)
            ),
            currentSchemaVersion = 4
        )
        // Shortcut edge alongside linear chain: 1 -> 2 -> 3 AND 1 -> 3
        assertRegistryRejected(
            expectedKeyword = "Ambiguous",
            migrations = arrayOf(
                noopMigration(1, 2),
                noopMigration(2, 3),
                noopMigration(1, 3)
            ),
            currentSchemaVersion = 3
        )
        // Converging alternate sub-path after node 2: 1 -> 2 -> 3 -> 4 AND 1 -> 2 -> 4
        assertRegistryRejected(
            expectedKeyword = "Ambiguous",
            migrations = arrayOf(
                noopMigration(1, 2),
                noopMigration(2, 3),
                noopMigration(3, 4),
                noopMigration(2, 4)
            ),
            currentSchemaVersion = 4
        )
    }

    @Test
    fun validateMigrationRegistry_parallelDuplicateTransition_isRejected() {
        assertRegistryRejected(
            expectedKeyword = "Duplicate/parallel",
            migrations = arrayOf(
                noopMigration(1, 2),
                noopMigration(1, 2)
            ),
            currentSchemaVersion = 2
        )
    }

    @Test
    fun validateMigrationRegistry_deadEndBranch_isRejected() {
        // Valid path 1 -> 2 -> 4 polluted by dead-end branch 1 -> 3
        assertRegistryRejected(
            expectedKeyword = "Dead-end",
            migrations = arrayOf(
                noopMigration(1, 2),
                noopMigration(2, 4),
                noopMigration(1, 3)
            ),
            currentSchemaVersion = 4
        )
        // Valid path 1 -> 2 -> 4 polluted by dead-end branch 2 -> 3
        assertRegistryRejected(
            expectedKeyword = "Dead-end",
            migrations = arrayOf(
                noopMigration(1, 2),
                noopMigration(2, 4),
                noopMigration(2, 3)
            ),
            currentSchemaVersion = 4
        )
    }

    @Test
    fun validateMigrationRegistry_cyclesInGraph_areExplicitlyDetectedAndRejected() {
        // 2-node cycle: 1 -> 2 -> 1
        assertRegistryRejected(
            expectedKeyword = "Cycle detected",
            migrations = arrayOf(
                noopMigration(1, 2),
                noopMigration(2, 1)
            ),
            currentSchemaVersion = 2
        )
        // 3-node cycle: 1 -> 2 -> 3 -> 1
        assertRegistryRejected(
            expectedKeyword = "Cycle detected",
            migrations = arrayOf(
                noopMigration(1, 2),
                noopMigration(2, 3),
                noopMigration(3, 1)
            ),
            currentSchemaVersion = 3
        )
    }

    @Test
    fun validateMigrationRegistry_invalidVersionsAndDowngrades_areRejected() {
        // Version below 1
        assertRegistryRejected(
            expectedKeyword = "initialSchemaVersion",
            migrations = arrayOf(noopMigration(0, 2)),
            currentSchemaVersion = 2
        )
        // Negative version
        assertRegistryRejected(
            expectedKeyword = "initialSchemaVersion",
            migrations = arrayOf(noopMigration(-1, 2)),
            currentSchemaVersion = 2
        )
        // Exceeding target version
        assertRegistryRejected(
            expectedKeyword = "exceed currentSchemaVersion",
            migrations = arrayOf(noopMigration(1, 2), noopMigration(2, 5)),
            currentSchemaVersion = 3
        )
        // Pure downgrade without cycle
        assertRegistryRejected(
            expectedKeyword = "Downgrade",
            migrations = arrayOf(noopMigration(2, 1)),
            currentSchemaVersion = 2
        )
        // Non-empty registry when schema version is 1
        assertRegistryRejected(
            expectedKeyword = "empty migration registry",
            migrations = arrayOf(noopMigration(1, 2)),
            currentSchemaVersion = 1
        )
        // Invalid schema bounds
        assertRegistryRejected(
            expectedKeyword = "initialSchemaVersion",
            migrations = emptyArray(),
            currentSchemaVersion = 1,
            initialSchemaVersion = 0
        )
        assertRegistryRejected(
            expectedKeyword = "currentSchemaVersion",
            migrations = emptyArray(),
            currentSchemaVersion = 1,
            initialSchemaVersion = 2
        )
    }

    @Test
    fun validateMigrationRegistry_sameStartAndEndVersion_isRejectedAsSelfLoop() {
        assertRegistryRejected(
            expectedKeyword = "self-loop",
            migrations = arrayOf(noopMigration(1, 1)),
            currentSchemaVersion = 2
        )
        assertRegistryRejected(
            expectedKeyword = "self-loop",
            migrations = arrayOf(
                noopMigration(1, 2),
                noopMigration(2, 2),
                noopMigration(2, 3)
            ),
            currentSchemaVersion = 3
        )
    }

    @Test
    fun validateMigrationRegistry_disconnectedComponentsAndOrphanMigrations_areRejected() {
        // Valid chain 1 -> 4 plus isolated component 2 -> 3
        assertRegistryRejected(
            expectedKeyword = "Disconnected",
            migrations = arrayOf(
                noopMigration(1, 4),
                noopMigration(2, 3)
            ),
            currentSchemaVersion = 4
        )
        // Valid chain 1 -> 3 plus orphan edge 2 -> 3 converging into target
        assertRegistryRejected(
            expectedKeyword = "Disconnected",
            migrations = arrayOf(
                noopMigration(1, 3),
                noopMigration(2, 3)
            ),
            currentSchemaVersion = 3
        )
    }

    // endregion

    // region Part B: rebuildTableSafely & Real SQLite Foreign Key Safety Tests

    @Test
    fun findIncomingForeignKeyReferences_identifiesAllSixParentTablesAndFiveLeafTablesOnRealV1Db() {
        val db = openPersistentV1Db()
        try {
            val sqlite = db.openHelper.writableDatabase

            // Verify all 6 parent tables in Schema v1 have exact expected child references
            val subjectsRefs = HadafmandMigrations.findIncomingForeignKeyReferences(sqlite, "subjects")
            assertEquals(
                setOf("class_sessions", "assignments", "exams", "plan_items", "study_sessions"),
                subjectsRefs.map { it.childTable }.toSet()
            )
            assertEquals(5, subjectsRefs.size)

            val studyPlansRefs = HadafmandMigrations.findIncomingForeignKeyReferences(sqlite, "study_plans")
            assertEquals(setOf("plan_items", "attachments"), studyPlansRefs.map { it.childTable }.toSet())

            val assignmentsRefs = HadafmandMigrations.findIncomingForeignKeyReferences(sqlite, "assignments")
            assertEquals(
                setOf("plan_items", "study_sessions", "reminders", "attachments"),
                assignmentsRefs.map { it.childTable }.toSet()
            )

            val examsRefs = HadafmandMigrations.findIncomingForeignKeyReferences(sqlite, "exams")
            assertEquals(
                setOf("plan_items", "reminders", "attachments"),
                examsRefs.map { it.childTable }.toSet()
            )

            val classSessionsRefs = HadafmandMigrations.findIncomingForeignKeyReferences(sqlite, "class_sessions")
            assertEquals(setOf("attachments"), classSessionsRefs.map { it.childTable }.toSet())

            val planItemsRefs = HadafmandMigrations.findIncomingForeignKeyReferences(sqlite, "plan_items")
            assertEquals(setOf("study_sessions", "reminders"), planItemsRefs.map { it.childTable }.toSet())

            // Verify all 5 leaf/standalone tables have zero incoming FKs
            val leafTables = listOf(
                "study_sessions",
                "reminders",
                "attachments",
                "student_profile",
                "system_metadata"
            )
            for (leaf in leafTables) {
                assertTrue(
                    "Leaf/standalone table '$leaf' should have 0 incoming FKs",
                    HadafmandMigrations.findIncomingForeignKeyReferences(sqlite, leaf).isEmpty()
                )
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun rebuildTableSafely_blocksParentTableRebuild_andPreservesAllParentChildDataTriggersAndFks() = runBlocking {
        val dbName = "hadafmand_p3a_parent_block_${UUID.randomUUID()}.db"
        val db = openPersistentV1Db(dbName = dbName)
        try {
            val engine = JalaliCalendarEngine()
            val clock = SchoolClock(calendarEngine = engine, nowUtcMillisProvider = { 1_760_000_000_000L })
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

            // Seed real parent + child relational records across CASCADE and SET NULL FKs
            val subject = academicRepo.createSubject(title = "شیمی ۳", colorHex = "#00897B")
            val classSession = academicRepo.createClassSession(
                subjectId = subject.id,
                weekdayIndex = 1,
                startMinuteOfDay = 480,
                endMinuteOfDay = 570,
                locationOrRoom = "آزمایشگاه ۱"
            )
            val assignment = academicRepo.createAssignment(
                subjectId = subject.id,
                title = "تمرین استوکیومتری",
                dueDateJalali = 14040820
            )
            val plan = studyPlanRepo.createPlanVersion(
                planDateJalali = 14040820,
                planType = StudyPlanType.INITIAL_BASELINE,
                items = listOf(
                    PlanItemDraft(
                        titleSnapshot = "مرور شیمی ۳",
                        startMinuteOfDay = 960,
                        durationMinutes = 60,
                        itemOrder = 0,
                        subjectId = subject.id,
                        assignmentId = assignment.id
                    )
                ),
                activateImmediately = true
            )
            val attachment = attachmentRepo.registerAttachment(
                relativeFilePath = "attachments/chem_lab_sheet.pdf",
                mimeType = "application/pdf",
                fileSizeBytes = 4_096L,
                sha256Hex = validSha1,
                classSessionId = classSession.id,
                lifecycleState = AttachmentLifecycleState.ACTIVE
            )
            val reminder = reminderRepo.createReminder(
                title = "یادآور تمرین شیمی",
                triggerDateJalali = 14040820,
                triggerAtUtcMillis = 1_760_100_000_000L,
                workRequestName = "hadafmand_work_chem_p3a",
                assignmentId = assignment.id
            )

            val sqlite = db.openHelper.writableDatabase

            // Attempt 1: Unsafe rebuild of parent table `subjects` must be blocked BEFORE any mutation
            var blockedSubjects = false
            try {
                HadafmandMigrations.executeSafeMigration(
                    db = sqlite,
                    startVersion = 1,
                    endVersion = 2
                ) { migrationDb ->
                    HadafmandMigrations.rebuildTableSafely(
                        db = migrationDb,
                        tableName = "subjects",
                        tempTableName = "subjects_migration_new",
                        createTempTableSql = "CREATE TABLE subjects_migration_new (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, title TEXT NOT NULL)",
                        copyDataSql = "INSERT INTO subjects_migration_new (id, title) SELECT id, title FROM subjects"
                    )
                }
            } catch (e: DatabaseMigrationIntegrityException) {
                blockedSubjects = true
                assertTrue(e.message.orEmpty().contains("Unsafe parent-table rebuild blocked"))
                assertTrue(e.message.orEmpty().contains("class_sessions"))
                assertTrue(e.message.orEmpty().contains("assignments"))
            }
            assertTrue("Rebuild of parent table 'subjects' MUST be blocked", blockedSubjects)
            assertFalse(
                "No temp table must be created when parent rebuild is blocked",
                HadafmandMigrations.hasTable(sqlite, "subjects_migration_new")
            )

            // Attempt 2: Unsafe rebuild of parent table `study_plans` (even inside an outer SAVEPOINT transaction)
            sqlite.beginTransaction()
            try {
                var blockedStudyPlans = false
                try {
                    HadafmandMigrations.executeSafeMigration(
                        db = sqlite,
                        startVersion = 1,
                        endVersion = 2
                    ) { migrationDb ->
                        HadafmandMigrations.rebuildTableSafely(
                            db = migrationDb,
                            tableName = "study_plans",
                            tempTableName = "study_plans_migration_new",
                            createTempTableSql = "CREATE TABLE study_plans_migration_new (id INTEGER PRIMARY KEY)",
                            copyDataSql = "INSERT INTO study_plans_migration_new (id) SELECT id FROM study_plans"
                        )
                    }
                } catch (e: DatabaseMigrationIntegrityException) {
                    blockedStudyPlans = true
                    assertTrue(e.message.orEmpty().contains("plan_items"))
                    assertTrue(e.message.orEmpty().contains("attachments"))
                }
                assertTrue("Rebuild of parent table 'study_plans' MUST be blocked", blockedStudyPlans)
                sqlite.setTransactionSuccessful()
            } finally {
                sqlite.endTransaction()
            }

            // Verify 100% of parent + child data, triggers, partial indexes, and FK check are intact
            assertEquals("شیمی ۳", db.subjectDao().getSubjectById(subject.id)?.title)
            assertEquals("آزمایشگاه ۱", db.classSessionDao().getClassSessionById(classSession.id)?.locationOrRoom)
            assertEquals(subject.id, db.assignmentDao().getAssignmentById(assignment.id)?.subjectId)
            assertEquals(1, db.studyPlanDao().getPlansForDate(14040820).size)
            assertEquals(1, db.studyPlanDao().getPlansForDate(14040820).first().orderedItems.size)
            assertEquals(plan.plan.id, db.studyPlanDao().getPlansForDate(14040820).first().plan.id)
            assertEquals(AttachmentLifecycleState.ACTIVE, db.attachmentDao().getAttachmentById(attachment.id)?.lifecycleState)
            assertEquals(classSession.id, db.attachmentDao().getAttachmentById(attachment.id)?.classSessionId)
            assertTrue(db.reminderDao().getReminderById(reminder.id)!!.isEnabled)
            assertFalse(db.reminderDao().getReminderById(reminder.id)!!.pendingWorkCancel)

            val status = HadafmandMigrations.inspectDatabaseStatus(sqlite)
            assertTrue("DB must remain completely healthy after blocked parent rebuild", status.isHealthy)
            assertTrue(HadafmandMigrations.runForeignKeyCheck(sqlite).isEmpty())
            assertEquals(HadafmandDatabaseIntegrity.ALL_TRIGGER_NAMES, status.installedTriggers)
            assertEquals(HadafmandDatabaseIntegrity.ALL_PARTIAL_INDEX_NAMES, status.installedPartialIndexes)
        } finally {
            db.close()
        }
    }

    @Test
    fun rebuildTableSafely_rebuildsStandaloneAndLeafTables_preservingDataFksTriggersAndPassingFkCheck() = runBlocking {
        val dbName = "hadafmand_p3a_leaf_rebuild_${UUID.randomUUID()}.db"
        val db = openPersistentV1Db(dbName = dbName)
        try {
            val engine = JalaliCalendarEngine()
            val clock = SchoolClock(calendarEngine = engine, nowUtcMillisProvider = { 1_760_000_000_000L })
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
            val attachmentRepo = AttachmentRepository(
                database = db,
                attachmentDao = db.attachmentDao(),
                systemMetadataDao = db.systemMetadataDao(),
                schoolClock = clock
            )

            metadataRepo.saveStudentProfile(
                displayName = "آرش رضایی",
                gradeLevel = 11,
                educationStage = "متوسطه دوم",
                studyField = "علوم تجربی",
                academicYearJalali = 1404,
                dailyStudyTargetMinutes = 240
            )
            val subject = academicRepo.createSubject(title = "زیست‌شناسی ۲", colorHex = "#2E7D32")
            val assignment = academicRepo.createAssignment(
                subjectId = subject.id,
                title = "جزوه تنفس سلولی",
                dueDateJalali = 14040822
            )
            val attachment = attachmentRepo.registerAttachment(
                relativeFilePath = "attachments/bio_notes_ch3.pdf",
                mimeType = "application/pdf",
                fileSizeBytes = 9_600L,
                sha256Hex = validSha2,
                assignmentId = assignment.id,
                lifecycleState = AttachmentLifecycleState.ACTIVE
            )

            val sqlite = db.openHelper.writableDatabase

            // Rebuild BOTH a standalone table (`student_profile`) AND a leaf table with outgoing FKs & triggers (`attachments`)
            HadafmandMigrations.executeSafeMigration(
                db = sqlite,
                startVersion = 1,
                endVersion = 2
            ) { migrationDb ->
                HadafmandMigrations.rebuildTableSafely(
                    db = migrationDb,
                    tableName = "student_profile",
                    createTempTableSql = """
                        CREATE TABLE student_profile_migration_new (
                            id INTEGER NOT NULL PRIMARY KEY,
                            displayName TEXT NOT NULL,
                            gradeLevel INTEGER NOT NULL,
                            educationStage TEXT NOT NULL,
                            studyField TEXT NOT NULL,
                            academicYearJalali INTEGER NOT NULL,
                            schoolTimeZoneId TEXT NOT NULL,
                            dailyStudyTargetMinutes INTEGER NOT NULL,
                            createdAtUtcMillis INTEGER NOT NULL,
                            updatedAtUtcMillis INTEGER NOT NULL,
                            profileNote TEXT DEFAULT NULL
                        )
                    """.trimIndent(),
                    copyDataSql = """
                        INSERT INTO student_profile_migration_new (
                            id, displayName, gradeLevel, educationStage, studyField,
                            academicYearJalali, schoolTimeZoneId, dailyStudyTargetMinutes,
                            createdAtUtcMillis, updatedAtUtcMillis, profileNote
                        )
                        SELECT
                            id, displayName, gradeLevel, educationStage, studyField,
                            academicYearJalali, schoolTimeZoneId, dailyStudyTargetMinutes,
                            createdAtUtcMillis, updatedAtUtcMillis, 'rebuilt_standalone_ok'
                        FROM student_profile
                    """.trimIndent()
                )

                HadafmandMigrations.rebuildTableSafely(
                    db = migrationDb,
                    tableName = "attachments",
                    createTempTableSql = """
                        CREATE TABLE attachments_migration_new (
                            id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                            assignmentId INTEGER,
                            examId INTEGER,
                            classSessionId INTEGER,
                            studyPlanId INTEGER,
                            relativeFilePath TEXT NOT NULL,
                            mimeType TEXT NOT NULL,
                            fileSizeBytes INTEGER NOT NULL,
                            sha256Hex TEXT NOT NULL,
                            lifecycleState TEXT NOT NULL,
                            createdAtUtcMillis INTEGER NOT NULL,
                            updatedAtUtcMillis INTEGER NOT NULL,
                            checksumVersion INTEGER NOT NULL DEFAULT 1,
                            FOREIGN KEY(assignmentId) REFERENCES assignments(id) ON UPDATE NO ACTION ON DELETE SET NULL,
                            FOREIGN KEY(examId) REFERENCES exams(id) ON UPDATE NO ACTION ON DELETE SET NULL,
                            FOREIGN KEY(classSessionId) REFERENCES class_sessions(id) ON UPDATE NO ACTION ON DELETE SET NULL,
                            FOREIGN KEY(studyPlanId) REFERENCES study_plans(id) ON UPDATE NO ACTION ON DELETE SET NULL
                        )
                    """.trimIndent(),
                    copyDataSql = """
                        INSERT INTO attachments_migration_new (
                            id, assignmentId, examId, classSessionId, studyPlanId,
                            relativeFilePath, mimeType, fileSizeBytes, sha256Hex,
                            lifecycleState, createdAtUtcMillis, updatedAtUtcMillis, checksumVersion
                        )
                        SELECT
                            id, assignmentId, examId, classSessionId, studyPlanId,
                            relativeFilePath, mimeType, fileSizeBytes, sha256Hex,
                            lifecycleState, createdAtUtcMillis, updatedAtUtcMillis, 2
                        FROM attachments
                    """.trimIndent(),
                    recreateStandardIndexesSql = listOf(
                        "CREATE INDEX IF NOT EXISTS index_attachments_assignmentId ON attachments (assignmentId)",
                        "CREATE INDEX IF NOT EXISTS index_attachments_examId ON attachments (examId)",
                        "CREATE INDEX IF NOT EXISTS index_attachments_classSessionId ON attachments (classSessionId)",
                        "CREATE INDEX IF NOT EXISTS index_attachments_studyPlanId ON attachments (studyPlanId)",
                        "CREATE INDEX IF NOT EXISTS index_attachments_relativeFilePath ON attachments (relativeFilePath)",
                        "CREATE INDEX IF NOT EXISTS index_attachments_lifecycleState ON attachments (lifecycleState)"
                    )
                )
            }

            // Verify data preservation, new columns, FK check == 0, and restored triggers
            sqlite.query("SELECT displayName, profileNote FROM student_profile WHERE id = 1").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("آرش رضایی", c.getString(0))
                assertEquals("rebuilt_standalone_ok", c.getString(1))
            }
            sqlite.query(
                "SELECT relativeFilePath, assignmentId, checksumVersion FROM attachments WHERE id = ?",
                arrayOf(attachment.id)
            ).use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("attachments/bio_notes_ch3.pdf", c.getString(0))
                assertEquals(assignment.id, c.getLong(1))
                assertEquals(2, c.getInt(2))
            }

            val status = HadafmandMigrations.inspectDatabaseStatus(sqlite)
            assertTrue(status.isHealthy)
            assertTrue(HadafmandMigrations.runForeignKeyCheck(sqlite).isEmpty())
            assertEquals(HadafmandDatabaseIntegrity.ALL_TRIGGER_NAMES, status.installedTriggers)
            assertEquals(HadafmandDatabaseIntegrity.ALL_PARTIAL_INDEX_NAMES, status.installedPartialIndexes)

            // Verify restored SQLite triggers on rebuilt tables are actively enforced!
            var singletonBlocked = false
            try {
                sqlite.execSQL(
                    """
                    INSERT INTO student_profile (
                        id, displayName, gradeLevel, educationStage, studyField,
                        academicYearJalali, schoolTimeZoneId, dailyStudyTargetMinutes,
                        createdAtUtcMillis, updatedAtUtcMillis
                    ) VALUES (2, 'دوم', 10, 'متوسطه دوم', 'ریاضی', 1404, 'Asia/Tehran', 120, 1000, 1000)
                    """.trimIndent()
                )
            } catch (_: SQLiteConstraintException) {
                singletonBlocked = true
            }
            assertTrue("Singleton trigger on rebuilt student_profile must remain active", singletonBlocked)

            var badPathBlocked = false
            try {
                sqlite.execSQL(
                    """
                    INSERT INTO attachments (
                        assignmentId, relativeFilePath, mimeType, fileSizeBytes,
                        sha256Hex, lifecycleState, createdAtUtcMillis, updatedAtUtcMillis
                    ) VALUES (${assignment.id}, '../escape.pdf', 'application/pdf', 10, '$validSha1', 'ACTIVE', 1000, 1000)
                    """.trimIndent()
                )
            } catch (_: SQLiteConstraintException) {
                badPathBlocked = true
            }
            assertTrue("Path security trigger on rebuilt attachments must remain active", badPathBlocked)
        } finally {
            db.close()
        }
    }

    @Test
    fun rebuildTableSafely_requiresActiveTransaction_refusesTempNameCollision_andRollsBackOnError() = runBlocking {
        val dbName = "hadafmand_p3a_guards_${UUID.randomUUID()}.db"
        val db = openPersistentV1Db(dbName = dbName)
        try {
            val engine = JalaliCalendarEngine()
            val clock = SchoolClock(calendarEngine = engine, nowUtcMillisProvider = { 1_760_000_000_000L })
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
            val subject = academicRepo.createSubject(title = "هندسه ۳", colorHex = "#5E35B1")
            val session = academicRepo.logStudySession(
                sessionDateJalali = 14040821,
                startedAtUtcMillis = 1_760_000_000_000L,
                endedAtUtcMillis = 1_760_002_700_000L,
                focusedMinutes = 45,
                subjectId = subject.id,
                notes = "جلسه قبل از تست خطا"
            )

            val sqlite = db.openHelper.writableDatabase

            // Guard 1: Calling rebuildTableSafely outside an active transaction MUST fail cleanly
            var outsideTxRejected = false
            try {
                HadafmandMigrations.rebuildTableSafely(
                    db = sqlite,
                    tableName = "study_sessions",
                    createTempTableSql = "CREATE TABLE study_sessions_migration_new (id INTEGER PRIMARY KEY)",
                    copyDataSql = "INSERT INTO study_sessions_migration_new SELECT id FROM study_sessions"
                )
            } catch (e: DatabaseMigrationIntegrityException) {
                outsideTxRejected = true
                assertTrue(e.message.orEmpty().contains("active transaction"))
            }
            assertTrue("rebuildTableSafely outside transaction must be rejected", outsideTxRejected)

            // Guard 2: Passing an existing production table name as tempTableName MUST fail BEFORE dropping it
            var collisionRejected = false
            try {
                HadafmandMigrations.executeSafeMigration(
                    db = sqlite,
                    startVersion = 1,
                    endVersion = 2
                ) { migrationDb ->
                    HadafmandMigrations.rebuildTableSafely(
                        db = migrationDb,
                        tableName = "study_sessions",
                        tempTableName = "subjects",
                        createTempTableSql = "CREATE TABLE subjects (id INTEGER PRIMARY KEY)",
                        copyDataSql = "INSERT INTO subjects (id) SELECT id FROM study_sessions"
                    )
                }
            } catch (e: DatabaseMigrationIntegrityException) {
                collisionRejected = true
                assertTrue(e.message.orEmpty().contains("already exists"))
            }
            assertTrue("Temp table collision with existing table must be rejected", collisionRejected)
            assertEquals("هندسه ۳", db.subjectDao().getSubjectById(subject.id)?.title)

            // Guard 3: Mid-rebuild SQL failure rolls back completely with zero leaked tables and intact data
            var midRebuildFailed = false
            try {
                HadafmandMigrations.executeSafeMigration(
                    db = sqlite,
                    startVersion = 1,
                    endVersion = 2
                ) { migrationDb ->
                    HadafmandMigrations.rebuildTableSafely(
                        db = migrationDb,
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
                                FOREIGN KEY(subjectId) REFERENCES subjects(id) ON UPDATE NO ACTION ON DELETE SET NULL
                            )
                        """.trimIndent(),
                        // Deliberately attempts to insert a non-existent subjectId (FK violation under PRAGMA foreign_keys = ON)
                        copyDataSql = """
                            INSERT INTO study_sessions_migration_new (
                                id, subjectId, planItemId, assignmentId, sessionDateJalali,
                                subjectNameSnapshot, startedAtUtcMillis, endedAtUtcMillis,
                                focusedMinutes, selfFocusRating, notes
                            )
                            SELECT
                                id, 999999, planItemId, assignmentId, sessionDateJalali,
                                subjectNameSnapshot, startedAtUtcMillis, endedAtUtcMillis,
                                focusedMinutes, selfFocusRating, notes
                            FROM study_sessions
                        """.trimIndent()
                    )
                }
            } catch (_: SQLiteConstraintException) {
                midRebuildFailed = true
            }
            assertTrue("FK violation during leaf rebuild copy must abort and roll back", midRebuildFailed)
            assertFalse(HadafmandMigrations.hasTable(sqlite, "study_sessions_migration_new"))

            val intactSession = db.studySessionDao().getStudySessionById(session.id)
            assertNotNull(intactSession)
            assertEquals(subject.id, intactSession!!.subjectId)
            assertEquals("جلسه قبل از تست خطا", intactSession.notes)
            assertTrue(HadafmandMigrations.runForeignKeyCheck(sqlite).isEmpty())
            assertTrue(HadafmandMigrations.inspectDatabaseStatus(sqlite).isHealthy)
        } finally {
            db.close()
        }
    }

    // endregion
}
