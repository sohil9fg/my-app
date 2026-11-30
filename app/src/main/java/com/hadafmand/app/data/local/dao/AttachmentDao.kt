package com.hadafmand.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.hadafmand.app.data.local.entity.AttachmentEntity
import com.hadafmand.app.data.local.entity.AttachmentLifecycleState
import kotlinx.coroutines.flow.Flow

@Dao
interface AttachmentDao {

    @Query("SELECT * FROM attachments ORDER BY createdAtUtcMillis DESC, id DESC")
    fun observeAllAttachments(): Flow<List<AttachmentEntity>>

    @Query("SELECT * FROM attachments WHERE assignmentId = :assignmentId ORDER BY createdAtUtcMillis DESC")
    fun observeAttachmentsForAssignment(assignmentId: Long): Flow<List<AttachmentEntity>>

    @Query("SELECT * FROM attachments WHERE examId = :examId ORDER BY createdAtUtcMillis DESC")
    fun observeAttachmentsForExam(examId: Long): Flow<List<AttachmentEntity>>

    @Query("SELECT * FROM attachments WHERE classSessionId = :classSessionId ORDER BY createdAtUtcMillis DESC")
    fun observeAttachmentsForClassSession(classSessionId: Long): Flow<List<AttachmentEntity>>

    @Query("SELECT * FROM attachments WHERE studyPlanId = :studyPlanId ORDER BY createdAtUtcMillis DESC")
    fun observeAttachmentsForStudyPlan(studyPlanId: Long): Flow<List<AttachmentEntity>>

    @Query("SELECT * FROM attachments WHERE lifecycleState = :state ORDER BY updatedAtUtcMillis ASC")
    fun observeAttachmentsByLifecycleState(state: AttachmentLifecycleState): Flow<List<AttachmentEntity>>

    @Query("SELECT * FROM attachments WHERE id = :id LIMIT 1")
    suspend fun getAttachmentById(id: Long): AttachmentEntity?

    @Query("SELECT COUNT(*) FROM attachments WHERE relativeFilePath = :relativeFilePath")
    suspend fun countAllReferencesForPath(relativeFilePath: String): Int

    @Query("SELECT COUNT(*) FROM attachments WHERE relativeFilePath = :relativeFilePath AND lifecycleState = 'ACTIVE'")
    suspend fun countActiveReferencesForPath(relativeFilePath: String): Int

    @Query(
        """
        SELECT * FROM attachments
        WHERE assignmentId IS NULL
          AND examId IS NULL
          AND classSessionId IS NULL
          AND studyPlanId IS NULL
        ORDER BY updatedAtUtcMillis ASC
        """
    )
    suspend fun getOrphanedAttachments(): List<AttachmentEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAttachment(attachment: AttachmentEntity): Long

    @Update
    suspend fun updateAttachment(attachment: AttachmentEntity): Int

    @Query(
        """
        UPDATE attachments
        SET lifecycleState = :newState,
            updatedAtUtcMillis = :updatedAtUtcMillis
        WHERE id = :id
        """
    )
    suspend fun updateLifecycleState(
        id: Long,
        newState: AttachmentLifecycleState,
        updatedAtUtcMillis: Long
    ): Int

    @Query(
        """
        UPDATE attachments
        SET lifecycleState = 'PENDING_DELETE',
            updatedAtUtcMillis = :updatedAtUtcMillis
        WHERE assignmentId IS NULL
          AND examId IS NULL
          AND classSessionId IS NULL
          AND studyPlanId IS NULL
          AND lifecycleState != 'PENDING_DELETE'
        """
    )
    suspend fun markOrphanedAttachmentsPendingDelete(updatedAtUtcMillis: Long): Int

    @Query("DELETE FROM attachments WHERE id = :id")
    suspend fun deleteAttachmentById(id: Long): Int
}
