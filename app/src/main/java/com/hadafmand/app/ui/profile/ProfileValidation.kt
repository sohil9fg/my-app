package com.hadafmand.app.ui.profile

import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.preferences.StudyPreferences
import com.hadafmand.app.data.local.entity.StudentProfileEntity
import com.hadafmand.app.ui.onboarding.DailyTargetInputUnit
import com.hadafmand.app.ui.onboarding.EducationStage
import com.hadafmand.app.ui.onboarding.OnboardingFormInput
import com.hadafmand.app.ui.onboarding.OnboardingValidation

/**
 * Editable form state for student profile management on [com.hadafmand.app.ui.screens.ProfileScreen].
 */
data class ProfileEditForm(
    val displayName: String = "",
    val educationStage: EducationStage? = null,
    val gradeLevel: Int? = null,
    val studyField: String = "",
    val schoolName: String = "",
    val academicYearText: String = "",
    val dailyTargetText: String = "120",
    val dailyTargetUnit: DailyTargetInputUnit = DailyTargetInputUnit.MINUTES,
    val preferredStudyStartMinuteOfDay: Int = StudyPreferences.DEFAULT_STUDY_START_MINUTE_OF_DAY,
    val preferredStudyEndMinuteOfDay: Int = StudyPreferences.DEFAULT_STUDY_END_MINUTE_OF_DAY,
    val schoolTimeZoneId: String = SchoolClock.DEFAULT_SCHOOL_TIMEZONE_ID
) {
    fun toOnboardingFormInput(): OnboardingFormInput = OnboardingFormInput(
        displayName = displayName,
        educationStage = educationStage,
        gradeLevel = gradeLevel,
        studyField = studyField,
        schoolName = schoolName,
        academicYearText = academicYearText,
        dailyTargetText = dailyTargetText,
        dailyTargetUnit = dailyTargetUnit,
        preferredStudyStartMinuteOfDay = preferredStudyStartMinuteOfDay,
        preferredStudyEndMinuteOfDay = preferredStudyEndMinuteOfDay,
        schoolTimeZoneId = schoolTimeZoneId
    )
}

/**
 * Per-field Persian validation error messages for profile editing.
 */
data class ProfileFieldErrors(
    val displayNameError: String? = null,
    val educationStageError: String? = null,
    val gradeLevelError: String? = null,
    val studyFieldError: String? = null,
    val schoolNameError: String? = null,
    val academicYearError: String? = null,
    val dailyTargetError: String? = null,
    val studyTimeRangeError: String? = null,
    val schoolTimeZoneError: String? = null
) {
    val hasAnyError: Boolean
        get() = displayNameError != null ||
            educationStageError != null ||
            gradeLevelError != null ||
            studyFieldError != null ||
            schoolNameError != null ||
            academicYearError != null ||
            dailyTargetError != null ||
            studyTimeRangeError != null ||
            schoolTimeZoneError != null
}

/**
 * Validated, normalized payload ready for coordinated Room + DataStore persistence.
 */
data class ValidatedProfileUpdate(
    val displayName: String,
    val educationStage: EducationStage,
    val gradeLevel: Int,
    val studyField: String,
    val schoolName: String?,
    val academicYearJalali: Int,
    val dailyStudyTargetMinutes: Int,
    val preferredStudyStartMinuteOfDay: Int,
    val preferredStudyEndMinuteOfDay: Int,
    val schoolTimeZoneId: String
)

sealed interface ProfileValidationResult {
    data class Valid(val data: ValidatedProfileUpdate) : ProfileValidationResult
    data class Invalid(val errors: ProfileFieldErrors) : ProfileValidationResult
}

class ProfileValidationException(
    val errors: ProfileFieldErrors,
    message: String = "ورودی‌های ویرایش پروفایل معتبر نیستند."
) : IllegalArgumentException(message)

/**
 * Unified validation engine for student profile edits.
 *
 * Reuses [OnboardingValidation] rules so Onboarding and Profile Editing share identical domain
 * constraints, with one explicit backward-compatibility rule for legacy persisted profiles:
 * - Newly entered or modified display names are strictly capped at [OnboardingValidation.MAX_DISPLAY_NAME_LENGTH] (60).
 * - Previously persisted profiles whose display name length is 61..80 characters remain valid and
 *   editable for all other fields as long as the display name itself is not modified (never silently
 *   deleted or truncated).
 */
object ProfileValidation {

    fun isLegacyExtendedNamePreserved(
        candidateTrimmedName: String,
        existingProfile: StudentProfileEntity
    ): Boolean {
        val existingTrimmed = existingProfile.displayName.trim()
        return candidateTrimmedName == existingTrimmed &&
            existingTrimmed.length in (OnboardingValidation.MAX_DISPLAY_NAME_LENGTH + 1)..OnboardingValidation.LEGACY_MAX_DISPLAY_NAME_LENGTH &&
            existingTrimmed.none { it.isISOControl() }
    }

    fun validateProfileUpdate(
        form: ProfileEditForm,
        existingProfile: StudentProfileEntity,
        referenceAcademicYear: Int
    ): ProfileValidationResult {
        val onboardingInput = form.toOnboardingFormInput()
        val step1 = OnboardingValidation.validateStep1(onboardingInput)
        val step2 = OnboardingValidation.validateStep2(onboardingInput, referenceAcademicYear)
        val step3 = OnboardingValidation.validateStep3(onboardingInput)

        val trimmedName = form.displayName.trim()
        val displayNameError = if (
            step1.displayNameError != null &&
            isLegacyExtendedNamePreserved(trimmedName, existingProfile)
        ) {
            null
        } else {
            step1.displayNameError
        }

        val combinedErrors = ProfileFieldErrors(
            displayNameError = displayNameError,
            educationStageError = step1.educationStageError,
            gradeLevelError = step1.gradeLevelError,
            studyFieldError = step1.studyFieldError,
            schoolNameError = step1.schoolNameError,
            academicYearError = step2.academicYearError,
            dailyTargetError = step2.dailyTargetError,
            studyTimeRangeError = step2.studyTimeRangeError,
            schoolTimeZoneError = step3.schoolTimeZoneError
        )

        if (combinedErrors.hasAnyError) {
            return ProfileValidationResult.Invalid(combinedErrors)
        }

        val stage = form.educationStage!!
        val grade = form.gradeLevel!!
        val resolvedStudyField = if (stage.requiresStudyField) {
            form.studyField.trim()
        } else {
            OnboardingValidation.LOWER_SECONDARY_DEFAULT_STUDY_FIELD
        }
        val normalizedSchool = form.schoolName.trim().takeIf { it.isNotEmpty() }
        val academicYear = OnboardingValidation.normalizeNumericText(form.academicYearText).toInt()
        val dailyTargetMinutes = OnboardingValidation.parseDailyTargetToMinutes(
            form.dailyTargetText,
            form.dailyTargetUnit
        )!!
        val timeZoneId = form.schoolTimeZoneId.trim()

        return ProfileValidationResult.Valid(
            ValidatedProfileUpdate(
                displayName = trimmedName,
                educationStage = stage,
                gradeLevel = grade,
                studyField = resolvedStudyField,
                schoolName = normalizedSchool,
                academicYearJalali = academicYear,
                dailyStudyTargetMinutes = dailyTargetMinutes,
                preferredStudyStartMinuteOfDay = form.preferredStudyStartMinuteOfDay,
                preferredStudyEndMinuteOfDay = form.preferredStudyEndMinuteOfDay,
                schoolTimeZoneId = timeZoneId
            )
        )
    }
}
