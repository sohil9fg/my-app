package com.hadafmand.app.data.local.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Weekly (or specific-date) class schedule session belonging to a [SubjectEntity].
 *
 * `weekdayIndex` follows the Iranian school week: 0 = Saturday .. 6 = Friday.
 * `ON DELETE CASCADE` is appropriate here because class timetable slots belong strictly
 * to the parent subject and carry no independent historical snapshot.
 */
@Entity(
    tableName = "class_sessions",
    foreignKeys = [
        ForeignKey(
            entity = SubjectEntity::class,
            parentColumns = ["id"],
            childColumns = ["subjectId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["subjectId"]),
        Index(value = ["weekdayIndex", "startMinuteOfDay"]),
        Index(value = ["specificDateJalali"])
    ]
)
data class ClassSessionEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val subjectId: Long,
    val weekdayIndex: Int,
    val startMinuteOfDay: Int,
    val endMinuteOfDay: Int,
    val locationOrRoom: String? = null,
    val isRecurringWeekly: Boolean = true,
    val specificDateJalali: Int? = null,
    val createdAtUtcMillis: Long
) {
    init {
        require(subjectId > 0L) { "subjectId must be positive, got $subjectId" }
        require(weekdayIndex in 0..6) {
            "weekdayIndex $weekdayIndex is invalid (expected 0=Saturday..6=Friday)"
        }
        require(startMinuteOfDay in 0..1439) {
            "startMinuteOfDay $startMinuteOfDay must be in 0..1439"
        }
        require(endMinuteOfDay in (startMinuteOfDay + 1)..1440) {
            "endMinuteOfDay $endMinuteOfDay must be strictly greater than startMinuteOfDay ($startMinuteOfDay) and <= 1440"
        }
        if (isRecurringWeekly) {
            require(specificDateJalali == null) {
                "Recurring weekly class session must not specify specificDateJalali (got $specificDateJalali)"
            }
        } else {
            require(specificDateJalali != null) {
                "Non-recurring class session must specify specificDateJalali"
            }
        }
        if (locationOrRoom != null) {
            require(locationOrRoom.length <= MAX_LOCATION_LENGTH) {
                "locationOrRoom length ${locationOrRoom.length} exceeds maximum allowed $MAX_LOCATION_LENGTH characters"
            }
        }
    }

    companion object {
        const val MAX_LOCATION_LENGTH: Int = 80
    }
}
