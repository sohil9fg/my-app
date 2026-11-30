package com.hadafmand.app.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

enum class StudyPlanType {
    INITIAL_BASELINE,
    RESCHEDULED_ADAPTIVE,
    EXAM_INTENSIVE,
    MANUAL_CUSTOM
}

enum class StudyPlanStatus {
    ACTIVE,
    ARCHIVED_BASELINE,
    SUPERSEDED,
    DRAFT
}

/**
 * Versioned daily study plan entity.
 *
 * Enforces `UNIQUE(planDateJalali, versionNumber)` so multiple immutable plan versions
 * (initial baseline and subsequent rescheduled revisions) can coexist for the same date
 * and be compared cleanly.
 */
@Entity(
    tableName = "study_plans",
    indices = [
        Index(value = ["planDateJalali", "versionNumber"], unique = true),
        Index(value = ["planDateJalali", "planStatus"])
    ]
)
data class StudyPlanEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val planDateJalali: Int,
    val versionNumber: Int,
    val planType: StudyPlanType,
    val planStatus: StudyPlanStatus,
    val generationReason: String? = null,
    val totalPlannedMinutes: Int,
    val createdAtUtcMillis: Long,
    val updatedAtUtcMillis: Long
) {
    init {
        require(versionNumber >= 1) {
            "versionNumber must be >= 1, got $versionNumber"
        }
        require(totalPlannedMinutes >= 0) {
            "totalPlannedMinutes must be >= 0, got $totalPlannedMinutes"
        }
        require(updatedAtUtcMillis >= createdAtUtcMillis) {
            "updatedAtUtcMillis ($updatedAtUtcMillis) cannot be earlier than createdAtUtcMillis ($createdAtUtcMillis)"
        }
    }
}
