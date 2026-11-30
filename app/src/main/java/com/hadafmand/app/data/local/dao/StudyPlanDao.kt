package com.hadafmand.app.data.local.dao

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Relation
import androidx.room.Transaction
import androidx.room.Update
import com.hadafmand.app.data.local.entity.PlanItemEntity
import com.hadafmand.app.data.local.entity.PlanItemStatus
import com.hadafmand.app.data.local.entity.StudyPlanEntity
import com.hadafmand.app.data.local.entity.StudyPlanStatus
import kotlinx.coroutines.flow.Flow

data class StudyPlanWithItems(
    @Embedded
    val plan: StudyPlanEntity,
    @Relation(
        parentColumn = "id",
        entityColumn = "studyPlanId"
    )
    val items: List<PlanItemEntity>
) {
    val orderedItems: List<PlanItemEntity>
        get() = items.sortedBy { it.itemOrder }
}

@Dao
interface StudyPlanDao {

    @Transaction
    @Query("SELECT * FROM study_plans WHERE planDateJalali = :planDateJalali ORDER BY versionNumber ASC")
    fun observePlansForDate(planDateJalali: Int): Flow<List<StudyPlanWithItems>>

    @Transaction
    @Query(
        """
        SELECT * FROM study_plans
        WHERE planDateJalali = :planDateJalali AND planStatus = 'ACTIVE'
        ORDER BY versionNumber DESC
        LIMIT 1
        """
    )
    fun observeActivePlanForDate(planDateJalali: Int): Flow<StudyPlanWithItems?>

    @Transaction
    @Query("SELECT * FROM study_plans WHERE planDateJalali = :planDateJalali ORDER BY versionNumber ASC")
    suspend fun getPlansForDate(planDateJalali: Int): List<StudyPlanWithItems>

    @Transaction
    @Query("SELECT * FROM study_plans WHERE id = :studyPlanId LIMIT 1")
    suspend fun getPlanWithItems(studyPlanId: Long): StudyPlanWithItems?

    @Query("SELECT * FROM study_plans WHERE id = :studyPlanId LIMIT 1")
    suspend fun getPlanById(studyPlanId: Long): StudyPlanEntity?

    @Query("SELECT MAX(versionNumber) FROM study_plans WHERE planDateJalali = :planDateJalali")
    suspend fun getMaxVersionNumberForDate(planDateJalali: Int): Int?

    @Query("SELECT * FROM study_plans WHERE planDateJalali = :planDateJalali AND planStatus = 'ACTIVE'")
    suspend fun getActivePlansForDate(planDateJalali: Int): List<StudyPlanEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertStudyPlan(plan: StudyPlanEntity): Long

    @Update
    suspend fun updateStudyPlan(plan: StudyPlanEntity): Int

    @Query("UPDATE study_plans SET planStatus = :newStatus, updatedAtUtcMillis = :updatedAtUtcMillis WHERE id = :studyPlanId")
    suspend fun updatePlanStatus(
        studyPlanId: Long,
        newStatus: StudyPlanStatus,
        updatedAtUtcMillis: Long
    ): Int

    @Query("DELETE FROM study_plans WHERE id = :studyPlanId")
    suspend fun deleteStudyPlanById(studyPlanId: Long): Int

    // PlanItem operations managed within StudyPlanDao
    @Query("SELECT * FROM plan_items WHERE studyPlanId = :studyPlanId ORDER BY itemOrder ASC, startMinuteOfDay ASC")
    fun observeItemsForPlan(studyPlanId: Long): Flow<List<PlanItemEntity>>

    @Query("SELECT * FROM plan_items WHERE id = :planItemId LIMIT 1")
    suspend fun getPlanItemById(planItemId: Long): PlanItemEntity?

    @Query("SELECT * FROM plan_items WHERE studyPlanId = :studyPlanId ORDER BY itemOrder ASC, startMinuteOfDay ASC")
    suspend fun getItemsForPlan(studyPlanId: Long): List<PlanItemEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertPlanItem(item: PlanItemEntity): Long

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertPlanItems(items: List<PlanItemEntity>): List<Long>

    @Update
    suspend fun updatePlanItem(item: PlanItemEntity): Int

    @Query("UPDATE plan_items SET itemStatus = :status, notes = :notes WHERE id = :planItemId")
    suspend fun updatePlanItemStatus(planItemId: Long, status: PlanItemStatus, notes: String?): Int

    @Query("DELETE FROM plan_items WHERE id = :planItemId")
    suspend fun deletePlanItemById(planItemId: Long): Int
}
