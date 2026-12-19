package com.hadafmand.app.assignments

import com.hadafmand.app.RoomTestIoRule
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.db.HadafmandDatabaseIntegrity
import com.hadafmand.app.data.local.entity.AssignmentPriority
import com.hadafmand.app.data.local.entity.AssignmentStatus
import com.hadafmand.app.data.repository.AcademicRepository
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AssignmentsActualMinutesRegressionTest {
    @get:Rule
    val roomTestIoRule = RoomTestIoRule()

    private lateinit var db: HadafmandDatabase
    private lateinit var academicRepository: AcademicRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, HadafmandDatabase::class.java)
            .build()
        HadafmandDatabaseIntegrity.install(db.openHelper.writableDatabase)
        val engine = JalaliCalendarEngine()
        val clock = SchoolClock(calendarEngine = engine)
        academicRepository = AcademicRepository(
            database = db,
            subjectDao = db.subjectDao(),
            classSessionDao = db.classSessionDao(),
            assignmentDao = db.assignmentDao(),
            examDao = db.examDao(),
            studySessionDao = db.studySessionDao(),
            calendarEngine = engine,
            schoolClock = clock
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun updateAssignmentStatus_persistsActualMinutesAndStatus() = runBlocking {
        val created = academicRepository.createAssignment(
            subjectId = null,
            subjectNameSnapshot = "ریاضی",
            title = "تمرین فصل ۳",
            description = null,
            dueDateJalali = 14050920,
            priority = AssignmentPriority.HIGH,
            estimatedMinutes = 30
        )
        val ok = academicRepository.updateAssignmentStatus(
            id = created.id,
            status = AssignmentStatus.COMPLETED,
            actualMinutes = 45
        )
        assertTrue(ok)
        val loaded = academicRepository.getAssignmentById(created.id)
        assertEquals(AssignmentStatus.COMPLETED, loaded?.status)
        assertEquals(45, loaded?.actualMinutes)
    }
}
