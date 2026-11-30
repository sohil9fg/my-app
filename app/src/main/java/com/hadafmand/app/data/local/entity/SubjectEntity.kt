package com.hadafmand.app.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Academic subject entity with soft-archiving support (`isArchived`).
 *
 * Permanent deletion is isolated from historical records (Assignments, Exams, PlanItems,
 * StudySessions) via `ON DELETE SET NULL` and explicit snapshot columns on child entities.
 */
@Entity(
    tableName = "subjects",
    indices = [
        Index(value = ["isArchived"]),
        Index(value = ["title"])
    ]
)
data class SubjectEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val title: String,
    val colorHex: String,
    val teacherName: String? = null,
    val importanceWeight: Int = 3,
    val difficultyLevel: Int = 3,
    val isArchived: Boolean = false,
    val createdAtUtcMillis: Long,
    val updatedAtUtcMillis: Long
) {
    init {
        require(title.replace('\u00A0', ' ').isNotBlank()) { "Subject title must not be blank" }
        require(title.length <= MAX_TITLE_LENGTH) {
            "Subject title length ${title.length} exceeds maximum allowed $MAX_TITLE_LENGTH characters"
        }
        require(COLOR_HEX_REGEX.matches(colorHex)) {
            "Subject colorHex '$colorHex' must be a valid #RRGGBB or #AARRGGBB hex color"
        }
        require(importanceWeight in 1..5) {
            "importanceWeight $importanceWeight must be in 1..5"
        }
        require(difficultyLevel in 1..5) {
            "difficultyLevel $difficultyLevel must be in 1..5"
        }
        require(updatedAtUtcMillis >= createdAtUtcMillis) {
            "updatedAtUtcMillis ($updatedAtUtcMillis) cannot be earlier than createdAtUtcMillis ($createdAtUtcMillis)"
        }
    }

    companion object {
        const val MAX_TITLE_LENGTH: Int = 256
        private val COLOR_HEX_REGEX = Regex("^#([A-Fa-f0-9]{6}|[A-Fa-f0-9]{8})$")
    }
}
