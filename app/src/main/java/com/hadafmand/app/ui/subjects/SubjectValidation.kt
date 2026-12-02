package com.hadafmand.app.ui.subjects

import androidx.compose.ui.graphics.Color
import com.hadafmand.app.data.local.entity.SubjectEntity
import com.hadafmand.app.data.repository.AcademicRepository
import java.util.Locale

data class SubjectColorOption(
    val hex: String,
    val label: String
)

data class SubjectFormInput(
    val title: String = "",
    val colorHex: String = SubjectValidation.DEFAULT_COLOR_HEX,
    val teacherName: String = "",
    val importanceWeight: Int = SubjectValidation.DEFAULT_IMPORTANCE_WEIGHT,
    val difficultyLevel: Int = SubjectValidation.DEFAULT_DIFFICULTY_LEVEL
)

data class SubjectFieldErrors(
    val titleError: String? = null,
    val colorError: String? = null,
    val teacherNameError: String? = null,
    val importanceWeightError: String? = null,
    val difficultyLevelError: String? = null
) {
    val hasAnyError: Boolean
        get() = titleError != null ||
            colorError != null ||
            teacherNameError != null ||
            importanceWeightError != null ||
            difficultyLevelError != null
}

data class ValidatedSubjectInput(
    val title: String,
    val colorHex: String,
    val teacherName: String?,
    val importanceWeight: Int,
    val difficultyLevel: Int
)

sealed interface SubjectValidationResult {
    data class Valid(val validated: ValidatedSubjectInput) : SubjectValidationResult
    data class Invalid(val errors: SubjectFieldErrors) : SubjectValidationResult
}

/**
 * Centralized validation and formatting rules for Subject Management (Phase 3 Sub-phase D).
 *
 * Strictly delegates title normalization to [AcademicRepository.normalizeSubjectTitle] and enforces
 * [SubjectEntity.MAX_TITLE_LENGTH] so UI/domain validation never diverges from Room or SQLite.
 */
object SubjectValidation {

    const val DEFAULT_COLOR_HEX: String = "#1D5FD6"
    const val DEFAULT_IMPORTANCE_WEIGHT: Int = 3
    const val DEFAULT_DIFFICULTY_LEVEL: Int = 3
    const val MIN_RATING: Int = 1
    const val MAX_RATING: Int = 5
    const val MAX_TEACHER_NAME_LENGTH: Int = 100

    private val COLOR_HEX_REGEX = Regex("^#([A-Fa-f0-9]{6}|[A-Fa-f0-9]{8})$")

    val COLOR_PALETTE: List<SubjectColorOption> = listOf(
        SubjectColorOption("#1D5FD6", "آبی کبالت"),
        SubjectColorOption("#00796B", "سبز زمردی"),
        SubjectColorOption("#6D4AFF", "بنفش سلطنتی"),
        SubjectColorOption("#D81B60", "زرشکی"),
        SubjectColorOption("#E65100", "نارنجی پررنگ"),
        SubjectColorOption("#2E7D32", "سبز جنگلی"),
        SubjectColorOption("#0277BD", "آبی اقیانوسی"),
        SubjectColorOption("#8E24AA", "ارغوانی"),
        SubjectColorOption("#C62828", "قرمز یاقوتی"),
        SubjectColorOption("#F9A825", "طلایی"),
        SubjectColorOption("#455A64", "خاکستری سربی"),
        SubjectColorOption("#5D4037", "قهوه‌ای گرم")
    )

    fun cleanTitleForPersistence(rawTitle: String): String =
        rawTitle.trim { ch ->
            ch <= ' ' || ch == '\u00A0' || ch == '\u000B' || ch == '\u000C'
        }

    fun cleanTeacherNameForPersistence(rawTeacherName: String?): String? =
        rawTeacherName
            ?.trim { ch -> ch <= ' ' || ch == '\u00A0' || ch == '\u000B' || ch == '\u000C' }
            ?.takeIf { it.isNotEmpty() }

    fun normalizeColorHex(rawColorHex: String): String =
        rawColorHex.trim().uppercase(Locale.ROOT)

    fun validate(input: SubjectFormInput): SubjectValidationResult {
        val cleanedTitle = cleanTitleForPersistence(input.title)
        val normalizedTitle = AcademicRepository.normalizeSubjectTitle(cleanedTitle)
        val titleError = when {
            normalizedTitle.isBlank() -> "عنوان درس نمی‌تواند خالی باشد."
            cleanedTitle.length > SubjectEntity.MAX_TITLE_LENGTH ->
                "عنوان درس نمی‌تواند بیش از ${SubjectEntity.MAX_TITLE_LENGTH} نویسه باشد."
            else -> null
        }

        val normalizedColor = normalizeColorHex(input.colorHex)
        val colorError = if (!COLOR_HEX_REGEX.matches(normalizedColor)) {
            "کد رنگ انتخاب‌شده معتبر نیست."
        } else {
            null
        }

        val cleanedTeacher = cleanTeacherNameForPersistence(input.teacherName)
        val teacherNameError = if (cleanedTeacher != null && cleanedTeacher.length > MAX_TEACHER_NAME_LENGTH) {
            "نام دبیر نمی‌تواند بیش از $MAX_TEACHER_NAME_LENGTH نویسه باشد."
        } else {
            null
        }

        val importanceError = if (input.importanceWeight !in MIN_RATING..MAX_RATING) {
            "ضریب درس باید عددی بین $MIN_RATING تا $MAX_RATING باشد."
        } else {
            null
        }

        val difficultyError = if (input.difficultyLevel !in MIN_RATING..MAX_RATING) {
            "سطح دشواری درس باید عددی بین $MIN_RATING تا $MAX_RATING باشد."
        } else {
            null
        }

        val errors = SubjectFieldErrors(
            titleError = titleError,
            colorError = colorError,
            teacherNameError = teacherNameError,
            importanceWeightError = importanceError,
            difficultyLevelError = difficultyError
        )

        return if (errors.hasAnyError) {
            SubjectValidationResult.Invalid(errors)
        } else {
            SubjectValidationResult.Valid(
                ValidatedSubjectInput(
                    title = cleanedTitle,
                    colorHex = normalizedColor,
                    teacherName = cleanedTeacher,
                    importanceWeight = input.importanceWeight,
                    difficultyLevel = input.difficultyLevel
                )
            )
        }
    }

    fun difficultyLabel(level: Int): String = when (level) {
        1 -> "خیلی آسان"
        2 -> "آسان"
        3 -> "متوسط"
        4 -> "دشوار"
        5 -> "خیلی دشوار"
        else -> "متوسط"
    }

    fun importanceLabel(weight: Int): String = when (weight) {
        1 -> "ضریب ۱ (کم)"
        2 -> "ضریب ۲"
        3 -> "ضریب ۳ (متوسط)"
        4 -> "ضریب ۴"
        5 -> "ضریب ۵ (بسیار مهم)"
        else -> "ضریب $weight"
    }

    fun colorNameOrHex(colorHex: String): String {
        val normalized = normalizeColorHex(colorHex)
        return COLOR_PALETTE.firstOrNull { it.hex.equals(normalized, ignoreCase = true) }?.label
            ?: normalized
    }

    fun parseColorOrDefault(colorHex: String): Color {
        val normalized = normalizeColorHex(colorHex)
        if (!COLOR_HEX_REGEX.matches(normalized)) {
            return Color(0xFF1D5FD6)
        }
        val hexDigits = normalized.removePrefix("#")
        val argbLong = if (hexDigits.length == 6) {
            "FF$hexDigits".toLong(16)
        } else {
            hexDigits.toLong(16)
        }
        return Color(argbLong.toInt())
    }

    fun fromEntity(entity: SubjectEntity): SubjectFormInput = SubjectFormInput(
        title = entity.title,
        colorHex = normalizeColorHex(entity.colorHex),
        teacherName = entity.teacherName.orEmpty(),
        importanceWeight = entity.importanceWeight,
        difficultyLevel = entity.difficultyLevel
    )
}
