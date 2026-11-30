package com.hadafmand.app.data.local.entity

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.hadafmand.app.core.calendar.JalaliDate
import com.hadafmand.app.core.calendar.SchoolClock

/**
 * Single-row student academic profile (`id = 1`) matching Hadafmand v1.5 architecture.
 */
@Entity(tableName = "student_profile")
data class StudentProfileEntity(
    @PrimaryKey
    val id: Int = SINGLETON_ID,
    val displayName: String,
    val gradeLevel: Int,
    val educationStage: String,
    val studyField: String,
    val academicYearJalali: Int,
    val schoolTimeZoneId: String = SchoolClock.DEFAULT_SCHOOL_TIMEZONE_ID,
    val dailyStudyTargetMinutes: Int,
    val createdAtUtcMillis: Long,
    val updatedAtUtcMillis: Long
) {
    init {
        require(id == SINGLETON_ID) {
            "StudentProfileEntity must use fixed singleton id=$SINGLETON_ID, got $id"
        }
        require(displayName.isNotBlank()) { "displayName must not be blank" }
        require(gradeLevel in MIN_GRADE_LEVEL..MAX_GRADE_LEVEL) {
            "gradeLevel $gradeLevel is outside valid range [$MIN_GRADE_LEVEL..$MAX_GRADE_LEVEL]"
        }
        require(educationStage.isNotBlank()) { "educationStage must not be blank" }
        require(studyField.isNotBlank()) { "studyField must not be blank" }
        require(academicYearJalali in JalaliDate.MIN_SUPPORTED_YEAR..JalaliDate.MAX_SUPPORTED_YEAR) {
            "academicYearJalali $academicYearJalali is outside supported Jalali year range"
        }
        require(schoolTimeZoneId.isNotBlank()) { "schoolTimeZoneId must not be blank" }
        require(dailyStudyTargetMinutes in MIN_DAILY_STUDY_MINUTES..MAX_DAILY_STUDY_MINUTES) {
            "dailyStudyTargetMinutes $dailyStudyTargetMinutes is outside valid range [$MIN_DAILY_STUDY_MINUTES..$MAX_DAILY_STUDY_MINUTES]"
        }
        require(updatedAtUtcMillis >= createdAtUtcMillis) {
            "updatedAtUtcMillis ($updatedAtUtcMillis) cannot be earlier than createdAtUtcMillis ($createdAtUtcMillis)"
        }
    }

    companion object {
        const val SINGLETON_ID: Int = 1
        const val MIN_GRADE_LEVEL: Int = 1
        const val MAX_GRADE_LEVEL: Int = 12
        const val MIN_DAILY_STUDY_MINUTES: Int = 15
        const val MAX_DAILY_STUDY_MINUTES: Int = 960
    }
}
