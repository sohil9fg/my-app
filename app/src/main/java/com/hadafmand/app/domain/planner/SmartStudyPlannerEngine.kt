package com.hadafmand.app.domain.planner

import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.data.local.entity.AssignmentEntity
import com.hadafmand.app.data.local.entity.AssignmentPriority
import com.hadafmand.app.data.local.entity.AssignmentStatus
import com.hadafmand.app.data.local.entity.ClassSessionEntity
import com.hadafmand.app.data.local.entity.ExamEntity
import com.hadafmand.app.data.local.entity.SubjectEntity
import com.hadafmand.app.data.repository.PlanItemDraft
import kotlin.math.min

/**
 * Pure-Kotlin deterministic Smart Study Planner Engine.
 *
 * Rules & Guarantees:
 * - Zero Android/Compose dependencies.
 * - Never overlaps with active [ClassSessionEntity] slots for the target day.
 * - Respects student's preferred study window (`preferredStartMinute..preferredEndMinute`),
 *   expanding cleanly to free morning/afternoon hours on `isSchoolOffDay` (holidays/closures)
 *   while scaling target load down cleanly on `hasPersonalFreeDay` or when `lightenFactor < 1.0`.
 * - Prioritizes upcoming exams (weighted by proximity & subject importance/difficulty), then
 *   overdue/urgent assignments, then regular assignments, then proactive review of high-difficulty subjects.
 * - Splits long study tasks into focused blocks (`maxBlockMinutes = 45`) separated by breaks
 *   (`breakMinutes = 10`) so schedules stay realistic and human-friendly for Iranian school students.
 */
object SmartStudyPlannerEngine {

    const val DEFAULT_BLOCK_MINUTES: Int = 45
    const val MIN_BLOCK_MINUTES: Int = 20
    const val DEFAULT_BREAK_MINUTES: Int = 10

    data class TimeInterval(val startMinute: Int, val endMinute: Int) {
        val durationMinutes: Int get() = (endMinute - startMinute).coerceAtLeast(0)
    }

    data class PlannerInput(
        val targetDateJalali: Int,
        val dailyStudyTargetMinutes: Int,
        val preferredStartMinute: Int,
        val preferredEndMinute: Int,
        val isSchoolOffDay: Boolean,
        val hasPersonalFreeDay: Boolean,
        val dayClasses: List<ClassSessionEntity>,
        val activeSubjects: List<SubjectEntity>,
        val pendingAssignments: List<AssignmentEntity>,
        val upcomingExams: List<ExamEntity>,
        val lightenFactor: Double = 1.0,
        val preferredBlockMinutes: Int = DEFAULT_BLOCK_MINUTES,
        val breakMinutes: Int = DEFAULT_BREAK_MINUTES
    )

    data class PlannerOutput(
        val items: List<PlanItemDraft>,
        val totalPlannedMinutes: Int,
        val effectiveTargetMinutes: Int,
        val generationReasonFa: String
    )

    private data class CandidateTask(
        val title: String,
        val subjectId: Long?,
        val assignmentId: Long?,
        val examId: Long?,
        val requestedMinutes: Int,
        val score: Double,
        val note: String
    )

    fun generateDailyPlan(
        input: PlannerInput,
        calendarEngine: JalaliCalendarEngine
    ): PlannerOutput {
        val targetDate = calendarEngine.parseJalaliDateInt(input.targetDateJalali)
        val subjectsById = input.activeSubjects.associateBy { it.id }

        // Determine effective daily target
        val personalScale = if (input.hasPersonalFreeDay) 0.45 else 1.0
        val effectiveTarget = (input.dailyStudyTargetMinutes * personalScale * input.lightenFactor)
            .toInt()
            .coerceIn(30, 600)

        // Compute free intervals avoiding all classes on that day
        val baseWindows = if (input.isSchoolOffDay) {
            listOf(
                TimeInterval(9 * 60, 13 * 60),
                TimeInterval(input.preferredStartMinute.coerceAtLeast(14 * 60), input.preferredEndMinute)
            )
        } else {
            listOf(TimeInterval(input.preferredStartMinute, input.preferredEndMinute))
        }
        val busyClasses = input.dayClasses
            .map { TimeInterval(it.startMinuteOfDay, it.endMinuteOfDay) }
            .sortedBy { it.startMinute }

        val freeSlots = subtractBusyIntervals(baseWindows, busyClasses)
            .filter { it.durationMinutes >= MIN_BLOCK_MINUTES }

        if (freeSlots.isEmpty()) {
            return PlannerOutput(
                items = emptyList(),
                totalPlannedMinutes = 0,
                effectiveTargetMinutes = effectiveTarget,
                generationReasonFa = "بازه خالی بدون تداخل با کلاس‌ها برای این روز یافت نشد."
            )
        }

        // Build prioritized candidate tasks
        val candidates = mutableListOf<CandidateTask>()

        // 1. Upcoming Exams within next 14 days
        for (exam in input.upcomingExams) {
            val examDate = calendarEngine.parseJalaliDateInt(exam.examDateJalali)
            val daysUntil = calendarEngine.daysBetween(targetDate, examDate)
            if (daysUntil in 0..14) {
                val subj = exam.subjectId?.let { subjectsById[it] }
                val weight = (subj?.importanceWeight ?: 3) + (subj?.difficultyLevel ?: 3)
                val urgencyScore = when {
                    daysUntil <= 1 -> 120.0
                    daysUntil <= 3 -> 95.0
                    daysUntil <= 7 -> 75.0
                    else -> 55.0
                } + weight * 3.0
                val minutes = when {
                    daysUntil <= 2 -> 90
                    daysUntil <= 5 -> 60
                    else -> 45
                }
                candidates += CandidateTask(
                    title = "آمادگی امتحان: ${exam.title} (${exam.subjectNameSnapshot})",
                    subjectId = exam.subjectId,
                    assignmentId = null,
                    examId = exam.id,
                    requestedMinutes = minutes,
                    score = urgencyScore,
                    note = if (daysUntil == 0) "امتحان امروز" else "$daysUntil روز تا امتحان"
                )
            }
        }

        // 2. Pending / In-Progress Assignments
        for (assignment in input.pendingAssignments) {
            if (assignment.status == AssignmentStatus.COMPLETED) continue
            val dueDate = calendarEngine.parseJalaliDateInt(assignment.dueDateJalali)
            val daysUntil = calendarEngine.daysBetween(targetDate, dueDate)
            if (daysUntil > 10) continue
            val subj = assignment.subjectId?.let { subjectsById[it] }
            val priorityBoost = when (assignment.priority) {
                AssignmentPriority.URGENT -> 35.0
                AssignmentPriority.HIGH -> 24.0
                AssignmentPriority.MEDIUM -> 12.0
                AssignmentPriority.LOW -> 4.0
            }
            val dueBoost = when {
                daysUntil < 0 -> 115.0 // Overdue
                daysUntil == 0 -> 100.0
                daysUntil == 1 -> 85.0
                daysUntil <= 3 -> 65.0
                else -> 40.0
            }
            val difficultyBoost = (subj?.difficultyLevel ?: 3) * 2.0
            val minutes = (assignment.estimatedMinutes ?: 45).coerceIn(MIN_BLOCK_MINUTES, 120)
            candidates += CandidateTask(
                title = "تکلیف: ${assignment.title} (${assignment.subjectNameSnapshot})",
                subjectId = assignment.subjectId,
                assignmentId = assignment.id,
                examId = null,
                requestedMinutes = minutes,
                score = dueBoost + priorityBoost + difficultyBoost,
                note = when {
                    daysUntil < 0 -> "تکلیف معوق (${-daysUntil} روز تاخیر)"
                    daysUntil == 0 -> "موعد امروز"
                    else -> "$daysUntil روز تا موعد"
                }
            )
        }

        // 3. Proactive subject review if remaining capacity exists
        val rankedSubjects = input.activeSubjects
            .filter { !it.isArchived }
            .sortedByDescending { it.importanceWeight * 2 + it.difficultyLevel }
        for (subj in rankedSubjects.take(4)) {
            candidates += CandidateTask(
                title = "مرور و تمرین درس ${subj.title}",
                subjectId = subj.id,
                assignmentId = null,
                examId = null,
                requestedMinutes = 40,
                score = 20.0 + subj.importanceWeight * 3.0 + subj.difficultyLevel * 2.0,
                note = "مرور مستمر بر اساس اهمیت و سختی درس"
            )
        }

        val sortedCandidates = candidates.sortedByDescending { it.score }

        // Pack into freeSlots with block splitting and breaks
        val drafts = mutableListOf<PlanItemDraft>()
        var remainingBudget = effectiveTarget
        var itemOrder = 0

        var slotIndex = 0
        var cursorMinute = freeSlots[0].startMinute

        fun advanceToAvailableSlot(minNeeded: Int): Boolean {
            while (slotIndex < freeSlots.size) {
                val slot = freeSlots[slotIndex]
                val effectiveStart = maxOf(cursorMinute, slot.startMinute)
                if (slot.endMinute - effectiveStart >= minNeeded) {
                    cursorMinute = effectiveStart
                    return true
                }
                slotIndex++
                if (slotIndex < freeSlots.size) {
                    cursorMinute = freeSlots[slotIndex].startMinute
                }
            }
            return false
        }

        val maxBlock = input.preferredBlockMinutes.coerceIn(MIN_BLOCK_MINUTES, 60)

        for (task in sortedCandidates) {
            if (remainingBudget < MIN_BLOCK_MINUTES) break
            var taskRemaining = min(task.requestedMinutes, remainingBudget)
            var partNumber = 1
            while (taskRemaining >= MIN_BLOCK_MINUTES && remainingBudget >= MIN_BLOCK_MINUTES) {
                if (!advanceToAvailableSlot(MIN_BLOCK_MINUTES)) break
                val slot = freeSlots[slotIndex]
                val availableInSlot = slot.endMinute - cursorMinute
                val chunk = minOf(taskRemaining, maxBlock, availableInSlot, remainingBudget)
                if (chunk < MIN_BLOCK_MINUTES) {
                    slotIndex++
                    if (slotIndex < freeSlots.size) cursorMinute = freeSlots[slotIndex].startMinute
                    continue
                }
                val partSuffix = if (task.requestedMinutes > maxBlock) " (بخش $partNumber)" else ""
                drafts += PlanItemDraft(
                    titleSnapshot = "${task.title}$partSuffix",
                    startMinuteOfDay = cursorMinute,
                    durationMinutes = chunk,
                    itemOrder = itemOrder++,
                    subjectId = task.subjectId,
                    assignmentId = task.assignmentId,
                    examId = task.examId,
                    notes = task.note
                )
                cursorMinute += chunk + input.breakMinutes
                taskRemaining -= chunk
                remainingBudget -= chunk
                partNumber++
            }
        }

        val totalPlanned = drafts.sumOf { it.durationMinutes }
        val reason = buildString {
            append("چیدمان هوشمند بدون تداخل با کلاس‌ها")
            if (input.hasPersonalFreeDay) append(" (سبک‌سازی‌شده برای روز آزاد شخصی)")
            else if (input.isSchoolOffDay) append(" (ظرفیت روز تعطیل مدرسه)")
            if (input.lightenFactor < 0.99) append(" (بازچینی سبک‌تر)")
        }

        return PlannerOutput(
            items = drafts,
            totalPlannedMinutes = totalPlanned,
            effectiveTargetMinutes = effectiveTarget,
            generationReasonFa = reason
        )
    }

    internal fun subtractBusyIntervals(
        windows: List<TimeInterval>,
        busy: List<TimeInterval>
    ): List<TimeInterval> {
        var current = windows.filter { it.endMinute > it.startMinute }
        for (block in busy) {
            if (block.endMinute <= block.startMinute) continue
            val next = mutableListOf<TimeInterval>()
            for (win in current) {
                if (block.endMinute <= win.startMinute || block.startMinute >= win.endMinute) {
                    next += win
                } else {
                    if (block.startMinute > win.startMinute) {
                        next += TimeInterval(win.startMinute, block.startMinute)
                    }
                    if (block.endMinute < win.endMinute) {
                        next += TimeInterval(block.endMinute, win.endMinute)
                    }
                }
            }
            current = next
        }
        return current.sortedBy { it.startMinute }
    }
}
