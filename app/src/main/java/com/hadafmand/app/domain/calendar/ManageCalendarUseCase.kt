package com.hadafmand.app.domain.calendar

import com.hadafmand.app.core.calendar.IranWeekday
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.JalaliDate
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.holidays.CalendarDayOverlay
import com.hadafmand.app.core.holidays.CalendarHolidayLayer
import com.hadafmand.app.core.holidays.CalendarOverlayStore
import com.hadafmand.app.core.holidays.HolidayPackLoadState
import com.hadafmand.app.core.holidays.OfficialHolidayEntry
import com.hadafmand.app.core.holidays.OfficialHolidayPack
import com.hadafmand.app.core.holidays.OfficialHolidayPackManager
import com.hadafmand.app.data.local.dao.StudyPlanWithItems
import com.hadafmand.app.data.local.entity.AssignmentEntity
import com.hadafmand.app.data.local.entity.ClassSessionEntity
import com.hadafmand.app.data.local.entity.ExamEntity
import com.hadafmand.app.data.local.entity.StudySessionEntity
import com.hadafmand.app.data.local.entity.SubjectEntity
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.StudyPlanRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/**
 * Unified three-tier calendar status for a single Jalali day.
 *
 * Layer hierarchy (strictly non-destructive & isolated):
 * 1. [officialHolidays]: Read-only Layer 1 (`NATIONAL_OFFICIAL`) from [OfficialHolidayPackManager].
 * 2. [schoolClosures]: Layer 2 (`SCHOOL_CLOSURE`) emergency/school closures.
 * 3. [personalFreeDays]: Layer 3 (`PERSONAL_FREE_DAY`) personal rest/review days.
 */
data class ResolvedDayCalendarStatus(
    val date: JalaliDate,
    val jalaliDateInt: Int,
    val weekday: IranWeekday,
    val isToday: Boolean,
    val isFriday: Boolean,
    val officialHolidays: List<OfficialHolidayEntry>,
    val schoolClosures: List<CalendarDayOverlay>,
    val personalFreeDays: List<CalendarDayOverlay>,
    val classCount: Int,
    val assignmentCount: Int,
    val examCount: Int
) {
    val isOfficialHoliday: Boolean get() = officialHolidays.isNotEmpty()
    val hasSchoolClosure: Boolean get() = schoolClosures.isNotEmpty()
    val hasPersonalFreeDay: Boolean get() = personalFreeDays.isNotEmpty()
    val isSchoolOffDay: Boolean get() = isFriday || isOfficialHoliday || hasSchoolClosure
    val isFullRestOrFreeDay: Boolean get() = isSchoolOffDay || hasPersonalFreeDay
}

data class CalendarDayDetail(
    val status: ResolvedDayCalendarStatus,
    val classes: List<Pair<ClassSessionEntity, SubjectEntity?>>,
    val assignments: List<AssignmentEntity>,
    val exams: List<ExamEntity>,
    val activeStudyPlan: StudyPlanWithItems?,
    val studySessions: List<StudySessionEntity>
)

data class JalaliMonthGrid(
    val year: Int,
    val month: Int,
    val leadingEmptyCells: Int,
    val days: List<ResolvedDayCalendarStatus>,
    val activePackVersion: String?,
    val loadState: HolidayPackLoadState
)

/**
 * Domain coordinator unifying the Jalali calendar engine, 3-tier holiday/closure layers,
 * weekly/specific-date classes, assignments, exams, study plans, and study sessions.
 */
class ManageCalendarUseCase(
    private val calendarEngine: JalaliCalendarEngine,
    private val schoolClock: SchoolClock,
    private val holidayPackManager: OfficialHolidayPackManager,
    private val overlayStore: CalendarOverlayStore,
    private val academicRepository: AcademicRepository,
    private val studyPlanRepository: StudyPlanRepository
) {

    fun observeMonthGrid(year: Int, month: Int): Flow<JalaliMonthGrid> {
        val baseCalendarFlow = combine(
            holidayPackManager.loadStateFlow,
            overlayStore.observeAllOverlays(),
            academicRepository.observeAllClassSessions()
        ) { loadState, overlays, classes ->
            Triple(loadState, overlays, classes)
        }
        return combine(
            baseCalendarFlow,
            academicRepository.observeAllAssignments(),
            academicRepository.observeAllExams(),
            academicRepository.observeAllSubjects()
        ) { (loadState, overlays, classes), assignments, exams, subjects ->
            val pack: OfficialHolidayPack? = (loadState as? HolidayPackLoadState.Ready)?.pack
            val todayInt = schoolClock.todayJalaliDateInt()
            val daysInMonth = calendarEngine.daysInMonth(year, month)
            val firstDay = calendarEngine.createValidatedDate(year, month, 1)
            val leadingEmpty = calendarEngine.weekdayOf(firstDay).indexFromSaturday
            val archivedSubjectIds = subjects.filter { it.isArchived }.map { it.id }.toSet()
            val activeClasses = classes.filter { it.subjectId !in archivedSubjectIds }

            val dayStatuses = (1..daysInMonth).map { day ->
                val date = calendarEngine.createValidatedDate(year, month, day)
                val dateInt = date.toInt()
                val weekday = calendarEngine.weekdayOf(date)
                val official = pack?.holidaysOn(dateInt).orEmpty()
                val dayOverlays = overlays.filter { it.jalaliDateInt == dateInt }
                val closures = dayOverlays.filter { it.layer == CalendarHolidayLayer.SCHOOL_CLOSURE }
                val freeDays = dayOverlays.filter { it.layer == CalendarHolidayLayer.PERSONAL_FREE_DAY }

                val dayClassesCount = if (weekday.isStandardWeekend || official.isNotEmpty() || closures.isNotEmpty()) {
                    activeClasses.count { !it.isRecurringWeekly && it.specificDateJalali == dateInt }
                } else {
                    activeClasses.count {
                        (it.isRecurringWeekly && it.weekdayIndex == weekday.indexFromSaturday) ||
                            (!it.isRecurringWeekly && it.specificDateJalali == dateInt)
                    }
                }

                ResolvedDayCalendarStatus(
                    date = date,
                    jalaliDateInt = dateInt,
                    weekday = weekday,
                    isToday = dateInt == todayInt,
                    isFriday = weekday == IranWeekday.FRIDAY,
                    officialHolidays = official,
                    schoolClosures = closures,
                    personalFreeDays = freeDays,
                    classCount = dayClassesCount,
                    assignmentCount = assignments.count { it.dueDateJalali == dateInt },
                    examCount = exams.count { it.examDateJalali == dateInt }
                )
            }

            JalaliMonthGrid(
                year = year,
                month = month,
                leadingEmptyCells = leadingEmpty,
                days = dayStatuses,
                activePackVersion = pack?.packVersion,
                loadState = loadState
            )
        }
    }

    fun observeDayDetail(jalaliDateInt: Int): Flow<CalendarDayDetail> {
        val date = calendarEngine.parseJalaliDateInt(jalaliDateInt)
        val weekday = calendarEngine.weekdayOf(date)

        val coreFlow = combine(
            holidayPackManager.loadStateFlow,
            overlayStore.observeAllOverlays(),
            academicRepository.observeAllSubjects(),
            academicRepository.observeAllClassSessions()
        ) { loadState, overlays, subjects, classes ->
            Quad(loadState, overlays, subjects, classes)
        }
        val tasksFlow = combine(
            academicRepository.observeAssignmentsByDate(jalaliDateInt),
            academicRepository.observeExamsByDate(jalaliDateInt),
            studyPlanRepository.observeActivePlanForDate(jalaliDateInt),
            academicRepository.observeStudySessionsByDate(jalaliDateInt)
        ) { assignments, exams, plan, sessions ->
            Quad(assignments, exams, plan, sessions)
        }

        return combine(coreFlow, tasksFlow) { core, tasks ->
            val (loadState, overlays, subjects, classes) = core
            val (assignments, exams, plan, sessions) = tasks
            val pack = (loadState as? HolidayPackLoadState.Ready)?.pack
            val todayInt = schoolClock.todayJalaliDateInt()
            val subjectsById = subjects.associateBy { it.id }

            val official = pack?.holidaysOn(jalaliDateInt).orEmpty()
            val dayOverlays = overlays.filter { it.jalaliDateInt == jalaliDateInt }
            val closures = dayOverlays.filter { it.layer == CalendarHolidayLayer.SCHOOL_CLOSURE }
            val freeDays = dayOverlays.filter { it.layer == CalendarHolidayLayer.PERSONAL_FREE_DAY }

            val dayClasses = classes
                .filter { subjectsById[it.subjectId]?.isArchived != true }
                .filter { session ->
                    if (!session.isRecurringWeekly) {
                        session.specificDateJalali == jalaliDateInt
                    } else {
                        !weekday.isStandardWeekend &&
                            official.isEmpty() &&
                            closures.isEmpty() &&
                            session.weekdayIndex == weekday.indexFromSaturday
                    }
                }
                .sortedBy { it.startMinuteOfDay }
                .map { it to subjectsById[it.subjectId] }

            val status = ResolvedDayCalendarStatus(
                date = date,
                jalaliDateInt = jalaliDateInt,
                weekday = weekday,
                isToday = jalaliDateInt == todayInt,
                isFriday = weekday == IranWeekday.FRIDAY,
                officialHolidays = official,
                schoolClosures = closures,
                personalFreeDays = freeDays,
                classCount = dayClasses.size,
                assignmentCount = assignments.size,
                examCount = exams.size
            )

            CalendarDayDetail(
                status = status,
                classes = dayClasses,
                assignments = assignments,
                exams = exams,
                activeStudyPlan = plan,
                studySessions = sessions
            )
        }
    }

    suspend fun addSchoolClosure(jalaliDateInt: Int, title: String, notes: String? = null): CalendarDayOverlay =
        overlayStore.addOverlay(
            jalaliDateInt = jalaliDateInt,
            layer = CalendarHolidayLayer.SCHOOL_CLOSURE,
            title = title,
            notes = notes
        )

    suspend fun addPersonalFreeDay(jalaliDateInt: Int, title: String, notes: String? = null): CalendarDayOverlay =
        overlayStore.addOverlay(
            jalaliDateInt = jalaliDateInt,
            layer = CalendarHolidayLayer.PERSONAL_FREE_DAY,
            title = title,
            notes = notes
        )

    suspend fun removeOverlay(id: String): Boolean = overlayStore.removeOverlay(id)

    suspend fun removeOverlayIfUnchanged(expected: CalendarDayOverlay): Boolean =
        overlayStore.removeOverlayIfUnchanged(expected)

    fun weekDaysContaining(jalaliDateInt: Int): List<JalaliDate> {
        val target = calendarEngine.parseJalaliDateInt(jalaliDateInt)
        val weekdayIdx = calendarEngine.weekdayOf(target).indexFromSaturday
        val saturday = calendarEngine.plusDays(target, -weekdayIdx)
        return (0..6).map { offset -> calendarEngine.plusDays(saturday, offset) }
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}
