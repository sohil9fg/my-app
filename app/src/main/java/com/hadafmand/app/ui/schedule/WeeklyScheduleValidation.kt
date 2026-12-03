package com.hadafmand.app.ui.schedule

import com.hadafmand.app.core.calendar.IranWeekday
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.JalaliDate
import com.hadafmand.app.data.local.entity.ClassSessionEntity
import com.hadafmand.app.data.local.entity.SubjectEntity
import com.hadafmand.app.domain.schedule.ClassSessionScheduleMode
import com.hadafmand.app.domain.schedule.ScheduleConflictDetail
import com.hadafmand.app.domain.schedule.TimetableImageCorruptionReason
import com.hadafmand.app.domain.schedule.TimetableImageErrorCode
import com.hadafmand.app.domain.schedule.TimetableImageSaveResult
import com.hadafmand.app.domain.schedule.TimetableImageState
import java.util.Locale

data class ValidatedClassSessionForm(
    val subjectId: Long,
    val mode: ClassSessionScheduleMode,
    val startMinuteOfDay: Int,
    val endMinuteOfDay: Int,
    val locationOrRoom: String?
)

sealed interface ClassSessionFormValidationResult {
    data class Valid(val validated: ValidatedClassSessionForm) : ClassSessionFormValidationResult
    data class Invalid(val errors: ClassSessionFieldErrors) : ClassSessionFormValidationResult
}

/**
 * Centralized UI validation, Persian/Arabic digit normalization, time/date formatting, and
 * human-readable Persian error formatting for Weekly Class Schedule (Phase 3 Sub-phase E Step 3).
 *
 * Note: UI enforces a minimum class duration of [MIN_UI_SESSION_DURATION_MINUTES] (15 minutes)
 * while preserving the data/entity layer's strict lower bound (1 minute).
 */
object WeeklyScheduleValidation {

    const val MIN_UI_SESSION_DURATION_MINUTES: Int = 15
    const val MAX_LOCATION_LENGTH: Int = ClassSessionEntity.MAX_LOCATION_LENGTH
    const val DEFAULT_START_MINUTE_OF_DAY: Int = 8 * 60
    const val DEFAULT_END_MINUTE_OF_DAY: Int = 9 * 60 + 30
    const val TIME_STEP_MINUTES: Int = 15

    private val WHITESPACE_COLLAPSE_REGEX = Regex("[ \\t\\n\\r]+")

    fun normalizeDigitsToAscii(raw: String): String {
        val builder = StringBuilder(raw.length)
        for (ch in raw) {
            when (ch) {
                in '۰'..'۹' -> builder.append(('0'.code + (ch.code - '۰'.code)).toChar())
                in '٠'..'٩' -> builder.append(('0'.code + (ch.code - '٠'.code)).toChar())
                else -> builder.append(ch)
            }
        }
        return builder.toString()
    }

    fun formatMinuteOfDayAscii(minuteOfDay: Int): String {
        val clamped = minuteOfDay.coerceIn(0, 1_440)
        val hours = clamped / 60
        val minutes = clamped % 60
        return String.format(Locale.US, "%02d:%02d", hours, minutes)
    }

    fun formatMinuteOfDayPersian(minuteOfDay: Int): String =
        JalaliDate.toPersianDigits(formatMinuteOfDayAscii(minuteOfDay))

    fun formatTimeRangePersian(startMinuteOfDay: Int, endMinuteOfDay: Int): String =
        "${formatMinuteOfDayPersian(startMinuteOfDay)} تا ${formatMinuteOfDayPersian(endMinuteOfDay)}"

    /**
     * Parses `HH:mm` / `H:mm` accepting Latin, Persian, and Arabic digits.
     * Supports `24:00` (= 1440) only when [allowEndOfDay2400] is true.
     */
    fun parseTimeToMinuteOfDay(
        rawText: String,
        allowEndOfDay2400: Boolean = false
    ): Int? {
        val normalized = normalizeDigitsToAscii(rawText)
            .replace('：', ':')
            .trim()
        val parts = normalized.split(':')
        if (parts.size != 2) return null
        val hourStr = parts[0].trim()
        val minuteStr = parts[1].trim()
        if (hourStr.isEmpty() || minuteStr.isEmpty() || hourStr.length > 2 || minuteStr.length != 2) {
            return null
        }
        val hour = hourStr.toIntOrNull() ?: return null
        val minute = minuteStr.toIntOrNull() ?: return null
        if (allowEndOfDay2400 && hour == 24 && minute == 0) {
            return 1_440
        }
        if (hour !in 0..23 || minute !in 0..59) {
            return null
        }
        return hour * 60 + minute
    }

    /**
     * Parses a Solar Hijri (Jalali) date string (`YYYY/MM/DD` or `YYYY-MM-DD`, Persian/Arabic/Latin
     * digits) and validates it strictly through [JalaliCalendarEngine.createValidatedDate].
     */
    fun parseJalaliDateText(
        rawText: String,
        calendarEngine: JalaliCalendarEngine
    ): JalaliDate? {
        val normalized = normalizeDigitsToAscii(rawText)
            .replace('-', '/')
            .replace('.', '/')
            .trim()
        val parts = normalized.split('/')
        if (parts.size != 3) return null
        val year = parts[0].trim().toIntOrNull() ?: return null
        val month = parts[1].trim().toIntOrNull() ?: return null
        val day = parts[2].trim().toIntOrNull() ?: return null
        return runCatching {
            calendarEngine.createValidatedDate(year, month, day)
        }.getOrNull()
    }

    fun cleanLocationOrRoom(rawLocation: String?): String? {
        if (rawLocation == null) return null
        val cleaned = rawLocation
            .replace('\u00A0', ' ')
            .replace('\u000B', ' ')
            .replace('\u000C', ' ')
            .replace(WHITESPACE_COLLAPSE_REGEX, " ")
            .trim()
        return cleaned.takeIf { it.isNotEmpty() }
    }

    fun validateForm(
        form: ClassSessionEditorForm,
        activeSubjects: List<SubjectEntity>,
        calendarEngine: JalaliCalendarEngine
    ): ClassSessionFormValidationResult {
        val activeIds = activeSubjects.asSequence().filterNot { it.isArchived }.map { it.id }.toSet()
        val subjectError = when {
            activeIds.isEmpty() -> "ابتدا باید حداقل یک درس فعال در بخش مدیریت دروس ثبت کنید."
            form.subjectId == null -> "انتخاب درس فعال الزامی است."
            form.subjectId !in activeIds -> "درس انتخاب‌شده فعال نیست. لطفاً یک درس فعال انتخاب کنید."
            else -> null
        }

        val resolvedMode: ClassSessionScheduleMode?
        val dateError: String?
        when (form.scheduleMode) {
            ClassSessionFormMode.RECURRING_WEEKLY -> {
                resolvedMode = ClassSessionScheduleMode.RecurringWeekly(weekday = form.weekday)
                dateError = null
            }

            ClassSessionFormMode.SPECIFIC_DATE -> {
                val parsedDate = parseJalaliDateText(form.specificDateText, calendarEngine)
                if (parsedDate == null) {
                    resolvedMode = null
                    dateError = "تاریخ شمسی معتبر نیست. قالب صحیح مانند ۱۴۰۴/۰۷/۱۵ است."
                } else {
                    resolvedMode = ClassSessionScheduleMode.SpecificDate(
                        jalaliDate = parsedDate,
                        weekday = calendarEngine.weekdayOf(parsedDate)
                    )
                    dateError = null
                }
            }
        }

        val startMinute = parseTimeToMinuteOfDay(form.startTimeText, allowEndOfDay2400 = false)
        val startTimeError = if (startMinute == null) {
            "ساعت شروع معتبر نیست (مثال: ۰۸:۰۰)."
        } else {
            null
        }

        val endMinute = parseTimeToMinuteOfDay(form.endTimeText, allowEndOfDay2400 = true)
        val endTimeError = if (endMinute == null) {
            "ساعت پایان معتبر نیست (مثال: ۰۹:۳۰)."
        } else {
            null
        }

        val timeRangeError = if (startMinute != null && endMinute != null) {
            when {
                endMinute <= startMinute ->
                    "ساعت پایان باید بعد از ساعت شروع باشد."
                (endMinute - startMinute) < MIN_UI_SESSION_DURATION_MINUTES ->
                    "مدت هر جلسه کلاس باید حداقل ${JalaliDate.toPersianDigits(MIN_UI_SESSION_DURATION_MINUTES.toString())} دقیقه باشد."
                else -> null
            }
        } else {
            null
        }

        val cleanedLocation = cleanLocationOrRoom(form.locationText)
        val locationError = if (cleanedLocation != null && cleanedLocation.length > MAX_LOCATION_LENGTH) {
            "نام مکان یا کلاس نمی‌تواند بیش از ${JalaliDate.toPersianDigits(MAX_LOCATION_LENGTH.toString())} نویسه باشد."
        } else {
            null
        }

        val errors = ClassSessionFieldErrors(
            subjectError = subjectError,
            dateError = dateError,
            startTimeError = startTimeError,
            endTimeError = endTimeError,
            timeRangeError = timeRangeError,
            locationError = locationError
        )

        return if (errors.hasAnyError || form.subjectId == null || resolvedMode == null || startMinute == null || endMinute == null) {
            ClassSessionFormValidationResult.Invalid(errors)
        } else {
            ClassSessionFormValidationResult.Valid(
                ValidatedClassSessionForm(
                    subjectId = form.subjectId,
                    mode = resolvedMode,
                    startMinuteOfDay = startMinute,
                    endMinuteOfDay = endMinute,
                    locationOrRoom = cleanedLocation
                )
            )
        }
    }

    fun formatConflictMessage(detail: ScheduleConflictDetail): String {
        val subjectLabel = detail.conflictingSubjectTitle?.takeIf { it.isNotBlank() } ?: "کلاس ثبت‌شده"
        val scheduleLabel = when (val mode = detail.conflictingMode) {
            is ClassSessionScheduleMode.RecurringWeekly ->
                "هر ${mode.weekday.persianName}"
            is ClassSessionScheduleMode.SpecificDate ->
                "${mode.weekday.persianName} ${JalaliDate.toPersianDigits(mode.jalaliDate.toSlashString())}"
        }
        val rangeLabel = formatTimeRangePersian(
            detail.conflictingStartMinuteOfDay,
            detail.conflictingEndMinuteOfDay
        )
        return "تداخل زمانی با کلاس «$subjectLabel» در $scheduleLabel ($rangeLabel) وجود دارد."
    }

    fun formatWeekRangeLabel(weekStartSaturday: JalaliDate, calendarEngine: JalaliCalendarEngine): String {
        val weekEndFriday = calendarEngine.plusDays(weekStartSaturday, 6)
        return if (weekStartSaturday.year == weekEndFriday.year && weekStartSaturday.month == weekEndFriday.month) {
            "${JalaliDate.toPersianDigits(weekStartSaturday.day.toString())} تا ${weekEndFriday.toPersianDisplayString()}"
        } else {
            "${weekStartSaturday.toPersianDisplayString()} تا ${weekEndFriday.toPersianDisplayString()}"
        }
    }

    fun formatTimetableImageSaveError(failure: TimetableImageSaveResult.Failure): String =
        when (failure.errorCode) {
            TimetableImageErrorCode.UNREADABLE_SOURCE ->
                "خواندن فایل تصویر انتخاب‌شده ممکن نشد. لطفاً عکس دیگری انتخاب کنید."
            TimetableImageErrorCode.EMPTY_FILE ->
                "فایل انتخاب‌شده خالی است و قابل ذخیره نیست."
            TimetableImageErrorCode.FILE_TOO_LARGE ->
                "حجم عکس بیش از حد مجاز (۱۰ مگابایت) است. لطفاً عکس کم‌حجم‌تری انتخاب کنید."
            TimetableImageErrorCode.UNSUPPORTED_MIME_TYPE,
            TimetableImageErrorCode.INVALID_MAGIC_BYTES,
            TimetableImageErrorCode.MIME_CONTENT_MISMATCH ->
                "فرمت فایل پشتیبانی نمی‌شود. فقط تصاویر معتبر JPEG، PNG و WebP مجاز هستند."
            TimetableImageErrorCode.INVALID_OR_CORRUPT_IMAGE ->
                "فایل انتخاب‌شده یک تصویر معتبر نیست یا آسیب دیده است."
            TimetableImageErrorCode.DIMENSIONS_TOO_LARGE ->
                "ابعاد تصویر بیش از حد مجاز است. لطفاً تصویر با وضوح متعادل‌تر انتخاب کنید."
            TimetableImageErrorCode.INVALID_STORAGE_PATH,
            TimetableImageErrorCode.STORAGE_IO_ERROR ->
                "ذخیره‌سازی تصویر در حافظه داخلی با خطا مواجه شد. لطفاً دوباره تلاش کنید."
        }

    fun formatTimetableImageStateIssue(state: TimetableImageState): String? = when (state) {
        TimetableImageState.NoImage,
        is TimetableImageState.Available -> null
        is TimetableImageState.MissingFile ->
            "فایل عکس برنامه هفتگی در حافظه داخلی یافت نشد. می‌توانید عکس جدیدی جایگزین کنید یا وضعیت آن را پاک نمایید."
        is TimetableImageState.CorruptFile -> when (state.reason) {
            TimetableImageCorruptionReason.SIZE_MISMATCH,
            TimetableImageCorruptionReason.CHECKSUM_MISMATCH ->
                "یکپارچگی فایل عکس برنامه هفتگی آسیب دیده است. می‌توانید عکس جدیدی جایگزین یا آن را حذف کنید."
            TimetableImageCorruptionReason.INVALID_IMAGE_HEADER_OR_DECODE,
            TimetableImageCorruptionReason.INVALID_DIMENSIONS ->
                "فایل عکس برنامه هفتگی قابل نمایش نیست. می‌توانید عکس جدیدی جایگزین یا آن را حذف کنید."
            TimetableImageCorruptionReason.UNREADABLE_FILE ->
                "خواندن فایل عکس برنامه هفتگی ممکن نیست. می‌توانید عکس جدیدی جایگزین یا آن را حذف کنید."
        }
        is TimetableImageState.InvalidMetadata ->
            "اطلاعات ذخیره‌شده عکس برنامه هفتگی معتبر نیست. لطفاً عکس جدیدی انتخاب یا آن را حذف کنید."
        is TimetableImageState.StorageFailure ->
            "خطا در بررسی وضعیت عکس برنامه هفتگی رخ داد. لطفاً دوباره تلاش کنید."
    }

    fun formatFileSizePersian(bytes: Long): String {
        val safeBytes = bytes.coerceAtLeast(0L)
        return when {
            safeBytes >= 1_048_576L -> {
                val mb = safeBytes / 1_048_576.0
                "${JalaliDate.toPersianDigits(String.format(Locale.US, "%.1f", mb))} مگابایت"
            }
            safeBytes >= 1_024L -> {
                val kb = (safeBytes + 512L) / 1_024L
                "${JalaliDate.toPersianDigits(kb.toString())} کیلوبایت"
            }
            else -> "${JalaliDate.toPersianDigits(safeBytes.toString())} بایت"
        }
    }

    fun stepMinuteOfDay(
        currentMinute: Int,
        deltaMinutes: Int,
        allowEndOfDay2400: Boolean
    ): Int {
        val maxMinute = if (allowEndOfDay2400) 1_440 else 1_439
        return (currentMinute + deltaMinutes).coerceIn(0, maxMinute)
    }
}
