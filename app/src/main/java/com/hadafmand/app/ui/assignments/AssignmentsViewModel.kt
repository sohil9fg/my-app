package com.hadafmand.app.ui.assignments

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.storage.AttachmentStorageManager
import com.hadafmand.app.core.work.ReminderScheduler
import com.hadafmand.app.data.local.entity.AssignmentPriority
import com.hadafmand.app.data.local.entity.AssignmentStatus
import com.hadafmand.app.data.local.entity.ExamType
import com.hadafmand.app.data.local.entity.SubjectEntity
import com.hadafmand.app.domain.assignments.AssignmentExamFilter
import com.hadafmand.app.domain.assignments.AssignmentInput
import com.hadafmand.app.domain.assignments.AssignmentDetailsInput
import com.hadafmand.app.domain.assignments.ExamDetailsInput
import com.hadafmand.app.domain.assignments.AssignmentViewItem
import com.hadafmand.app.domain.assignments.ExamInput
import com.hadafmand.app.domain.assignments.ExamViewItem
import com.hadafmand.app.domain.assignments.ManageAssignmentsAndExamsUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class AssignmentsUiState(
    val todayJalaliInt: Int = 14040701,
    val selectedFilter: AssignmentExamFilter = AssignmentExamFilter.ALL,
    val searchQuery: String = "",
    val subjects: List<SubjectEntity> = emptyList(),
    val filteredAssignments: List<AssignmentViewItem> = emptyList(),
    val filteredExams: List<ExamViewItem> = emptyList(),
    val overdueCount: Int = 0,
    val dueTodayCount: Int = 0,
    val upcomingExamsCount: Int = 0,
    val isBusy: Boolean = false,
    val statusMessageFa: String? = null,
    val errorMessageFa: String? = null
)

class AssignmentsViewModel(
    private val useCase: ManageAssignmentsAndExamsUseCase,
    private val attachmentStorageManager: AttachmentStorageManager,
    private val reminderScheduler: ReminderScheduler,
    private val calendarEngine: JalaliCalendarEngine,
    private val schoolClock: SchoolClock
) : ViewModel() {

    private val selectedFilterFlow = MutableStateFlow(AssignmentExamFilter.ALL)
    private val searchQueryFlow = MutableStateFlow("")
    private val isBusyFlow = MutableStateFlow(false)
    private val statusMessageFlow = MutableStateFlow<String?>(null)
    private val errorMessageFlow = MutableStateFlow<String?>(null)

    private val feedbackFlow = combine(
        isBusyFlow,
        statusMessageFlow,
        errorMessageFlow
    ) { busy, status, err -> Triple(busy, status, err) }

    val uiState: StateFlow<AssignmentsUiState> = combine(
        useCase.observeOverview(),
        selectedFilterFlow,
        searchQueryFlow,
        feedbackFlow
    ) { overview, filter, query, (busy, statusMsg, errMsg) ->
        val q = query.trim().lowercase()
        val assignmentsMatchingSearch = if (q.isEmpty()) {
            overview.assignments
        } else {
            overview.assignments.filter {
                it.entity.title.lowercase().contains(q) ||
                    it.displaySubjectTitle.lowercase().contains(q) ||
                    it.entity.description.orEmpty().lowercase().contains(q)
            }
        }
        val examsMatchingSearch = if (q.isEmpty()) {
            overview.exams
        } else {
            overview.exams.filter {
                it.entity.title.lowercase().contains(q) ||
                    it.displaySubjectTitle.lowercase().contains(q) ||
                    it.entity.syllabusNotes.orEmpty().lowercase().contains(q)
            }
        }

        val finalAssignments = when (filter) {
            AssignmentExamFilter.ALL, AssignmentExamFilter.HOMEWORK -> assignmentsMatchingSearch
            AssignmentExamFilter.EXAMS -> emptyList()
            AssignmentExamFilter.OVERDUE_ONLY -> assignmentsMatchingSearch.filter { it.isOverdue }
            AssignmentExamFilter.COMPLETED_ONLY -> assignmentsMatchingSearch.filter {
                it.entity.status == AssignmentStatus.COMPLETED
            }
        }

        val finalExams = when (filter) {
            AssignmentExamFilter.ALL, AssignmentExamFilter.EXAMS -> examsMatchingSearch
            AssignmentExamFilter.HOMEWORK,
            AssignmentExamFilter.OVERDUE_ONLY,
            AssignmentExamFilter.COMPLETED_ONLY -> emptyList()
        }

        AssignmentsUiState(
            todayJalaliInt = overview.todayJalaliInt,
            selectedFilter = filter,
            searchQuery = query,
            subjects = overview.subjects,
            filteredAssignments = finalAssignments,
            filteredExams = finalExams,
            overdueCount = overview.overdueCount,
            dueTodayCount = overview.dueTodayCount,
            upcomingExamsCount = overview.upcomingExamsCount,
            isBusy = busy,
            statusMessageFa = statusMsg,
            errorMessageFa = errMsg
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = AssignmentsUiState(todayJalaliInt = schoolClock.todayJalaliDateInt())
    )

    fun selectFilter(filter: AssignmentExamFilter) {
        selectedFilterFlow.value = filter
    }

    fun updateSearchQuery(query: String) {
        searchQueryFlow.value = query
    }

    fun dismissMessages() {
        statusMessageFlow.value = null
        errorMessageFlow.value = null
    }

    fun saveAssignment(
        editingId: Long?,
        subjectId: Long?,
        subjectNameSnapshot: String?,
        title: String,
        description: String?,
        dueDateInput: String,
        priority: AssignmentPriority,
        estimatedMinutes: Int?
    ) {
        runAction(
            successMessage = if (editingId == null) "تکلیف جدید ثبت شد." else "تکلیف به‌روزرسانی شد."
        ) {
            val dueDateInt = parseJalaliInput(dueDateInput)
            val input = AssignmentInput(
                subjectId = subjectId,
                subjectNameSnapshot = subjectNameSnapshot,
                title = title,
                description = description?.trim()?.takeIf { it.isNotEmpty() },
                dueDateJalali = dueDateInt,
                priority = priority,
                estimatedMinutes = estimatedMinutes
            )
            if (editingId == null) {
                useCase.createAssignment(input)
            } else {
                useCase.updateAssignmentDetails(editingId, AssignmentDetailsInput(
                    subjectId = subjectId,
                    subjectNameSnapshot = subjectNameSnapshot,
                    title = title,
                    description = input.description,
                    dueDateJalali = dueDateInt,
                    priority = priority,
                    estimatedMinutes = estimatedMinutes
                ))
            }
        }
    }

    fun toggleAssignmentCompleted(item: AssignmentViewItem) {
        val nextStatus = if (item.entity.status == AssignmentStatus.COMPLETED) {
            AssignmentStatus.PENDING
        } else {
            AssignmentStatus.COMPLETED
        }
        runAction(
            successMessage = if (nextStatus == AssignmentStatus.COMPLETED) {
                "تکلیف «${item.entity.title}» انجام شد."
            } else {
                "تکلیف به حالت در انتظار بازگشت."
            }
        ) {
            useCase.updateAssignmentStatus(item.entity.id, nextStatus)
        }
    }

    fun recordAssignmentActualMinutes(
        assignmentId: Long,
        status: AssignmentStatus,
        actualMinutes: Int?
    ) {
        runAction(
            successMessage = if (actualMinutes != null) {
                "زمان واقعی مطالعه ($actualMinutes دقیقه) ثبت شد."
            } else {
                "وضعیت تکلیف به‌روزرسانی شد."
            }
        ) {
            useCase.updateAssignmentStatus(
                assignmentId = assignmentId,
                newStatus = status,
                actualMinutes = actualMinutes
            )
        }
    }

    fun deleteAssignment(assignmentId: Long) {
        runAction(successMessage = "تکلیف حذف شد.") {
            useCase.deleteAssignment(assignmentId)
        }
    }

    fun saveExam(
        editingId: Long?,
        subjectId: Long?,
        subjectNameSnapshot: String?,
        title: String,
        syllabusNotes: String?,
        examDateInput: String,
        examType: ExamType,
        durationMinutes: Int?
    ) {
        runAction(
            successMessage = if (editingId == null) "امتحان جدید ثبت شد." else "اطلاعات امتحان به‌روزرسانی شد."
        ) {
            val examDateInt = parseJalaliInput(examDateInput)
            val input = ExamInput(
                subjectId = subjectId,
                subjectNameSnapshot = subjectNameSnapshot,
                title = title,
                syllabusNotes = syllabusNotes?.trim()?.takeIf { it.isNotEmpty() },
                examDateJalali = examDateInt,
                durationMinutes = durationMinutes,
                examType = examType
            )
            if (editingId == null) {
                useCase.createExam(input)
            } else {
                useCase.updateExamDetails(editingId, ExamDetailsInput(
                    subjectId = subjectId,
                    subjectNameSnapshot = subjectNameSnapshot,
                    title = title,
                    syllabusNotes = input.syllabusNotes,
                    examDateJalali = examDateInt,
                    durationMinutes = durationMinutes,
                    examType = examType
                ))
            }
        }
    }

    fun recordExamScore(examId: Long, scoreObtained: Double, maxScore: Double) {
        runAction(successMessage = "نمره امتحان ثبت شد.") {
            useCase.recordExamScore(examId, scoreObtained, maxScore)
        }
    }

    fun clearExamScore(examId: Long) {
        runAction(successMessage = "نمره امتحان پاک شد.") {
            useCase.clearExamScore(examId)
        }
    }

    fun deleteExam(examId: Long) {
        runAction(successMessage = "امتحان حذف شد.") {
            useCase.deleteExam(examId)
        }
    }

    fun attachFileFromUri(
        context: Context,
        uri: Uri,
        assignmentId: Long? = null,
        examId: Long? = null
    ) {
        runAction(successMessage = "پیوست با موفقیت اعتبارسنجی و ذخیره شد.") {
            attachmentStorageManager.importFromUri(
                context = context,
                uri = uri,
                assignmentId = assignmentId,
                examId = examId
            )
        }
    }

    fun deleteAttachment(attachmentId: Long) {
        runAction(successMessage = "پیوست حذف شد.") {
            attachmentStorageManager.deleteOwnedAttachment(attachmentId)
        }
    }

    fun scheduleReminder(
        title: String,
        triggerDateJalali: Int,
        delayMinutesFromNow: Long,
        assignmentId: Long? = null,
        examId: Long? = null
    ) {
        runAction(successMessage = "یادآور آفلاین در WorkManager ثبت شد.") {
            val triggerUtc = schoolClock.currentEpochUtcMillis() + (delayMinutesFromNow.coerceAtLeast(1L) * 60_000L)
            reminderScheduler.scheduleReminder(
                title = title,
                triggerDateJalali = triggerDateJalali,
                triggerAtUtcMillis = triggerUtc,
                assignmentId = assignmentId,
                examId = examId
            )
        }
    }

    fun cancelReminder(reminderId: Long) {
        runAction(successMessage = "یادآور لغو شد.") {
            reminderScheduler.cancelReminder(reminderId)
        }
    }

    private fun parseJalaliInput(raw: String): Int {
        val cleaned = raw.trim()
            .replace('۰', '0').replace('۱', '1').replace('۲', '2').replace('۳', '3').replace('۴', '4')
            .replace('۵', '5').replace('۶', '6').replace('۷', '7').replace('۸', '8').replace('۹', '9')
            .replace('-', '/')
        val parts = cleaned.split('/').filter { it.isNotBlank() }
        require(parts.size == 3) { "فرمت تاریخ شمسی باید مانند 1404/07/15 باشد." }
        val y = parts[0].toIntOrNull() ?: throw IllegalArgumentException("سال شمسی نامعتبر است.")
        val m = parts[1].toIntOrNull() ?: throw IllegalArgumentException("ماه شمسی نامعتبر است.")
        val d = parts[2].toIntOrNull() ?: throw IllegalArgumentException("روز شمسی نامعتبر است.")
        return calendarEngine.createValidatedDate(y, m, d).toInt()
    }

    private fun runAction(successMessage: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            isBusyFlow.value = true
            errorMessageFlow.value = null
            statusMessageFlow.value = null
            try {
                block()
                statusMessageFlow.value = successMessage
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                errorMessageFlow.value = t.message ?: "خطا در انجام عملیات."
            } finally {
                isBusyFlow.value = false
            }
        }
    }

    companion object {
        fun factory(
            useCase: ManageAssignmentsAndExamsUseCase,
            attachmentStorageManager: AttachmentStorageManager,
            reminderScheduler: ReminderScheduler,
            calendarEngine: JalaliCalendarEngine,
            schoolClock: SchoolClock
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return AssignmentsViewModel(
                    useCase = useCase,
                    attachmentStorageManager = attachmentStorageManager,
                    reminderScheduler = reminderScheduler,
                    calendarEngine = calendarEngine,
                    schoolClock = schoolClock
                ) as T
            }
        }
    }
}
