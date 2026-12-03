package com.hadafmand.app.ui.schedule

import com.hadafmand.app.core.calendar.IranWeekday
import com.hadafmand.app.core.calendar.JalaliDate
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.data.local.entity.SubjectEntity
import com.hadafmand.app.domain.schedule.ClassSessionConflictPair
import com.hadafmand.app.domain.schedule.TimetableImageState
import com.hadafmand.app.domain.schedule.WeeklyScheduleDay
import com.hadafmand.app.domain.schedule.WeeklyScheduleSessionItem

enum class WeeklyScheduleViewMode {
    DAILY,
    WEEKLY
}

enum class ClassSessionEditorMode {
    CLOSED,
    CREATE,
    EDIT
}

enum class ClassSessionFormMode {
    RECURRING_WEEKLY,
    SPECIFIC_DATE
}

sealed interface WeeklyScheduleLoadStatus {
    data object Loading : WeeklyScheduleLoadStatus
    data object EmptyNoSubjects : WeeklyScheduleLoadStatus
    data object EmptyNoSessions : WeeklyScheduleLoadStatus
    data object Content : WeeklyScheduleLoadStatus
    data class Error(val message: String) : WeeklyScheduleLoadStatus
}

data class ClassSessionEditorForm(
    val subjectId: Long? = null,
    val scheduleMode: ClassSessionFormMode = ClassSessionFormMode.RECURRING_WEEKLY,
    val weekday: IranWeekday = IranWeekday.SATURDAY,
    val specificDateText: String = "",
    val startTimeText: String = WeeklyScheduleValidation.formatMinuteOfDayAscii(
        WeeklyScheduleValidation.DEFAULT_START_MINUTE_OF_DAY
    ),
    val endTimeText: String = WeeklyScheduleValidation.formatMinuteOfDayAscii(
        WeeklyScheduleValidation.DEFAULT_END_MINUTE_OF_DAY
    ),
    val locationText: String = ""
)

data class ClassSessionFieldErrors(
    val subjectError: String? = null,
    val dateError: String? = null,
    val startTimeError: String? = null,
    val endTimeError: String? = null,
    val timeRangeError: String? = null,
    val locationError: String? = null,
    val conflictError: String? = null
) {
    val hasAnyError: Boolean
        get() = subjectError != null ||
            dateError != null ||
            startTimeError != null ||
            endTimeError != null ||
            timeRangeError != null ||
            locationError != null ||
            conflictError != null
}

/**
 * Immutable UI state for Weekly Class Schedule management (Phase 3 Sub-phase E Step 3).
 *
 * Strictly free of Android `Context`, `Uri`, `Activity`, and Room DAO references.
 */
data class WeeklyScheduleUiState(
    val status: WeeklyScheduleLoadStatus = WeeklyScheduleLoadStatus.Loading,
    val viewMode: WeeklyScheduleViewMode = WeeklyScheduleViewMode.DAILY,
    val schoolTimeZoneId: String = SchoolClock.DEFAULT_SCHOOL_TIMEZONE_ID,
    val todayJalaliDate: JalaliDate? = null,
    val todayWeekday: IranWeekday = IranWeekday.SATURDAY,
    val displayedWeekStartSaturday: JalaliDate? = null,
    val weekRangeLabel: String = "",
    val isViewingCurrentWeek: Boolean = true,
    val selectedWeekday: IranWeekday = IranWeekday.SATURDAY,
    val weekDays: List<WeeklyScheduleDay> = emptyList(),
    val activeSubjects: List<SubjectEntity> = emptyList(),
    val activeConflicts: List<ClassSessionConflictPair> = emptyList(),
    val conflictingSessionIds: Set<Long> = emptySet(),
    val editorMode: ClassSessionEditorMode = ClassSessionEditorMode.CLOSED,
    val editingSessionId: Long? = null,
    val editorForm: ClassSessionEditorForm = ClassSessionEditorForm(),
    val editorErrors: ClassSessionFieldErrors = ClassSessionFieldErrors(),
    val editorSpecificDateWeekdayLabel: String? = null,
    val pendingDeleteSession: WeeklyScheduleSessionItem? = null,
    val timetableImageState: TimetableImageState = TimetableImageState.NoImage,
    val isTimetableImageLoading: Boolean = true,
    val pendingImagePreviewUriString: String? = null,
    val pendingRemoveImageConfirmation: Boolean = false,
    val imageDecodeErrorFileKey: String? = null,
    val isSubmitting: Boolean = false,
    val isImageMutating: Boolean = false,
    val successMessage: String? = null,
    val errorMessage: String? = null,
    val canRetryLoad: Boolean = false
) {
    val isEditorOpen: Boolean
        get() = editorMode != ClassSessionEditorMode.CLOSED

    val selectedDay: WeeklyScheduleDay?
        get() = weekDays.firstOrNull { it.weekday == selectedWeekday }

    val hasActiveConflicts: Boolean
        get() = activeConflicts.isNotEmpty()

    val hasActiveSubjects: Boolean
        get() = activeSubjects.isNotEmpty()
}
