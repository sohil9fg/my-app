package com.hadafmand.app.data.repository

import androidx.room.withTransaction
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.JalaliDateIntValidator
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.data.local.dao.ReminderDao
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.entity.ReminderEntity
import kotlinx.coroutines.flow.Flow

/**
 * Repository managing persistent [ReminderEntity] metadata, exact single-owner enforcement on
 * creation (mirrored by SQLite `BEFORE INSERT`/`BEFORE UPDATE` triggers), and deterministic
 * cancellation flags (`pendingWorkCancel`, `workRequestName`).
 *
 * Intentionally does NOT schedule WorkManager tasks or post Android notifications;
 * actual WorkManager workers will be wired in subsequent phases.
 */
class ReminderRepository(
    private val database: HadafmandDatabase,
    private val reminderDao: ReminderDao,
    private val calendarEngine: JalaliCalendarEngine,
    private val schoolClock: SchoolClock
) {

    fun observeAllReminders(): Flow<List<ReminderEntity>> = reminderDao.observeAllReminders()

    fun observeEnabledReminders(): Flow<List<ReminderEntity>> = reminderDao.observeEnabledReminders()

    fun observePendingCancellationReminders(): Flow<List<ReminderEntity>> =
        reminderDao.observePendingCancellationReminders()

    fun observeRemindersByDate(triggerDateJalali: Int): Flow<List<ReminderEntity>> {
        JalaliDateIntValidator.requireValid(triggerDateJalali, calendarEngine)
        return reminderDao.observeRemindersByDate(triggerDateJalali)
    }

    suspend fun getReminderById(id: Long): ReminderEntity? = reminderDao.getReminderById(id)

    suspend fun getPendingCancellationReminders(): List<ReminderEntity> =
        reminderDao.getPendingCancellationReminders()

    suspend fun getOrphanedReminders(): List<ReminderEntity> = reminderDao.getOrphanedReminders()

    suspend fun createReminder(
        title: String,
        triggerDateJalali: Int,
        triggerAtUtcMillis: Long,
        workRequestName: String,
        assignmentId: Long? = null,
        examId: Long? = null,
        planItemId: Long? = null,
        isEnabled: Boolean = true
    ): ReminderEntity {
        val ownerCount = ReminderEntity.countOwners(
            assignmentId = assignmentId,
            examId = examId,
            planItemId = planItemId
        )
        require(ownerCount == 1) {
            "Reminder must reference exactly one owner (assignmentId, examId, or planItemId); found $ownerCount"
        }
        JalaliDateIntValidator.requireValid(triggerDateJalali, calendarEngine)
        return database.withTransaction {
            val now = schoolClock.currentEpochUtcMillis()
            val entity = ReminderEntity(
                assignmentId = assignmentId,
                examId = examId,
                planItemId = planItemId,
                title = title.trim(),
                triggerDateJalali = triggerDateJalali,
                triggerAtUtcMillis = triggerAtUtcMillis,
                workRequestName = workRequestName.trim(),
                isEnabled = isEnabled,
                isDelivered = false,
                pendingWorkCancel = false,
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now
            )
            val id = reminderDao.insertReminder(entity)
            entity.copy(id = id)
        }
    }

    suspend fun updateReminder(reminder: ReminderEntity): ReminderEntity {
        require(reminder.id > 0L) { "Reminder id must be positive for update" }
        val newOwnerCount = ReminderEntity.countOwners(
            assignmentId = reminder.assignmentId,
            examId = reminder.examId,
            planItemId = reminder.planItemId
        )
        require(newOwnerCount <= 1) {
            "Reminder cannot reference multiple owners simultaneously; found $newOwnerCount"
        }
        if (newOwnerCount == 0) {
            require(!reminder.isEnabled) {
                "Orphaned reminder (0 owners) cannot be enabled"
            }
        }
        JalaliDateIntValidator.requireValid(reminder.triggerDateJalali, calendarEngine)
        return database.withTransaction {
            val existing = reminderDao.getReminderById(reminder.id)
                ?: throw IllegalArgumentException("Reminder id=${reminder.id} does not exist")
            val existingOwnerCount = ReminderEntity.countOwners(
                assignmentId = existing.assignmentId,
                examId = existing.examId,
                planItemId = existing.planItemId
            )
            require(existingOwnerCount == 0 || newOwnerCount == 1) {
                "Cannot manually detach an owned reminder to zero owners via updateReminder"
            }
            val now = maxOf(schoolClock.currentEpochUtcMillis(), existing.createdAtUtcMillis)
            val updated = reminder.copy(
                title = reminder.title.trim(),
                workRequestName = reminder.workRequestName.trim(),
                createdAtUtcMillis = existing.createdAtUtcMillis,
                updatedAtUtcMillis = now
            )
            reminderDao.updateReminder(updated)
            updated
        }
    }

    suspend fun requestWorkCancellation(id: Long): Boolean = database.withTransaction {
        val existing = reminderDao.getReminderById(id) ?: return@withTransaction false
        val now = maxOf(schoolClock.currentEpochUtcMillis(), existing.createdAtUtcMillis)
        reminderDao.markPendingWorkCancel(id = id, updatedAtUtcMillis = now) > 0
    }

    /**
     * Marks reminders whose owning entity was deleted (`ON DELETE SET NULL` left all owner FKs
     * null) as `pendingWorkCancel = true` and `isEnabled = false` while keeping `workRequestName`
     * intact for future WorkManager cancellation.
     */
    suspend fun markOrphanedRemindersForCancellation(): Int = database.withTransaction {
        val now = schoolClock.currentEpochUtcMillis()
        reminderDao.markOrphanedRemindersPendingCancel(updatedAtUtcMillis = now)
    }

    suspend fun confirmWorkCancelled(id: Long): Boolean = database.withTransaction {
        val existing = reminderDao.getReminderById(id) ?: return@withTransaction false
        val now = maxOf(schoolClock.currentEpochUtcMillis(), existing.createdAtUtcMillis)
        reminderDao.confirmWorkCancelled(id = id, updatedAtUtcMillis = now) > 0
    }

    suspend fun markDelivered(id: Long): Boolean = database.withTransaction {
        val existing = reminderDao.getReminderById(id) ?: return@withTransaction false
        val now = maxOf(schoolClock.currentEpochUtcMillis(), existing.createdAtUtcMillis)
        reminderDao.markDelivered(id = id, updatedAtUtcMillis = now) > 0
    }

    suspend fun deleteReminder(id: Long): Boolean = reminderDao.deleteReminderById(id) > 0
}
