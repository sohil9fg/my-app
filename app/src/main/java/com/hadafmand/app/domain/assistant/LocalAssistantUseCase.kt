package com.hadafmand.app.domain.assistant

import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.JalaliDate
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.storage.AuditActorSource
import com.hadafmand.app.core.storage.AuditExecutionStatus
import com.hadafmand.app.core.storage.OperationAuditEntry
import com.hadafmand.app.core.storage.OperationAuditStore
import com.hadafmand.app.data.local.entity.AssignmentStatus
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.domain.analytics.StudyAnalyticsEngine
import com.hadafmand.app.domain.assignments.AssignmentInput
import com.hadafmand.app.domain.assignments.ExamInput
import com.hadafmand.app.domain.assignments.ManageAssignmentsAndExamsUseCase
import com.hadafmand.app.domain.calendar.ManageCalendarUseCase
import com.hadafmand.app.domain.planner.ManageStudyPlanUseCase
import kotlinx.coroutines.flow.first
import java.util.UUID

/**
 * Preview payload presented to the student BEFORE any mutating assistant command executes.
 */
data class PendingAssistantAction(
    val proposalId: String = UUID.randomUUID().toString(),
    val intent: AssistantIntent,
    val titleFa: String,
    val previewDetailsFa: String
)

sealed interface AssistantResponse {
    data class ReadOnlyAnswer(val answerFa: String) : AssistantResponse
    data class ClarificationNeeded(val questionFa: String, val isUncertaintyHedge: Boolean) : AssistantResponse
    data class RejectedByGuardrail(val reasonFa: String) : AssistantResponse
    data class ConfirmationRequired(val pendingAction: PendingAssistantAction) : AssistantResponse
    data class ExecutedSuccess(
        val summaryFa: String,
        val auditEntryId: String?,
        val canUndo: Boolean
    ) : AssistantResponse
}

sealed interface ValidatedUndoResult {
    data class Undone(val messageFa: String) : ValidatedUndoResult
    data class ConflictDetected(val reasonFa: String) : ValidatedUndoResult
    data class NotUndoable(val reasonFa: String) : ValidatedUndoResult
}

/**
 * Local Offline Student Assistant implementing the strict 8-step security pipeline:
 * 1. Intent Parsing ([PersianIntentParser])
 * 2. Strict Whitelist Router (only explicitly permitted intents)
 * 3. Authorization & Input Validation Guard (forbids Layer 1 mutation, SQL, bulk deletes)
 * 4. Ambiguity & Uncertainty Hedge Check (never guesses on uncertain input)
 * 5. Dry-Run Preview ([PendingAssistantAction])
 * 6. Explicit User Confirmation ([confirmAndExecute])
 * 7. Execution strictly through Domain UseCases (zero direct DAO/SQL writes)
 * 8. Post-Write Verification + [OperationAuditStore] logging + Conflict-Checked [undoLastAssistantAction]
 */
class LocalAssistantUseCase(
    private val academicRepository: AcademicRepository,
    private val assignmentsUseCase: ManageAssignmentsAndExamsUseCase,
    private val calendarUseCase: ManageCalendarUseCase,
    private val studyPlanUseCase: ManageStudyPlanUseCase,
    private val analyticsEngine: StudyAnalyticsEngine,
    private val auditStore: OperationAuditStore,
    private val calendarEngine: JalaliCalendarEngine,
    private val schoolClock: SchoolClock
) {

    suspend fun handleUserPrompt(rawPrompt: String): AssistantResponse {
        // Step 1: Parse intent
        val intent = PersianIntentParser.parse(rawPrompt, calendarEngine, schoolClock)

        // Step 2, 3, 4: Route through whitelist, guardrails, and ambiguity/uncertainty checks
        return when (intent) {
            is AssistantIntent.ForbiddenOperation -> {
                auditStore.record(
                    operationType = "FORBIDDEN_ASSISTANT_REQUEST",
                    entityType = "SECURITY_GUARD",
                    entityId = null,
                    summaryFa = "رد درخواست غیرمجاز دستیار: ${intent.reasonFa}",
                    beforeStateJson = null,
                    afterStateJson = null,
                    actorSource = AuditActorSource.LOCAL_ASSISTANT,
                    executionStatus = AuditExecutionStatus.REJECTED
                )
                AssistantResponse.RejectedByGuardrail(intent.reasonFa)
            }

            is AssistantIntent.NeedsClarification ->
                AssistantResponse.ClarificationNeeded(intent.questionFa, intent.detectedUncertainty)

            is AssistantIntent.UnknownCommand ->
                AssistantResponse.ReadOnlyAnswer(intent.hintFa)

            // Read-only queries execute immediately without mutation
            AssistantIntent.QueryTodayOverview ->
                AssistantResponse.ReadOnlyAnswer(buildTodayOverviewText())

            AssistantIntent.QueryUpcomingExams ->
                AssistantResponse.ReadOnlyAnswer(buildUpcomingExamsText())

            AssistantIntent.QueryOverdueAssignments ->
                AssistantResponse.ReadOnlyAnswer(buildOverdueAssignmentsText())

            AssistantIntent.QueryWeeklyProgress ->
                AssistantResponse.ReadOnlyAnswer(buildWeeklyProgressText())

            // Step 5: ALL mutating intents produce a Preview requiring Explicit Confirmation
            is AssistantIntent.AddAssignment -> {
                val dateStr = calendarEngine.parseJalaliDateInt(intent.dueDateJalali).toPersianDisplayString()
                val subjectLabel = resolveSubjectName(intent.subjectHint)
                AssistantResponse.ConfirmationRequired(
                    PendingAssistantAction(
                        intent = intent,
                        titleFa = "ثبت تکلیف جدید",
                        previewDetailsFa = "عنوان: ${intent.title}\nدرس: $subjectLabel\nموعد تحویل: $dateStr\nاولویت: ${intent.priority.name}"
                    )
                )
            }

            is AssistantIntent.AddExam -> {
                val dateStr = calendarEngine.parseJalaliDateInt(intent.examDateJalali).toPersianDisplayString()
                val subjectLabel = resolveSubjectName(intent.subjectHint)
                AssistantResponse.ConfirmationRequired(
                    PendingAssistantAction(
                        intent = intent,
                        titleFa = "ثبت امتحان جدید",
                        previewDetailsFa = "عنوان: ${intent.title}\nدرس: $subjectLabel\nتاریخ امتحان: $dateStr"
                    )
                )
            }

            is AssistantIntent.AddSchoolClosure -> {
                val dateStr = calendarEngine.parseJalaliDateInt(intent.dateJalali).toPersianDisplayString()
                AssistantResponse.ConfirmationRequired(
                    PendingAssistantAction(
                        intent = intent,
                        titleFa = "ثبت تعطیلی مدرسه (لایه ۲)",
                        previewDetailsFa = "عنوان: ${intent.title}\nتاریخ: $dateStr\n(لایه تعطیلات رسمی کشور بدون تغییر می‌ماند)"
                    )
                )
            }

            is AssistantIntent.AddPersonalFreeDay -> {
                val dateStr = calendarEngine.parseJalaliDateInt(intent.dateJalali).toPersianDisplayString()
                AssistantResponse.ConfirmationRequired(
                    PendingAssistantAction(
                        intent = intent,
                        titleFa = "ثبت روز آزاد شخصی (لایه ۳)",
                        previewDetailsFa = "عنوان: ${intent.title}\nتاریخ: $dateStr\n(فقط روی برنامه‌ریز مطالعه اثر می‌گذارد)"
                    )
                )
            }

            is AssistantIntent.LightenTodayPlan -> {
                val dateStr = calendarEngine.parseJalaliDateInt(intent.dateJalali).toPersianDisplayString()
                AssistantResponse.ConfirmationRequired(
                    PendingAssistantAction(
                        intent = intent,
                        titleFa = "بازچینی سبک‌تر برنامه مطالعه",
                        previewDetailsFa = "تاریخ: $dateStr\nمیزان سبک‌سازی: ۳۰٪ کاهش حجم\nنسخه پایه اولیه (Baseline) حفظ می‌شود و نسخه جدید فعال خواهد شد."
                    )
                )
            }

            is AssistantIntent.LogQuickStudySession -> {
                val subjectLabel = resolveSubjectName(intent.subjectHint)
                AssistantResponse.ConfirmationRequired(
                    PendingAssistantAction(
                        intent = intent,
                        titleFa = "ثبت جلسه مطالعه واقعی",
                        previewDetailsFa = "درس: $subjectLabel\nمدت تمرکز: ${JalaliDate.toPersianDigits(intent.minutes.toString())} دقیقه\nتاریخ: امروز"
                    )
                )
            }
        }
    }

    /**
     * Step 6, 7, 8: Executes a previewed action strictly AFTER explicit user confirmation,
     * verifies persistence post-write, and records an auditable entry.
     */
    suspend fun confirmAndExecute(pending: PendingAssistantAction): AssistantResponse {
        return when (val intent = pending.intent) {
            is AssistantIntent.AddAssignment -> {
                val matchedSubject = findMatchingSubject(intent.subjectHint)
                val created = assignmentsUseCase.createAssignment(
                    input = AssignmentInput(
                        subjectId = matchedSubject?.id,
                        subjectNameSnapshot = matchedSubject?.title ?: (intent.subjectHint ?: "عمومی"),
                        title = intent.title,
                        dueDateJalali = intent.dueDateJalali,
                        priority = intent.priority
                    ),
                    actorSource = AuditActorSource.LOCAL_ASSISTANT
                )
                // Step 8: Post-Write Verification
                val verified = academicRepository.getAssignmentById(created.id)
                    ?: throw IllegalStateException("راستی‌آزمایی پس از ثبت تکلیف ناموفق بود.")
                val latestAudit = auditStore.exportAll().firstOrNull {
                    it.operationType == "CREATE_ASSIGNMENT" && it.actorSource == AuditActorSource.LOCAL_ASSISTANT &&
                        it.entityType == "ASSIGNMENT" && it.entityId == created.id &&
                        AcademicUndoSnapshots.matches(it.afterStateJson, AcademicUndoSnapshots.assignment(created))
                }
                AssistantResponse.ExecutedSuccess(
                    summaryFa = "تکلیف «${verified.title}» با موفقیت ثبت و راستی‌آزمایی شد.",
                    auditEntryId = latestAudit?.id,
                    canUndo = latestAudit != null
                )
            }

            is AssistantIntent.AddExam -> {
                val matchedSubject = findMatchingSubject(intent.subjectHint)
                val created = assignmentsUseCase.createExam(
                    input = ExamInput(
                        subjectId = matchedSubject?.id,
                        subjectNameSnapshot = matchedSubject?.title ?: (intent.subjectHint ?: "عمومی"),
                        title = intent.title,
                        examDateJalali = intent.examDateJalali
                    ),
                    actorSource = AuditActorSource.LOCAL_ASSISTANT
                )
                val verified = academicRepository.getExamById(created.id)
                    ?: throw IllegalStateException("راستی‌آزمایی پس از ثبت امتحان ناموفق بود.")
                val latestAudit = auditStore.exportAll().firstOrNull {
                    it.operationType == "CREATE_EXAM" && it.actorSource == AuditActorSource.LOCAL_ASSISTANT &&
                        it.entityType == "EXAM" && it.entityId == created.id &&
                        AcademicUndoSnapshots.matches(it.afterStateJson, AcademicUndoSnapshots.exam(created))
                }
                AssistantResponse.ExecutedSuccess(
                    summaryFa = "امتحان «${verified.title}» با موفقیت ثبت و راستی‌آزمایی شد.",
                    auditEntryId = latestAudit?.id,
                    canUndo = latestAudit != null
                )
            }

            is AssistantIntent.AddSchoolClosure -> {
                val created = calendarUseCase.addSchoolClosure(
                    jalaliDateInt = intent.dateJalali,
                    title = intent.title
                )
                val audit = auditStore.record(
                    operationType = "ADD_SCHOOL_CLOSURE",
                    entityType = "CALENDAR_OVERLAY",
                    entityId = null,
                    summaryFa = "ثبت تعطیلی مدرسه: ${created.title}",
                    beforeStateJson = null,
                    afterStateJson = AcademicUndoSnapshots.overlay(created),
                    actorSource = AuditActorSource.LOCAL_ASSISTANT
                )
                AssistantResponse.ExecutedSuccess(
                    summaryFa = "تعطیلی مدرسه «${created.title}» در لایه ۲ ثبت شد.",
                    auditEntryId = audit.id,
                    canUndo = true
                )
            }

            is AssistantIntent.AddPersonalFreeDay -> {
                val created = calendarUseCase.addPersonalFreeDay(
                    jalaliDateInt = intent.dateJalali,
                    title = intent.title
                )
                val audit = auditStore.record(
                    operationType = "ADD_PERSONAL_FREE_DAY",
                    entityType = "CALENDAR_OVERLAY",
                    entityId = null,
                    summaryFa = "ثبت روز آزاد شخصی: ${created.title}",
                    beforeStateJson = null,
                    afterStateJson = AcademicUndoSnapshots.overlay(created),
                    actorSource = AuditActorSource.LOCAL_ASSISTANT
                )
                AssistantResponse.ExecutedSuccess(
                    summaryFa = "روز آزاد شخصی در لایه ۳ ثبت شد.",
                    auditEntryId = audit.id,
                    canUndo = true
                )
            }

            is AssistantIntent.LightenTodayPlan -> {
                val created = studyPlanUseCase.generateOrRescheduleDailyPlan(
                    planDateJalali = intent.dateJalali,
                    lightenFactor = intent.lightenFactor,
                    customReasonFa = "بازچینی سبک‌تر با تأیید دانش‌آموز (دستیار محلی)",
                    actorSource = AuditActorSource.LOCAL_ASSISTANT
                )
                val latestAudit = auditStore.exportAll().firstOrNull {
                    it.entityType == "STUDY_PLAN" && it.entityId == created.plan.id
                }
                AssistantResponse.ExecutedSuccess(
                    summaryFa = "نسخه ${created.plan.versionNumber} برنامه مطالعه (${created.plan.totalPlannedMinutes} دقیقه) فعال شد و نسخه پایه اولیه حفظ گردید.",
                    auditEntryId = latestAudit?.id,
                    canUndo = false
                )
            }

            is AssistantIntent.LogQuickStudySession -> {
                val matchedSubject = findMatchingSubject(intent.subjectHint)
                val created = analyticsEngine.logStudySession(
                    subjectId = matchedSubject?.id,
                    subjectNameSnapshot = matchedSubject?.title ?: (intent.subjectHint ?: "مطالعه عمومی"),
                    focusedMinutes = intent.minutes,
                    selfFocusRating = null,
                    notes = "ثبت سریع از دستیار محلی"
                )
                val verified = academicRepository.getStudySessionById(created.id)
                    ?: throw IllegalStateException("راستی‌آزمایی جلسه مطالعه ناموفق بود.")
                val audit = auditStore.record(
                    operationType = "LOG_STUDY_SESSION",
                    entityType = "STUDY_SESSION",
                    entityId = verified.id,
                    summaryFa = "ثبت ${verified.focusedMinutes} دقیقه مطالعه ${verified.subjectNameSnapshot}",
                    beforeStateJson = null,
                    afterStateJson = AcademicUndoSnapshots.studySession(created),
                    actorSource = AuditActorSource.LOCAL_ASSISTANT
                )
                AssistantResponse.ExecutedSuccess(
                    summaryFa = "${verified.focusedMinutes} دقیقه مطالعه «${verified.subjectNameSnapshot}» ثبت شد.",
                    auditEntryId = audit.id,
                    canUndo = true
                )
            }

            else -> AssistantResponse.RejectedByGuardrail("این عملیات قابل اجرا نیست.")
        }
    }

    /**
     * Conflict-Checked Validated Undo:
     * Verifies the target entity has NOT been modified externally since the assistant created it
     * before rolling back cleanly.
     */
    suspend fun undoAuditEntry(auditId: String): ValidatedUndoResult {
        val entry: OperationAuditEntry = auditStore.getEntryById(auditId)
            ?: return ValidatedUndoResult.NotUndoable("رکورد ممیزی یافت نشد.")
        if (entry.executionStatus != AuditExecutionStatus.COMMITTED || entry.actorSource != AuditActorSource.LOCAL_ASSISTANT) {
            return ValidatedUndoResult.NotUndoable("این عملیات قابل بازگردانی توسط دستیار نیست یا قبلاً بازگردانی شده است.")
        }

        return when (entry.operationType) {
            "CREATE_ASSIGNMENT" -> {
                if (entry.entityType != "ASSIGNMENT") return ValidatedUndoResult.NotUndoable("نوع رکورد ممیزی معتبر نیست.")
                val id = entry.entityId ?: return ValidatedUndoResult.NotUndoable("شناسه تکلیف نامعتبر است.")
                val removed = academicRepository.deleteAssignmentIfUnchanged(id) { live ->
                    AcademicUndoSnapshots.matches(entry.afterStateJson, AcademicUndoSnapshots.assignment(live))
                }
                if (!removed) {
                    return ValidatedUndoResult.ConflictDetected(
                        "تکلیف تغییر کرده، حذف شده یا تصویر ممیزی کامل نیست؛ بازگردانی خودکار متوقف شد."
                    )
                }
                auditStore.markUndone(auditId)
                ValidatedUndoResult.Undone("تکلیف با موفقیت بازگردانی (حذف) شد.")
            }

            "CREATE_EXAM" -> {
                if (entry.entityType != "EXAM") return ValidatedUndoResult.NotUndoable("نوع رکورد ممیزی معتبر نیست.")
                val id = entry.entityId ?: return ValidatedUndoResult.NotUndoable("شناسه امتحان نامعتبر است.")
                val removed = academicRepository.deleteExamIfUnchanged(id) { live ->
                    AcademicUndoSnapshots.matches(entry.afterStateJson, AcademicUndoSnapshots.exam(live))
                }
                if (!removed) {
                    return ValidatedUndoResult.ConflictDetected(
                        "اطلاعات امتحان تغییر کرده، حذف شده یا تصویر ممیزی کامل نیست؛ بازگردانی متوقف شد."
                    )
                }
                auditStore.markUndone(auditId)
                ValidatedUndoResult.Undone("امتحان با موفقیت بازگردانی شد.")
            }

            "ADD_SCHOOL_CLOSURE", "ADD_PERSONAL_FREE_DAY" -> {
                val expected = AcademicUndoSnapshots.parseOverlay(entry.afterStateJson)
                    ?: return ValidatedUndoResult.NotUndoable("تصویر ممیزی قدیمی یا ناقص است؛ حذف خودکار رویداد مجاز نیست.")
                val expectedLayer = if (entry.operationType == "ADD_SCHOOL_CLOSURE") {
                    com.hadafmand.app.core.holidays.CalendarHolidayLayer.SCHOOL_CLOSURE
                } else {
                    com.hadafmand.app.core.holidays.CalendarHolidayLayer.PERSONAL_FREE_DAY
                }
                if (entry.entityType != "CALENDAR_OVERLAY" || expected.layer != expectedLayer) {
                    return ValidatedUndoResult.NotUndoable("تصویر ممیزی رویداد معتبر نیست.")
                }
                val removed = calendarUseCase.removeOverlayIfUnchanged(expected)
                if (!removed) {
                    return ValidatedUndoResult.ConflictDetected("این رویداد تقویم تغییر کرده یا قبلاً حذف شده است.")
                }
                auditStore.markUndone(auditId)
                ValidatedUndoResult.Undone("رویداد لایه تقویم با موفقیت بازگردانی شد.")
            }

            "LOG_STUDY_SESSION" -> {
                if (entry.entityType != "STUDY_SESSION") return ValidatedUndoResult.NotUndoable("نوع رکورد ممیزی معتبر نیست.")
                val id = entry.entityId ?: return ValidatedUndoResult.NotUndoable("شناسه جلسه مطالعه نامعتبر است.")
                val removed = academicRepository.deleteStudySessionIfUnchanged(id) { live ->
                    AcademicUndoSnapshots.matches(entry.afterStateJson, AcademicUndoSnapshots.studySession(live))
                }
                if (!removed) {
                    return ValidatedUndoResult.ConflictDetected(
                        "جلسه مطالعه تغییر کرده، حذف شده یا تصویر ممیزی کامل نیست؛ بازگردانی متوقف شد."
                    )
                }
                auditStore.markUndone(auditId)
                ValidatedUndoResult.Undone("جلسه مطالعه با موفقیت بازگردانی شد.")
            }

            else -> ValidatedUndoResult.NotUndoable("این نوع عملیات از بازگردانی خودکار پشتیبانی نمی‌کند.")
        }
    }

    private suspend fun findMatchingSubject(hint: String?) =
        if (hint.isNullOrBlank()) null
        else academicRepository.observeActiveSubjects().first().firstOrNull {
            PersianIntentParser.normalizePersian(it.title).contains(PersianIntentParser.normalizePersian(hint))
        }

    private suspend fun resolveSubjectName(hint: String?): String =
        findMatchingSubject(hint)?.title ?: (hint ?: "عمومی")

    private suspend fun buildTodayOverviewText(): String {
        val todayInt = schoolClock.todayJalaliDateInt()
        val detail = calendarUseCase.observeDayDetail(todayInt).first()
        val dateStr = detail.status.date.toPersianDisplayString()
        val pendingAssignments = detail.assignments.count { it.status != AssignmentStatus.COMPLETED }
        val planMinutes = detail.activeStudyPlan?.plan?.totalPlannedMinutes ?: 0
        val loggedMinutes = detail.studySessions.sumOf { it.focusedMinutes }
        return buildString {
            appendLine("خلاصه امروز (${detail.status.weekday.persianName} $dateStr):")
            if (detail.status.isOfficialHoliday) {
                appendLine("• تعطیل رسمی: ${detail.status.officialHolidays.joinToString("، ") { it.titleFa }}")
            }
            if (detail.status.hasSchoolClosure) {
                appendLine("• تعطیلی مدرسه: ${detail.status.schoolClosures.joinToString("، ") { it.title }}")
            }
            appendLine("• کلاس‌ها: ${detail.classes.size} جلسه")
            appendLine("• تکالیف باقی‌مانده امروز: $pendingAssignments مورد")
            appendLine("• امتحان‌های امروز: ${detail.exams.size} مورد")
            appendLine("• برنامه مطالعه فعال: $planMinutes دقیقه | مطالعه ثبت‌شده: $loggedMinutes دقیقه")
        }.trim()
    }

    private suspend fun buildUpcomingExamsText(): String {
        val todayInt = schoolClock.todayJalaliDateInt()
        val exams = academicRepository.observeUpcomingExams(todayInt).first().take(5)
        if (exams.isEmpty()) return "در حال حاضر امتحان پیش‌رویی ثبت نشده است."
        return buildString {
            appendLine("امتحان‌های پیش‌رو:")
            for (exam in exams) {
                val dateStr = calendarEngine.parseJalaliDateInt(exam.examDateJalali).toPersianDisplayString()
                appendLine("• ${exam.title} (${exam.subjectNameSnapshot}) — $dateStr")
            }
        }.trim()
    }

    private suspend fun buildOverdueAssignmentsText(): String {
        val overview = assignmentsUseCase.observeOverview().first()
        val overdue = overview.assignments.filter { it.isOverdue }
        if (overdue.isEmpty()) return "عالی! هیچ تکلیف معوقه‌ای ندارید."
        return buildString {
            appendLine("تکالیف معوق (${overdue.size} مورد):")
            for (item in overdue.take(6)) {
                appendLine("• ${item.entity.title} (${item.displaySubjectTitle}) — ${-item.daysRemaining} روز تأخیر")
            }
        }.trim()
    }

    private suspend fun buildWeeklyProgressText(): String {
        val snap = analyticsEngine.observeAnalyticsSnapshot().first()
        return buildString {
            appendLine("گزارش عملکرد ۷ روز اخیر:")
            appendLine("• مجموع مطالعه هفته: ${snap.weeklyFocusedMinutes} دقیقه (میانگین روزانه ${snap.weeklyAverageMinutesPerDay} دقیقه)")
            appendLine("• مطالعه امروز: ${snap.todayFocusedMinutes} از ${snap.dailyTargetMinutes} دقیقه هدف")
            appendLine("• زنجیره مطالعه مستمر: ${snap.streakDays} روز")
            if (!snap.learningMemory.hasSufficientData) {
                appendLine("• حافظه یادگیری: داده کافی برای نتیجه‌گیری قطعی هنوز جمع‌آوری نشده است.")
            } else {
                snap.learningMemory.insightsFa.forEach { appendLine("• $it") }
            }
        }.trim()
    }
}
