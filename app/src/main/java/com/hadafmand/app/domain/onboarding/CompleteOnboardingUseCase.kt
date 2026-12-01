package com.hadafmand.app.domain.onboarding

import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.preferences.StudyPreferences
import com.hadafmand.app.core.preferences.StudyPreferencesRepository
import com.hadafmand.app.data.repository.MetadataRepository
import com.hadafmand.app.data.repository.TimeZoneUpdatePolicy
import com.hadafmand.app.ui.onboarding.OnboardingFormInput
import com.hadafmand.app.ui.onboarding.OnboardingValidation
import com.hadafmand.app.ui.onboarding.OnboardingValidationException
import com.hadafmand.app.ui.onboarding.OnboardingValidationResult
import com.hadafmand.app.ui.onboarding.ValidatedOnboardingData
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * Dynamic defaults computed from live [SchoolClock], `system_metadata`, and [StudyPreferences].
 */
data class OnboardingInitialDefaults(
    val suggestedAcademicYearJalali: Int,
    val authoritativeSchoolTimeZoneId: String,
    val studyPreferences: StudyPreferences
)

/**
 * Clean Architecture UseCase coordinating Onboarding completion across:
 * 1. [OnboardingValidation] (strict pre-write validation),
 * 2. [MetadataRepository] (Room `student_profile` + `system_metadata` + [SchoolClock] atomic sync),
 * 3. [StudyPreferencesRepository] (lightweight DataStore preferences for optional `schoolName`
 *    and preferred study window).
 *
 * Crash & Rollback Safety Guarantees:
 * - Onboarding completion is strictly defined by the presence of a valid [StudentProfileEntity]
 *   in Room (`student_profile` row `id = 1`).
 * - Before mutating DataStore, the previous [StudyPreferences] snapshot is captured.
 * - DataStore preferences are saved BEFORE the Room transaction commits:
 *     - If process crashes mid-way before Room commits, Room still has no profile row so
 *       Onboarding is NOT falsely marked completed on restart.
 *     - If the Room transaction fails for any reason, Room rolls back atomically, [SchoolClock]
 *       is never mutated, and DataStore is restored to the previous snapshot before rethrowing.
 * - Existing valid student profiles are never silently overwritten by Onboarding.
 */
class CompleteOnboardingUseCase(
    private val metadataRepository: MetadataRepository,
    private val studyPreferencesRepository: StudyPreferencesRepository,
    private val schoolClock: SchoolClock
) {

    /**
     * Observes Onboarding completion reactively from Room via [MetadataRepository].
     * Emits only after Room reads the live database, preventing UI flashes during startup.
     */
    fun observeOnboardingCompleted(): Flow<Boolean> =
        metadataRepository.observeStudentProfile()
            .map { profile -> OnboardingValidation.isCompletedProfile(profile) }
            .distinctUntilChanged()

    /**
     * Checks current persisted Onboarding completion status via [MetadataRepository].
     */
    suspend fun isOnboardingCompleted(): Boolean =
        OnboardingValidation.isCompletedProfile(metadataRepository.getStudentProfile())

    /**
     * Loads dynamic, non-hardcoded defaults from [SchoolClock], `system_metadata`, and DataStore.
     */
    suspend fun loadInitialDefaults(): OnboardingInitialDefaults {
        val persistedZone = runCatching {
            metadataRepository.getMetadata()?.schoolTimeZoneId
        }.getOrNull()
        val effectiveZone = if (persistedZone != null && SchoolClock.isValidTimeZoneId(persistedZone)) {
            persistedZone
        } else {
            schoolClock.currentTimeZoneId()
        }

        val todayJalali = schoolClock.todayJalaliDate(effectiveZone)
        val suggestedAcademicYear = schoolClock.resolveAcademicYearStart(todayJalali)
        val preferences = runCatching {
            studyPreferencesRepository.getStudyPreferences()
        }.getOrDefault(StudyPreferences())

        return OnboardingInitialDefaults(
            suggestedAcademicYearJalali = suggestedAcademicYear,
            authoritativeSchoolTimeZoneId = effectiveZone,
            studyPreferences = preferences
        )
    }

    /**
     * Validates all Onboarding fields and persists them with full rollback safety.
     *
     * @throws OnboardingValidationException if any field fails validation (zero writes performed).
     * @throws IllegalStateException if a valid completed student profile already exists.
     */
    suspend fun execute(input: OnboardingFormInput): ValidatedOnboardingData {
        val todayJalali = schoolClock.todayJalaliDate()
        val referenceAcademicYear = schoolClock.resolveAcademicYearStart(todayJalali)

        val validated = when (val result = OnboardingValidation.validateAll(input, referenceAcademicYear)) {
            is OnboardingValidationResult.Valid -> result.data
            is OnboardingValidationResult.Invalid -> throw OnboardingValidationException(result.errors)
        }

        // Guard: never overwrite an already completed valid student profile via Onboarding.
        val existingProfile = metadataRepository.getStudentProfile()
        if (OnboardingValidation.isCompletedProfile(existingProfile)) {
            throw IllegalStateException("پروفایل دانش‌آموز قبلاً ثبت و تکمیل شده است.")
        }

        val previousPreferences = studyPreferencesRepository.getStudyPreferences()
        val targetPreferences = StudyPreferences(
            schoolName = validated.schoolName,
            preferredStudyStartMinuteOfDay = validated.preferredStudyStartMinuteOfDay,
            preferredStudyEndMinuteOfDay = validated.preferredStudyEndMinuteOfDay
        )

        studyPreferencesRepository.saveStudyPreferences(targetPreferences)

        try {
            metadataRepository.saveStudentProfile(
                displayName = validated.displayName,
                gradeLevel = validated.gradeLevel,
                educationStage = validated.educationStage.persistedValue,
                studyField = validated.studyField,
                academicYearJalali = validated.academicYearJalali,
                schoolTimeZoneId = validated.schoolTimeZoneId,
                dailyStudyTargetMinutes = validated.dailyStudyTargetMinutes,
                timeZonePolicy = TimeZoneUpdatePolicy.UPDATE_SYSTEM_AUTHORITATIVE
            )
        } catch (t: Throwable) {
            // Rollback supplementary DataStore preferences so previous state remains intact.
            runCatching {
                studyPreferencesRepository.saveStudyPreferences(previousPreferences)
            }
            throw t
        }

        return validated
    }
}
