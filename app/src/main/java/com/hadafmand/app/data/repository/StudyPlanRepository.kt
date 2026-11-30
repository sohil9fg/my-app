package com.hadafmand.app.data.repository

import androidx.room.withTransaction
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.JalaliDateIntValidator
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.data.local.dao.StudyPlanDao
import com.hadafmand.app.data.local.dao.StudyPlanWithItems
import com.hadafmand.app.data.local.dao.StudySessionDao
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.entity.PlanItemEntity
import com.hadafmand.app.data.local.entity.PlanItemStatus
import com.hadafmand.app.data.local.entity.StudyPlanEntity
import com.hadafmand.app.data.local.entity.StudyPlanStatus
import com.hadafmand.app.data.local.entity.StudyPlanType
import kotlinx.coroutines.flow.Flow

/**
 * Input specification for a [PlanItemEntity] belonging to a newly created study plan version.
 */
data class PlanItemDraft(
    val titleSnapshot: String,
    val startMinuteOfDay: Int,
    val durationMinutes: Int,
    val itemOrder: Int,
    val subjectId: Long? = null,
    val assignmentId: Long? = null,
    val examId: Long? = null,
    val itemStatus: PlanItemStatus = PlanItemStatus.PLANNED,
    val notes: String? = null
)

/**
 * Structured comparison between a day's initial baseline study plan and its currently active
 * plan version, alongside real completed study minutes for that date.
 */
data class BaselineVsActivePlanComparison(
    val planDateJalali: Int,
    val baselinePlan: StudyPlanWithItems?,
    val activePlan: StudyPlanWithItems?,
    val totalVersionsForDate: Int,
    val baselinePlannedMinutes: Int,
    val activePlannedMinutes: Int,
    val plannedMinutesDelta: Int,
    val baselineItemCount: Int,
    val activeItemCount: Int,
    val completedActiveItemsCount: Int,
    val actualFocusedMinutes: Int,
    val hasRescheduledSinceBaseline: Boolean
)

/**
 * Repository managing versioned daily [StudyPlanEntity] records and their [PlanItemEntity]
 * schedules with atomic version activation and baseline-vs-active comparison.
 */
class StudyPlanRepository(
    private val database: HadafmandDatabase,
    private val studyPlanDao: StudyPlanDao,
    private val studySessionDao: StudySessionDao,
    private val calendarEngine: JalaliCalendarEngine,
    private val schoolClock: SchoolClock
) {

    fun observePlansForDate(planDateJalali: Int): Flow<List<StudyPlanWithItems>> {
        JalaliDateIntValidator.requireValid(planDateJalali, calendarEngine)
        return studyPlanDao.observePlansForDate(planDateJalali)
    }

    fun observeActivePlanForDate(planDateJalali: Int): Flow<StudyPlanWithItems?> {
        JalaliDateIntValidator.requireValid(planDateJalali, calendarEngine)
        return studyPlanDao.observeActivePlanForDate(planDateJalali)
    }

    suspend fun getPlanWithItems(studyPlanId: Long): StudyPlanWithItems? =
        studyPlanDao.getPlanWithItems(studyPlanId)

    suspend fun getPlansForDate(planDateJalali: Int): List<StudyPlanWithItems> {
        JalaliDateIntValidator.requireValid(planDateJalali, calendarEngine)
        return studyPlanDao.getPlansForDate(planDateJalali)
    }

    /**
     * Atomically creates a new versioned study plan for [planDateJalali] along with all of its
     * [PlanItemEntity] entries.
     *
     * When [activateImmediately] is `true`, any previously `ACTIVE` plan on the same date is
     * transitioned to `ARCHIVED_BASELINE` (if it was `INITIAL_BASELINE`) or `SUPERSEDED` so the
     * historical baseline is preserved intact for future comparisons.
     */
    suspend fun createPlanVersion(
        planDateJalali: Int,
        planType: StudyPlanType,
        items: List<PlanItemDraft>,
        generationReason: String? = null,
        activateImmediately: Boolean = true
    ): StudyPlanWithItems {
        JalaliDateIntValidator.requireValid(planDateJalali, calendarEngine)
        return database.withTransaction {
            val now = schoolClock.currentEpochUtcMillis()
            val nextVersion = (studyPlanDao.getMaxVersionNumberForDate(planDateJalali) ?: 0) + 1

            if (activateImmediately) {
                deactivateCurrentActivePlansForDate(planDateJalali, now)
            }

            val totalMinutes = items.sumOf { it.durationMinutes }
            val planEntity = StudyPlanEntity(
                planDateJalali = planDateJalali,
                versionNumber = nextVersion,
                planType = planType,
                planStatus = if (activateImmediately) StudyPlanStatus.ACTIVE else StudyPlanStatus.DRAFT,
                generationReason = generationReason?.trim()?.takeIf { it.isNotEmpty() },
                totalPlannedMinutes = totalMinutes,
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now
            )
            val planId = studyPlanDao.insertStudyPlan(planEntity)

            val itemEntities = items.map { draft ->
                PlanItemEntity(
                    studyPlanId = planId,
                    subjectId = draft.subjectId,
                    assignmentId = draft.assignmentId,
                    examId = draft.examId,
                    titleSnapshot = draft.titleSnapshot.trim(),
                    startMinuteOfDay = draft.startMinuteOfDay,
                    durationMinutes = draft.durationMinutes,
                    itemOrder = draft.itemOrder,
                    itemStatus = draft.itemStatus,
                    notes = draft.notes?.trim()?.takeIf { it.isNotEmpty() }
                )
            }
            if (itemEntities.isNotEmpty()) {
                studyPlanDao.insertPlanItems(itemEntities)
            }

            studyPlanDao.getPlanWithItems(planId)
                ?: throw IllegalStateException("Inserted StudyPlan id=$planId could not be reloaded")
        }
    }

    /**
     * Atomically activates an existing study plan version (e.g., promoting a `DRAFT` or rolling
     * back to a prior version) while archiving/superseding the previously active version on that date.
     */
    suspend fun activatePlanVersion(studyPlanId: Long): StudyPlanWithItems =
        database.withTransaction {
            val target = studyPlanDao.getPlanById(studyPlanId)
                ?: throw IllegalArgumentException("StudyPlan id=$studyPlanId does not exist")
            val now = maxOf(schoolClock.currentEpochUtcMillis(), target.createdAtUtcMillis)

            if (target.planStatus != StudyPlanStatus.ACTIVE) {
                deactivateCurrentActivePlansForDate(
                    planDateJalali = target.planDateJalali,
                    nowUtcMillis = now,
                    excludingPlanId = target.id
                )
                studyPlanDao.updatePlanStatus(
                    studyPlanId = target.id,
                    newStatus = StudyPlanStatus.ACTIVE,
                    updatedAtUtcMillis = now
                )
            }

            studyPlanDao.getPlanWithItems(target.id)
                ?: throw IllegalStateException("Activated StudyPlan id=$studyPlanId could not be reloaded")
        }

    suspend fun updatePlanItemStatus(
        planItemId: Long,
        status: PlanItemStatus,
        notes: String? = null
    ): Boolean = database.withTransaction {
        val existing = studyPlanDao.getPlanItemById(planItemId) ?: return@withTransaction false
        studyPlanDao.updatePlanItemStatus(
            planItemId = planItemId,
            status = status,
            notes = notes ?: existing.notes
        ) > 0
    }

    suspend fun getPlanItemById(planItemId: Long): PlanItemEntity? =
        studyPlanDao.getPlanItemById(planItemId)

    suspend fun deletePlanVersion(studyPlanId: Long): Boolean =
        studyPlanDao.deleteStudyPlanById(studyPlanId) > 0

    /**
     * Compares the preserved `INITIAL_BASELINE` plan version for [planDateJalali] against the
     * currently `ACTIVE` plan version (plus actual logged study minutes for that date).
     */
    suspend fun compareBaselineWithActive(planDateJalali: Int): BaselineVsActivePlanComparison {
        JalaliDateIntValidator.requireValid(planDateJalali, calendarEngine)
        return database.withTransaction {
            val allVersions = studyPlanDao.getPlansForDate(planDateJalali)
            val baseline = allVersions.firstOrNull {
                it.plan.planType == StudyPlanType.INITIAL_BASELINE
            }
            val active = allVersions.lastOrNull {
                it.plan.planStatus == StudyPlanStatus.ACTIVE
            }
            val actualMinutes = studySessionDao.getTotalFocusedMinutesForDate(planDateJalali)

            val baselineMinutes = baseline?.plan?.totalPlannedMinutes ?: 0
            val activeMinutes = active?.plan?.totalPlannedMinutes ?: 0
            val completedActiveCount = active?.items?.count {
                it.itemStatus == PlanItemStatus.DONE
            } ?: 0

            BaselineVsActivePlanComparison(
                planDateJalali = planDateJalali,
                baselinePlan = baseline,
                activePlan = active,
                totalVersionsForDate = allVersions.size,
                baselinePlannedMinutes = baselineMinutes,
                activePlannedMinutes = activeMinutes,
                plannedMinutesDelta = activeMinutes - baselineMinutes,
                baselineItemCount = baseline?.items?.size ?: 0,
                activeItemCount = active?.items?.size ?: 0,
                completedActiveItemsCount = completedActiveCount,
                actualFocusedMinutes = actualMinutes,
                hasRescheduledSinceBaseline = baseline != null &&
                    active != null &&
                    baseline.plan.id != active.plan.id
            )
        }
    }

    private suspend fun deactivateCurrentActivePlansForDate(
        planDateJalali: Int,
        nowUtcMillis: Long,
        excludingPlanId: Long? = null
    ) {
        val currentActives = studyPlanDao.getActivePlansForDate(planDateJalali)
        for (active in currentActives) {
            if (active.id == excludingPlanId) continue
            val nextStatus = if (active.planType == StudyPlanType.INITIAL_BASELINE) {
                StudyPlanStatus.ARCHIVED_BASELINE
            } else {
                StudyPlanStatus.SUPERSEDED
            }
            studyPlanDao.updatePlanStatus(
                studyPlanId = active.id,
                newStatus = nextStatus,
                updatedAtUtcMillis = maxOf(nowUtcMillis, active.createdAtUtcMillis)
            )
        }
    }
}
