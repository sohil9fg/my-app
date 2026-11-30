package com.hadafmand.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.hadafmand.app.data.local.entity.AssignmentEntity
import com.hadafmand.app.data.local.entity.AssignmentStatus
import kotlinx.coroutines.flow.Flow

@Dao
interface AssignmentDao {

    @Query("SELECT * FROM assignments ORDER BY dueDateJalali ASC, dueMinuteOfDay ASC, id ASC")
    fun observeAllAssignments(): Flow<List<AssignmentEntity>>

    @Query("SELECT * FROM assignments WHERE dueDateJalali = :dueDateJalali ORDER BY dueMinuteOfDay ASC, id ASC")
    fun observeAssignmentsByDate(dueDateJalali: Int): Flow<List<AssignmentEntity>>

    @Query("SELECT * FROM assignments WHERE status = :status ORDER BY dueDateJalali ASC, dueMinuteOfDay ASC")
    fun observeAssignmentsByStatus(status: AssignmentStatus): Flow<List<AssignmentEntity>>

    @Query("SELECT * FROM assignments WHERE subjectId = :subjectId ORDER BY dueDateJalali ASC")
    fun observeAssignmentsForSubject(subjectId: Long): Flow<List<AssignmentEntity>>

    @Query("SELECT * FROM assignments WHERE id = :id LIMIT 1")
    suspend fun getAssignmentById(id: Long): AssignmentEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAssignment(assignment: AssignmentEntity): Long

    @Update
    suspend fun updateAssignment(assignment: AssignmentEntity): Int

    @Query(
        """
        UPDATE assignments
        SET status = :status,
            actualMinutes = :actualMinutes,
            completedAtUtcMillis = :completedAtUtcMillis,
            updatedAtUtcMillis = :updatedAtUtcMillis
        WHERE id = :id
        """
    )
    suspend fun updateAssignmentStatus(
        id: Long,
        status: AssignmentStatus,
        actualMinutes: Int?,
        completedAtUtcMillis: Long?,
        updatedAtUtcMillis: Long
    ): Int

    @Query("DELETE FROM assignments WHERE id = :id")
    suspend fun deleteAssignmentById(id: Long): Int
}
