package com.hadafmand.app.core.work

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.WorkerParameters
import com.hadafmand.app.HadafmandApplication
import com.hadafmand.app.R
import com.hadafmand.app.data.local.entity.AssignmentStatus
import com.hadafmand.app.data.local.entity.PlanItemStatus
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.ReminderRepository
import com.hadafmand.app.data.repository.StudyPlanRepository
import kotlinx.coroutines.CancellationException

/**
 * Result of Step 3 (Worker-side ghost-notification guard) verifying the live Room state right
 * before displaying a local notification.
 */
sealed interface ReminderDeliveryEvaluation {
    data class Deliver(val reminderId: Long, val title: String, val body: String) : ReminderDeliveryEvaluation
    data class Suppress(val reason: String, val shouldConfirmCancelled: Boolean = false) : ReminderDeliveryEvaluation
}

/**
 * WorkManager worker for Hadafmand study/assignment/exam reminders implementing Step 3 of the
 * 4-step crash-safe reminder protocol:
 *
 * Before showing any notification, re-reads SQLite to confirm:
 * 1. The [com.hadafmand.app.data.local.entity.ReminderEntity] still exists, `isEnabled == true`,
 *    `isDelivered == false`, and `pendingWorkCancel == false`.
 * 2. Its owning record (`Assignment`, `Exam`, or `PlanItem`) still exists and is still active
 *    (e.g., assignment is NOT `COMPLETED` and plan item is NOT `DONE`).
 *
 * If any condition fails, suppresses the notification cleanly and prevents ghost notifications.
 */
class ReminderNotificationWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val reminderId = inputData.getLong(KEY_REMINDER_ID, -1L)
        if (reminderId <= 0L) return Result.success()

        val app = applicationContext as? HadafmandApplication ?: return Result.success()
        val container = app.container

        return try {
            val evaluation = evaluateReminderForDelivery(
                reminderId = reminderId,
                reminderRepository = container.reminderRepository,
                academicRepository = container.academicRepository,
                studyPlanRepository = container.studyPlanRepository
            )
            when (evaluation) {
                is ReminderDeliveryEvaluation.Suppress -> {
                    if (evaluation.shouldConfirmCancelled) {
                        container.reminderRepository.confirmWorkCancelled(reminderId)
                    }
                    NotificationManagerCompat.from(applicationContext).cancel(reminderId.toInt())
                    Result.success()
                }
                is ReminderDeliveryEvaluation.Deliver -> {
                    val posted = postAndMarkDelivered(
                        evaluation = evaluation,
                        reminderRepository = container.reminderRepository
                    ) {
                        postLocalNotificationIfPermitted(
                            context = applicationContext,
                            reminderId = evaluation.reminderId,
                            title = evaluation.title,
                            body = evaluation.body
                        )
                    }
                    if (posted) {
                        Result.success()
                    } else {
                        // Keep the DB row enabled and undelivered. Startup reconciliation retries
                        // after permission/channel settings change, without a background retry loop.
                        Result.success(Data.Builder().putString(KEY_DELIVERY_STATUS, "permission_blocked").build())
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            Result.retry()
        }
    }

    companion object {
        const val KEY_REMINDER_ID: String = "reminder_id"
        const val KEY_DELIVERY_STATUS: String = "delivery_status"
        const val CHANNEL_ID: String = "hadafmand_study_reminders"
        const val CHANNEL_NAME: String = "یادآورهای تحصیلی هدفمند"

        /**
         * Pure testable evaluation used both by [ReminderNotificationWorker.doWork] and
         * deterministic Robolectric crash/race tests.
         */
        suspend fun evaluateReminderForDelivery(
            reminderId: Long,
            reminderRepository: ReminderRepository,
            academicRepository: AcademicRepository,
            studyPlanRepository: StudyPlanRepository
        ): ReminderDeliveryEvaluation {
            val reminder = reminderRepository.getReminderById(reminderId)
                ?: return ReminderDeliveryEvaluation.Suppress("reminder_deleted")

            if (reminder.pendingWorkCancel) {
                return ReminderDeliveryEvaluation.Suppress(
                    reason = "pending_work_cancel",
                    shouldConfirmCancelled = true
                )
            }
            if (!reminder.isEnabled) {
                return ReminderDeliveryEvaluation.Suppress("reminder_disabled")
            }
            if (reminder.isDelivered) {
                return ReminderDeliveryEvaluation.Suppress("already_delivered")
            }

            // Re-verify owner existence & active status directly from Room
            return when {
                reminder.assignmentId != null -> {
                    val assignment = academicRepository.getAssignmentById(reminder.assignmentId)
                    if (assignment == null || assignment.status == AssignmentStatus.COMPLETED) {
                        reminderRepository.requestWorkCancellation(reminder.id)
                        ReminderDeliveryEvaluation.Suppress(
                            reason = "assignment_missing_or_completed",
                            shouldConfirmCancelled = true
                        )
                    } else {
                        ReminderDeliveryEvaluation.Deliver(
                            reminderId = reminder.id,
                            title = reminder.title,
                            body = "تکلیف ${assignment.subjectNameSnapshot}: ${assignment.title}"
                        )
                    }
                }
                reminder.examId != null -> {
                    val exam = academicRepository.getExamById(reminder.examId)
                    if (exam == null) {
                        reminderRepository.requestWorkCancellation(reminder.id)
                        ReminderDeliveryEvaluation.Suppress(
                            reason = "exam_missing",
                            shouldConfirmCancelled = true
                        )
                    } else {
                        ReminderDeliveryEvaluation.Deliver(
                            reminderId = reminder.id,
                            title = reminder.title,
                            body = "امتحان ${exam.subjectNameSnapshot}: ${exam.title}"
                        )
                    }
                }
                reminder.planItemId != null -> {
                    val item = studyPlanRepository.getPlanItemById(reminder.planItemId)
                    if (item == null || item.itemStatus == PlanItemStatus.DONE) {
                        reminderRepository.requestWorkCancellation(reminder.id)
                        ReminderDeliveryEvaluation.Suppress(
                            reason = "plan_item_missing_or_done",
                            shouldConfirmCancelled = true
                        )
                    } else {
                        ReminderDeliveryEvaluation.Deliver(
                            reminderId = reminder.id,
                            title = reminder.title,
                            body = "برنامه مطالعه: ${item.titleSnapshot}"
                        )
                    }
                }
                else -> {
                    reminderRepository.requestWorkCancellation(reminder.id)
                    ReminderDeliveryEvaluation.Suppress(
                        reason = "orphaned_reminder",
                        shouldConfirmCancelled = true
                    )
                }
            }
        }

        /** A blocked post is not delivery and remains eligible for explicit startup catch-up. */
        internal suspend fun postAndMarkDelivered(
            evaluation: ReminderDeliveryEvaluation.Deliver,
            reminderRepository: ReminderRepository,
            post: () -> Boolean
        ): Boolean {
            if (!post()) return false
            reminderRepository.markDelivered(evaluation.reminderId)
            return true
        }

        fun ensureNotificationChannel(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    ?: return
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    CHANNEL_NAME,
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "یادآورهای محلی تکالیف، امتحانات و برنامه مطالعه روزانه"
                }
                manager.createNotificationChannel(channel)
            }
        }

        fun postLocalNotificationIfPermitted(
            context: Context,
            reminderId: Long,
            title: String,
            body: String
        ): Boolean {
            ensureNotificationChannel(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return false
            }
            if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    ?: return false
                if (manager.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) {
                    return false
                }
            }
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(body)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setAutoCancel(true)
                .build()
            NotificationManagerCompat.from(context).notify(reminderId.toInt(), notification)
            return true
        }
    }
}
