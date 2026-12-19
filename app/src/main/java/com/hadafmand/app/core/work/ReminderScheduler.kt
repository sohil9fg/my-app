package com.hadafmand.app.core.work

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.data.local.entity.AssignmentStatus
import com.hadafmand.app.data.local.entity.PlanItemStatus
import com.hadafmand.app.data.local.entity.ReminderEntity
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.ReminderRepository
import com.hadafmand.app.data.repository.StudyPlanRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Summary of a startup or on-demand reminder reconciliation pass.
 */
data class ReminderReconciliationReport(
    val cancelledWorkCount: Int,
    val deletedStaleRemindersCount: Int,
    val ensuredActiveWorkCount: Int,
    val overdueCatchUpCount: Int = 0
)

/**
 * Coordinates the 4-step crash-safe Reminder lifecycle across Room ([ReminderRepository]) and
 * Android [WorkManager]:
 * 1. Persist DB changes inside a Room transaction FIRST.
 * 2. Schedule or cancel [WorkManager] unique work strictly AFTER DB commit.
 * 3. [ReminderNotificationWorker] re-validates DB state right before notifying.
 * 4. [reconcileRemindersOnStartup] reconciles any crash window between DB commit and WorkManager.
 */
class ReminderScheduler(
    private val context: Context,
    private val reminderRepository: ReminderRepository,
    private val academicRepository: AcademicRepository,
    private val studyPlanRepository: StudyPlanRepository,
    private val schoolClock: SchoolClock,
    private val workManagerProvider: () -> WorkManager = { WorkManager.getInstance(context.applicationContext) },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val schedulerMutex = Mutex()

    suspend fun scheduleReminder(
        title: String,
        triggerDateJalali: Int,
        triggerAtUtcMillis: Long,
        assignmentId: Long? = null,
        examId: Long? = null,
        planItemId: Long? = null
    ): ReminderEntity = withContext(ioDispatcher) {
        schedulerMutex.withLock {
            val workRequestName = buildUniqueWorkName(
                assignmentId = assignmentId,
                examId = examId,
                planItemId = planItemId,
                triggerAtUtcMillis = triggerAtUtcMillis
            )
            // Step 1: Commit reminder row in Room first
            val saved = reminderRepository.createReminder(
                title = title,
                triggerDateJalali = triggerDateJalali,
                triggerAtUtcMillis = triggerAtUtcMillis,
                workRequestName = workRequestName,
                assignmentId = assignmentId,
                examId = examId,
                planItemId = planItemId,
                isEnabled = true
            )
            // Step 2: Enqueue WorkManager strictly AFTER Room commit
            enqueueUniqueReminderWork(saved)
            saved
        }
    }

    suspend fun cancelReminder(reminderId: Long): Boolean = withContext(ioDispatcher) {
        schedulerMutex.withLock {
            val existing = reminderRepository.getReminderById(reminderId) ?: return@withLock false
            // Step 1: Persist pendingWorkCancel = true & isEnabled = false in Room
            val marked = reminderRepository.requestWorkCancellation(reminderId)
            if (!marked) return@withLock false
            // Step 2: Cancel WorkManager & Notification AFTER commit, then confirm cancelled
            cancelWorkAndNotification(existing)
            reminderRepository.confirmWorkCancelled(reminderId)
            true
        }
    }

    /**
     * Cancels all reminders linked to an owner (e.g., when an assignment is completed or deleted)
     * strictly following DB-first -> post-commit WorkManager cancellation.
     */
    suspend fun cancelRemindersForOwner(
        assignmentId: Long? = null,
        examId: Long? = null,
        planItemId: Long? = null
    ): Int = withContext(ioDispatcher) {
        schedulerMutex.withLock {
            val all = reminderRepository.observeAllReminders().first()
            val matching = all.filter { reminder ->
                (assignmentId != null && reminder.assignmentId == assignmentId) ||
                    (examId != null && reminder.examId == examId) ||
                    (planItemId != null && reminder.planItemId == planItemId)
            }
            var cancelled = 0
            for (reminder in matching) {
                reminderRepository.requestWorkCancellation(reminder.id)
                cancelWorkAndNotification(reminder)
                reminderRepository.confirmWorkCancelled(reminder.id)
                cancelled++
            }
            // Also cancel any orphaned rows whose BEFORE DELETE trigger already cleared the FK
            val pending = reminderRepository.getPendingCancellationReminders()
            for (orphan in pending) {
                cancelWorkAndNotification(orphan)
                reminderRepository.confirmWorkCancelled(orphan.id)
                cancelled++
            }
            cancelled
        }
    }

    /**
     * Step 4: Startup reconciliation recovering cleanly from crashes occurring between Room
     * commit and WorkManager cancellation/scheduling.
     */
    suspend fun reconcileRemindersOnStartup(): ReminderReconciliationReport = withContext(ioDispatcher) {
        schedulerMutex.withLock {
            try {
                reminderRepository.markOrphanedRemindersForCancellation()
                val all = reminderRepository.observeAllReminders().first()

                var cancelledWork = 0
                var deletedStale = 0
                var ensuredActive = 0
                var overdueCatchUp = 0
                val now = schoolClock.currentEpochUtcMillis()

                for (reminder in all) {
                    val ownerValid = isOwnerStillActive(reminder)
                    if (!ownerValid || !reminder.isEnabled || reminder.pendingWorkCancel) {
                        cancelWorkAndNotification(reminder)
                        if (reminder.pendingWorkCancel) {
                            reminderRepository.confirmWorkCancelled(reminder.id)
                        }
                        cancelledWork++
                        // Clean up orphaned/cancelled rows that have no owner left
                        if (ReminderEntity.countOwners(reminder.assignmentId, reminder.examId, reminder.planItemId) == 0) {
                            if (reminderRepository.deleteReminder(reminder.id)) {
                                deletedStale++
                            }
                        }
                    } else if (!reminder.isDelivered) {
                        // Catch-up policy: deliver every enabled, still-owned, undelivered reminder
                        // once at the next reconciliation, even when its trigger passed during a crash.
                        // The Worker rechecks the owner and permission before posting.
                        enqueueUniqueReminderWork(reminder, keepExisting = true)
                        ensuredActive++
                        if (reminder.triggerAtUtcMillis <= now) overdueCatchUp++
                    }
                }

                ReminderReconciliationReport(
                    cancelledWorkCount = cancelledWork,
                    deletedStaleRemindersCount = deletedStale,
                    ensuredActiveWorkCount = ensuredActive,
                    overdueCatchUpCount = overdueCatchUp
                )
            } catch (ce: CancellationException) {
                throw ce
            }
        }
    }

    private suspend fun isOwnerStillActive(reminder: ReminderEntity): Boolean {
        return when {
            reminder.assignmentId != null -> {
                val assignment = academicRepository.getAssignmentById(reminder.assignmentId)
                assignment != null && assignment.status != AssignmentStatus.COMPLETED
            }
            reminder.examId != null -> {
                academicRepository.getExamById(reminder.examId) != null
            }
            reminder.planItemId != null -> {
                val item = studyPlanRepository.getPlanItemById(reminder.planItemId)
                item != null && item.itemStatus != PlanItemStatus.DONE
            }
            else -> false
        }
    }

    private fun enqueueUniqueReminderWork(reminder: ReminderEntity, keepExisting: Boolean = false) {
        val delayMillis = maxOf(0L, reminder.triggerAtUtcMillis - schoolClock.currentEpochUtcMillis())
        val inputData = Data.Builder()
            .putLong(ReminderNotificationWorker.KEY_REMINDER_ID, reminder.id)
            .build()
        val request = OneTimeWorkRequestBuilder<ReminderNotificationWorker>()
            .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
            .setInputData(inputData)
            .addTag(reminder.workRequestName)
            .addTag(TAG_ALL_REMINDERS)
            .build()

        workManagerProvider().enqueueUniqueWork(
            reminder.workRequestName,
            if (keepExisting) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE,
            request
        )
    }

    private fun cancelWorkAndNotification(reminder: ReminderEntity) {
        val wm = workManagerProvider()
        wm.cancelUniqueWork(reminder.workRequestName)
        wm.cancelAllWorkByTag(reminder.workRequestName)
        runCatching {
            NotificationManagerCompat.from(context.applicationContext).cancel(reminder.id.toInt())
        }
    }

    companion object {
        const val TAG_ALL_REMINDERS: String = "hadafmand_reminders"

        fun buildUniqueWorkName(
            assignmentId: Long? = null,
            examId: Long? = null,
            planItemId: Long? = null,
            triggerAtUtcMillis: Long
        ): String {
            val prefix = when {
                assignmentId != null -> "reminder_assignment_${assignmentId}"
                examId != null -> "reminder_exam_${examId}"
                planItemId != null -> "reminder_planitem_${planItemId}"
                else -> "reminder_generic"
            }
            return "${prefix}_$triggerAtUtcMillis"
        }
    }
}
