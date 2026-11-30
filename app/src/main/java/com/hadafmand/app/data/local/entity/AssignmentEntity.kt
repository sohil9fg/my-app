package com.hadafmand.app.data.local.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

enum class AssignmentStatus {
    PENDING,
    IN_PROGRESS,
    COMPLETED,
    MISSED
}

enum class AssignmentPriority {
    LOW,
    MEDIUM,
    HIGH,
    URGENT
}

/**
 * Student homework/assignment entity.
 *
 * Uses nullable [subjectId] with `ON DELETE SET NULL` alongside [subjectNameSnapshot]
 * so assignment history remains fully readable even after permanent subject deletion.
 */
@Entity(
    tableName = "assignments",
    foreignKeys = [
        ForeignKey(
            entity = SubjectEntity::class,
            parentColumns = ["id"],
            childColumns = ["subjectId"],
            onDelete = ForeignKey.SET_NULL
        )
    ],
    indices = [
        Index(value = ["subjectId"]),
        Index(value = ["dueDateJalali"]),
        Index(value = ["status", "dueDateJalali"])
    ]
)
data class AssignmentEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val subjectId: Long? = null,
    val subjectNameSnapshot: String,
    val title: String,
    val description: String? = null,
    val dueDateJalali: Int,
    val dueMinuteOfDay: Int? = null,
    val priority: AssignmentPriority = AssignmentPriority.MEDIUM,
    val status: AssignmentStatus = AssignmentStatus.PENDING,
    val estimatedMinutes: Int? = null,
    val actualMinutes: Int? = null,
    val completedAtUtcMillis: Long? = null,
    val createdAtUtcMillis: Long,
    val updatedAtUtcMillis: Long
) {
    init {
        require(subjectNameSnapshot.isNotBlank()) { "subjectNameSnapshot must not be blank" }
        require(title.isNotBlank()) { "Assignment title must not be blank" }
        if (dueMinuteOfDay != null) {
            require(dueMinuteOfDay in 0..1439) {
                "dueMinuteOfDay $dueMinuteOfDay must be in 0..1439"
            }
        }
        if (estimatedMinutes != null) {
            require(estimatedMinutes > 0) {
                "estimatedMinutes must be > 0, got $estimatedMinutes"
            }
        }
        if (actualMinutes != null) {
            require(actualMinutes >= 0) {
                "actualMinutes must be >= 0, got $actualMinutes"
            }
        }
        require(updatedAtUtcMillis >= createdAtUtcMillis) {
            "updatedAtUtcMillis ($updatedAtUtcMillis) cannot be earlier than createdAtUtcMillis ($createdAtUtcMillis)"
        }
    }
}
