package com.hadafmand.app.domain.schedule

import com.hadafmand.app.core.calendar.IranWeekday
import com.hadafmand.app.core.calendar.JalaliDate

/**
 * Unambiguous scheduling mode for a student class session.
 *
 * Strictly enforces the two-mode domain contract:
 * - [RecurringWeekly]: repeats every week on [weekday] (Saturday = 0 .. Friday = 6) with no specific date.
 * - [SpecificDate]: occurs once on a validated Solar Hijri [jalaliDate], with [weekday] derived
 *   canonically from [com.hadafmand.app.core.calendar.JalaliCalendarEngine.weekdayOf].
 */
sealed interface ClassSessionScheduleMode {
    val weekday: IranWeekday

    data class RecurringWeekly(
        override val weekday: IranWeekday
    ) : ClassSessionScheduleMode

    data class SpecificDate(
        val jalaliDate: JalaliDate,
        override val weekday: IranWeekday
    ) : ClassSessionScheduleMode {
        val jalaliDateInt: Int
            get() = jalaliDate.toInt()
    }
}

/**
 * Pure, immutable representation of a class session used by [ClassSessionConflictChecker].
 *
 * Independent of Android, Jetpack Compose, and Room so conflict evaluation stays deterministic
 * and directly testable in isolation as well as inside transactional repository writes.
 */
data class ClassSessionConflictCandidate(
    val sessionId: Long? = null,
    val subjectId: Long,
    val subjectTitle: String? = null,
    val subjectIsArchived: Boolean = false,
    val mode: ClassSessionScheduleMode,
    val startMinuteOfDay: Int,
    val endMinuteOfDay: Int,
    val locationOrRoom: String? = null
) {
    init {
        if (sessionId != null) {
            require(sessionId > 0L) { "sessionId must be positive when present, got $sessionId" }
        }
        require(subjectId > 0L) { "subjectId must be positive, got $subjectId" }
        require(startMinuteOfDay in MIN_MINUTE_OF_DAY..MAX_START_MINUTE_OF_DAY) {
            "startMinuteOfDay $startMinuteOfDay must be in $MIN_MINUTE_OF_DAY..$MAX_START_MINUTE_OF_DAY"
        }
        require(endMinuteOfDay in (startMinuteOfDay + 1)..MAX_END_MINUTE_OF_DAY) {
            "endMinuteOfDay $endMinuteOfDay must be strictly greater than startMinuteOfDay ($startMinuteOfDay) and <= $MAX_END_MINUTE_OF_DAY"
        }
    }

    val weekday: IranWeekday
        get() = mode.weekday

    val isRecurringWeekly: Boolean
        get() = mode is ClassSessionScheduleMode.RecurringWeekly

    val specificDateJalali: Int?
        get() = (mode as? ClassSessionScheduleMode.SpecificDate)?.jalaliDateInt

    companion object {
        const val MIN_MINUTE_OF_DAY: Int = 0
        const val MAX_START_MINUTE_OF_DAY: Int = 1_439
        const val MAX_END_MINUTE_OF_DAY: Int = 1_440
    }
}

/**
 * Classification of the four pairwise scheduling conflict scenarios between a candidate session
 * and an existing active session.
 */
enum class ClassSessionConflictKind {
    RECURRING_VS_RECURRING,
    SPECIFIC_DATE_VS_SPECIFIC_DATE,
    RECURRING_VS_SPECIFIC_DATE,
    SPECIFIC_DATE_VS_RECURRING
}

/**
 * Detailed metadata describing an active class schedule conflict for domain reporting and future UI feedback.
 */
data class ScheduleConflictDetail(
    val conflictKind: ClassSessionConflictKind,
    val conflictingSessionId: Long?,
    val conflictingSubjectId: Long,
    val conflictingSubjectTitle: String?,
    val conflictingMode: ClassSessionScheduleMode,
    val conflictingStartMinuteOfDay: Int,
    val conflictingEndMinuteOfDay: Int,
    val overlapStartMinuteOfDay: Int,
    val overlapEndMinuteOfDay: Int
) {
    init {
        require(overlapStartMinuteOfDay in 0..1_439) {
            "overlapStartMinuteOfDay $overlapStartMinuteOfDay must be in 0..1439"
        }
        require(overlapEndMinuteOfDay in (overlapStartMinuteOfDay + 1)..1_440) {
            "overlapEndMinuteOfDay $overlapEndMinuteOfDay must be > overlapStartMinuteOfDay and <= 1440"
        }
    }

    val overlapDurationMinutes: Int
        get() = overlapEndMinuteOfDay - overlapStartMinuteOfDay
}

/**
 * Unordered pair of active class sessions that currently conflict with each other
 * (for example, legacy conflicts surfaced after unarchiving a previously archived subject).
 */
data class ClassSessionConflictPair(
    val first: ClassSessionConflictCandidate,
    val second: ClassSessionConflictCandidate,
    val conflictKind: ClassSessionConflictKind,
    val overlapStartMinuteOfDay: Int,
    val overlapEndMinuteOfDay: Int
) {
    init {
        require(overlapStartMinuteOfDay in 0..1_439) {
            "overlapStartMinuteOfDay $overlapStartMinuteOfDay must be in 0..1439"
        }
        require(overlapEndMinuteOfDay in (overlapStartMinuteOfDay + 1)..1_440) {
            "overlapEndMinuteOfDay $overlapEndMinuteOfDay must be > overlapStartMinuteOfDay and <= 1440"
        }
    }

    val overlapDurationMinutes: Int
        get() = overlapEndMinuteOfDay - overlapStartMinuteOfDay
}

/**
 * Explicit result of evaluating a candidate class session against existing sessions.
 */
sealed interface ClassSessionConflictCheckResult {
    data object Valid : ClassSessionConflictCheckResult
    data class Conflict(val detail: ScheduleConflictDetail) : ClassSessionConflictCheckResult
}

/**
 * Thrown by transactional repository writes when inserting or updating a class session would
 * overlap an active conflicting session.
 */
class ClassSessionConflictException(
    val conflict: ScheduleConflictDetail,
    message: String
) : IllegalStateException(message)
