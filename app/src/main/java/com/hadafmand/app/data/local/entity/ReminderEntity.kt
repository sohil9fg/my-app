package com.hadafmand.app.data.local.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Persistent reminder metadata record.
 *
 * Security & cancellation invariant:
 * All owner foreign keys ([assignmentId], [examId], [planItemId]) MUST be nullable with
 * `ON DELETE SET NULL`. Deleting a parent entity must never cascade-delete the reminder row,
 * ensuring [workRequestName] and [pendingWorkCancel] remain available for deterministic future
 * cancellation of scheduled background work.
 */
@Entity(
    tableName = "reminders",
    foreignKeys = [
        ForeignKey(
            entity = AssignmentEntity::class,
            parentColumns = ["id"],
            childColumns = ["assignmentId"],
            onDelete = ForeignKey.SET_NULL
        ),
        ForeignKey(
            entity = ExamEntity::class,
            parentColumns = ["id"],
            childColumns = ["examId"],
            onDelete = ForeignKey.SET_NULL
        ),
        ForeignKey(
            entity = PlanItemEntity::class,
            parentColumns = ["id"],
            childColumns = ["planItemId"],
            onDelete = ForeignKey.SET_NULL
        )
    ],
    indices = [
        Index(value = ["assignmentId"]),
        Index(value = ["examId"]),
        Index(value = ["planItemId"]),
        Index(value = ["triggerDateJalali"]),
        Index(value = ["pendingWorkCancel"]),
        Index(value = ["workRequestName"], unique = true)
    ]
)
data class ReminderEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val assignmentId: Long? = null,
    val examId: Long? = null,
    val planItemId: Long? = null,
    val title: String,
    val triggerDateJalali: Int,
    val triggerAtUtcMillis: Long,
    val workRequestName: String,
    val isEnabled: Boolean = true,
    val isDelivered: Boolean = false,
    val pendingWorkCancel: Boolean = false,
    val createdAtUtcMillis: Long,
    val updatedAtUtcMillis: Long
) {
    init {
        val ownerCount = countOwners(assignmentId, examId, planItemId)
        require(ownerCount <= 1) {
            "ReminderEntity cannot reference multiple owners simultaneously (got $ownerCount)"
        }
        if (ownerCount == 0) {
            require(!isEnabled) {
                "Orphaned ReminderEntity (0 owners) must have isEnabled = false"
            }
        }
        require(title.isNotBlank()) { "Reminder title must not be blank" }
        require(workRequestName.isNotBlank()) { "Reminder workRequestName must not be blank" }
        require(updatedAtUtcMillis >= createdAtUtcMillis) {
            "updatedAtUtcMillis ($updatedAtUtcMillis) cannot be earlier than createdAtUtcMillis ($createdAtUtcMillis)"
        }
    }

    companion object {
        fun countOwners(
            assignmentId: Long?,
            examId: Long?,
            planItemId: Long?
        ): Int = listOfNotNull(assignmentId, examId, planItemId).size
    }
}
