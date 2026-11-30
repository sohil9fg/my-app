package com.hadafmand.app.data

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.db.HadafmandDatabaseIntegrity
import com.hadafmand.app.data.local.entity.AttachmentEntity
import com.hadafmand.app.data.local.entity.AttachmentLifecycleState
import com.hadafmand.app.data.local.entity.ReminderEntity
import com.hadafmand.app.data.local.entity.StudyPlanEntity
import com.hadafmand.app.data.local.entity.StudyPlanStatus
import com.hadafmand.app.data.local.entity.StudyPlanType
import com.hadafmand.app.data.local.entity.SubjectEntity
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.AttachmentRepository
import com.hadafmand.app.data.repository.PlanItemDraft
import com.hadafmand.app.data.repository.ReminderRepository
import com.hadafmand.app.data.repository.StudyPlanRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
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
import java.util.UUID

/**
 * Phase 2 Sub-phase F real SQLite verification suite covering:
 * - All 2 Partial Unique Indexes & 18 SQLite triggers in `sqlite_master` + idempotent upgrade on existing v1 DBs.
 * - Singleton enforcement (`id = 1`) on `system_metadata` & `student_profile`.
 * - Subject normalized active uniqueness (including >16 consecutive spaces & 256-char length parity).
 * - Single `ACTIVE` study plan per Jalali date.
 * - CRITICAL-01: Full attachment ownership/lifecycle contract across Repository, DAO, raw SQL, and FK cascades.
 * - CRITICAL-02: Automatic reminder disabling & `pendingWorkCancel` across Repository, DAO, raw SQL, and FK cascades.
 * - HIGH-01: 1-to-1 Kotlin/SQLite `relativeFilePath` validation parity on both INSERT and UPDATE.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SqliteConstraintsAndTriggersTest {

    private lateinit var context: Context
    private lateinit var database: HadafmandDatabase
    private lateinit var academicRepository: AcademicRepository
    private lateinit var studyPlanRepository: StudyPlanRepository
    private lateinit var attachmentRepository: AttachmentRepository
    private lateinit var reminderRepository: ReminderRepository
    private var fakeNowMillis = 1_755_000_000_000L
    private val activeGenId = "9f44c7a1-gen-token-001"
    private val validSha = "a1b2c3d4e5f60718".repeat(4)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val calendarEngine = JalaliCalendarEngine()
        val schoolClock = SchoolClock(
            calendarEngine = calendarEngine,
            nowUtcMillisProvider = { fakeNowMillis }
        )
        database = Room.inMemoryDatabaseBuilder(context, HadafmandDatabase::class.java)
            .addCallback(
                HadafmandDatabase.createInitialSeedCallback(
                    nowUtcMillisProvider = { fakeNowMillis },
                    generationIdProvider = { activeGenId }
                )
            )
            .allowMainThreadQueries()
            .build()

        academicRepository = AcademicRepository(
            database = database,
            subjectDao = database.subjectDao(),
            classSessionDao = database.classSessionDao(),
            assignmentDao = database.assignmentDao(),
            examDao = database.examDao(),
            studySessionDao = database.studySessionDao(),
            calendarEngine = calendarEngine,
            schoolClock = schoolClock
        )
        studyPlanRepository = StudyPlanRepository(
            database = database,
            studyPlanDao = database.studyPlanDao(),
            studySessionDao = database.studySessionDao(),
            calendarEngine = calendarEngine,
            schoolClock = schoolClock
        )
        attachmentRepository = AttachmentRepository(
            database = database,
            attachmentDao = database.attachmentDao(),
            systemMetadataDao = database.systemMetadataDao(),
            schoolClock = schoolClock
        )
        reminderRepository = ReminderRepository(
            database = database,
            reminderDao = database.reminderDao(),
            calendarEngine = calendarEngine,
            schoolClock = schoolClock
        )
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun sqliteMaster_containsAllExpectedTriggersAndPartialIndexes_andInstallIsIdempotent() {
        val db = database.openHelper.writableDatabase
        assertEquals(
            HadafmandDatabaseIntegrity.ALL_PARTIAL_INDEX_NAMES,
            querySqliteMasterNames(type = "index").intersect(HadafmandDatabaseIntegrity.ALL_PARTIAL_INDEX_NAMES)
        )
        assertEquals(
            HadafmandDatabaseIntegrity.ALL_TRIGGER_NAMES,
            querySqliteMasterNames(type = "trigger")
        )

        // Explicitly disable recursive_triggers to prove our cascade-ancestor BEFORE DELETE triggers
        // do NOT depend on PRAGMA recursive_triggers = ON.
        db.execSQL("PRAGMA recursive_triggers = OFF")
        db.query("PRAGMA recursive_triggers").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(0, cursor.getInt(0))
        }

        // Idempotent re-installation must succeed cleanly with identical object sets
        HadafmandDatabaseIntegrity.install(db)
        HadafmandDatabaseIntegrity.install(db)

        assertEquals(
            HadafmandDatabaseIntegrity.ALL_PARTIAL_INDEX_NAMES,
            querySqliteMasterNames(type = "index").intersect(HadafmandDatabaseIntegrity.ALL_PARTIAL_INDEX_NAMES)
        )
        assertEquals(
            HadafmandDatabaseIntegrity.ALL_TRIGGER_NAMES,
            querySqliteMasterNames(type = "trigger")
        )
    }

    @Test
    fun existingV1DatabaseReopen_upgradesLegacyTriggersAndIndexes_withoutDroppingUnrelatedTriggers() {
        val dbName = "hadafmand_v1_upgrade_${UUID.randomUUID()}.db"
        try {
            val db1 = Room.databaseBuilder(context, HadafmandDatabase::class.java, dbName)
                .addCallback(HadafmandDatabase.createInitialSeedCallback(nowUtcMillisProvider = { fakeNowMillis }))
                .allowMainThreadQueries()
                .build()
            try {
                val sqlite = db1.openHelper.writableDatabase
                // Simulate an older v1 database that had legacy (weaker) triggers, a legacy 4-pass index,
                // missing BEFORE DELETE triggers, AND an unrelated custom trigger.
                sqlite.execSQL("DROP TRIGGER IF EXISTS ${HadafmandDatabaseIntegrity.TRG_ATTACHMENTS_OWNER_UPDATE}")
                sqlite.execSQL("DROP TRIGGER IF EXISTS ${HadafmandDatabaseIntegrity.TRG_ASSIGNMENTS_BEFORE_DELETE_ORPHAN_CLEANUP}")
                sqlite.execSQL("DROP INDEX IF EXISTS ${HadafmandDatabaseIntegrity.IDX_SUBJECTS_UNIQUE_ACTIVE_NORMALIZED_TITLE}")
                sqlite.execSQL(
                    """
                    CREATE TRIGGER ${HadafmandDatabaseIntegrity.TRG_ATTACHMENTS_OWNER_UPDATE}
                    BEFORE UPDATE ON attachments
                    FOR EACH ROW WHEN 0
                    BEGIN SELECT 1; END
                    """.trimIndent()
                )
                sqlite.execSQL(
                    """
                    CREATE UNIQUE INDEX ${HadafmandDatabaseIntegrity.IDX_SUBJECTS_UNIQUE_ACTIVE_NORMALIZED_TITLE}
                    ON subjects (lower(trim(title))) WHERE isArchived = 0
                    """.trimIndent()
                )
                sqlite.execSQL(
                    """
                    CREATE TRIGGER trg_unrelated_external_keep
                    AFTER INSERT ON subjects
                    FOR EACH ROW
                    BEGIN SELECT 1; END
                    """.trimIndent()
                )
            } finally {
                db1.close()
            }

            // Reopen the existing v1 DB -> onOpen upgrades all Hadafmand triggers & indexes atomically
            val db2 = Room.databaseBuilder(context, HadafmandDatabase::class.java, dbName)
                .addCallback(HadafmandDatabase.createInitialSeedCallback(nowUtcMillisProvider = { fakeNowMillis }))
                .allowMainThreadQueries()
                .build()
            try {
                val sqlite = db2.openHelper.writableDatabase
                val indexes = mutableSetOf<String>()
                sqlite.query("SELECT name FROM sqlite_master WHERE type = 'index'").use { c ->
                    while (c.moveToNext()) indexes += c.getString(0)
                }
                val triggers = mutableSetOf<String>()
                sqlite.query("SELECT name FROM sqlite_master WHERE type = 'trigger'").use { c ->
                    while (c.moveToNext()) triggers += c.getString(0)
                }
                assertEquals(
                    HadafmandDatabaseIntegrity.ALL_PARTIAL_INDEX_NAMES,
                    indexes.intersect(HadafmandDatabaseIntegrity.ALL_PARTIAL_INDEX_NAMES)
                )
                assertTrue(
                    "All Hadafmand triggers must be installed/upgraded on reopen",
                    triggers.containsAll(HadafmandDatabaseIntegrity.ALL_TRIGGER_NAMES)
                )
                assertTrue(
                    "Unrelated triggers must NEVER be dropped by HadafmandDatabaseIntegrity.install()",
                    "trg_unrelated_external_keep" in triggers
                )

                // Verify upgraded subject index now catches >16-space Arabic/Persian equivalent duplicate
                sqlite.execSQL(
                    """
                    INSERT INTO subjects (title, colorHex, teacherName, importanceWeight, difficultyLevel, isArchived, createdAtUtcMillis, updatedAtUtcMillis)
                    VALUES ('ریاضی گسسته', '#1E88E5', NULL, 3, 3, 0, 1000, 1000)
                    """.trimIndent()
                )
                val spaces25 = " ".repeat(25)
                var rejected = false
                try {
                    sqlite.execSQL(
                        """
                        INSERT INTO subjects (title, colorHex, teacherName, importanceWeight, difficultyLevel, isArchived, createdAtUtcMillis, updatedAtUtcMillis)
                        VALUES ('رياضي${spaces25}گسسته', '#43A047', NULL, 3, 3, 0, 1000, 1000)
                        """.trimIndent()
                    )
                } catch (_: SQLiteConstraintException) {
                    rejected = true
                }
                assertTrue("Upgraded partial index must reject >16-space normalized duplicate", rejected)
            } finally {
                db2.close()
            }
        } finally {
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun systemMetadata_rejectsNonSingletonIdOnRawSqlInsertAndUpdate() = runTest {
        val db = database.openHelper.writableDatabase

        assertThrowsSqliteConstraint("INSERT system_metadata with id=2") {
            db.execSQL(
                """
                INSERT INTO system_metadata (
                    id, activeAttachmentGenerationId, schoolTimeZoneId,
                    activeHolidayPackVersion, activeHolidayPackSha256,
                    leapCalendarSourceVersion, leapCalendarSourceSha256,
                    schemaIntegrityVersion, createdAtUtcMillis, updatedAtUtcMillis
                ) VALUES (2, 'gen-rogue', 'Asia/Tehran', NULL, NULL, 'v1', NULL, 1, 1000, 1000)
                """.trimIndent()
            )
        }

        assertThrowsSqliteConstraint("UPDATE system_metadata id from 1 to 2") {
            db.execSQL("UPDATE system_metadata SET id = 2 WHERE id = 1")
        }

        assertEquals(1, database.systemMetadataDao().countRows())
        assertNotNull(database.systemMetadataDao().getMetadata())
    }

    @Test
    fun studentProfile_rejectsNonSingletonIdOnRawSqlInsertAndUpdate() = runTest {
        val db = database.openHelper.writableDatabase

        assertThrowsSqliteConstraint("INSERT student_profile with id=2") {
            db.execSQL(
                """
                INSERT INTO student_profile (
                    id, displayName, gradeLevel, educationStage, studyField,
                    academicYearJalali, schoolTimeZoneId, dailyStudyTargetMinutes,
                    createdAtUtcMillis, updatedAtUtcMillis
                ) VALUES (2, 'کاربر غیرمجاز', 12, 'متوسطه دوم', 'ریاضی', 1404, 'Asia/Tehran', 240, 1000, 1000)
                """.trimIndent()
            )
        }

        db.execSQL(
            """
            INSERT INTO student_profile (
                id, displayName, gradeLevel, educationStage, studyField,
                academicYearJalali, schoolTimeZoneId, dailyStudyTargetMinutes,
                createdAtUtcMillis, updatedAtUtcMillis
            ) VALUES (1, 'مریم احمدی', 11, 'متوسطه دوم', 'تجربی', 1404, 'Asia/Tehran', 300, 1000, 1000)
            """.trimIndent()
        )

        assertThrowsSqliteConstraint("UPDATE student_profile id from 1 to 3") {
            db.execSQL("UPDATE student_profile SET id = 3 WHERE id = 1")
        }

        assertEquals(1, database.studentProfileDao().getProfile()?.id)
    }

    @Test
    fun subjects_partialUniqueIndex_blocksActiveDuplicates_includingOver16SpacesAndMaxLengthParity() = runTest {
        val db = database.openHelper.writableDatabase

        val math = academicRepository.createSubject(title = "ریاضی گسسته", colorHex = "#1E88E5")

        // Exact & normalized active duplicates blocked via direct DAO (bypassing Repository)
        val equivalentTitles = listOf(
            "ریاضی گسسته",
            "  رياضي   گسسته ",
            "\u00A0رياضي\tگسسته\u00A0",
            "ریاضی\n\rگسسته",
            // LOW-01 boundary: > 16 consecutive spaces (20, 40, and 100 consecutive spaces)
            "رياضي${" ".repeat(20)}گسسته",
            "ریاضی${" ".repeat(40)}گسسته",
            "رياضي${"\u00A0".repeat(50)}${"\t".repeat(50)}گسسته"
        )
        for (variant in equivalentTitles) {
            assertEquals(
                "Kotlin normalizeSubjectTitle must match canonical form for '$variant'",
                AcademicRepository.normalizeSubjectTitle("ریاضی گسسته"),
                AcademicRepository.normalizeSubjectTitle(variant)
            )
            assertThrowsSqliteConstraint("Direct DAO normalized active duplicate len=${variant.length}") {
                database.subjectDao().insertSubject(
                    SubjectEntity(
                        title = variant,
                        colorHex = "#FB8C00",
                        isArchived = false,
                        createdAtUtcMillis = fakeNowMillis,
                        updatedAtUtcMillis = fakeNowMillis
                    )
                )
            }
        }

        // Arabic Kaf folding + ASCII case insensitivity via direct DAO
        val comp = academicRepository.createSubject(title = "کامپیوتر Physics", colorHex = "#3949AB")
        assertThrowsSqliteConstraint("Direct DAO Arabic Kaf + uppercase duplicate") {
            database.subjectDao().insertSubject(
                SubjectEntity(
                    title = "  كامپيوتر   PHYSICS  ",
                    colorHex = "#8E24AA",
                    isArchived = false,
                    createdAtUtcMillis = fakeNowMillis,
                    updatedAtUtcMillis = fakeNowMillis
                )
            )
        }

        // Title exceeding MAX_TITLE_LENGTH (256) rejected in Kotlin Entity, Repository, AND raw SQL
        val tooLongTitle = "a" + " ".repeat(255) + "b" // length = 257
        assertThrowsIllegalArgument("Repository title length 257") {
            academicRepository.createSubject(title = tooLongTitle, colorHex = "#000000")
        }
        assertThrowsSqliteConstraint("Raw SQL subject title length 257") {
            db.execSQL(
                """
                INSERT INTO subjects (
                    title, colorHex, teacherName, importanceWeight, difficultyLevel,
                    isArchived, createdAtUtcMillis, updatedAtUtcMillis
                ) VALUES ('$tooLongTitle', '#000000', NULL, 3, 3, 0, 1000, 1000)
                """.trimIndent()
            )
        }

        // Blank / NBSP-only titles blocked even on raw SQL bypass
        assertThrowsSqliteConstraint("Raw SQL blank subject title") {
            db.execSQL(
                """
                INSERT INTO subjects (
                    title, colorHex, teacherName, importanceWeight, difficultyLevel,
                    isArchived, createdAtUtcMillis, updatedAtUtcMillis
                ) VALUES ('   ' || char(160) || char(9), '#000000', NULL, 3, 3, 0, 1000, 1000)
                """.trimIndent()
            )
        }

        // Archived subject with identical normalized title IS allowed; unarchiving collision rejected
        val archivedDuplicateId = database.subjectDao().insertSubject(
            SubjectEntity(
                title = "  رياضي  گسسته ",
                colorHex = "#757575",
                isArchived = true,
                createdAtUtcMillis = fakeNowMillis,
                updatedAtUtcMillis = fakeNowMillis
            )
        )
        assertTrue(archivedDuplicateId > 0L)
        assertThrowsSqliteConstraint("Direct DAO unarchive colliding with active subject") {
            database.subjectDao().updateArchiveStatus(
                id = archivedDuplicateId,
                isArchived = false,
                updatedAtUtcMillis = fakeNowMillis + 1_000L
            )
        }
        assertTrue(academicRepository.archiveSubject(math.id))
        assertEquals(
            1,
            database.subjectDao().updateArchiveStatus(
                id = archivedDuplicateId,
                isArchived = false,
                updatedAtUtcMillis = fakeNowMillis + 2_000L
            )
        )
        assertNotNull(database.subjectDao().getSubjectById(comp.id))
    }

    @Test
    fun studyPlans_partialUniqueIndex_enforcesSingleActivePerDate_andAllowsDifferentDates() = runTest {
        val db = database.openHelper.writableDatabase

        val planDay1V1 = database.studyPlanDao().insertStudyPlan(
            StudyPlanEntity(
                planDateJalali = 14040720,
                versionNumber = 1,
                planType = StudyPlanType.INITIAL_BASELINE,
                planStatus = StudyPlanStatus.ACTIVE,
                totalPlannedMinutes = 120,
                createdAtUtcMillis = fakeNowMillis,
                updatedAtUtcMillis = fakeNowMillis
            )
        )
        assertTrue(planDay1V1 > 0L)

        assertThrowsSqliteConstraint("Direct DAO second ACTIVE study_plan on same date") {
            database.studyPlanDao().insertStudyPlan(
                StudyPlanEntity(
                    planDateJalali = 14040720,
                    versionNumber = 2,
                    planType = StudyPlanType.RESCHEDULED_ADAPTIVE,
                    planStatus = StudyPlanStatus.ACTIVE,
                    totalPlannedMinutes = 90,
                    createdAtUtcMillis = fakeNowMillis,
                    updatedAtUtcMillis = fakeNowMillis
                )
            )
        }

        val planDay1V2Draft = database.studyPlanDao().insertStudyPlan(
            StudyPlanEntity(
                planDateJalali = 14040720,
                versionNumber = 2,
                planType = StudyPlanType.RESCHEDULED_ADAPTIVE,
                planStatus = StudyPlanStatus.DRAFT,
                totalPlannedMinutes = 90,
                createdAtUtcMillis = fakeNowMillis,
                updatedAtUtcMillis = fakeNowMillis
            )
        )
        assertThrowsSqliteConstraint("Raw SQL UPDATE creating second ACTIVE study_plan on same date") {
            db.execSQL("UPDATE study_plans SET planStatus = 'ACTIVE' WHERE id = $planDay1V2Draft")
        }

        val planDay2V1 = database.studyPlanDao().insertStudyPlan(
            StudyPlanEntity(
                planDateJalali = 14040721,
                versionNumber = 1,
                planType = StudyPlanType.INITIAL_BASELINE,
                planStatus = StudyPlanStatus.ACTIVE,
                totalPlannedMinutes = 150,
                createdAtUtcMillis = fakeNowMillis,
                updatedAtUtcMillis = fakeNowMillis
            )
        )
        assertTrue(planDay2V1 > 0L)
        assertEquals(1, database.studyPlanDao().getActivePlansForDate(14040720).size)
        assertEquals(1, database.studyPlanDao().getActivePlansForDate(14040721).size)
    }

    // CRITICAL-01: Full Attachment ownership & lifecycle contract across all deletion & mutation paths
    @Test
    fun attachments_enforceExactOwnershipLifecycleContract_andAutoTransitionToPendingDeleteOnAnyOwnerDelete() = runTest {
        val db = database.openHelper.writableDatabase
        // Explicitly force PRAGMA recursive_triggers = OFF to prove Subject -> ClassSession cascade
        // does not depend on recursive triggers.
        db.execSQL("PRAGMA recursive_triggers = OFF")
        db.query("PRAGMA recursive_triggers").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(0, cursor.getInt(0))
        }
        val subject1 = academicRepository.createSubject(title = "فیزیک ۱", colorHex = "#E53935")
        val subject2 = academicRepository.createSubject(title = "فیزیک ۲", colorHex = "#D81B60")
        val csDirect = academicRepository.createClassSession(subject1.id, 0, 480, 540)
        val csCascade = academicRepository.createClassSession(subject2.id, 1, 540, 600)
        val assignRepo = academicRepository.createAssignment(subject1.id, "تکلیف ریپو", 14040715)
        val assignDao = academicRepository.createAssignment(subject1.id, "تکلیف دائو", 14040716)
        val assignSql = academicRepository.createAssignment(subject1.id, "تکلیف خام", 14040717)
        val assignBulk1 = academicRepository.createAssignment(subject1.id, "تکلیف گروهی ۱", 14040718)
        val assignBulk2 = academicRepository.createAssignment(subject1.id, "تکلیف گروهی ۲", 14040719)
        val examRepo = academicRepository.createExam(subject1.id, "آزمون ۱", 14040725)
        val examReassignTarget = academicRepository.createExam(subject1.id, "آزمون مقصد", 14040726)
        val plan = studyPlanRepository.createPlanVersion(
            planDateJalali = 14040714,
            planType = StudyPlanType.INITIAL_BASELINE,
            items = listOf(PlanItemDraft("مطالعه فیزیک", 900, 60, 0, subjectId = subject1.id))
        )

        // 9. Reject 0 owners, 2+ owners, and 1-owner with PENDING_DELETE on INSERT (Entity, Repo, SQL)
        assertThrowsIllegalArgument("Entity 0 owners ACTIVE") {
            AttachmentEntity(
                relativeFilePath = "attachments/zero_active.pdf",
                mimeType = "application/pdf",
                fileSizeBytes = 100L,
                sha256Hex = validSha,
                lifecycleState = AttachmentLifecycleState.ACTIVE,
                createdAtUtcMillis = fakeNowMillis,
                updatedAtUtcMillis = fakeNowMillis
            )
        }
        assertThrowsIllegalArgument("Entity 1 owner PENDING_DELETE") {
            AttachmentEntity(
                assignmentId = assignRepo.id,
                relativeFilePath = "attachments/owned_pending.pdf",
                mimeType = "application/pdf",
                fileSizeBytes = 100L,
                sha256Hex = validSha,
                lifecycleState = AttachmentLifecycleState.PENDING_DELETE,
                createdAtUtcMillis = fakeNowMillis,
                updatedAtUtcMillis = fakeNowMillis
            )
        }
        assertThrowsIllegalArgument("Repo 0 owners") {
            attachmentRepository.registerAttachment("attachments/no_owner.pdf", "application/pdf", 100L, validSha)
        }
        assertThrowsIllegalArgument("Repo 2 owners") {
            attachmentRepository.registerAttachment(
                "attachments/two_owners.pdf", "application/pdf", 100L, validSha,
                assignmentId = assignRepo.id, examId = examRepo.id
            )
        }
        assertThrowsIllegalArgument("Repo 1 owner PENDING_DELETE") {
            attachmentRepository.registerAttachment(
                "attachments/owned_pending_repo.pdf", "application/pdf", 100L, validSha,
                assignmentId = assignRepo.id, lifecycleState = AttachmentLifecycleState.PENDING_DELETE
            )
        }
        assertThrowsSqliteConstraint("Raw SQL 0 owners PENDING_DELETE on INSERT") {
            db.execSQL(
                """
                INSERT INTO attachments (
                    assignmentId, examId, classSessionId, studyPlanId,
                    relativeFilePath, mimeType, fileSizeBytes, sha256Hex,
                    lifecycleState, createdAtUtcMillis, updatedAtUtcMillis
                ) VALUES (NULL, NULL, NULL, NULL, 'attachments/raw_zero.pdf', 'application/pdf', 100, '$validSha', 'PENDING_DELETE', $fakeNowMillis, $fakeNowMillis)
                """.trimIndent()
            )
        }
        assertThrowsSqliteConstraint("Raw SQL 1 owner PENDING_DELETE on INSERT") {
            db.execSQL(
                """
                INSERT INTO attachments (
                    assignmentId, examId, classSessionId, studyPlanId,
                    relativeFilePath, mimeType, fileSizeBytes, sha256Hex,
                    lifecycleState, createdAtUtcMillis, updatedAtUtcMillis
                ) VALUES (${assignRepo.id}, NULL, NULL, NULL, 'attachments/raw_owned_pd.pdf', 'application/pdf', 100, '$validSha', 'PENDING_DELETE', $fakeNowMillis, $fakeNowMillis)
                """.trimIndent()
            )
        }
        assertThrowsSqliteConstraint("Raw SQL 2 owners ACTIVE on INSERT") {
            db.execSQL(
                """
                INSERT INTO attachments (
                    assignmentId, examId, classSessionId, studyPlanId,
                    relativeFilePath, mimeType, fileSizeBytes, sha256Hex,
                    lifecycleState, createdAtUtcMillis, updatedAtUtcMillis
                ) VALUES (${assignRepo.id}, ${examRepo.id}, NULL, NULL, 'attachments/raw_two.pdf', 'application/pdf', 100, '$validSha', 'ACTIVE', $fakeNowMillis, $fakeNowMillis)
                """.trimIndent()
            )
        }

        // Register valid single-owner attachments across every deletion path
        val aAssignRepo = attachmentRepository.registerAttachment("attachments/p_assign_repo.pdf", "application/pdf", 200L, validSha, assignmentId = assignRepo.id)
        val aAssignDao = attachmentRepository.registerAttachment("attachments/p_assign_dao.pdf", "application/pdf", 200L, validSha, assignmentId = assignDao.id)
        val aAssignSql = attachmentRepository.registerAttachment("attachments/p_assign_sql.pdf", "application/pdf", 200L, validSha, assignmentId = assignSql.id)
        val aBulk1 = attachmentRepository.registerAttachment("attachments/p_bulk_1.pdf", "application/pdf", 200L, validSha, assignmentId = assignBulk1.id)
        val aBulk2 = attachmentRepository.registerAttachment("attachments/p_bulk_2.pdf", "application/pdf", 200L, validSha, assignmentId = assignBulk2.id)
        val aExam = attachmentRepository.registerAttachment("attachments/p_exam.pdf", "application/pdf", 200L, validSha, examId = examRepo.id)
        val aCsDirect = attachmentRepository.registerAttachment("attachments/p_cs_direct.png", "image/png", 200L, validSha, classSessionId = csDirect.id)
        val aCsCascade = attachmentRepository.registerAttachment("attachments/p_cs_cascade.png", "image/png", 200L, validSha, classSessionId = csCascade.id)
        val aPlan = attachmentRepository.registerAttachment("attachments/p_plan.png", "image/png", 200L, validSha, studyPlanId = plan.plan.id)
        val aReassign = attachmentRepository.registerAttachment("attachments/p_reassign.pdf", "application/pdf", 200L, validSha, assignmentId = assignRepo.id)

        // 8. Reassigning a valid owner (assignmentId -> examId while keeping ownerCount == 1) succeeds
        db.execSQL("UPDATE attachments SET assignmentId = NULL, examId = ${examReassignTarget.id} WHERE id = ${aReassign.id}")
        val reassigned = attachmentRepository.getAttachmentById(aReassign.id)!!
        assertNull(reassigned.assignmentId)
        assertEquals(examReassignTarget.id, reassigned.examId)
        assertEquals(AttachmentLifecycleState.ACTIVE, reassigned.lifecycleState)

        // 11. Trying to put a 1-owner attachment into PENDING_DELETE rejected (Repo & SQL)
        assertThrowsIllegalArgument("Repo 1-owner -> PENDING_DELETE") {
            attachmentRepository.updateLifecycleState(aReassign.id, AttachmentLifecycleState.PENDING_DELETE)
        }
        assertThrowsSqliteConstraint("Raw SQL 1-owner -> PENDING_DELETE") {
            db.execSQL("UPDATE attachments SET lifecycleState = 'PENDING_DELETE' WHERE id = ${aReassign.id}")
        }
        assertThrowsSqliteConstraint("Raw SQL UPDATE 1-owner -> 2 owners") {
            db.execSQL("UPDATE attachments SET assignmentId = ${assignRepo.id} WHERE id = ${aReassign.id}")
        }
        assertThrowsSqliteConstraint("Raw SQL manual detach keeping ACTIVE") {
            db.execSQL("UPDATE attachments SET examId = NULL WHERE id = ${aReassign.id}")
        }

        // 1. Delete Assignment via Repository -> immediate PENDING_DELETE + 0 active references (NO manual backfill!)
        assertEquals(1, attachmentRepository.countActiveReferencesForPath("attachments/p_assign_repo.pdf"))
        assertTrue(academicRepository.deleteAssignment(assignRepo.id))
        val afterAssignRepo = attachmentRepository.getAttachmentById(aAssignRepo.id)!!
        assertNull(afterAssignRepo.assignmentId)
        assertEquals(AttachmentLifecycleState.PENDING_DELETE, afterAssignRepo.lifecycleState)
        assertEquals(0, attachmentRepository.countActiveReferencesForPath("attachments/p_assign_repo.pdf"))

        // 2. Delete Assignment via DAO -> immediate PENDING_DELETE
        assertEquals(1, database.assignmentDao().deleteAssignmentById(assignDao.id))
        val afterAssignDao = attachmentRepository.getAttachmentById(aAssignDao.id)!!
        assertNull(afterAssignDao.assignmentId)
        assertEquals(AttachmentLifecycleState.PENDING_DELETE, afterAssignDao.lifecycleState)
        assertEquals(0, attachmentRepository.countActiveReferencesForPath("attachments/p_assign_dao.pdf"))

        // 3. Delete Assignment via raw SQL -> immediate PENDING_DELETE
        db.execSQL("DELETE FROM assignments WHERE id = ${assignSql.id}")
        val afterAssignSql = attachmentRepository.getAttachmentById(aAssignSql.id)!!
        assertNull(afterAssignSql.assignmentId)
        assertEquals(AttachmentLifecycleState.PENDING_DELETE, afterAssignSql.lifecycleState)
        assertEquals(0, attachmentRepository.countActiveReferencesForPath("attachments/p_assign_sql.pdf"))

        // Multi-owner bulk delete -> all affected attachments immediately PENDING_DELETE
        db.execSQL("DELETE FROM assignments WHERE id IN (${assignBulk1.id}, ${assignBulk2.id})")
        assertEquals(AttachmentLifecycleState.PENDING_DELETE, attachmentRepository.getAttachmentById(aBulk1.id)?.lifecycleState)
        assertEquals(AttachmentLifecycleState.PENDING_DELETE, attachmentRepository.getAttachmentById(aBulk2.id)?.lifecycleState)

        // 4. Delete Exam -> immediate PENDING_DELETE
        assertTrue(academicRepository.deleteExam(examRepo.id))
        val afterExam = attachmentRepository.getAttachmentById(aExam.id)!!
        assertNull(afterExam.examId)
        assertEquals(AttachmentLifecycleState.PENDING_DELETE, afterExam.lifecycleState)
        assertEquals(0, attachmentRepository.countActiveReferencesForPath("attachments/p_exam.pdf"))

        // 5. Delete ClassSession -> immediate PENDING_DELETE
        assertTrue(academicRepository.deleteClassSession(csDirect.id))
        val afterCsDirect = attachmentRepository.getAttachmentById(aCsDirect.id)!!
        assertNull(afterCsDirect.classSessionId)
        assertEquals(AttachmentLifecycleState.PENDING_DELETE, afterCsDirect.lifecycleState)
        assertEquals(0, attachmentRepository.countActiveReferencesForPath("attachments/p_cs_direct.png"))

        // 6. Cascade delete Subject -> ClassSession -> Attachment immediately PENDING_DELETE (even with recursive_triggers=0)
        assertTrue(academicRepository.deleteSubjectPermanently(subject2.id))
        assertNull(database.classSessionDao().getClassSessionById(csCascade.id))
        val afterCsCascade = attachmentRepository.getAttachmentById(aCsCascade.id)!!
        assertNull(afterCsCascade.classSessionId)
        assertEquals(AttachmentLifecycleState.PENDING_DELETE, afterCsCascade.lifecycleState)
        assertEquals(0, attachmentRepository.countActiveReferencesForPath("attachments/p_cs_cascade.png"))

        // 7. Delete StudyPlan -> immediate PENDING_DELETE
        assertTrue(studyPlanRepository.deletePlanVersion(plan.plan.id))
        val afterPlan = attachmentRepository.getAttachmentById(aPlan.id)!!
        assertNull(afterPlan.studyPlanId)
        assertEquals(AttachmentLifecycleState.PENDING_DELETE, afterPlan.lifecycleState)
        assertEquals(0, attachmentRepository.countActiveReferencesForPath("attachments/p_plan.png"))

        // 10. Trying to transition a 0-owner PENDING_DELETE attachment to ACTIVE or MISSING_FILE is rejected (Repo & SQL)
        assertThrowsIllegalArgument("Repo 0-owner -> ACTIVE") {
            attachmentRepository.updateLifecycleState(aAssignRepo.id, AttachmentLifecycleState.ACTIVE)
        }
        assertThrowsIllegalArgument("Repo 0-owner -> MISSING_FILE") {
            attachmentRepository.updateLifecycleState(aAssignRepo.id, AttachmentLifecycleState.MISSING_FILE)
        }
        assertThrowsSqliteConstraint("Raw SQL 0-owner -> ACTIVE") {
            db.execSQL("UPDATE attachments SET lifecycleState = 'ACTIVE' WHERE id = ${aAssignRepo.id}")
        }
        assertThrowsSqliteConstraint("Raw SQL 0-owner -> MISSING_FILE") {
            db.execSQL("UPDATE attachments SET lifecycleState = 'MISSING_FILE' WHERE id = ${aAssignRepo.id}")
        }
    }

    // HIGH-01: 1-to-1 Kotlin & SQLite relativeFilePath validation parity on both INSERT and UPDATE
    @Test
    fun attachmentPaths_sqliteTriggersMatchKotlinValidationOneToOne_onInsertAndUpdate() = runTest {
        val db = database.openHelper.writableDatabase
        val assignment = academicRepository.createAssignment(
            subjectId = null,
            title = "تکلیف مسیر",
            dueDateJalali = 14040720,
            subjectNameSnapshot = "ریاضی"
        )

        // Valid paths (including exact 128-char boundary and benign words containing 'gen')
        val maxLen128Filename = "A" + "b".repeat(123) + ".pdf" // length = 128
        assertEquals(128, maxLen128Filename.length)
        val validPaths = listOf(
            "attachments/Math_Sheet-01.pdf",
            "attachments/oxygen.pdf",
            "attachments/general_notes.pdf",
            "attachments/$maxLen128Filename"
        )
        var validIdForUpdateTest = 0L
        for (validPath in validPaths) {
            assertEquals(validPath, AttachmentEntity.validateRelativeFilePathFormat(validPath, activeGenId))
            val saved = attachmentRepository.registerAttachment(
                relativeFilePath = validPath,
                mimeType = "application/pdf",
                fileSizeBytes = 128L,
                sha256Hex = validSha,
                assignmentId = assignment.id
            )
            validIdForUpdateTest = saved.id
        }

        // Invalid paths MUST be rejected by BOTH Kotlin AND SQLite INSERT/UPDATE triggers
        val overLen129Filename = "A" + "b".repeat(124) + ".pdf" // length = 129
        assertEquals(129, overLen129Filename.length)
        val forbiddenPaths = listOf(
            "",
            "   ",
            "note.pdf",
            "ATTACHMENTS/upper_prefix.pdf",
            "/attachments/leading_slash.pdf",
            "attachments/",
            "attachments/../secret.pdf",
            "attachments/subdir/note.pdf",
            "attachments\\backslash.pdf",
            "attachments/.hidden.pdf",
            "attachments/_leading_underscore.pdf",
            "attachments/-leading_dash.pdf",
            "attachments/note with spaces.pdf",
            "attachments/note\ttab.pdf",
            "attachments/note\nnewline.pdf",
            "attachments/note\rcarriage.pdf",
            "attachments/bad*star.pdf",
            "attachments/bad?question.pdf",
            "attachments/bad\$dollar.pdf",
            "attachments/bad;semi.pdf",
            "attachments/bad|pipe.pdf",
            "attachments/bad\"quote.pdf",
            "attachments/bad<lt.pdf",
            "attachments/bad>gt.pdf",
            "attachments/$overLen129Filename",
            "attachments/gen_001_note.pdf",
            "attachments/gen1_note.pdf",
            "attachments/GEN-2.pdf",
            "attachments/generation_2.pdf",
            "attachments/file_gen_1.pdf",
            "attachments/file-gen2.pdf",
            "attachments/doc_generation-3.pdf",
            "attachments/${activeGenId}_doc.pdf",
            "attachments/embedded_${activeGenId.uppercase()}.pdf"
        )

        for (badPath in forbiddenPaths) {
            assertThrowsIllegalArgument("Kotlin validation for '$badPath'") {
                AttachmentEntity.validateRelativeFilePathFormat(badPath, activeGenId)
            }
            assertThrowsSqliteConstraint("SQLite INSERT trigger for '$badPath'") {
                db.execSQL(
                    """
                    INSERT INTO attachments (
                        assignmentId, examId, classSessionId, studyPlanId,
                        relativeFilePath, mimeType, fileSizeBytes, sha256Hex,
                        lifecycleState, createdAtUtcMillis, updatedAtUtcMillis
                    ) VALUES (?, NULL, NULL, NULL, ?, 'application/pdf', 128, ?, 'ACTIVE', ?, ?)
                    """.trimIndent(),
                    arrayOf<Any?>(assignment.id, badPath, validSha, fakeNowMillis, fakeNowMillis)
                )
            }
            assertThrowsSqliteConstraint("SQLite UPDATE trigger for '$badPath'") {
                db.execSQL(
                    "UPDATE attachments SET relativeFilePath = ? WHERE id = ?",
                    arrayOf<Any?>(badPath, validIdForUpdateTest)
                )
            }
        }

        // Embedded NUL byte rejected on both INSERT and UPDATE in SQLite
        assertThrowsSqliteConstraint("SQLite INSERT trigger with NUL byte") {
            db.execSQL(
                """
                INSERT INTO attachments (
                    assignmentId, examId, classSessionId, studyPlanId,
                    relativeFilePath, mimeType, fileSizeBytes, sha256Hex,
                    lifecycleState, createdAtUtcMillis, updatedAtUtcMillis
                ) VALUES (${assignment.id}, NULL, NULL, NULL, CAST(X'6174746163686D656E74732F6100622E706466' AS TEXT), 'application/pdf', 128, '$validSha', 'ACTIVE', $fakeNowMillis, $fakeNowMillis)
                """.trimIndent()
            )
        }
        assertThrowsSqliteConstraint("SQLite UPDATE trigger with NUL byte") {
            db.execSQL(
                "UPDATE attachments SET relativeFilePath = CAST(X'6174746163686D656E74732F6100622E706466' AS TEXT) WHERE id = $validIdForUpdateTest"
            )
        }
    }

    // CRITICAL-02: Automatic Reminder disabling & pendingWorkCancel across all owner deletion paths
    @Test
    fun reminders_autoDisableAndMarkPendingWorkCancel_immediatelyOnAnyOwnerDelete() = runTest {
        val db = database.openHelper.writableDatabase
        // Explicitly force PRAGMA recursive_triggers = OFF to prove StudyPlan -> PlanItem cascade
        // does not depend on recursive triggers.
        db.execSQL("PRAGMA recursive_triggers = OFF")
        db.query("PRAGMA recursive_triggers").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals(0, cursor.getInt(0))
        }
        val assignRepo = academicRepository.createAssignment(null, "تکلیف ریپو", 14040801, subjectNameSnapshot = "شیمی")
        val assignDao = academicRepository.createAssignment(null, "تکلیف دائو", 14040802, subjectNameSnapshot = "شیمی")
        val assignSql = academicRepository.createAssignment(null, "تکلیف خام", 14040803, subjectNameSnapshot = "شیمی")
        val examRepo = academicRepository.createExam(null, "آزمون ریپو", 14040804, subjectNameSnapshot = "زیست")
        val examSql = academicRepository.createExam(null, "آزمون خام", 14040805, subjectNameSnapshot = "زیست")
        val planDirectItem = studyPlanRepository.createPlanVersion(
            planDateJalali = 14040801,
            planType = StudyPlanType.INITIAL_BASELINE,
            items = listOf(PlanItemDraft("مرور مستقیم", 900, 45, 0))
        )
        val planCascade = studyPlanRepository.createPlanVersion(
            planDateJalali = 14040802,
            planType = StudyPlanType.INITIAL_BASELINE,
            items = listOf(PlanItemDraft("مرور آبشاری", 960, 45, 0))
        )
        val directPlanItem = planDirectItem.items.first()
        val cascadePlanItem = planCascade.items.first()

        // 0 owners and 2+ owners rejected across Entity, Repo, and SQLite
        assertThrowsIllegalArgument("Entity 0-owner enabled reminder") {
            ReminderEntity(
                title = "بی‌مالک فعال",
                triggerDateJalali = 14040801,
                triggerAtUtcMillis = fakeNowMillis + 60_000L,
                workRequestName = "work_e_0",
                isEnabled = true,
                createdAtUtcMillis = fakeNowMillis,
                updatedAtUtcMillis = fakeNowMillis
            )
        }
        assertThrowsIllegalArgument("Repo 0 owners") {
            reminderRepository.createReminder("بی‌مالک", 14040801, fakeNowMillis + 60_000L, "work_r_0")
        }
        assertThrowsIllegalArgument("Repo 2 owners") {
            reminderRepository.createReminder(
                "دو مالک", 14040801, fakeNowMillis + 60_000L, "work_r_2",
                assignmentId = assignRepo.id, examId = examRepo.id
            )
        }
        assertThrowsSqliteConstraint("Raw SQL 0-owner disabled reminder INSERT") {
            db.execSQL(
                """
                INSERT INTO reminders (
                    assignmentId, examId, planItemId, title, triggerDateJalali, triggerAtUtcMillis,
                    workRequestName, isEnabled, isDelivered, pendingWorkCancel, createdAtUtcMillis, updatedAtUtcMillis
                ) VALUES (NULL, NULL, NULL, 'خام صفر', 14040801, ${fakeNowMillis + 60_000L}, 'work_sql_0', 0, 0, 1, $fakeNowMillis, $fakeNowMillis)
                """.trimIndent()
            )
        }
        assertThrowsSqliteConstraint("Raw SQL 2-owner reminder INSERT") {
            db.execSQL(
                """
                INSERT INTO reminders (
                    assignmentId, examId, planItemId, title, triggerDateJalali, triggerAtUtcMillis,
                    workRequestName, isEnabled, isDelivered, pendingWorkCancel, createdAtUtcMillis, updatedAtUtcMillis
                ) VALUES (${assignRepo.id}, ${examRepo.id}, NULL, 'خام دو', 14040801, ${fakeNowMillis + 60_000L}, 'work_sql_2', 1, 0, 0, $fakeNowMillis, $fakeNowMillis)
                """.trimIndent()
            )
        }

        val rAssignRepo = reminderRepository.createReminder("یادآور تکلیف ریپو", 14040801, fakeNowMillis + 60_000L, "work_assign_repo", assignmentId = assignRepo.id)
        val rAssignDao = reminderRepository.createReminder("یادآور تکلیف دائو", 14040802, fakeNowMillis + 60_000L, "work_assign_dao", assignmentId = assignDao.id)
        val rAssignSql = reminderRepository.createReminder("یادآور تکلیف خام", 14040803, fakeNowMillis + 60_000L, "work_assign_sql", assignmentId = assignSql.id)
        val rExamRepo = reminderRepository.createReminder("یادآور آزمون ریپو", 14040804, fakeNowMillis + 60_000L, "work_exam_repo", examId = examRepo.id)
        val rExamSql = reminderRepository.createReminder("یادآور آزمون خام", 14040805, fakeNowMillis + 60_000L, "work_exam_sql", examId = examSql.id)
        val rPlanItemDirect = reminderRepository.createReminder("یادآور آیتم مستقیم", 14040801, fakeNowMillis + 60_000L, "work_pi_direct", planItemId = directPlanItem.id)
        val rPlanItemCascade = reminderRepository.createReminder("یادآور آیتم آبشاری", 14040802, fakeNowMillis + 60_000L, "work_pi_cascade", planItemId = cascadePlanItem.id)

        // Raw SQL UPDATE adding 2nd owner or detaching without disabling+pendingWorkCancel blocked
        assertThrowsSqliteConstraint("Raw SQL UPDATE reminder to 2 owners") {
            db.execSQL("UPDATE reminders SET examId = ${examRepo.id} WHERE id = ${rAssignRepo.id}")
        }
        assertThrowsSqliteConstraint("Raw SQL manual detach leaving reminder enabled") {
            db.execSQL("UPDATE reminders SET assignmentId = NULL WHERE id = ${rAssignRepo.id}")
        }

        // Helper assertion: NO manual markOrphanedRemindersForCancellation() call!
        suspend fun assertImmediatelyAutoCancelled(reminderId: Long, expectedWorkName: String) {
            val reloaded = reminderRepository.getReminderById(reminderId)
            assertNotNull("Orphaned reminder $expectedWorkName must remain in DB", reloaded)
            assertNull(reloaded!!.assignmentId)
            assertNull(reloaded.examId)
            assertNull(reloaded.planItemId)
            assertEquals(expectedWorkName, reloaded.workRequestName)
            assertFalse("Reminder $expectedWorkName must be auto-disabled", reloaded.isEnabled)
            assertTrue("Reminder $expectedWorkName must auto-set pendingWorkCancel=true", reloaded.pendingWorkCancel)
            assertFalse(
                "Orphaned reminder must NOT appear in observeEnabledReminders()",
                reminderRepository.observeEnabledReminders().first().any { it.id == reminderId }
            )
            assertTrue(
                "Orphaned reminder MUST immediately appear in getPendingCancellationReminders()",
                reminderRepository.getPendingCancellationReminders().any { it.id == reminderId }
            )
        }

        // 1. Delete Assignment via Repository
        assertTrue(academicRepository.deleteAssignment(assignRepo.id))
        assertImmediatelyAutoCancelled(rAssignRepo.id, "work_assign_repo")

        // 2. Delete Assignment via DAO
        assertEquals(1, database.assignmentDao().deleteAssignmentById(assignDao.id))
        assertImmediatelyAutoCancelled(rAssignDao.id, "work_assign_dao")

        // 3. Delete Assignment via raw SQL
        db.execSQL("DELETE FROM assignments WHERE id = ${assignSql.id}")
        assertImmediatelyAutoCancelled(rAssignSql.id, "work_assign_sql")

        // 4. Delete Exam via Repository and raw SQL
        assertTrue(academicRepository.deleteExam(examRepo.id))
        assertImmediatelyAutoCancelled(rExamRepo.id, "work_exam_repo")

        db.execSQL("DELETE FROM exams WHERE id = ${examSql.id}")
        assertImmediatelyAutoCancelled(rExamSql.id, "work_exam_sql")

        // 5. Delete PlanItem directly
        assertEquals(1, database.studyPlanDao().deletePlanItemById(directPlanItem.id))
        assertImmediatelyAutoCancelled(rPlanItemDirect.id, "work_pi_direct")

        // 6. Cascade delete StudyPlan -> PlanItem
        assertTrue(studyPlanRepository.deletePlanVersion(planCascade.plan.id))
        assertImmediatelyAutoCancelled(rPlanItemCascade.id, "work_pi_cascade")

        // Attempting to re-enable an orphaned reminder MUST be rejected by SQLite AND Repository
        assertThrowsSqliteConstraint("Raw SQL re-enabling orphaned reminder") {
            db.execSQL("UPDATE reminders SET isEnabled = 1 WHERE id = ${rAssignRepo.id}")
        }
        assertThrowsIllegalArgument("Repository re-enabling orphaned reminder") {
            val orphan = reminderRepository.getReminderById(rAssignRepo.id)!!
            reminderRepository.updateReminder(orphan.copy(isEnabled = true))
        }

        // Confirming cancellation on orphaned reminder works cleanly and keeps workRequestName intact
        fakeNowMillis += 2_000L
        assertTrue(reminderRepository.confirmWorkCancelled(rAssignRepo.id))
        val confirmed = reminderRepository.getReminderById(rAssignRepo.id)!!
        assertEquals("work_assign_repo", confirmed.workRequestName)
        assertFalse(confirmed.isEnabled)
        assertFalse(confirmed.pendingWorkCancel)
    }

    private fun querySqliteMasterNames(type: String): Set<String> {
        val names = mutableSetOf<String>()
        database.openHelper.writableDatabase.query(
            "SELECT name FROM sqlite_master WHERE type = ?",
            arrayOf(type)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                names += cursor.getString(0)
            }
        }
        return names
    }

    private suspend fun assertThrowsSqliteConstraint(label: String, block: suspend () -> Unit) {
        try {
            block()
            fail("Expected SQLiteConstraintException for: $label")
        } catch (_: SQLiteConstraintException) {
            // Expected
        }
    }

    private suspend fun assertThrowsIllegalArgument(label: String, block: suspend () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException for: $label")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }
}
