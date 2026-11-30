package com.hadafmand.app.data.local.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

enum class PlanItemStatus {
    PLANNED,
    DONE,
    SKIPPED,
    POSTPONED
}

/**
 * Individual study block inside a versioned [StudyPlanEntity].
 *
 * - Owning [studyPlanId] uses `ON DELETE CASCADE` since items belong strictly to their plan version.
 * - Optional references ([subjectId], [assignmentId], [examId]) are nullable with `ON DELETE SET NULL`
 *   so deleting a subject, assignment, or exam never erases the historical [titleSnapshot].
 */
@Entity(
    tableName = "plan_items",
    foreignKeys = [
        ForeignKey(
            entity = StudyPlanEntity::class,
            parentColumns = ["id"],
            childColumns = ["studyPlanId"],
            onDelete = ForeignKey.CASCADE
        ),
        ForeignKey(
            entity = SubjectEntity::class,
            parentColumns = ["id"],
            childColumns = ["subjectId"],
            onDelete = ForeignKey.SET_NULL
        ),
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
        )
    ],
    indices = [
        Index(value = ["studyPlanId", "itemOrder"]),
        Index(value = ["subjectId"]),
        Index(value = ["assignmentId"]),
        Index(value = ["examId"])
    ]
)
data class PlanItemEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val studyPlanId: Long,
    val subjectId: Long? = null,
    val assignmentId: Long? = null,
    val examId: Long? = null,
    val titleSnapshot: String,
    val startMinuteOfDay: Int,
    val durationMinutes: Int,
    val itemOrder: Int,
    val itemStatus: PlanItemStatus = PlanItemStatus.PLANNED,
    val notes: String? = null
) {
    init {
        require(studyPlanId > 0L) { "studyPlanId must be positive, got $studyPlanId" }
        require(titleSnapshot.isNotBlank()) { "PlanItem titleSnapshot must not be blank" }
        require(startMinuteOfDay in 0..1439) {
            "startMinuteOfDay $startMinuteOfDay must be in 0..1439"
        }
        require(durationMinutes > 0) {
            "durationMinutes must be > 0, got $durationMinutes"
        }
        require(itemOrder >= 0) {
            "itemOrder must be >= 0, got $itemOrder"
        }
    }
}
