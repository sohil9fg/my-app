package com.hadafmand.app.data

import com.hadafmand.app.RoomTestIoRule
import org.junit.Rule
import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.entity.AssignmentEntity
import com.hadafmand.app.data.local.entity.AttachmentEntity
import com.hadafmand.app.data.local.entity.ClassSessionEntity
import com.hadafmand.app.data.local.entity.ExamEntity
import com.hadafmand.app.data.local.entity.PlanItemEntity
import com.hadafmand.app.data.local.entity.ReminderEntity
import com.hadafmand.app.data.local.entity.StudyPlanEntity
import com.hadafmand.app.data.local.entity.StudyPlanStatus
import com.hadafmand.app.data.local.entity.StudyPlanType
import com.hadafmand.app.data.local.entity.StudySessionEntity
import com.hadafmand.app.data.local.entity.SubjectEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EntityForeignKeyIntegrityTest {
    @get:Rule
    val roomTestIoRule = RoomTestIoRule()

    private lateinit var database: HadafmandDatabase

    private data class ForeignKeySpec(
        val parentTable: String,
        val fromColumn: String,
        val toColumn: String,
        val onDelete: String
    )

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, HadafmandDatabase::class.java)
            .addCallback(HadafmandDatabase.createInitialSeedCallback())
            .build()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun sqlitePragmaForeignKeyList_matchesExactCascadeAndSetNullPolicies() {
        assertEquals(
            setOf(ForeignKeySpec("subjects", "subjectId", "id", "CASCADE")),
            readForeignKeys("class_sessions")
        )
        assertEquals(
            setOf(ForeignKeySpec("subjects", "subjectId", "id", "SET NULL")),
            readForeignKeys("assignments")
        )
        assertEquals(
            setOf(ForeignKeySpec("subjects", "subjectId", "id", "SET NULL")),
            readForeignKeys("exams")
        )
        assertEquals(
            setOf(
                ForeignKeySpec("study_plans", "studyPlanId", "id", "CASCADE"),
                ForeignKeySpec("subjects", "subjectId", "id", "SET NULL"),
                ForeignKeySpec("assignments", "assignmentId", "id", "SET NULL"),
                ForeignKeySpec("exams", "examId", "id", "SET NULL")
            ),
            readForeignKeys("plan_items")
        )
        assertEquals(
            setOf(
                ForeignKeySpec("subjects", "subjectId", "id", "SET NULL"),
                ForeignKeySpec("plan_items", "planItemId", "id", "SET NULL"),
                ForeignKeySpec("assignments", "assignmentId", "id", "SET NULL")
            ),
            readForeignKeys("study_sessions")
        )
        assertEquals(
            setOf(
                ForeignKeySpec("assignments", "assignmentId", "id", "SET NULL"),
                ForeignKeySpec("exams", "examId", "id", "SET NULL"),
                ForeignKeySpec("plan_items", "planItemId", "id", "SET NULL")
            ),
            readForeignKeys("reminders")
        )
        assertEquals(
            setOf(
                ForeignKeySpec("assignments", "assignmentId", "id", "SET NULL"),
                ForeignKeySpec("exams", "examId", "id", "SET NULL"),
                ForeignKeySpec("class_sessions", "classSessionId", "id", "SET NULL"),
                ForeignKeySpec("study_plans", "studyPlanId", "id", "SET NULL")
            ),
            readForeignKeys("attachments")
        )

        // Verify all SET_NULL FK columns are nullable in SQLite PRAGMA table_info
        assertColumnNullable("assignments", "subjectId")
        assertColumnNullable("exams", "subjectId")
        assertColumnNullable("plan_items", "subjectId")
        assertColumnNullable("plan_items", "assignmentId")
        assertColumnNullable("plan_items", "examId")
        assertColumnNullable("study_sessions", "subjectId")
        assertColumnNullable("study_sessions", "planItemId")
        assertColumnNullable("study_sessions", "assignmentId")
        assertColumnNullable("reminders", "assignmentId")
        assertColumnNullable("reminders", "examId")
        assertColumnNullable("reminders", "planItemId")
        assertColumnNullable("attachments", "assignmentId")
        assertColumnNullable("attachments", "examId")
        assertColumnNullable("attachments", "classSessionId")
        assertColumnNullable("attachments", "studyPlanId")
    }

    @Test
    fun insertingChildWithMissingParent_failsWithSqliteConstraintException() = runTest {
        try {
            database.classSessionDao().insertClassSession(
                ClassSessionEntity(
                    subjectId = 999_999L,
                    weekdayIndex = 1,
                    startMinuteOfDay = 480,
                    endMinuteOfDay = 540,
                    createdAtUtcMillis = 1_000L
                )
            )
            fail("Expected SQLiteConstraintException for missing subjectId parent")
        } catch (_: SQLiteConstraintException) {
            // Expected
        }
    }

    @Test
    fun deletingSubject_cascadesClassSessions_andPreservesHistoricalSnapshotsWithSetNull() = runTest {
        val now = 1_750_000_000_000L
        val subjectId = database.subjectDao().insertSubject(
            SubjectEntity(
                title = "فیزیک دوازدهم",
                colorHex = "#E53935",
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now
            )
        )
        val classSessionId = database.classSessionDao().insertClassSession(
            ClassSessionEntity(
                subjectId = subjectId,
                weekdayIndex = 2,
                startMinuteOfDay = 540,
                endMinuteOfDay = 630,
                createdAtUtcMillis = now
            )
        )
        val classAttachmentId = database.attachmentDao().insertAttachment(
            AttachmentEntity(
                classSessionId = classSessionId,
                relativeFilePath = "attachments/physics_board_photo.jpg",
                mimeType = "image/jpeg",
                fileSizeBytes = 1024L,
                sha256Hex = "b".repeat(64),
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now
            )
        )
        val assignmentId = database.assignmentDao().insertAssignment(
            AssignmentEntity(
                subjectId = subjectId,
                subjectNameSnapshot = "فیزیک دوازدهم",
                title = "مسائل دینامیک",
                dueDateJalali = 14040720,
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now
            )
        )
        val examId = database.examDao().insertExam(
            ExamEntity(
                subjectId = subjectId,
                subjectNameSnapshot = "فیزیک دوازدهم",
                title = "امتحان نوسان",
                examDateJalali = 14040810,
                scoreObtained = 18.5,
                maxScore = 20.0,
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now
            )
        )
        val planId = database.studyPlanDao().insertStudyPlan(
            StudyPlanEntity(
                planDateJalali = 14040719,
                versionNumber = 1,
                planType = StudyPlanType.INITIAL_BASELINE,
                planStatus = StudyPlanStatus.ACTIVE,
                totalPlannedMinutes = 60,
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now
            )
        )
        val planItemId = database.studyPlanDao().insertPlanItem(
            PlanItemEntity(
                studyPlanId = planId,
                subjectId = subjectId,
                assignmentId = assignmentId,
                examId = examId,
                titleSnapshot = "مطالعه دینامیک",
                startMinuteOfDay = 1000,
                durationMinutes = 60,
                itemOrder = 0
            )
        )
        val studySessionId = database.studySessionDao().insertStudySession(
            StudySessionEntity(
                subjectId = subjectId,
                planItemId = planItemId,
                assignmentId = assignmentId,
                sessionDateJalali = 14040719,
                subjectNameSnapshot = "فیزیک دوازدهم",
                startedAtUtcMillis = now,
                endedAtUtcMillis = now + 3_600_000L,
                focusedMinutes = 55
            )
        )

        // Permanently delete the parent Subject
        assertEquals(1, database.subjectDao().deleteSubjectById(subjectId))

        // ClassSession cascades; its attachment survives with classSessionId = null
        assertNull("ClassSession must cascade-delete with Subject", database.classSessionDao().getClassSessionById(classSessionId))
        val survivedAttachment = database.attachmentDao().getAttachmentById(classAttachmentId)
        assertNotNull("Attachment must survive ClassSession cascade delete", survivedAttachment)
        assertNull(survivedAttachment!!.classSessionId)

        // Historical entities survive with subjectId = null and snapshots preserved
        val survivedAssignment = database.assignmentDao().getAssignmentById(assignmentId)
        assertNotNull(survivedAssignment)
        assertNull(survivedAssignment!!.subjectId)
        assertEquals("فیزیک دوازدهم", survivedAssignment.subjectNameSnapshot)
        assertEquals("مسائل دینامیک", survivedAssignment.title)

        val survivedExam = database.examDao().getExamById(examId)
        assertNotNull(survivedExam)
        assertNull(survivedExam!!.subjectId)
        assertEquals("فیزیک دوازدهم", survivedExam.subjectNameSnapshot)
        assertEquals(18.5, survivedExam.scoreObtained ?: 0.0, 0.001)

        val survivedPlanItem = database.studyPlanDao().getPlanItemById(planItemId)
        assertNotNull(survivedPlanItem)
        assertNull(survivedPlanItem!!.subjectId)
        assertEquals("مطالعه دینامیک", survivedPlanItem.titleSnapshot)

        val survivedSession = database.studySessionDao().getStudySessionById(studySessionId)
        assertNotNull(survivedSession)
        assertNull(survivedSession!!.subjectId)
        assertEquals("فیزیک دوازدهم", survivedSession.subjectNameSnapshot)
    }

    @Test
    fun deletingAssignmentAndStudyPlan_preservesSnapshotsRemindersAndAttachmentsViaSetNull() = runTest {
        val now = 1_750_000_000_000L
        val assignmentId = database.assignmentDao().insertAssignment(
            AssignmentEntity(
                subjectId = null,
                subjectNameSnapshot = "شیمی",
                title = "تمرین استوکیومتری",
                dueDateJalali = 14040725,
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now
            )
        )
        val planId = database.studyPlanDao().insertStudyPlan(
            StudyPlanEntity(
                planDateJalali = 14040724,
                versionNumber = 1,
                planType = StudyPlanType.INITIAL_BASELINE,
                planStatus = StudyPlanStatus.ACTIVE,
                totalPlannedMinutes = 45,
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now
            )
        )
        val planItemId = database.studyPlanDao().insertPlanItem(
            PlanItemEntity(
                studyPlanId = planId,
                assignmentId = assignmentId,
                titleSnapshot = "تکلیف شیمی استوکیومتری",
                startMinuteOfDay = 900,
                durationMinutes = 45,
                itemOrder = 0
            )
        )
        val assignmentReminderId = database.reminderDao().insertReminder(
            ReminderEntity(
                assignmentId = assignmentId,
                title = "یادآوری تکلیف شیمی",
                triggerDateJalali = 14040725,
                triggerAtUtcMillis = now + 7_200_000L,
                workRequestName = "work_chem_assignment_01",
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now
            )
        )
        val planItemReminderId = database.reminderDao().insertReminder(
            ReminderEntity(
                planItemId = planItemId,
                title = "یادآوری آیتم برنامه شیمی",
                triggerDateJalali = 14040724,
                triggerAtUtcMillis = now + 3_600_000L,
                workRequestName = "work_chem_plan_item_01",
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now
            )
        )
        val assignmentAttachmentId = database.attachmentDao().insertAttachment(
            AttachmentEntity(
                assignmentId = assignmentId,
                relativeFilePath = "attachments/chem_worksheet.pdf",
                mimeType = "application/pdf",
                fileSizeBytes = 4096L,
                sha256Hex = "c".repeat(64),
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now
            )
        )
        val planAttachmentId = database.attachmentDao().insertAttachment(
            AttachmentEntity(
                studyPlanId = planId,
                relativeFilePath = "attachments/plan_note.png",
                mimeType = "image/png",
                fileSizeBytes = 2048L,
                sha256Hex = "d".repeat(64),
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now
            )
        )

        // Delete assignment -> PlanItem, Assignment Reminder, Attachment survive with assignmentId = null
        assertEquals(1, database.assignmentDao().deleteAssignmentById(assignmentId))

        val planItemAfterAssignmentDelete = database.studyPlanDao().getPlanItemById(planItemId)
        assertNotNull(planItemAfterAssignmentDelete)
        assertNull(planItemAfterAssignmentDelete!!.assignmentId)
        assertEquals("تکلیف شیمی استوکیومتری", planItemAfterAssignmentDelete.titleSnapshot)

        val reminderAfterAssignmentDelete = database.reminderDao().getReminderById(assignmentReminderId)
        assertNotNull(reminderAfterAssignmentDelete)
        assertNull(reminderAfterAssignmentDelete!!.assignmentId)
        assertNull(reminderAfterAssignmentDelete.planItemId)
        assertEquals("work_chem_assignment_01", reminderAfterAssignmentDelete.workRequestName)

        val attachmentAfterAssignmentDelete = database.attachmentDao().getAttachmentById(assignmentAttachmentId)
        assertNotNull(attachmentAfterAssignmentDelete)
        assertNull(attachmentAfterAssignmentDelete!!.assignmentId)

        // Delete StudyPlan -> PlanItem cascades, while PlanItem Reminder and StudyPlan Attachment survive with null FK
        assertEquals(1, database.studyPlanDao().deleteStudyPlanById(planId))

        assertNull(database.studyPlanDao().getPlanItemById(planItemId))
        val reminderAfterPlanDelete = database.reminderDao().getReminderById(planItemReminderId)
        assertNotNull(reminderAfterPlanDelete)
        assertNull(reminderAfterPlanDelete!!.planItemId)
        assertEquals("work_chem_plan_item_01", reminderAfterPlanDelete.workRequestName)

        val planAttachmentAfterPlanDelete = database.attachmentDao().getAttachmentById(planAttachmentId)
        assertNotNull(planAttachmentAfterPlanDelete)
        assertNull(planAttachmentAfterPlanDelete!!.studyPlanId)
    }

    private fun readForeignKeys(tableName: String): Set<ForeignKeySpec> {
        val result = mutableSetOf<ForeignKeySpec>()
        database.openHelper.writableDatabase.query("PRAGMA foreign_key_list($tableName)").use { cursor ->
            val tableIdx = cursor.getColumnIndexOrThrow("table")
            val fromIdx = cursor.getColumnIndexOrThrow("from")
            val toIdx = cursor.getColumnIndexOrThrow("to")
            val onDeleteIdx = cursor.getColumnIndexOrThrow("on_delete")
            while (cursor.moveToNext()) {
                result += ForeignKeySpec(
                    parentTable = cursor.getString(tableIdx),
                    fromColumn = cursor.getString(fromIdx),
                    toColumn = cursor.getString(toIdx),
                    onDelete = cursor.getString(onDeleteIdx)
                )
            }
        }
        return result
    }

    private fun assertColumnNullable(tableName: String, columnName: String) {
        var found = false
        database.openHelper.writableDatabase.query("PRAGMA table_info($tableName)").use { cursor ->
            val nameIdx = cursor.getColumnIndexOrThrow("name")
            val notNullIdx = cursor.getColumnIndexOrThrow("notnull")
            while (cursor.moveToNext()) {
                if (cursor.getString(nameIdx) == columnName) {
                    found = true
                    assertEquals(
                        "Column $tableName.$columnName must be nullable for ON DELETE SET NULL",
                        0,
                        cursor.getInt(notNullIdx)
                    )
                }
            }
        }
        assertTrue("Column $tableName.$columnName not found in schema", found)
    }
}
