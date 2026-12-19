package com.hadafmand.app.domain.assignments

import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.JalaliDateIntValidator
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.storage.AuditActorSource
import com.hadafmand.app.core.storage.OperationAuditStore
import com.hadafmand.app.data.local.entity.AssignmentEntity
import com.hadafmand.app.data.local.entity.AssignmentStatus
import com.hadafmand.app.data.local.entity.AttachmentLifecycleState
import com.hadafmand.app.data.local.entity.ExamEntity
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.AttachmentRepository
import com.hadafmand.app.data.repository.ReminderRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/**
 * Pure-Kotlin domain use case managing student Assignments & Exams:
 * - Full CRUD with Jalali validation & subject snapshot preservation
 * - Status transitions (PENDING / IN_PROGRESS / COMPLETED / MISSED)
 * - Exam score recording & clearing
 * - Exact JDN-based countdown & overdue calculation using [SchoolClock]
 * - Reactive joining of attachments and reminders
 * - Audit logging via optional [OperationAuditStore]
 */
class ManageAssignmentsAndExamsUseCase(
    private val academicRepository: AcademicRepository,
    private val attachmentRepository: AttachmentRepository,
    private val reminderRepository: ReminderRepository,
    private val calendarEngine: JalaliCalendarEngine,
    private val schoolClock: SchoolClock,
    private val auditStore: OperationAuditStore? = null,
    private val onOwnerRemindersCancelled: (suspend (assignmentId: Long?, examId: Long?) -> Unit)? = null
) {

    fun observeOverview(): Flow<AssignmentsAndExamsOverview> = combine(
        academicRepository.observeAllSubjects(),
        academicRepository.observeAllAssignments(),
        academicRepository.observeAllExams(),
        attachmentRepository.observeAllAttachments(),
        reminderRepository.observeAllReminders()
    ) { subjects, assignments, exams, attachments, reminders ->
        val today = schoolClock.todayJalaliDate()
        val todayInt = today.toInt()
        val subjectsById = subjects.associateBy { it.id }

        val activeAttachments = attachments.filter {
            it.lifecycleState != AttachmentLifecycleState.PENDING_DELETE
        }
        val activeReminders = reminders.filter {
            it.isEnabled && !it.pendingWorkCancel && !it.isDelivered
        }

        val assignmentItems = assignments.map { entity ->
            val dueDate = calendarEngine.parseJalaliDateInt(entity.dueDateJalali)
            val daysRemaining = calendarEngine.daysBetween(today, dueDate)
            val isOverdue = entity.status != AssignmentStatus.COMPLETED && daysRemaining < 0
            AssignmentViewItem(
                entity = entity,
                subject = entity.subjectId?.let { subjectsById[it] },
                daysRemaining = daysRemaining,
                isOverdue = isOverdue,
                attachments = activeAttachments.filter { it.assignmentId == entity.id },
                activeReminders = activeReminders.filter { it.assignmentId == entity.id }
            )
        }.sortedWith(
            compareBy<AssignmentViewItem> { it.entity.status == AssignmentStatus.COMPLETED }
                .thenBy { !it.isOverdue }
                .thenBy { it.entity.dueDateJalali }
                .thenByDescending { it.entity.priority.ordinal }
                .thenBy { it.entity.id }
        )

        val examItems = exams.map { entity ->
            val examDate = calendarEngine.parseJalaliDateInt(entity.examDateJalali)
            val daysRemaining = calendarEngine.daysBetween(today, examDate)
            val scorePct = if (entity.scoreObtained != null && entity.maxScore != null && entity.maxScore > 0.0) {
                (entity.scoreObtained / entity.maxScore) * 100.0
            } else {
                null
            }
            ExamViewItem(
                entity = entity,
                subject = entity.subjectId?.let { subjectsById[it] },
                daysRemaining = daysRemaining,
                isPast = daysRemaining < 0,
                scorePercentage = scorePct,
                attachments = activeAttachments.filter { it.examId == entity.id },
                activeReminders = activeReminders.filter { it.examId == entity.id }
            )
        }.sortedWith(
            compareBy<ExamViewItem> { it.isPast }
                .thenBy { it.entity.examDateJalali }
                .thenBy { it.entity.startMinuteOfDay ?: Int.MAX_VALUE }
                .thenBy { it.entity.id }
        )

        AssignmentsAndExamsOverview(
            todayJalaliInt = todayInt,
            subjects = subjects.filter { !it.isArchived },
            assignments = assignmentItems,
            exams = examItems,
            overdueCount = assignmentItems.count { it.isOverdue },
            dueTodayCount = assignmentItems.count {
                it.entity.status != AssignmentStatus.COMPLETED && it.daysRemaining == 0
            },
            upcomingExamsCount = examItems.count { !it.isPast }
        )
    }

    suspend fun createAssignment(
        input: AssignmentInput,
        actorSource: AuditActorSource = AuditActorSource.USER_UI
    ): AssignmentEntity {
        val cleanedTitle = input.title.trim()
        require(cleanedTitle.isNotEmpty()) { "عنوان تکلیف نمی‌تواند خالی باشد." }
        JalaliDateIntValidator.requireValid(input.dueDateJalali, calendarEngine)
        val created = academicRepository.createAssignment(
            subjectId = input.subjectId,
            title = cleanedTitle,
            dueDateJalali = input.dueDateJalali,
            subjectNameSnapshot = input.subjectNameSnapshot,
            description = input.description,
            dueMinuteOfDay = input.dueMinuteOfDay,
            priority = input.priority,
            status = input.status,
            estimatedMinutes = input.estimatedMinutes
        )
        auditStore?.record(
            operationType = "CREATE_ASSIGNMENT",
            entityType = "ASSIGNMENT",
            entityId = created.id,
            summaryFa = "ثبت تکلیف «${created.title}» (${created.subjectNameSnapshot})",
            beforeStateJson = null,
            afterStateJson = serializeAssignment(created),
            actorSource = actorSource
        )
        return created
    }

    suspend fun updateAssignmentDetails(
        existingId: Long,
        input: AssignmentDetailsInput,
        actorSource: AuditActorSource = AuditActorSource.USER_UI
    ): AssignmentEntity {
        require(input.title.trim().isNotEmpty()) { "عنوان تکلیف نمی‌تواند خالی باشد." }
        JalaliDateIntValidator.requireValid(input.dueDateJalali, calendarEngine)
        val (before, after) = academicRepository.editAssignmentDetails(
            existingId, input.subjectId, input.subjectNameSnapshot, input.title,
            input.description, input.dueDateJalali, input.priority, input.estimatedMinutes
        )
        auditStore?.record(
            operationType = "UPDATE_ASSIGNMENT", entityType = "ASSIGNMENT", entityId = after.id,
            summaryFa = "ویرایش تکلیف «${after.title}»", beforeStateJson = serializeAssignment(before),
            afterStateJson = serializeAssignment(after), actorSource = actorSource
        )
        return after
    }

    suspend fun updateAssignment(
        existingId: Long,
        input: AssignmentInput,
        actorSource: AuditActorSource = AuditActorSource.USER_UI
    ): AssignmentEntity {
        val existing = academicRepository.getAssignmentById(existingId)
            ?: throw IllegalArgumentException("تکلیف با شناسه $existingId یافت نشد.")
        val cleanedTitle = input.title.trim()
        require(cleanedTitle.isNotEmpty()) { "عنوان تکلیف نمی‌تواند خالی باشد." }
        JalaliDateIntValidator.requireValid(input.dueDateJalali, calendarEngine)

        val updated = academicRepository.updateAssignment(
            existing.copy(
                subjectId = input.subjectId,
                subjectNameSnapshot = input.subjectNameSnapshot?.trim()?.takeIf { it.isNotEmpty() }
                    ?: existing.subjectNameSnapshot,
                title = cleanedTitle,
                description = input.description,
                dueDateJalali = input.dueDateJalali,
                dueMinuteOfDay = input.dueMinuteOfDay,
                priority = input.priority,
                status = input.status,
                estimatedMinutes = input.estimatedMinutes
            )
        )
        if (updated.status == AssignmentStatus.COMPLETED) {
            onOwnerRemindersCancelled?.invoke(updated.id, null)
        }
        auditStore?.record(
            operationType = "UPDATE_ASSIGNMENT",
            entityType = "ASSIGNMENT",
            entityId = updated.id,
            summaryFa = "ویرایش تکلیف «${updated.title}»",
            beforeStateJson = serializeAssignment(existing),
            afterStateJson = serializeAssignment(updated),
            actorSource = actorSource
        )
        return updated
    }

    suspend fun updateAssignmentStatus(
        assignmentId: Long,
        newStatus: AssignmentStatus,
        actualMinutes: Int? = null,
        actorSource: AuditActorSource = AuditActorSource.USER_UI
    ): Boolean {
        val existing = academicRepository.getAssignmentById(assignmentId) ?: return false
        val updated = academicRepository.updateAssignmentStatus(
            id = assignmentId,
            status = newStatus,
            actualMinutes = actualMinutes
        )
        if (updated) {
            if (newStatus == AssignmentStatus.COMPLETED) {
                onOwnerRemindersCancelled?.invoke(assignmentId, null)
            }
            val after = academicRepository.getAssignmentById(assignmentId)
            auditStore?.record(
                operationType = "UPDATE_ASSIGNMENT_STATUS",
                entityType = "ASSIGNMENT",
                entityId = assignmentId,
                summaryFa = "تغییر وضعیت تکلیف «${existing.title}» به ${newStatus.name}",
                beforeStateJson = serializeAssignment(existing),
                afterStateJson = after?.let(::serializeAssignment),
                actorSource = actorSource
            )
        }
        return updated
    }

    suspend fun deleteAssignment(
        assignmentId: Long,
        actorSource: AuditActorSource = AuditActorSource.USER_UI
    ): Boolean {
        val existing = academicRepository.getAssignmentById(assignmentId) ?: return false
        val deleted = academicRepository.deleteAssignment(assignmentId)
        if (deleted) {
            onOwnerRemindersCancelled?.invoke(assignmentId, null)
            auditStore?.record(
                operationType = "DELETE_ASSIGNMENT",
                entityType = "ASSIGNMENT",
                entityId = assignmentId,
                summaryFa = "حذف تکلیف «${existing.title}»",
                beforeStateJson = serializeAssignment(existing),
                afterStateJson = null,
                actorSource = actorSource
            )
        }
        return deleted
    }

    suspend fun createExam(
        input: ExamInput,
        actorSource: AuditActorSource = AuditActorSource.USER_UI
    ): ExamEntity {
        val cleanedTitle = input.title.trim()
        require(cleanedTitle.isNotEmpty()) { "عنوان امتحان نمی‌تواند خالی باشد." }
        JalaliDateIntValidator.requireValid(input.examDateJalali, calendarEngine)
        val created = academicRepository.createExam(
            subjectId = input.subjectId,
            title = cleanedTitle,
            examDateJalali = input.examDateJalali,
            subjectNameSnapshot = input.subjectNameSnapshot,
            syllabusNotes = input.syllabusNotes,
            startMinuteOfDay = input.startMinuteOfDay,
            durationMinutes = input.durationMinutes,
            examType = input.examType,
            scoreObtained = input.scoreObtained,
            maxScore = input.maxScore
        )
        auditStore?.record(
            operationType = "CREATE_EXAM",
            entityType = "EXAM",
            entityId = created.id,
            summaryFa = "ثبت امتحان «${created.title}» (${created.subjectNameSnapshot})",
            beforeStateJson = null,
            afterStateJson = serializeExam(created),
            actorSource = actorSource
        )
        return created
    }

    suspend fun updateExamDetails(
        existingId: Long,
        input: ExamDetailsInput,
        actorSource: AuditActorSource = AuditActorSource.USER_UI
    ): ExamEntity {
        require(input.title.trim().isNotEmpty()) { "عنوان امتحان نمی‌تواند خالی باشد." }
        JalaliDateIntValidator.requireValid(input.examDateJalali, calendarEngine)
        val (before, after) = academicRepository.editExamDetails(
            existingId, input.subjectId, input.subjectNameSnapshot, input.title,
            input.syllabusNotes, input.examDateJalali, input.durationMinutes, input.examType
        )
        auditStore?.record(
            operationType = "UPDATE_EXAM", entityType = "EXAM", entityId = after.id,
            summaryFa = "ویرایش امتحان «${after.title}»", beforeStateJson = serializeExam(before),
            afterStateJson = serializeExam(after), actorSource = actorSource
        )
        return after
    }

    suspend fun updateExam(
        existingId: Long,
        input: ExamInput,
        actorSource: AuditActorSource = AuditActorSource.USER_UI
    ): ExamEntity {
        val existing = academicRepository.getExamById(existingId)
            ?: throw IllegalArgumentException("امتحان با شناسه $existingId یافت نشد.")
        val cleanedTitle = input.title.trim()
        require(cleanedTitle.isNotEmpty()) { "عنوان امتحان نمی‌تواند خالی باشد." }
        JalaliDateIntValidator.requireValid(input.examDateJalali, calendarEngine)

        val updated = academicRepository.updateExam(
            existing.copy(
                subjectId = input.subjectId,
                subjectNameSnapshot = input.subjectNameSnapshot?.trim()?.takeIf { it.isNotEmpty() }
                    ?: existing.subjectNameSnapshot,
                title = cleanedTitle,
                syllabusNotes = input.syllabusNotes,
                examDateJalali = input.examDateJalali,
                startMinuteOfDay = input.startMinuteOfDay,
                durationMinutes = input.durationMinutes,
                examType = input.examType,
                scoreObtained = input.scoreObtained,
                maxScore = input.maxScore
            )
        )
        auditStore?.record(
            operationType = "UPDATE_EXAM",
            entityType = "EXAM",
            entityId = updated.id,
            summaryFa = "ویرایش امتحان «${updated.title}»",
            beforeStateJson = serializeExam(existing),
            afterStateJson = serializeExam(updated),
            actorSource = actorSource
        )
        return updated
    }

    suspend fun recordExamScore(
        examId: Long,
        scoreObtained: Double,
        maxScore: Double,
        actorSource: AuditActorSource = AuditActorSource.USER_UI
    ): Boolean {
        val existing = academicRepository.getExamById(examId) ?: return false
        val updated = academicRepository.recordExamScore(examId, scoreObtained, maxScore)
        if (updated) {
            val after = academicRepository.getExamById(examId)
            auditStore?.record(
                operationType = "RECORD_EXAM_SCORE",
                entityType = "EXAM",
                entityId = examId,
                summaryFa = "ثبت نمره امتحان «${existing.title}»: $scoreObtained از $maxScore",
                beforeStateJson = serializeExam(existing),
                afterStateJson = after?.let(::serializeExam),
                actorSource = actorSource
            )
        }
        return updated
    }

    suspend fun clearExamScore(examId: Long): Boolean = academicRepository.clearExamScore(examId)

    suspend fun deleteExam(
        examId: Long,
        actorSource: AuditActorSource = AuditActorSource.USER_UI
    ): Boolean {
        val existing = academicRepository.getExamById(examId) ?: return false
        val deleted = academicRepository.deleteExam(examId)
        if (deleted) {
            onOwnerRemindersCancelled?.invoke(null, examId)
            auditStore?.record(
                operationType = "DELETE_EXAM",
                entityType = "EXAM",
                entityId = examId,
                summaryFa = "حذف امتحان «${existing.title}»",
                beforeStateJson = serializeExam(existing),
                afterStateJson = null,
                actorSource = actorSource
            )
        }
        return deleted
    }

    companion object {
        fun serializeAssignment(a: AssignmentEntity): String =
            com.hadafmand.app.domain.assistant.AcademicUndoSnapshots.assignment(a)

        fun serializeExam(e: ExamEntity): String =
            com.hadafmand.app.domain.assistant.AcademicUndoSnapshots.exam(e)
    }
}
