package com.hadafmand.app.data

import com.hadafmand.app.RoomTestIoRule
import org.junit.Rule
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.entity.AssignmentPriority
import com.hadafmand.app.data.local.entity.AssignmentStatus
import com.hadafmand.app.data.local.entity.ExamType
import com.hadafmand.app.data.local.entity.StudentProfileEntity
import com.hadafmand.app.data.local.entity.SystemMetadataEntity
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.MetadataRepository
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RepositoryCrudAndFlowTest {
    @get:Rule
    val roomTestIoRule = RoomTestIoRule()

    private lateinit var database: HadafmandDatabase
    private lateinit var calendarEngine: JalaliCalendarEngine
    private lateinit var schoolClock: SchoolClock
    private lateinit var metadataRepository: MetadataRepository
    private lateinit var academicRepository: AcademicRepository
    private var fakeNowMillis = 1_750_000_000_000L

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        calendarEngine = JalaliCalendarEngine()
        schoolClock = SchoolClock(
            calendarEngine = calendarEngine,
            nowUtcMillisProvider = { fakeNowMillis }
        )
        database = Room.inMemoryDatabaseBuilder(context, HadafmandDatabase::class.java)
            .addCallback(
                HadafmandDatabase.createInitialSeedCallback(
                    nowUtcMillisProvider = { fakeNowMillis },
                    generationIdProvider = { "gen-crud-test-1" }
                )
            )
            .build()

        metadataRepository = MetadataRepository(
            database = database,
            systemMetadataDao = database.systemMetadataDao(),
            studentProfileDao = database.studentProfileDao(),
            schoolClock = schoolClock
        )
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
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun metadataAndStudentProfile_enforceSingletonRows_validateTimeZones_andEmitFlows() = runTest {
        val initialMeta = metadataRepository.observeMetadata().first()
        assertNotNull(initialMeta)
        assertEquals(SystemMetadataEntity.SINGLETON_ID, initialMeta!!.id)
        assertEquals("Asia/Tehran", initialMeta.schoolTimeZoneId)

        fakeNowMillis += 5_000L
        val updatedMeta = metadataRepository.updateActiveHolidayPackMetadata(
            packVersion = "1404-1406-v1.0.0",
            packSha256 = "a".repeat(64)
        )
        assertEquals("1404-1406-v1.0.0", updatedMeta.activeHolidayPackVersion)
        assertEquals(1, metadataRepository.getMetadataRowCount())

        // Invalid timezone must be strictly rejected
        assertThrowsIllegalArgument {
            metadataRepository.updateSchoolTimeZone("Invalid/Timezone")
        }

        val profileCreated = metadataRepository.saveStudentProfile(
            displayName = "سارا کریمی",
            gradeLevel = 11,
            educationStage = "متوسطه دوم",
            studyField = "علوم تجربی",
            academicYearJalali = 1404,
            dailyStudyTargetMinutes = 240
        )
        assertEquals(StudentProfileEntity.SINGLETON_ID, profileCreated.id)
        assertEquals("سارا کریمی", metadataRepository.observeStudentProfile().first()?.displayName)

        fakeNowMillis += 10_000L
        val profileUpdated = metadataRepository.saveStudentProfile(
            displayName = "سارا کریمی",
            gradeLevel = 12,
            educationStage = "متوسطه دوم",
            studyField = "علوم تجربی",
            academicYearJalali = 1405,
            dailyStudyTargetMinutes = 360
        )
        assertEquals(StudentProfileEntity.SINGLETON_ID, profileUpdated.id)
        assertEquals(profileCreated.createdAtUtcMillis, profileUpdated.createdAtUtcMillis)
        assertEquals(360, metadataRepository.observeStudentProfile().first()?.dailyStudyTargetMinutes)
    }

    @Test
    fun activeSubjectDuplicatePrevention_blocksDuplicateActiveTitles_andAllowsArchivedCoexistence() = runTest {
        val math = academicRepository.createSubject(
            title = "ریاضی گسسته",
            colorHex = "#1E88E5",
            importanceWeight = 5,
            difficultyLevel = 4
        )
        assertEquals(1, academicRepository.observeActiveSubjects().first().size)

        // Exact duplicate active subject rejected
        assertThrowsIllegalArgument {
            academicRepository.createSubject(
                title = "ریاضی گسسته",
                colorHex = "#43A047"
            )
        }

        // Normalized Arabic Yeh/Kaf + extra whitespace duplicate rejected
        assertThrowsIllegalArgument {
            academicRepository.createSubject(
                title = "  رياضي   گسسته ",
                colorHex = "#43A047"
            )
        }

        // Soft-archive the original subject -> creating a new active subject with same title succeeds
        assertTrue(academicRepository.archiveSubject(math.id))
        assertEquals(0, academicRepository.observeActiveSubjects().first().size)
        assertEquals(1, academicRepository.observeAllSubjects().first().size)

        val newMath = academicRepository.createSubject(
            title = "ریاضی گسسته",
            colorHex = "#00897B"
        )
        assertEquals(1, academicRepository.observeActiveSubjects().first().size)
        assertEquals(2, academicRepository.observeAllSubjects().first().size)

        // Unarchiving the archived duplicate while an active subject exists must be rejected
        assertThrowsIllegalArgument {
            academicRepository.unarchiveSubject(math.id)
        }

        // Archiving the second allows unarchiving the first
        assertTrue(academicRepository.archiveSubject(newMath.id))
        assertTrue(academicRepository.unarchiveSubject(math.id))
        val activeAfter = academicRepository.observeActiveSubjects().first()
        assertEquals(1, activeAfter.size)
        assertEquals(math.id, activeAfter.first().id)
    }

    @Test
    fun jalaliDateValidation_acceptsLeap14031230_andRejectsInvalid14041230AcrossAllAcademicTables() = runTest {
        val subject = academicRepository.createSubject(title = "زیست‌شناسی", colorHex = "#2E7D32")

        // Valid leap year date 1403/12/30 succeeds across all academic entities
        val leapSession = academicRepository.createClassSession(
            subjectId = subject.id,
            weekdayIndex = 5,
            startMinuteOfDay = 480,
            endMinuteOfDay = 540,
            isRecurringWeekly = false,
            specificDateJalali = 14031230
        )
        assertEquals(14031230, leapSession.specificDateJalali)

        val leapAssignment = academicRepository.createAssignment(
            subjectId = subject.id,
            title = "تکلیف پایان سال ۱۴۰۳",
            dueDateJalali = 14031230,
            priority = AssignmentPriority.HIGH
        )
        assertEquals(14031230, leapAssignment.dueDateJalali)

        val leapExam = academicRepository.createExam(
            subjectId = subject.id,
            title = "آزمون جامع ۱۴۰۳",
            examDateJalali = 14031230,
            examType = ExamType.FINAL
        )
        assertEquals(14031230, leapExam.examDateJalali)

        val leapStudySession = academicRepository.logStudySession(
            sessionDateJalali = 14031230,
            startedAtUtcMillis = fakeNowMillis,
            endedAtUtcMillis = fakeNowMillis + 3_600_000L,
            focusedMinutes = 55,
            subjectId = subject.id
        )
        assertEquals(14031230, leapStudySession.sessionDateJalali)

        // Invalid non-leap Esfand 30 (1404/12/30) and impossible dates rejected on insert AND update
        for (invalidDate in listOf(14041230, 14040232, 14041301, 14040010)) {
            assertThrowsIllegalArgument {
                academicRepository.createClassSession(
                    subjectId = subject.id,
                    weekdayIndex = 1,
                    startMinuteOfDay = 480,
                    endMinuteOfDay = 540,
                    isRecurringWeekly = false,
                    specificDateJalali = invalidDate
                )
            }
            assertThrowsIllegalArgument {
                academicRepository.createAssignment(
                    subjectId = subject.id,
                    title = "نامعتبر",
                    dueDateJalali = invalidDate
                )
            }
            assertThrowsIllegalArgument {
                academicRepository.updateAssignment(leapAssignment.copy(dueDateJalali = invalidDate))
            }
            assertThrowsIllegalArgument {
                academicRepository.createExam(
                    subjectId = subject.id,
                    title = "نامعتبر",
                    examDateJalali = invalidDate
                )
            }
            assertThrowsIllegalArgument {
                academicRepository.updateExam(leapExam.copy(examDateJalali = invalidDate))
            }
            assertThrowsIllegalArgument {
                academicRepository.logStudySession(
                    sessionDateJalali = invalidDate,
                    startedAtUtcMillis = fakeNowMillis,
                    endedAtUtcMillis = fakeNowMillis + 1_800_000L,
                    focusedMinutes = 30,
                    subjectId = subject.id
                )
            }
        }
    }

    @Test
    fun crudStatusFlowsAndPermanentSubjectDeletion_preserveHistorySnapshots() = runTest {
        val subject = academicRepository.createSubject(title = "ادبیات فارسی", colorHex = "#8E24AA")
        val assignment = academicRepository.createAssignment(
            subjectId = subject.id,
            title = "تحلیل شعر حافظ",
            dueDateJalali = 14040710,
            estimatedMinutes = 40
        )
        assertEquals("ادبیات فارسی", assignment.subjectNameSnapshot)
        assertEquals(1, academicRepository.observeAssignmentsByDate(14040710).first().size)

        fakeNowMillis += 3_000L
        assertTrue(
            academicRepository.updateAssignmentStatus(
                id = assignment.id,
                status = AssignmentStatus.COMPLETED,
                actualMinutes = 35
            )
        )
        val completed = academicRepository.getAssignmentById(assignment.id)!!
        assertEquals(AssignmentStatus.COMPLETED, completed.status)
        assertEquals(35, completed.actualMinutes)
        assertNotNull(completed.completedAtUtcMillis)
        assertEquals(1, academicRepository.observeAssignmentsByStatus(AssignmentStatus.COMPLETED).first().size)

        val exam = academicRepository.createExam(
            subjectId = subject.id,
            title = "آزمون قرابت معنایی",
            examDateJalali = 14040718
        )
        assertTrue(academicRepository.recordExamScore(exam.id, scoreObtained = 19.5, maxScore = 20.0))
        assertEquals(19.5, academicRepository.getExamById(exam.id)?.scoreObtained ?: 0.0, 0.001)

        val session = academicRepository.logStudySession(
            sessionDateJalali = 14040710,
            startedAtUtcMillis = fakeNowMillis,
            endedAtUtcMillis = fakeNowMillis + 2_100_000L,
            focusedMinutes = 35,
            subjectId = subject.id,
            assignmentId = assignment.id,
            selfFocusRating = 4
        )
        assertEquals("ادبیات فارسی", session.subjectNameSnapshot)

        // Permanently delete subject -> history stays fully readable via snapshots
        assertTrue(academicRepository.deleteSubjectPermanently(subject.id))
        assertNull(academicRepository.getSubjectById(subject.id))
        assertFalse(academicRepository.observeActiveSubjects().first().any { it.id == subject.id })

        val assignmentAfterDelete = academicRepository.getAssignmentById(assignment.id)!!
        assertNull(assignmentAfterDelete.subjectId)
        assertEquals("ادبیات فارسی", assignmentAfterDelete.subjectNameSnapshot)

        val examAfterDelete = academicRepository.getExamById(exam.id)!!
        assertNull(examAfterDelete.subjectId)
        assertEquals("ادبیات فارسی", examAfterDelete.subjectNameSnapshot)

        val sessionAfterDelete = academicRepository.getStudySessionById(session.id)!!
        assertNull(sessionAfterDelete.subjectId)
        assertEquals("ادبیات فارسی", sessionAfterDelete.subjectNameSnapshot)
    }

    private suspend fun assertThrowsIllegalArgument(block: suspend () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException, but operation succeeded")
        } catch (_: IllegalArgumentException) {
            // Expected
        }
    }
}
