package com.hadafmand.app.data.local.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Actual completed study session log used as the ground truth for comparing planned
 * study blocks against real student performance.
 *
 * All parent foreign keys are nullable with `ON DELETE SET NULL` and [subjectNameSnapshot]
 * is preserved so historical study analytics survive parent deletions.
 */
@Entity(
    tableName = "study_sessions",
    foreignKeys = [
        ForeignKey(
            entity = SubjectEntity::class,
            parentColumns = ["id"],
            childColumns = ["subjectId"],
            onDelete = ForeignKey.SET_NULL
        ),
        ForeignKey(
            entity = PlanItemEntity::class,
            parentColumns = ["id"],
            childColumns = ["planItemId"],
            onDelete = ForeignKey.SET_NULL
        ),
        ForeignKey(
            entity = AssignmentEntity::class,
            parentColumns = ["id"],
            childColumns = ["assignmentId"],
            onDelete = ForeignKey.SET_NULL
        )
    ],
    indices = [
        Index(value = ["subjectId"]),
        Index(value = ["planItemId"]),
        Index(value = ["assignmentId"]),
        Index(value = ["sessionDateJalali"])
    ]
)
data class StudySessionEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val subjectId: Long? = null,
    val planItemId: Long? = null,
    val assignmentId: Long? = null,
    val sessionDateJalali: Int,
    val subjectNameSnapshot: String,
    val startedAtUtcMillis: Long,
    val endedAtUtcMillis: Long,
    val focusedMinutes: Int,
    val selfFocusRating: Int? = null,
    val notes: String? = null
) {
    init {
        require(subjectNameSnapshot.isNotBlank()) { "subjectNameSnapshot must not be blank" }
        require(endedAtUtcMillis >= startedAtUtcMillis) {
            "endedAtUtcMillis ($endedAtUtcMillis) cannot be earlier than startedAtUtcMillis ($startedAtUtcMillis)"
        }
        require(focusedMinutes > 0) {
            "focusedMinutes must be > 0, got $focusedMinutes"
        }
        if (selfFocusRating != null) {
            require(selfFocusRating in 1..5) {
                "selfFocusRating $selfFocusRating must be in 1..5"
            }
        }
    }
}
