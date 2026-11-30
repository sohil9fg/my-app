package com.hadafmand.app.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.hadafmand.app.data.local.entity.ReminderEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface ReminderDao {

    @Query("SELECT * FROM reminders ORDER BY triggerAtUtcMillis ASC, id ASC")
    fun observeAllReminders(): Flow<List<ReminderEntity>>

    @Query("SELECT * FROM reminders WHERE isEnabled = 1 AND pendingWorkCancel = 0 ORDER BY triggerAtUtcMillis ASC")
    fun observeEnabledReminders(): Flow<List<ReminderEntity>>

    @Query("SELECT * FROM reminders WHERE pendingWorkCancel = 1 ORDER BY updatedAtUtcMillis ASC")
    fun observePendingCancellationReminders(): Flow<List<ReminderEntity>>

    @Query("SELECT * FROM reminders WHERE triggerDateJalali = :triggerDateJalali ORDER BY triggerAtUtcMillis ASC")
    fun observeRemindersByDate(triggerDateJalali: Int): Flow<List<ReminderEntity>>

    @Query("SELECT * FROM reminders WHERE id = :id LIMIT 1")
    suspend fun getReminderById(id: Long): ReminderEntity?

    @Query("SELECT * FROM reminders WHERE pendingWorkCancel = 1 ORDER BY updatedAtUtcMillis ASC")
    suspend fun getPendingCancellationReminders(): List<ReminderEntity>

    @Query(
        """
        SELECT * FROM reminders
        WHERE assignmentId IS NULL AND examId IS NULL AND planItemId IS NULL
        ORDER BY updatedAtUtcMillis ASC
        """
    )
    suspend fun getOrphanedReminders(): List<ReminderEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertReminder(reminder: ReminderEntity): Long

    @Update
    suspend fun updateReminder(reminder: ReminderEntity): Int

    @Query(
        """
        UPDATE reminders
        SET isEnabled = 0,
            pendingWorkCancel = 1,
            updatedAtUtcMillis = :updatedAtUtcMillis
        WHERE id = :id
        """
    )
    suspend fun markPendingWorkCancel(id: Long, updatedAtUtcMillis: Long): Int

    @Query(
        """
        UPDATE reminders
        SET isEnabled = 0,
            pendingWorkCancel = 1,
            updatedAtUtcMillis = :updatedAtUtcMillis
        WHERE assignmentId IS NULL
          AND examId IS NULL
          AND planItemId IS NULL
          AND (isEnabled = 1 OR pendingWorkCancel = 0)
        """
    )
    suspend fun markOrphanedRemindersPendingCancel(updatedAtUtcMillis: Long): Int

    @Query(
        """
        UPDATE reminders
        SET isEnabled = 0,
            pendingWorkCancel = 0,
            updatedAtUtcMillis = :updatedAtUtcMillis
        WHERE id = :id
        """
    )
    suspend fun confirmWorkCancelled(id: Long, updatedAtUtcMillis: Long): Int

    @Query(
        """
        UPDATE reminders
        SET isDelivered = 1,
            updatedAtUtcMillis = :updatedAtUtcMillis
        WHERE id = :id
        """
    )
    suspend fun markDelivered(id: Long, updatedAtUtcMillis: Long): Int

    @Query("DELETE FROM reminders WHERE id = :id")
    suspend fun deleteReminderById(id: Long): Int
}
