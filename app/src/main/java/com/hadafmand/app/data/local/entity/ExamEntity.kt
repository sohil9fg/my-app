package com.hadafmand.app.data.local.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

enum class ExamType {
    QUIZ,
    CLASS_EXAM,
    MIDTERM,
    FINAL,
    MOCK_KONKUR,
    OTHER
}

/**
 * Academic exam record.
 *
 * Uses nullable [subjectId] with `ON DELETE SET NULL` and [subjectNameSnapshot] so exam
 * history and scores remain intact even if the parent subject is permanently deleted.
 */
@Entity(
    tableName = "exams",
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
        Index(value = ["examDateJalali"])
    ]
)
data class ExamEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val subjectId: Long? = null,
    val subjectNameSnapshot: String,
    val title: String,
    val syllabusNotes: String? = null,
    val examDateJalali: Int,
    val startMinuteOfDay: Int? = null,
    val durationMinutes: Int? = null,
    val examType: ExamType = ExamType.CLASS_EXAM,
    val scoreObtained: Double? = null,
    val maxScore: Double? = null,
    val createdAtUtcMillis: Long,
    val updatedAtUtcMillis: Long
) {
    init {
        require(subjectNameSnapshot.isNotBlank()) { "subjectNameSnapshot must not be blank" }
        require(title.isNotBlank()) { "Exam title must not be blank" }
        if (startMinuteOfDay != null) {
            require(startMinuteOfDay in 0..1439) {
                "startMinuteOfDay $startMinuteOfDay must be in 0..1439"
            }
        }
        if (durationMinutes != null) {
            require(durationMinutes > 0) {
                "durationMinutes must be > 0, got $durationMinutes"
            }
        }
        if (scoreObtained != null) {
            require(scoreObtained >= 0.0) {
                "scoreObtained must be >= 0.0, got $scoreObtained"
            }
        }
        if (maxScore != null) {
            require(maxScore > 0.0) {
                "maxScore must be > 0.0, got $maxScore"
            }
        }
        if (scoreObtained != null && maxScore != null) {
            require(scoreObtained <= maxScore) {
                "scoreObtained ($scoreObtained) cannot exceed maxScore ($maxScore)"
            }
        }
        require(updatedAtUtcMillis >= createdAtUtcMillis) {
            "updatedAtUtcMillis ($updatedAtUtcMillis) cannot be earlier than createdAtUtcMillis ($createdAtUtcMillis)"
        }
    }
}
