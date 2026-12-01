package com.hadafmand.app.core.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

/**
 * Lightweight, local-only supplementary study preferences stored in Preferences DataStore.
 *
 * Architectural boundary (zero duplication with Room):
 * - Room (`student_profile` + `system_metadata`) is the single source of truth for core durable
 *   student profile fields (`displayName`, `educationStage`, `gradeLevel`, `studyField`,
 *   `academicYearJalali`, `dailyStudyTargetMinutes`, `schoolTimeZoneId`) and Onboarding completion.
 * - This DataStore holds ONLY optional supplementary preferences absent from Schema v1:
 *   optional `schoolName` and daily preferred study window (`preferredStudyStartMinuteOfDay`,
 *   `preferredStudyEndMinuteOfDay`).
 */
data class StudyPreferences(
    val schoolName: String? = null,
    val preferredStudyStartMinuteOfDay: Int = DEFAULT_STUDY_START_MINUTE_OF_DAY,
    val preferredStudyEndMinuteOfDay: Int = DEFAULT_STUDY_END_MINUTE_OF_DAY
) {
    init {
        if (schoolName != null) {
            require(schoolName.length <= MAX_SCHOOL_NAME_LENGTH) {
                "schoolName exceeds max length $MAX_SCHOOL_NAME_LENGTH"
            }
        }
        require(preferredStudyStartMinuteOfDay in MIN_MINUTE_OF_DAY..MAX_MINUTE_OF_DAY) {
            "preferredStudyStartMinuteOfDay $preferredStudyStartMinuteOfDay is out of 0..1439"
        }
        require(preferredStudyEndMinuteOfDay in MIN_MINUTE_OF_DAY..MAX_MINUTE_OF_DAY) {
            "preferredStudyEndMinuteOfDay $preferredStudyEndMinuteOfDay is out of 0..1439"
        }
        require(preferredStudyEndMinuteOfDay > preferredStudyStartMinuteOfDay) {
            "preferredStudyEndMinuteOfDay ($preferredStudyEndMinuteOfDay) must be after start ($preferredStudyStartMinuteOfDay)"
        }
    }

    companion object {
        const val MIN_MINUTE_OF_DAY: Int = 0
        const val MAX_MINUTE_OF_DAY: Int = 1_439
        const val DEFAULT_STUDY_START_MINUTE_OF_DAY: Int = 16 * 60 // 16:00
        const val DEFAULT_STUDY_END_MINUTE_OF_DAY: Int = 21 * 60 // 21:00
        const val MIN_STUDY_WINDOW_MINUTES: Int = 30
        const val MAX_SCHOOL_NAME_LENGTH: Int = 100
    }
}

private val Context.hadafmandStudyPreferencesDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "hadafmand_study_preferences"
)

/**
 * Offline DataStore repository for lightweight supplementary study preferences.
 */
class StudyPreferencesRepository(
    private val dataStore: DataStore<Preferences>
) {
    constructor(context: Context) : this(context.applicationContext.hadafmandStudyPreferencesDataStore)

    private object Keys {
        val SCHOOL_NAME = stringPreferencesKey("student_school_name")
        val PREFERRED_STUDY_START_MINUTE = intPreferencesKey("preferred_study_start_minute")
        val PREFERRED_STUDY_END_MINUTE = intPreferencesKey("preferred_study_end_minute")
    }

    val studyPreferencesFlow: Flow<StudyPreferences> = dataStore.data.map { prefs ->
        decodePreferences(prefs)
    }

    suspend fun getStudyPreferences(): StudyPreferences = studyPreferencesFlow.first()

    suspend fun saveStudyPreferences(preferences: StudyPreferences) {
        val normalizedSchool = preferences.schoolName?.trim()?.takeIf { it.isNotEmpty() }
        dataStore.edit { prefs ->
            if (normalizedSchool == null) {
                prefs.remove(Keys.SCHOOL_NAME)
            } else {
                prefs[Keys.SCHOOL_NAME] = normalizedSchool
            }
            prefs[Keys.PREFERRED_STUDY_START_MINUTE] = preferences.preferredStudyStartMinuteOfDay
            prefs[Keys.PREFERRED_STUDY_END_MINUTE] = preferences.preferredStudyEndMinuteOfDay
        }
    }

    private fun decodePreferences(prefs: Preferences): StudyPreferences {
        val rawSchool = prefs[Keys.SCHOOL_NAME]?.trim()?.takeIf {
            it.isNotEmpty() && it.length <= StudyPreferences.MAX_SCHOOL_NAME_LENGTH
        }
        val rawStart = prefs[Keys.PREFERRED_STUDY_START_MINUTE]
        val rawEnd = prefs[Keys.PREFERRED_STUDY_END_MINUTE]

        val validWindow = rawStart != null &&
            rawEnd != null &&
            rawStart in StudyPreferences.MIN_MINUTE_OF_DAY..StudyPreferences.MAX_MINUTE_OF_DAY &&
            rawEnd in StudyPreferences.MIN_MINUTE_OF_DAY..StudyPreferences.MAX_MINUTE_OF_DAY &&
            rawEnd > rawStart

        return if (validWindow) {
            StudyPreferences(
                schoolName = rawSchool,
                preferredStudyStartMinuteOfDay = rawStart,
                preferredStudyEndMinuteOfDay = rawEnd
            )
        } else {
            StudyPreferences(
                schoolName = rawSchool,
                preferredStudyStartMinuteOfDay = StudyPreferences.DEFAULT_STUDY_START_MINUTE_OF_DAY,
                preferredStudyEndMinuteOfDay = StudyPreferences.DEFAULT_STUDY_END_MINUTE_OF_DAY
            )
        }
    }
}
