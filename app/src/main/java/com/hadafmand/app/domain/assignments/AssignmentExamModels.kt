package com.hadafmand.app.domain.assignments

import com.hadafmand.app.data.local.entity.AssignmentEntity
import com.hadafmand.app.data.local.entity.AssignmentPriority
import com.hadafmand.app.data.local.entity.AssignmentStatus
import com.hadafmand.app.data.local.entity.AttachmentEntity
import com.hadafmand.app.data.local.entity.ExamEntity
import com.hadafmand.app.data.local.entity.ExamType
import com.hadafmand.app.data.local.entity.ReminderEntity
import com.hadafmand.app.data.local.entity.SubjectEntity

enum class AssignmentExamFilter {
    ALL,
    HOMEWORK,
    EXAMS,
    OVERDUE_ONLY,
    COMPLETED_ONLY
}

data class AssignmentViewItem(
    val entity: AssignmentEntity,
    val subject: SubjectEntity?,
    val daysRemaining: Int,
    val isOverdue: Boolean,
    val attachments: List<AttachmentEntity>,
    val activeReminders: List<ReminderEntity>
) {
    val displaySubjectTitle: String
        get() = subject?.title ?: entity.subjectNameSnapshot

    val displayColorHex: String
        get() = subject?.colorHex ?: DEFAULT_FALLBACK_COLOR_HEX

    companion object {
        const val DEFAULT_FALLBACK_COLOR_HEX = "#1E88E5"
    }
}

data class ExamViewItem(
    val entity: ExamEntity,
    val subject: SubjectEntity?,
    val daysRemaining: Int,
    val isPast: Boolean,
    val scorePercentage: Double?,
    val attachments: List<AttachmentEntity>,
    val activeReminders: List<ReminderEntity>
) {
    val displaySubjectTitle: String
        get() = subject?.title ?: entity.subjectNameSnapshot

    val displayColorHex: String
        get() = subject?.colorHex ?: AssignmentViewItem.DEFAULT_FALLBACK_COLOR_HEX
}

data class AssignmentInput(
    val subjectId: Long?,
    val subjectNameSnapshot: String? = null,
    val title: String,
    val description: String? = null,
    val dueDateJalali: Int,
    val dueMinuteOfDay: Int? = null,
    val priority: AssignmentPriority = AssignmentPriority.MEDIUM,
    val status: AssignmentStatus = AssignmentStatus.PENDING,
    val estimatedMinutes: Int? = null
)

data class ExamInput(
    val subjectId: Long?,
    val subjectNameSnapshot: String? = null,
    val title: String,
    val syllabusNotes: String? = null,
    val examDateJalali: Int,
    val startMinuteOfDay: Int? = null,
    val durationMinutes: Int? = null,
    val examType: ExamType = ExamType.CLASS_EXAM,
    val scoreObtained: Double? = null,
    val maxScore: Double? = null
)

// General editor contracts deliberately exclude completion, due/start time and grade fields.
data class AssignmentDetailsInput(
    val subjectId: Long?,
    val subjectNameSnapshot: String? = null,
    val title: String,
    val description: String? = null,
    val dueDateJalali: Int,
    val priority: AssignmentPriority = AssignmentPriority.MEDIUM,
    val estimatedMinutes: Int? = null
)

data class ExamDetailsInput(
    val subjectId: Long?,
    val subjectNameSnapshot: String? = null,
    val title: String,
    val syllabusNotes: String? = null,
    val examDateJalali: Int,
    val durationMinutes: Int? = null,
    val examType: ExamType = ExamType.CLASS_EXAM
)

data class AssignmentsAndExamsOverview(
    val todayJalaliInt: Int,
    val subjects: List<SubjectEntity>,
    val assignments: List<AssignmentViewItem>,
    val exams: List<ExamViewItem>,
    val overdueCount: Int,
    val dueTodayCount: Int,
    val upcomingExamsCount: Int
)
