package com.hadafmand.app.domain.planner

import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.holidays.CalendarHolidayLayer
import com.hadafmand.app.core.holidays.CalendarOverlayStore
import com.hadafmand.app.core.holidays.HolidayPackLoadState
import com.hadafmand.app.core.holidays.OfficialHolidayPackManager
import com.hadafmand.app.core.preferences.StudyPreferences
import com.hadafmand.app.core.preferences.StudyPreferencesRepository
import com.hadafmand.app.core.storage.AuditActorSource
import com.hadafmand.app.core.storage.OperationAuditStore
import com.hadafmand.app.data.local.dao.StudyPlanWithItems
import com.hadafmand.app.data.local.entity.PlanItemStatus
import com.hadafmand.app.data.local.entity.StudyPlanType
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.BaselineVsActivePlanComparison
import com.hadafmand.app.data.repository.MetadataRepository
import com.hadafmand.app.data.repository.PlanItemDraft
import com.hadafmand.app.data.repository.StudyPlanRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

/**
 * UseCase coordinating versioned Study Plan generation, adaptive rescheduling, manual customization,
 * item status tracking (DONE / SKIPPED / POSTPONED with reason), and Baseline-vs-Active comparison.
 *
 * Guarantees:
 * - The first plan generated for a date is stored as [StudyPlanType.INITIAL_BASELINE].
 * - Subsequent adaptive or manual regenerations archive the baseline (`ARCHIVED_BASELINE`) and
 *   never overwrite it, enabling accurate planned-vs-actual and baseline-vs-active comparisons.
 */
class ManageStudyPlanUseCase(
    private val studyPlanRepository: StudyPlanRepository,
    private val academicRepository: AcademicRepository,
    private val metadataRepository: MetadataRepository,
    private val studyPreferencesRepository: StudyPreferencesRepository,
    private val holidayPackManager: OfficialHolidayPackManager,
    private val overlayStore: CalendarOverlayStore,
    private val calendarEngine: JalaliCalendarEngine,
    private val schoolClock: SchoolClock,
    private val auditStore: OperationAuditStore? = null,
    private val onPlanItemCompleted: (suspend (planItemId: Long) -> Unit)? = null
) {

    fun observeActivePlan(planDateJalali: Int): Flow<StudyPlanWithItems?> =
        studyPlanRepository.observeActivePlanForDate(planDateJalali)

    fun observeAllVersions(planDateJalali: Int): Flow<List<StudyPlanWithItems>> =
        studyPlanRepository.observePlansForDate(planDateJalali)

    suspend fun compareBaselineWithActive(planDateJalali: Int): BaselineVsActivePlanComparison =
        studyPlanRepository.compareBaselineWithActive(planDateJalali)

    suspend fun generateOrRescheduleDailyPlan(
        planDateJalali: Int,
        lightenFactor: Double = 1.0,
        customReasonFa: String? = null,
        actorSource: AuditActorSource = AuditActorSource.PLANNER_ENGINE
    ): StudyPlanWithItems {
        val date = calendarEngine.parseJalaliDateInt(planDateJalali)
        val weekday = calendarEngine.weekdayOf(date)
        val existingVersions = studyPlanRepository.getPlansForDate(planDateJalali)
        val hasBaseline = existingVersions.any { it.plan.planType == StudyPlanType.INITIAL_BASELINE }

        val profile = metadataRepository.getStudentProfile()
        val dailyTarget = profile?.dailyStudyTargetMinutes ?: 180
        val studyPrefs = runCatching { studyPreferencesRepository.getStudyPreferences() }
            .getOrDefault(StudyPreferences())

        val pack = (holidayPackManager.loadStateFlow.value as? HolidayPackLoadState.Ready)?.pack
        val isOfficialHoliday = pack?.isOfficialHoliday(planDateJalali) == true
        val dayOverlays = overlayStore.getAllOverlays().filter { it.jalaliDateInt == planDateJalali }
        val hasClosure = dayOverlays.any { it.layer == CalendarHolidayLayer.SCHOOL_CLOSURE }
        val hasPersonalFree = dayOverlays.any { it.layer == CalendarHolidayLayer.PERSONAL_FREE_DAY }
        val isSchoolOff = weekday.isStandardWeekend || isOfficialHoliday || hasClosure

        val allSubjects = academicRepository.observeActiveSubjects().first()
        val activeSubjectIds = allSubjects.map { it.id }.toSet()
        val allClasses = academicRepository.observeAllClassSessions().first()
            .filter { it.subjectId in activeSubjectIds }
        val dayClasses = allClasses.filter { session ->
            if (!session.isRecurringWeekly) {
                session.specificDateJalali == planDateJalali
            } else {
                !isSchoolOff && session.weekdayIndex == weekday.indexFromSaturday
            }
        }
        val assignments = academicRepository.observeAllAssignments().first()
        val exams = academicRepository.observeAllExams().first()

        val output = SmartStudyPlannerEngine.generateDailyPlan(
            input = SmartStudyPlannerEngine.PlannerInput(
                targetDateJalali = planDateJalali,
                dailyStudyTargetMinutes = dailyTarget,
                preferredStartMinute = studyPrefs.preferredStudyStartMinuteOfDay,
                preferredEndMinute = studyPrefs.preferredStudyEndMinuteOfDay,
                isSchoolOffDay = isSchoolOff,
                hasPersonalFreeDay = hasPersonalFree,
                dayClasses = dayClasses,
                activeSubjects = allSubjects,
                pendingAssignments = assignments,
                upcomingExams = exams,
                lightenFactor = lightenFactor
            ),
            calendarEngine = calendarEngine
        )

        val planType = if (!hasBaseline) {
            StudyPlanType.INITIAL_BASELINE
        } else {
            StudyPlanType.RESCHEDULED_ADAPTIVE
        }

        val created = studyPlanRepository.createPlanVersion(
            planDateJalali = planDateJalali,
            planType = planType,
            items = output.items,
            generationReason = customReasonFa ?: output.generationReasonFa,
            activateImmediately = true
        )

        auditStore?.record(
            operationType = if (!hasBaseline) "GENERATE_BASELINE_PLAN" else "RESCHEDULE_ADAPTIVE_PLAN",
            entityType = "STUDY_PLAN",
            entityId = created.plan.id,
            summaryFa = "تولید برنامه مطالعاتی نسخه ${created.plan.versionNumber} (${created.plan.totalPlannedMinutes} دقیقه)",
            beforeStateJson = existingVersions.lastOrNull()?.let { """{"planId":${it.plan.id},"version":${it.plan.versionNumber}}""" },
            afterStateJson = """{"planId":${created.plan.id},"version":${created.plan.versionNumber},"totalMinutes":${created.plan.totalPlannedMinutes}}""",
            actorSource = actorSource
        )
        return created
    }

    suspend fun generateWeeklyPlans(
        startDateJalali: Int,
        lightenFactor: Double = 1.0
    ): List<StudyPlanWithItems> {
        val start = calendarEngine.parseJalaliDateInt(startDateJalali)
        val result = mutableListOf<StudyPlanWithItems>()
        for (offset in 0 until 7) {
            val dayInt = calendarEngine.plusDays(start, offset).toInt()
            result += generateOrRescheduleDailyPlan(
                planDateJalali = dayInt,
                lightenFactor = lightenFactor,
                customReasonFa = "برنامه‌ریزی هفتگی هوشمند"
            )
        }
        return result
    }

    suspend fun createManualCustomPlanVersion(
        planDateJalali: Int,
        items: List<PlanItemDraft>,
        reasonFa: String = "ویرایش دستی توسط دانش‌آموز",
        actorSource: AuditActorSource = AuditActorSource.USER_UI
    ): StudyPlanWithItems {
        val created = studyPlanRepository.createPlanVersion(
            planDateJalali = planDateJalali,
            planType = StudyPlanType.MANUAL_CUSTOM,
            items = items,
            generationReason = reasonFa,
            activateImmediately = true
        )
        auditStore?.record(
            operationType = "CREATE_MANUAL_PLAN",
            entityType = "STUDY_PLAN",
            entityId = created.plan.id,
            summaryFa = "ذخیره نسخه دستی برنامه (نسخه ${created.plan.versionNumber})",
            beforeStateJson = null,
            afterStateJson = """{"planId":${created.plan.id},"version":${created.plan.versionNumber}}""",
            actorSource = actorSource
        )
        return created
    }

    suspend fun updatePlanItemStatus(
        planItemId: Long,
        status: PlanItemStatus,
        reasonNote: String? = null
    ): Boolean {
        val updated = studyPlanRepository.updatePlanItemStatus(
            planItemId = planItemId,
            status = status,
            notes = reasonNote
        )
        if (updated && status == PlanItemStatus.DONE) {
            onPlanItemCompleted?.invoke(planItemId)
        }
        return updated
    }

    suspend fun activatePlanVersion(studyPlanId: Long): StudyPlanWithItems =
        studyPlanRepository.activatePlanVersion(studyPlanId)
}
