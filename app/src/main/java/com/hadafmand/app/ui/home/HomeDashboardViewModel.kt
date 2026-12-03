package com.hadafmand.app.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.JalaliDate
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.holidays.HolidayPackLoadState
import com.hadafmand.app.core.holidays.OfficialHolidayPackManager
import com.hadafmand.app.data.local.entity.PlanItemStatus
import com.hadafmand.app.data.repository.MetadataRepository
import com.hadafmand.app.domain.analytics.StudyAnalyticsEngine
import com.hadafmand.app.domain.assignments.AssignmentViewItem
import com.hadafmand.app.domain.assignments.ExamViewItem
import com.hadafmand.app.domain.assignments.ManageAssignmentsAndExamsUseCase
import com.hadafmand.app.domain.calendar.ManageCalendarUseCase
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

data class HomeDashboardUiState(
    val studentName: String = "",
    val todayDisplayFa: String = "",
    val todayWeekdayFa: String = "",
    val isSchoolOffDay: Boolean = false,
    val dayStatusBannerFa: String? = null,
    val todayClassesCount: Int = 0,
    val nextClassLabelFa: String? = null,
    val overdueAssignmentsCount: Int = 0,
    val dueTodayAssignmentsCount: Int = 0,
    val upcomingExamsCount: Int = 0,
    val urgentAssignments: List<AssignmentViewItem> = emptyList(),
    val upcomingExams: List<ExamViewItem> = emptyList(),
    val todayFocusedMinutes: Int = 0,
    val dailyTargetMinutes: Int = 180,
    val streakDays: Int = 0,
    val activePlanTotalItems: Int = 0,
    val activePlanDoneItems: Int = 0,
    val holidayPackVersion: String? = null,
    val isReady: Boolean = false
)

class HomeDashboardViewModel(
    metadataRepository: MetadataRepository,
    manageCalendarUseCase: ManageCalendarUseCase,
    manageAssignmentsAndExamsUseCase: ManageAssignmentsAndExamsUseCase,
    studyAnalyticsEngine: StudyAnalyticsEngine,
    holidayPackManager: OfficialHolidayPackManager,
    calendarEngine: JalaliCalendarEngine,
    schoolClock: SchoolClock
) : ViewModel() {

    private val todayInt: Int = schoolClock.todayJalaliDateInt()

    val uiState: StateFlow<HomeDashboardUiState> = combine(
        metadataRepository.observeStudentProfile(),
        manageCalendarUseCase.observeDayDetail(todayInt),
        manageAssignmentsAndExamsUseCase.observeOverview(),
        studyAnalyticsEngine.observeAnalyticsSnapshot(),
        holidayPackManager.loadStateFlow
    ) { profile, dayDetail, overview, analytics, packLoadState ->
        val status = dayDetail.status
        val banner = when {
            status.isOfficialHoliday ->
                "تعطیل رسمی: ${status.officialHolidays.joinToString("، ") { it.titleFa }}"
            status.hasSchoolClosure ->
                "تعطیلی مدرسه: ${status.schoolClosures.joinToString("، ") { it.title }}"
            status.hasPersonalFreeDay ->
                "روز آزاد شخصی: ${status.personalFreeDays.joinToString("، ") { it.title }}"
            status.isFriday -> "جمعه — روز استراحت و مرور"
            else -> null
        }

        val firstClass = dayDetail.classes.firstOrNull()
        val nextClassLabel = firstClass?.let { (session, subject) ->
            val title = subject?.title ?: "کلاس درسی"
            val startH = session.startMinuteOfDay / 60
            val startM = session.startMinuteOfDay % 60
            val timeStr = JalaliDate.toPersianDigits("%02d:%02d".format(startH, startM))
            "$title — ساعت $timeStr"
        }

        val planItems = dayDetail.activeStudyPlan?.items.orEmpty()
        val packVersion = (packLoadState as? HolidayPackLoadState.Ready)?.pack?.packVersion

        HomeDashboardUiState(
            studentName = profile?.displayName.orEmpty(),
            todayDisplayFa = status.date.toPersianDisplayString(),
            todayWeekdayFa = status.weekday.persianName,
            isSchoolOffDay = status.isSchoolOffDay,
            dayStatusBannerFa = banner,
            todayClassesCount = dayDetail.classes.size,
            nextClassLabelFa = nextClassLabel,
            overdueAssignmentsCount = overview.overdueCount,
            dueTodayAssignmentsCount = overview.dueTodayCount,
            upcomingExamsCount = overview.upcomingExamsCount,
            urgentAssignments = overview.assignments
                .filter { it.entity.status != com.hadafmand.app.data.local.entity.AssignmentStatus.COMPLETED }
                .take(3),
            upcomingExams = overview.exams.filter { !it.isPast }.take(3),
            todayFocusedMinutes = analytics.todayFocusedMinutes,
            dailyTargetMinutes = analytics.dailyTargetMinutes,
            streakDays = analytics.streakDays,
            activePlanTotalItems = planItems.size,
            activePlanDoneItems = planItems.count { it.itemStatus == PlanItemStatus.DONE },
            holidayPackVersion = packVersion,
            isReady = true
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = HomeDashboardUiState(
            todayDisplayFa = calendarEngine.parseJalaliDateInt(todayInt).toPersianDisplayString()
        )
    )

    companion object {
        fun factory(
            metadataRepository: MetadataRepository,
            manageCalendarUseCase: ManageCalendarUseCase,
            manageAssignmentsAndExamsUseCase: ManageAssignmentsAndExamsUseCase,
            studyAnalyticsEngine: StudyAnalyticsEngine,
            holidayPackManager: OfficialHolidayPackManager,
            calendarEngine: JalaliCalendarEngine,
            schoolClock: SchoolClock
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return HomeDashboardViewModel(
                    metadataRepository = metadataRepository,
                    manageCalendarUseCase = manageCalendarUseCase,
                    manageAssignmentsAndExamsUseCase = manageAssignmentsAndExamsUseCase,
                    studyAnalyticsEngine = studyAnalyticsEngine,
                    holidayPackManager = holidayPackManager,
                    calendarEngine = calendarEngine,
                    schoolClock = schoolClock
                ) as T
            }
        }
    }
}
