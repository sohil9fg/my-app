package com.hadafmand.app.domain.assistant

import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.JalaliDate
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.data.local.entity.AssignmentPriority

sealed interface AssistantIntent {
    // Read-only queries (never require confirmation)
    data object QueryTodayOverview : AssistantIntent
    data object QueryUpcomingExams : AssistantIntent
    data object QueryOverdueAssignments : AssistantIntent
    data object QueryWeeklyProgress : AssistantIntent

    // Whitelisted mutating commands (ALWAYS require preview + explicit user confirmation)
    data class AddAssignment(
        val title: String,
        val subjectHint: String?,
        val dueDateJalali: Int,
        val priority: AssignmentPriority = AssignmentPriority.MEDIUM
    ) : AssistantIntent

    data class AddExam(
        val title: String,
        val subjectHint: String?,
        val examDateJalali: Int
    ) : AssistantIntent

    data class AddSchoolClosure(
        val dateJalali: Int,
        val title: String
    ) : AssistantIntent

    data class AddPersonalFreeDay(
        val dateJalali: Int,
        val title: String
    ) : AssistantIntent

    data class LightenTodayPlan(
        val dateJalali: Int,
        val lightenFactor: Double = 0.70
    ) : AssistantIntent

    data class LogQuickStudySession(
        val subjectHint: String?,
        val minutes: Int
    ) : AssistantIntent

    // Security / Guardrail rejections & clarifications
    data class ForbiddenOperation(val reasonFa: String) : AssistantIntent
    data class NeedsClarification(val questionFa: String, val detectedUncertainty: Boolean) : AssistantIntent
    data class UnknownCommand(val hintFa: String) : AssistantIntent
}

/**
 * Pure-Kotlin offline Persian intent & entity parser.
 *
 * Security & Epistemic Rules:
 * - Detects forbidden intents BEFORE routing: Layer 1 official holiday mutations, raw SQL,
 *   and unconfirmed bulk deletion requests.
 * - Detects uncertainty hedges ("شاید", "احتمالا", "فکر کنم", "دقیق نمی‌دونم", "تقریبا") on
 *   mutating commands and forces [AssistantIntent.NeedsClarification] instead of guessing.
 * - Normalizes Arabic/Persian Yeh, Kaf, and Persian/Arabic digits cleanly.
 */
object PersianIntentParser {

    private val UNCERTAINTY_HEDGES = listOf(
        "شاید", "احتمالا", "احتمالاً", "فکر کنم", "فکر میکنم", "فکر می‌کنم",
        "نمیدونم", "نمی‌دونم", "مطمئن نیستم", "تقریبا", "تقریباً", "گمان کنم"
    )

    private val FORBIDDEN_SQL_PATTERNS = listOf(
        "drop table", "delete from", "alter table", "pragma ", "select * from", "truncate ", "update "
    )

    private val FORBIDDEN_OFFICIAL_HOLIDAY_WORDS = listOf(
        "تعطیل رسمی", "تعطیلی رسمی", "تعطیلات رسمی", "تقویم رسمی",
        "حذف تعطیل رسمی", "ویرایش تعطیل رسمی", "تغییر تعطیل رسمی"
    )

    private val FORBIDDEN_BULK_DELETE_WORDS = listOf(
        "همه را پاک کن", "همه رو پاک کن", "پاک کردن کل", "حذف همه", "حذف کل دیتابیس", "همه تکالیف را حذف"
    )

    fun parse(
        rawInput: String,
        calendarEngine: JalaliCalendarEngine,
        schoolClock: SchoolClock
    ): AssistantIntent {
        val normalized = normalizePersian(rawInput)
        if (normalized.isBlank()) {
            return AssistantIntent.UnknownCommand("لطفاً دستور یا پرسش خود را بنویسید.")
        }
        val lower = normalized.lowercase()

        // 1. Hard Security Guardrails (raw SQL, Layer 1 official holiday mutation, bulk delete)
        if (FORBIDDEN_SQL_PATTERNS.any { lower.contains(it) }) {
            return AssistantIntent.ForbiddenOperation(
                "اجرای دستورات مستقیم SQL یا دستکاری ساختار پایگاه داده مجاز نیست."
            )
        }
        if (FORBIDDEN_BULK_DELETE_WORDS.any { normalized.contains(it) }) {
            return AssistantIntent.ForbiddenOperation(
                "حذف گروهی یا پاک‌سازی کلی اطلاعات از طریق دستیار مجاز نیست."
            )
        }
        val isMutationVerb = listOf("حذف", "پاک", "تغییر", "ویرایش", "عوض", "اضافه", "ثبت", "بذار", "بگذار", "بساز")
            .any { normalized.contains(it) }
        if (isMutationVerb && FORBIDDEN_OFFICIAL_HOLIDAY_WORDS.any { normalized.contains(it) }) {
            return AssistantIntent.ForbiddenOperation(
                "لایه تعطیلات رسمی کشور فقط-خواندنی است و از طریق دستیار قابل تغییر یا حذف نیست. برای تعطیلی مدرسه یا روز آزاد شخصی از لایه ۲ یا ۳ استفاده کنید."
            )
        }

        // 2. Read-only queries
        if (normalized.contains("امروز چی دارم") || normalized.contains("برنامه امروز") ||
            normalized.contains("خلاصه امروز") || normalized.contains("کارهای امروز")
        ) {
            return AssistantIntent.QueryTodayOverview
        }
        if ((normalized.contains("امتحان") || normalized.contains("آزمون")) &&
            (normalized.contains("کی") || normalized.contains("چه") || normalized.contains("نزدیک") || normalized.contains("لیست") || normalized.contains("پیش رو")) &&
            !normalized.contains("ثبت") && !normalized.contains("اضافه")
        ) {
            return AssistantIntent.QueryUpcomingExams
        }
        if (normalized.contains("معوق") || normalized.contains("عقب افتاده") || normalized.contains("عقب‌افتاده")) {
            return AssistantIntent.QueryOverdueAssignments
        }
        if (normalized.contains("گزارش") || normalized.contains("عملکرد") || normalized.contains("پیشرفت") || normalized.contains("چقدر خوندم") || normalized.contains("چقدر مطالعه")) {
            return AssistantIntent.QueryWeeklyProgress
        }

        val today = schoolClock.todayJalaliDate()
        val hasUncertainty = UNCERTAINTY_HEDGES.any { normalized.contains(it) }

        // 3. Lighten / reschedule study plan
        if (normalized.contains("سبک") && (normalized.contains("برنامه") || normalized.contains("امروز") || normalized.contains("مطالعه"))) {
            if (hasUncertainty) {
                return AssistantIntent.NeedsClarification(
                    questionFa = "در پیام شما تردید دیده شد. آیا مطمئن هستید که می‌خواهید برنامه مطالعه امروز سبک‌تر بازچینی شود؟",
                    detectedUncertainty = true
                )
            }
            val date = resolveDateFromText(normalized, today, calendarEngine) ?: today
            return AssistantIntent.LightenTodayPlan(dateJalali = date.toInt(), lightenFactor = 0.70)
        }

        // 4. Layer 2 School Closure
        if (normalized.contains("تعطیلی مدرسه") || normalized.contains("آلودگی") || normalized.contains("برف") ||
            (normalized.contains("مدرسه") && normalized.contains("تعطیل"))
        ) {
            val resolvedDate = resolveDateFromText(normalized, today, calendarEngine)
            if (hasUncertainty || resolvedDate == null) {
                return AssistantIntent.NeedsClarification(
                    questionFa = "تاریخ دقیق تعطیلی مدرسه را مشخص کنید (مثلاً: «فردا تعطیلی مدرسه به دلیل آلودگی ثبت کن» یا تاریخ ۱۴۰۵/۰۱/۲۰).",
                    detectedUncertainty = hasUncertainty
                )
            }
            val reason = when {
                normalized.contains("آلودگی") -> "تعطیلی مدرسه (آلودگی هوا)"
                normalized.contains("برف") || normalized.contains("سرما") -> "تعطیلی مدرسه (برودت هوا)"
                else -> "تعطیلی اضطراری مدرسه"
            }
            return AssistantIntent.AddSchoolClosure(dateJalali = resolvedDate.toInt(), title = reason)
        }

        // 5. Layer 3 Personal Free Day
        if (normalized.contains("روز آزاد") || normalized.contains("استراحت") || normalized.contains("مرخصی")) {
            val resolvedDate = resolveDateFromText(normalized, today, calendarEngine)
            if (hasUncertainty || resolvedDate == null) {
                return AssistantIntent.NeedsClarification(
                    questionFa = "برای ثبت روز آزاد شخصی، لطفاً تاریخ دقیق را مشخص کنید (مثلاً: «فردا را روز آزاد شخصی ثبت کن»).",
                    detectedUncertainty = hasUncertainty
                )
            }
            return AssistantIntent.AddPersonalFreeDay(dateJalali = resolvedDate.toInt(), title = "روز آزاد شخصی")
        }

        // 6. Log quick study session
        if ((normalized.contains("مطالعه") || normalized.contains("خوندم") || normalized.contains("خواندم")) &&
            normalized.contains("دقیقه")
        ) {
            val minutes = extractFirstInteger(normalized)
            if (hasUncertainty || minutes == null || minutes !in 1..600) {
                return AssistantIntent.NeedsClarification(
                    questionFa = "لطفاً مدت دقیق مطالعه را به دقیقه و نام درس مشخص کنید (مثلاً: «۴۵ دقیقه مطالعه ریاضی ثبت کن»).",
                    detectedUncertainty = hasUncertainty
                )
            }
            val subjectHint = extractSubjectHint(normalized)
            return AssistantIntent.LogQuickStudySession(subjectHint = subjectHint, minutes = minutes)
        }

        // 7. Add Exam
        if ((normalized.contains("امتحان") || normalized.contains("آزمون")) &&
            (hasUncertainty || normalized.contains("ثبت") || normalized.contains("اضافه") || normalized.contains("بذار") || normalized.contains("دارم"))
        ) {
            val resolvedDate = resolveDateFromText(normalized, today, calendarEngine)
            if (hasUncertainty || resolvedDate == null) {
                return AssistantIntent.NeedsClarification(
                    questionFa = "برای ثبت امتحان، نام درس و تاریخ قطعی لازم است (مثلاً: «امتحان ریاضی برای پس‌فردا ثبت کن» یا «امتحان فیزیک ۱۴۰۵/۰۲/۱۰»).",
                    detectedUncertainty = hasUncertainty
                )
            }
            val subjectHint = extractSubjectHint(normalized)
            val title = buildCleanTitle(normalized, fallback = if (subjectHint != null) "امتحان $subjectHint" else "امتحان جدید")
            return AssistantIntent.AddExam(
                title = title,
                subjectHint = subjectHint,
                examDateJalali = resolvedDate.toInt()
            )
        }

        // 8. Add Assignment
        if (normalized.contains("تکلیف") || normalized.contains("تمرین") || normalized.contains("مشق")) {
            val resolvedDate = resolveDateFromText(normalized, today, calendarEngine)
            if (hasUncertainty || resolvedDate == null) {
                return AssistantIntent.NeedsClarification(
                    questionFa = "تاریخ تحویل تکلیف قطعی نیست. لطفاً عنوان و تاریخ دقیق را بگویید (مثلاً: «تکلیف تمرین فصل ۳ ریاضی برای فردا ثبت کن»).",
                    detectedUncertainty = hasUncertainty
                )
            }
            val subjectHint = extractSubjectHint(normalized)
            val priority = when {
                normalized.contains("فوری") -> AssignmentPriority.URGENT
                normalized.contains("مهم") || normalized.contains("بالا") -> AssignmentPriority.HIGH
                normalized.contains("کم") -> AssignmentPriority.LOW
                else -> AssignmentPriority.MEDIUM
            }
            val title = buildCleanTitle(normalized, fallback = if (subjectHint != null) "تکلیف $subjectHint" else "تکلیف جدید")
            return AssistantIntent.AddAssignment(
                title = title,
                subjectHint = subjectHint,
                dueDateJalali = resolvedDate.toInt(),
                priority = priority
            )
        }

        return AssistantIntent.UnknownCommand(
            "متوجه دستور نشدم. می‌توانید بپرسید «امروز چی دارم؟»، «امتحان‌های پیش رو چیه؟»، «گزارش هفته»، یا بگویید «تکلیف ریاضی برای فردا ثبت کن» یا «برنامه امروز را سبک‌تر کن»."
        )
    }

    fun normalizePersian(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw.trim()) {
            val mapped = when (ch) {
                '\u064A' -> '\u06CC'
                '\u0643' -> '\u06A9'
                in '۰'..'۹' -> ('0'.code + (ch.code - '۰'.code)).toChar()
                in '٠'..'٩' -> ('0'.code + (ch.code - '٠'.code)).toChar()
                else -> ch
            }
            sb.append(mapped)
        }
        return sb.toString().replace(Regex("\\s+"), " ").trim()
    }

    private fun resolveDateFromText(
        text: String,
        today: JalaliDate,
        calendarEngine: JalaliCalendarEngine
    ): JalaliDate? {
        // Explicit YYYY/MM/DD or YYYY-MM-DD
        val dateRegex = Regex("(1[34]\\d{2})[/\\-](\\d{1,2})[/\\-](\\d{1,2})")
        val match = dateRegex.find(text)
        if (match != null) {
            val y = match.groupValues[1].toIntOrNull()
            val m = match.groupValues[2].toIntOrNull()
            val d = match.groupValues[3].toIntOrNull()
            if (y != null && m != null && d != null && calendarEngine.isValidDate(y, m, d)) {
                return calendarEngine.createValidatedDate(y, m, d)
            }
        }
        return when {
            text.contains("پس فردا") || text.contains("پس‌فردا") -> calendarEngine.plusDays(today, 2)
            text.contains("فردا") -> calendarEngine.plusDays(today, 1)
            text.contains("امروز") -> today
            text.contains("هفته بعد") -> calendarEngine.plusDays(today, 7)
            else -> null
        }
    }

    private fun extractFirstInteger(text: String): Int? =
        Regex("\\b(\\d{1,3})\\b").find(text)?.groupValues?.get(1)?.toIntOrNull()

    private fun extractSubjectHint(text: String): String? {
        val knownSubjects = listOf(
            "ریاضی", "فیزیک", "شیمی", "زیست", "ادبیات", "فارسی", "عربی",
            "زبان", "انگلیسی", "دینی", "تاریخ", "جغرافیا", "هندسه", "حسابان", "گسسته", "آمار", "علوم"
        )
        return knownSubjects.firstOrNull { text.contains(it) }
    }

    private fun buildCleanTitle(text: String, fallback: String): String {
        val cleaned = text
            .replace(Regex("(1[34]\\d{2})[/\\-](\\d{1,2})[/\\-](\\d{1,2})"), "")
            .replace("ثبت کن", "")
            .replace("اضافه کن", "")
            .replace("بذار", "")
            .replace("برای", "")
            .replace("پس‌فردا", "")
            .replace("پس فردا", "")
            .replace("فردا", "")
            .replace("امروز", "")
            .replace("فوری", "")
            .replace(Regex("\\s+"), " ")
            .trim()
        return if (cleaned.length in 3..80) cleaned else fallback
    }
}
