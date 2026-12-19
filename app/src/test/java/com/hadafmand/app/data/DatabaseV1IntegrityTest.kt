package com.hadafmand.app.data

import com.hadafmand.app.RoomTestIoRule
import org.junit.Rule
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.HadafmandApplication
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.entity.AssignmentEntity
import com.hadafmand.app.data.local.entity.AssignmentPriority
import com.hadafmand.app.data.local.entity.AssignmentStatus
import com.hadafmand.app.data.local.entity.AttachmentEntity
import com.hadafmand.app.data.local.entity.AttachmentLifecycleState
import com.hadafmand.app.data.local.entity.ClassSessionEntity
import com.hadafmand.app.data.local.entity.ExamEntity
import com.hadafmand.app.data.local.entity.ExamType
import com.hadafmand.app.data.local.entity.PlanItemEntity
import com.hadafmand.app.data.local.entity.PlanItemStatus
import com.hadafmand.app.data.local.entity.ReminderEntity
import com.hadafmand.app.data.local.entity.StudentProfileEntity
import com.hadafmand.app.data.local.entity.StudyPlanEntity
import com.hadafmand.app.data.local.entity.StudyPlanStatus
import com.hadafmand.app.data.local.entity.StudyPlanType
import com.hadafmand.app.data.local.entity.StudySessionEntity
import com.hadafmand.app.data.local.entity.SubjectEntity
import com.hadafmand.app.data.local.entity.SystemMetadataEntity
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DatabaseV1IntegrityTest {
    @get:Rule
    val roomTestIoRule = RoomTestIoRule()

    private lateinit var context: Context
    private lateinit var database: HadafmandDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, HadafmandDatabase::class.java)
            .addCallback(
                HadafmandDatabase.createInitialSeedCallback(
                    nowUtcMillisProvider = { 1_750_000_000_000L },
                    generationIdProvider = { "gen-test-0001" }
                )
            )
            .build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun schemaV1_createsExactlyElevenExpectedTables_andEnablesForeignKeys() {
        val db = database.openHelper.writableDatabase

        val userTables = mutableSetOf<String>()
        db.query(
            """
            SELECT name FROM sqlite_master
            WHERE type = 'table'
              AND name NOT LIKE 'sqlite_%'
              AND name NOT IN ('android_metadata', 'room_master_table')
            """.trimIndent()
        ).use { cursor ->
            while (cursor.moveToNext()) {
                userTables += cursor.getString(0)
            }
        }

        val expectedTables = setOf(
            "system_metadata",
            "student_profile",
            "subjects",
            "class_sessions",
            "assignments",
            "exams",
            "study_plans",
            "plan_items",
            "study_sessions",
            "reminders",
            "attachments"
        )
        assertEquals("Database v1 must contain exactly the 11 specified tables", expectedTables, userTables)

        db.query("PRAGMA foreign_keys").use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("SQLite PRAGMA foreign_keys must be enabled", 1, cursor.getInt(0))
        }
    }

    @Test
    fun onCreateCallback_seedsSingleRowSystemMetadataWithAsiaTehranDefault() = runTest {
        val metadata = database.systemMetadataDao().getMetadata()
        assertNotNull("SystemMetadata row id=1 must be seeded on database creation", metadata)
        assertEquals(SystemMetadataEntity.SINGLETON_ID, metadata!!.id)
        assertEquals("gen-test-0001", metadata.activeAttachmentGenerationId)
        assertEquals(SchoolClock.DEFAULT_SCHOOL_TIMEZONE_ID, metadata.schoolTimeZoneId)
        assertEquals(JalaliCalendarEngine.DEFAULT_TABLE_VERSION, metadata.leapCalendarSourceVersion)
        assertEquals(1, metadata.schemaIntegrityVersion)
        assertEquals(1, database.systemMetadataDao().countRows())

        // Enforce singleton id=1 invariant at entity level
        var rejectedId2 = false
        try {
            SystemMetadataEntity(
                id = 2,
                activeAttachmentGenerationId = "other",
                createdAtUtcMillis = 100L,
                updatedAtUtcMillis = 100L
            )
        } catch (_: IllegalArgumentException) {
            rejectedId2 = true
        }
        assertTrue("SystemMetadataEntity must reject any id != 1", rejectedId2)
    }

    @Test
    fun allElevenTables_supportEndToEndInsertAndReadOnRealSqlite() = runTest {
        val now = 1_750_000_000_000L
        val validSha = "a".repeat(64)

        // 1. system_metadata (already seeded)
        assertNotNull(database.systemMetadataDao().getMetadata())

        // 2. student_profile
        database.studentProfileDao().insertProfile(
            StudentProfileEntity(
                displayName = "آرش محمدی",
                gradeLevel = 12,
                educationStage = "متوسطه دوم",
                studyField = "ریاضی فیزیک",
                academicYearJalali = 1404,
                schoolTimeZoneId = "Asia/Tehran",
                dailyStudyTargetMinutes = 300,
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now
            )
        )
        assertEquals("آرش محمدی", database.studentProfileDao().getProfile()?.displayName)

        // 3. subjects
        val subjectId = database.subjectDao().insertSubject(
            SubjectEntity(
                title = "حسابان ۲",
                colorHex = "#1E88E5",
                teacherName = "استاد رضایی",
                importanceWeight = 5,
                difficultyLevel = 4,
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now
            )
        )
        assertEquals("حسابان ۲", database.subjectDao().getSubjectById(subjectId)?.title)

        // 4. class_sessions
        val classSessionId = database.classSessionDao().insertClassSession(
            ClassSessionEntity(
                subjectId = subjectId,
                weekdayIndex = 0,
                startMinuteOfDay = 480,
                endMinuteOfDay = 570,
                locationOrRoom = "کلاس ۳۰۲",
                isRecurringWeekly = true,
                specificDateJalali = null,
                createdAtUtcMillis = now
            )
        )
        assertEquals(subjectId, database.classSessionDao().getClassSessionById(classSessionId)?.subjectId)

        // 5. assignments
        val assignmentId = database.assignmentDao().insertAssignment(
            AssignmentEntity(
                subjectId = subjectId,
                subjectNameSnapshot = "حسابان ۲",
                title = "حل تمرین فصل مشتق",
                description = "صفحات ۴۵ تا ۵۰",
                dueDateJalali = 14040715,
                dueMinuteOfDay = 1080,
                priority = AssignmentPriority.HIGH,
                status = AssignmentStatus.PENDING,
                estimatedMinutes = 60,
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now
            )
        )
        assertEquals("حل تمرین فصل مشتق", database.assignmentDao().getAssignmentById(assignmentId)?.title)

        // 6. exams
        val examId = database.examDao().insertExam(
            ExamEntity(
                subjectId = subjectId,
                subjectNameSnapshot = "حسابان ۲",
                title = "آزمون میان‌ترم اول",
                syllabusNotes = "فصل ۱ و ۲",
                examDateJalali = 14040820,
                startMinuteOfDay = 510,
                durationMinutes = 90,
                examType = ExamType.MIDTERM,
                scoreObtained = 19.25,
                maxScore = 20.0,
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now
            )
        )
        assertEquals(19.25, database.examDao().getExamById(examId)?.scoreObtained ?: 0.0, 0.001)

        // 7. study_plans
        val planId = database.studyPlanDao().insertStudyPlan(
            StudyPlanEntity(
                planDateJalali = 14040714,
                versionNumber = 1,
                planType = StudyPlanType.INITIAL_BASELINE,
                planStatus = StudyPlanStatus.ACTIVE,
                generationReason = "برنامه اولیه روز",
                totalPlannedMinutes = 90,
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now
            )
        )
        assertEquals(1, database.studyPlanDao().getPlanById(planId)?.versionNumber)

        // 8. plan_items
        val planItemId = database.studyPlanDao().insertPlanItem(
            PlanItemEntity(
                studyPlanId = planId,
                subjectId = subjectId,
                assignmentId = assignmentId,
                examId = examId,
                titleSnapshot = "مرور مشتق و حل تمرین",
                startMinuteOfDay = 960,
                durationMinutes = 90,
                itemOrder = 0,
                itemStatus = PlanItemStatus.PLANNED,
                notes = "تمرکز روی مسائل کاربردی"
            )
        )
        assertEquals("مرور مشتق و حل تمرین", database.studyPlanDao().getPlanItemById(planItemId)?.titleSnapshot)

        // 9. study_sessions
        val studySessionId = database.studySessionDao().insertStudySession(
            StudySessionEntity(
                subjectId = subjectId,
                planItemId = planItemId,
                assignmentId = assignmentId,
                sessionDateJalali = 14040714,
                subjectNameSnapshot = "حسابان ۲",
                startedAtUtcMillis = now,
                endedAtUtcMillis = now + 50 * 60_000L,
                focusedMinutes = 50,
                selfFocusRating = 5,
                notes = "تمرکز عالی"
            )
        )
        assertEquals(50, database.studySessionDao().getStudySessionById(studySessionId)?.focusedMinutes)

        // 10. reminders
        val reminderId = database.reminderDao().insertReminder(
            ReminderEntity(
                assignmentId = assignmentId,
                examId = null,
                planItemId = null,
                title = "یادآوری تحویل تمرین حسابان",
                triggerDateJalali = 14040715,
                triggerAtUtcMillis = now + 3_600_000L,
                workRequestName = "reminder_assignment_$assignmentId",
                isEnabled = true,
                isDelivered = false,
                pendingWorkCancel = false,
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now
            )
        )
        assertEquals("reminder_assignment_$assignmentId", database.reminderDao().getReminderById(reminderId)?.workRequestName)

        // 11. attachments
        val attachmentId = database.attachmentDao().insertAttachment(
            AttachmentEntity(
                assignmentId = assignmentId,
                examId = null,
                classSessionId = null,
                studyPlanId = null,
                relativeFilePath = "attachments/calculus_sheet_01.pdf",
                mimeType = "application/pdf",
                fileSizeBytes = 245_760L,
                sha256Hex = validSha,
                lifecycleState = AttachmentLifecycleState.ACTIVE,
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now
            )
        )
        assertEquals(
            "attachments/calculus_sheet_01.pdf",
            database.attachmentDao().getAttachmentById(attachmentId)?.relativeFilePath
        )
    }

    @Test
    fun exportedSchemaV1Json_existsAndMatchesElevenEntities() {
        val relativeSchemaPath = "com.hadafmand.app.data.local.db.HadafmandDatabase/1.json"
        val candidateFiles = listOf(
            java.io.File("schemas/$relativeSchemaPath"),
            java.io.File("app/schemas/$relativeSchemaPath")
        )
        val rawJson = candidateFiles.firstOrNull { it.isFile }?.readText()
            ?: context.assets.open(relativeSchemaPath).bufferedReader().use { it.readText() }
        val root = JSONObject(rawJson)
        val dbObj = root.getJSONObject("database")

        assertEquals(1, dbObj.getInt("version"))
        assertFalse(dbObj.getString("identityHash").isBlank())
        val entities = dbObj.getJSONArray("entities")
        assertEquals(11, entities.length())

        val tableNames = (0 until entities.length()).map { idx ->
            entities.getJSONObject(idx).getString("tableName")
        }.toSet()
        assertEquals(
            setOf(
                "system_metadata",
                "student_profile",
                "subjects",
                "class_sessions",
                "assignments",
                "exams",
                "study_plans",
                "plan_items",
                "study_sessions",
                "reminders",
                "attachments"
            ),
            tableNames
        )
    }

    @Test
    fun persistentDatabase_usesWalMode_andAppContainerExposesSingletons() {
        val persistentDb = HadafmandDatabase.create(context)
        try {
            assertEquals(HadafmandDatabase.DATABASE_NAME, persistentDb.openHelper.databaseName)
            val sqliteDb = persistentDb.openHelper.writableDatabase
            sqliteDb.query("PRAGMA journal_mode").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("wal", cursor.getString(0).lowercase())
            }
        } finally {
            persistentDb.close()
        }

        val app = context as HadafmandApplication
        val container = app.container
        assertSame(container.hadafmandDatabase, container.hadafmandDatabase)
        assertSame(container.metadataRepository, container.metadataRepository)
        assertSame(container.academicRepository, container.academicRepository)
        assertSame(container.studyPlanRepository, container.studyPlanRepository)
        assertSame(container.reminderRepository, container.reminderRepository)
        assertSame(container.attachmentRepository, container.attachmentRepository)
        assertFalse(container.hadafmandDatabase.openHelper.databaseName.isNullOrBlank())
    }
}
