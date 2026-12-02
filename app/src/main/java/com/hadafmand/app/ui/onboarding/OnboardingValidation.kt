package com.hadafmand.app.ui.onboarding

import com.hadafmand.app.core.calendar.JalaliDate
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.preferences.StudyPreferences
import com.hadafmand.app.data.local.entity.StudentProfileEntity
import kotlin.math.roundToInt

/**
 * Supported Iranian secondary education stages for Hadafmand Onboarding.
 */
enum class EducationStage(
    val persistedValue: String,
    val allowedGrades: IntRange,
    val requiresStudyField: Boolean
) {
    LOWER_SECONDARY(
        persistedValue = "متوسطه اول",
        allowedGrades = 7..9,
        requiresStudyField = false
    ),
    UPPER_SECONDARY(
        persistedValue = "متوسطه دوم",
        allowedGrades = 10..12,
        requiresStudyField = true
    );

    companion object {
        fun fromPersistedValue(value: String?): EducationStage? =
            entries.firstOrNull { it.persistedValue == value?.trim() }
    }
}

enum class DailyTargetInputUnit {
    MINUTES,
    HOURS
}

enum class OnboardingStep(val index: Int) {
    IDENTITY_AND_EDUCATION(0),
    STUDY_SCHEDULE_AND_GOAL(1),
    TIMEZONE_AND_REVIEW(2);

    val stepNumber: Int get() = index + 1

    fun next(): OnboardingStep? = entries.getOrNull(index + 1)
    fun previous(): OnboardingStep? = entries.getOrNull(index - 1)

    companion object {
        val TOTAL_STEPS: Int = entries.size
    }
}

/**
 * Raw user input held temporarily across Onboarding steps.
 */
data class OnboardingFormInput(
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
)

/**
 * Validated, normalized Onboarding payload ready for persistent storage.
 */
data class ValidatedOnboardingData(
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

/**
 * Per-field Persian validation error messages.
 */
data class OnboardingFieldErrors(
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
    val hasStep1Errors: Boolean
        get() = displayNameError != null ||
            educationStageError != null ||
            gradeLevelError != null ||
            studyFieldError != null ||
            schoolNameError != null

    val hasStep2Errors: Boolean
        get() = academicYearError != null ||
            dailyTargetError != null ||
            studyTimeRangeError != null

    val hasStep3Errors: Boolean
        get() = schoolTimeZoneError != null

    val hasAnyError: Boolean
        get() = hasStep1Errors || hasStep2Errors || hasStep3Errors

    fun firstErrorStep(): OnboardingStep? = when {
        hasStep1Errors -> OnboardingStep.IDENTITY_AND_EDUCATION
        hasStep2Errors -> OnboardingStep.STUDY_SCHEDULE_AND_GOAL
        hasStep3Errors -> OnboardingStep.TIMEZONE_AND_REVIEW
        else -> null
    }
}

sealed interface OnboardingValidationResult {
    data class Valid(val data: ValidatedOnboardingData) : OnboardingValidationResult
    data class Invalid(val errors: OnboardingFieldErrors) : OnboardingValidationResult
}

class OnboardingValidationException(
    val errors: OnboardingFieldErrors,
    message: String = "ورودی‌های فرم راه‌اندازی اولیه معتبر نیستند."
) : IllegalArgumentException(message)

/**
 * Pure, deterministic validation engine for Onboarding inputs and persisted profile completeness.
 */
object OnboardingValidation {

    const val MIN_DISPLAY_NAME_LENGTH: Int = 2
    const val MAX_DISPLAY_NAME_LENGTH: Int = 60
    const val LEGACY_MAX_DISPLAY_NAME_LENGTH: Int = 80
    const val MAX_STUDY_FIELD_LENGTH: Int = 60
    const val MAX_ACADEMIC_YEAR_OFFSET: Int = 2

    /**
     * Standardized non-blank value persisted in `student_profile.studyField` for lower secondary
     * students (متوسطه اول), where selecting a track is not required by Iranian curriculum.
     */
    const val LOWER_SECONDARY_DEFAULT_STUDY_FIELD: String = "عمومی"

    val UPPER_SECONDARY_STUDY_FIELDS: List<String> = listOf(
        "ریاضی فیزیک",
        "علوم تجربی",
        "ادبیات و علوم انسانی",
        "فنی و حرفه‌ای",
        "کاردانش"
    )

    val COMMON_TIMEZONE_IDS: List<String> = listOf(
        SchoolClock.DEFAULT_SCHOOL_TIMEZONE_ID,
        "Asia/Dubai",
        "Europe/Istanbul",
        "Europe/Berlin",
        "Europe/London",
        "UTC"
    )

    /**
     * Converts Persian (`۰-۹`) and Arabic-Indic (`٠-٩`) digits and decimal separators to ASCII.
     */
    fun normalizeNumericText(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw.trim()) {
            when (ch) {
                in '\u06F0'..'\u06F9' -> sb.append(('0'.code + (ch.code - '\u06F0'.code)).toChar())
                in '\u0660'..'\u0669' -> sb.append(('0'.code + (ch.code - '\u0660'.code)).toChar())
                '٫', '،', ',' -> sb.append('.')
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun allowedAcademicYearRange(referenceAcademicYear: Int): IntRange {
        val minAllowed = maxOf(JalaliDate.MIN_SUPPORTED_YEAR, referenceAcademicYear - MAX_ACADEMIC_YEAR_OFFSET)
        val maxAllowed = minOf(JalaliDate.MAX_SUPPORTED_YEAR, referenceAcademicYear + MAX_ACADEMIC_YEAR_OFFSET)
        return minAllowed..maxAllowed
    }

    fun parseDailyTargetToMinutes(rawText: String, unit: DailyTargetInputUnit): Int? {
        val normalized = normalizeNumericText(rawText)
        if (normalized.isBlank()) return null
        return when (unit) {
            DailyTargetInputUnit.MINUTES -> {
                val parsed = normalized.toIntOrNull() ?: return null
                parsed
            }
            DailyTargetInputUnit.HOURS -> {
                val parsedHours = normalized.toDoubleOrNull() ?: return null
                if (!parsedHours.isFinite() || parsedHours <= 0.0) return null
                (parsedHours * 60.0).roundToInt()
            }
        }
    }

    fun formatMinutesAsTime(minuteOfDay: Int): String {
        val clamped = minuteOfDay.coerceIn(0, StudyPreferences.MAX_MINUTE_OF_DAY)
        val hour = clamped / 60
        val minute = clamped % 60
        return "%02d:%02d".format(hour, minute)
    }

    fun formatDurationSummary(totalMinutes: Int): String {
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        return when {
            hours > 0 && minutes > 0 -> "$hours ساعت و $minutes دقیقه ($totalMinutes دقیقه)"
            hours > 0 -> "$hours ساعت ($totalMinutes دقیقه)"
            else -> "$minutes دقیقه"
        }
    }

    fun gradeLabel(grade: Int): String = when (grade) {
        7 -> "پایه هفتم"
        8 -> "پایه هشتم"
        9 -> "پایه نهم"
        10 -> "پایه دهم"
        11 -> "پایه یازدهم"
        12 -> "پایه دوازدهم"
        else -> "پایه $grade"
    }

    fun validateStep1(input: OnboardingFormInput): OnboardingFieldErrors {
        val trimmedName = input.displayName.trim()
        val displayNameError = when {
            trimmedName.isEmpty() -> "لطفاً نام دانش‌آموز را وارد کنید."
            trimmedName.length < MIN_DISPLAY_NAME_LENGTH -> "نام باید حداقل $MIN_DISPLAY_NAME_LENGTH حرف باشد."
            trimmedName.length > MAX_DISPLAY_NAME_LENGTH -> "نام نباید بیشتر از $MAX_DISPLAY_NAME_LENGTH حرف باشد."
            trimmedName.any { it.isISOControl() } -> "نام شامل نویسه‌های غیرمجاز است."
            else -> null
        }

        val stage = input.educationStage
        val educationStageError = if (stage == null) {
            "لطفاً مقطع تحصیلی را انتخاب کنید."
        } else {
            null
        }

        val grade = input.gradeLevel
        val gradeLevelError = when {
            grade == null -> "لطفاً پایه تحصیلی را انتخاب کنید."
            stage != null && grade !in stage.allowedGrades ->
                "پایه انتخاب‌شده با مقطع ${stage.persistedValue} سازگار نیست."
            stage == null && grade !in StudentProfileEntity.MIN_GRADE_LEVEL..StudentProfileEntity.MAX_GRADE_LEVEL ->
                "پایه تحصیلی نامعتبر است."
            else -> null
        }

        val trimmedField = input.studyField.trim()
        val studyFieldError = if (stage != null && stage.requiresStudyField) {
            when {
                trimmedField.isEmpty() -> "برای متوسطه دوم، انتخاب رشته تحصیلی الزامی است."
                trimmedField.length > MAX_STUDY_FIELD_LENGTH -> "نام رشته تحصیلی بیش از حد طولانی است."
                trimmedField.any { it.isISOControl() } -> "نام رشته تحصیلی شامل نویسه‌های غیرمجاز است."
                else -> null
            }
        } else {
            null
        }

        val trimmedSchool = input.schoolName.trim()
        val schoolNameError = when {
            trimmedSchool.length > StudyPreferences.MAX_SCHOOL_NAME_LENGTH ->
                "نام مدرسه نباید بیشتر از ${StudyPreferences.MAX_SCHOOL_NAME_LENGTH} حرف باشد."
            trimmedSchool.any { it.isISOControl() } -> "نام مدرسه شامل نویسه‌های غیرمجاز است."
            else -> null
        }

        return OnboardingFieldErrors(
            displayNameError = displayNameError,
            educationStageError = educationStageError,
            gradeLevelError = gradeLevelError,
            studyFieldError = studyFieldError,
            schoolNameError = schoolNameError
        )
    }

    fun validateStep2(
        input: OnboardingFormInput,
        referenceAcademicYear: Int
    ): OnboardingFieldErrors {
        val allowedYears = allowedAcademicYearRange(referenceAcademicYear)
        val normalizedYear = normalizeNumericText(input.academicYearText)
        val parsedYear = normalizedYear.toIntOrNull()
        val academicYearError = when {
            normalizedYear.isBlank() -> "لطفاً سال تحصیلی شمسی را وارد کنید."
            parsedYear == null -> "سال تحصیلی باید به صورت عدد صحیح شمسی وارد شود."
            parsedYear !in allowedYears ->
                "سال تحصیلی شمسی باید در بازه مجاز ${allowedYears.first} تا ${allowedYears.last} باشد."
            else -> null
        }

        val parsedTargetMinutes = parseDailyTargetToMinutes(input.dailyTargetText, input.dailyTargetUnit)
        val dailyTargetError = when {
            input.dailyTargetText.isBlank() -> "لطفاً هدف مطالعه روزانه را وارد کنید."
            parsedTargetMinutes == null -> "مقدار هدف مطالعه روزانه معتبر نیست."
            parsedTargetMinutes !in StudentProfileEntity.MIN_DAILY_STUDY_MINUTES..StudentProfileEntity.MAX_DAILY_STUDY_MINUTES ->
                "هدف مطالعه روزانه باید بین ${StudentProfileEntity.MIN_DAILY_STUDY_MINUTES} تا ${StudentProfileEntity.MAX_DAILY_STUDY_MINUTES} دقیقه (حداکثر ۱۶ ساعت) باشد."
            else -> null
        }

        val startMin = input.preferredStudyStartMinuteOfDay
        val endMin = input.preferredStudyEndMinuteOfDay
        val studyTimeRangeError = when {
            startMin !in StudyPreferences.MIN_MINUTE_OF_DAY..StudyPreferences.MAX_MINUTE_OF_DAY ||
                endMin !in StudyPreferences.MIN_MINUTE_OF_DAY..StudyPreferences.MAX_MINUTE_OF_DAY ->
                "ساعت شروع و پایان مطالعه باید در بازه ۰۰:۰۰ تا ۲۳:۵۹ باشند."
            endMin <= startMin ->
                "ساعت پایان مطالعه باید بعد از ساعت شروع مطالعه باشد."
            (endMin - startMin) < StudyPreferences.MIN_STUDY_WINDOW_MINUTES ->
                "بازه زمانی مطالعه باید حداقل ${StudyPreferences.MIN_STUDY_WINDOW_MINUTES} دقیقه باشد."
            else -> null
        }

        return OnboardingFieldErrors(
            academicYearError = academicYearError,
            dailyTargetError = dailyTargetError,
            studyTimeRangeError = studyTimeRangeError
        )
    }

    fun validateStep3(input: OnboardingFormInput): OnboardingFieldErrors {
        val trimmedZone = input.schoolTimeZoneId.trim()
        val zoneError = when {
            trimmedZone.isEmpty() -> "لطفاً شناسه منطقه زمانی مدرسه را مشخص کنید."
            !SchoolClock.isValidTimeZoneId(trimmedZone) ->
                "شناسه منطقه زمانی «$trimmedZone» معتبر نیست (مثال: Asia/Tehran)."
            else -> null
        }
        return OnboardingFieldErrors(schoolTimeZoneError = zoneError)
    }

    fun validateAll(
        input: OnboardingFormInput,
        referenceAcademicYear: Int
    ): OnboardingValidationResult {
        val step1 = validateStep1(input)
        val step2 = validateStep2(input, referenceAcademicYear)
        val step3 = validateStep3(input)

        val combined = OnboardingFieldErrors(
            displayNameError = step1.displayNameError,
            educationStageError = step1.educationStageError,
            gradeLevelError = step1.gradeLevelError,
            studyFieldError = step1.studyFieldError,
            schoolNameError = step1.schoolNameError,
            academicYearError = step2.academicYearError,
            dailyTargetError = step2.dailyTargetError,
            studyTimeRangeError = step2.studyTimeRangeError,
            schoolTimeZoneError = step3.schoolTimeZoneError
        )

        if (combined.hasAnyError) {
            return OnboardingValidationResult.Invalid(combined)
        }

        val stage = input.educationStage!!
        val grade = input.gradeLevel!!
        val resolvedStudyField = if (stage.requiresStudyField) {
            input.studyField.trim()
        } else {
            LOWER_SECONDARY_DEFAULT_STUDY_FIELD
        }
        val normalizedSchool = input.schoolName.trim().takeIf { it.isNotEmpty() }
        val academicYear = normalizeNumericText(input.academicYearText).toInt()
        val dailyTargetMinutes = parseDailyTargetToMinutes(input.dailyTargetText, input.dailyTargetUnit)!!
        val timeZoneId = input.schoolTimeZoneId.trim()

        return OnboardingValidationResult.Valid(
            ValidatedOnboardingData(
                displayName = input.displayName.trim(),
                educationStage = stage,
                gradeLevel = grade,
                studyField = resolvedStudyField,
                schoolName = normalizedSchool,
                academicYearJalali = academicYear,
                dailyStudyTargetMinutes = dailyTargetMinutes,
                preferredStudyStartMinuteOfDay = input.preferredStudyStartMinuteOfDay,
                preferredStudyEndMinuteOfDay = input.preferredStudyEndMinuteOfDay,
                schoolTimeZoneId = timeZoneId
            )
        )
    }

    /**
     * Evaluates whether a persisted [StudentProfileEntity] represents a valid, completed student
     * profile. Used by the Onboarding completion gate so corrupted or incomplete records never
     * bypass Onboarding while all valid persisted profiles enter Home directly.
     */
    fun isCompletedProfile(profile: StudentProfileEntity?): Boolean {
        if (profile == null) return false
        if (profile.displayName.isBlank()) return false
        if (profile.educationStage.isBlank()) return false
        if (profile.studyField.isBlank()) return false

        val matchedStage = EducationStage.fromPersistedValue(profile.educationStage)
        if (matchedStage != null && profile.gradeLevel !in matchedStage.allowedGrades) {
            return false
        }
        if (profile.gradeLevel !in StudentProfileEntity.MIN_GRADE_LEVEL..StudentProfileEntity.MAX_GRADE_LEVEL) {
            return false
        }
        if (profile.academicYearJalali !in JalaliDate.MIN_SUPPORTED_YEAR..JalaliDate.MAX_SUPPORTED_YEAR) {
            return false
        }
        if (profile.dailyStudyTargetMinutes !in StudentProfileEntity.MIN_DAILY_STUDY_MINUTES..StudentProfileEntity.MAX_DAILY_STUDY_MINUTES) {
            return false
        }
        if (!SchoolClock.isValidTimeZoneId(profile.schoolTimeZoneId)) {
            return false
        }
        return true
    }
}
