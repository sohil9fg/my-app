package com.hadafmand.app.domain.schedule

/**
 * Pure-Kotlin, framework-free conflict detection engine for weekly recurring and specific-date
 * school class sessions.
 *
 * Core mathematical and domain rules:
 * 1. **Half-open intervals `[startMinuteOfDay, endMinuteOfDay)`**:
 *    Two sessions overlap iff `A.start < B.end && B.start < A.end`.
 *    Back-to-back sessions (e.g. `08:00-09:30` and `09:30-11:00`) do NOT overlap and are allowed.
 * 2. **Four pairwise interaction modes**:
 *    - Recurring vs Recurring: conflict iff same `IranWeekday` and time overlap.
 *    - SpecificDate vs SpecificDate: conflict iff same `jalaliDateInt` and time overlap.
 *    - Recurring (candidate) vs SpecificDate (existing): conflict iff same `IranWeekday`,
 *      time overlap, AND `existing.jalaliDateInt >= referenceTodayJalaliInt` (past specific-date
 *      sessions are historical records and never block new recurring weekly classes).
 *    - SpecificDate (candidate) vs Recurring (existing): conflict iff same `IranWeekday` and time overlap.
 * 3. **Archived subjects**:
 *    Existing sessions belonging to archived subjects (`subjectIsArchived == true`) are excluded
 *    from active schedule conflict detection while keeping their database history intact.
 * 4. **Self-exclusion on edit**:
 *    `excludeSessionId` excludes the session currently being edited from colliding with itself.
 */
object ClassSessionConflictChecker {

    /**
     * Evaluates half-open interval overlap for `[startA, endA)` and `[startB, endB)`.
     */
    fun hasTimeOverlap(
        startA: Int,
        endA: Int,
        startB: Int,
        endB: Int
    ): Boolean {
        require(startA in 0..1_439 && endA in (startA + 1)..1_440) {
            "Invalid time interval A: [$startA, $endA)"
        }
        require(startB in 0..1_439 && endB in (startB + 1)..1_440) {
            "Invalid time interval B: [$startB, $endB)"
        }
        return startA < endB && startB < endA
    }

    /**
     * Checks [candidate] against [existingSessions] using [referenceTodayJalaliInt] (canonical
     * `YYYYMMDD` from `SchoolClock.todayJalaliDateInt()`) and returns either
     * [ClassSessionConflictCheckResult.Valid] or [ClassSessionConflictCheckResult.Conflict] with
     * the first deterministic conflicting session.
     */
    fun checkForConflict(
        candidate: ClassSessionConflictCandidate,
        existingSessions: List<ClassSessionConflictCandidate>,
        referenceTodayJalaliInt: Int,
        excludeSessionId: Long? = candidate.sessionId
    ): ClassSessionConflictCheckResult {
        val detail = findConflict(
            candidate = candidate,
            existingSessions = existingSessions,
            referenceTodayJalaliInt = referenceTodayJalaliInt,
            excludeSessionId = excludeSessionId
        )
        return if (detail == null) {
            ClassSessionConflictCheckResult.Valid
        } else {
            ClassSessionConflictCheckResult.Conflict(detail)
        }
    }

    /**
     * Returns the first deterministic [ScheduleConflictDetail] blocking [candidate], or `null`
     * when no active conflict exists.
     */
    fun findConflict(
        candidate: ClassSessionConflictCandidate,
        existingSessions: List<ClassSessionConflictCandidate>,
        referenceTodayJalaliInt: Int,
        excludeSessionId: Long? = candidate.sessionId
    ): ScheduleConflictDetail? {
        val orderedExisting = existingSessions.sortedWith(CANDIDATE_ORDER_COMPARATOR)
        for (existing in orderedExisting) {
            if (existing.subjectIsArchived) continue
            if (excludeSessionId != null && existing.sessionId == excludeSessionId) continue

            val conflictKind = evaluateCandidateAgainstExistingKind(
                candidate = candidate,
                existing = existing,
                referenceTodayJalaliInt = referenceTodayJalaliInt
            ) ?: continue

            val overlapStart = maxOf(candidate.startMinuteOfDay, existing.startMinuteOfDay)
            val overlapEnd = minOf(candidate.endMinuteOfDay, existing.endMinuteOfDay)
            return ScheduleConflictDetail(
                conflictKind = conflictKind,
                conflictingSessionId = existing.sessionId,
                conflictingSubjectId = existing.subjectId,
                conflictingSubjectTitle = existing.subjectTitle,
                conflictingMode = existing.mode,
                conflictingStartMinuteOfDay = existing.startMinuteOfDay,
                conflictingEndMinuteOfDay = existing.endMinuteOfDay,
                overlapStartMinuteOfDay = overlapStart,
                overlapEndMinuteOfDay = overlapEnd
            )
        }
        return null
    }

    /**
     * Detects all unordered pairs of currently active sessions that conflict with each other
     * (e.g. legacy schedule overlaps exposed after unarchiving a subject).
     *
     * Rules:
     * - Archived-subject sessions are excluded.
     * - Symmetric & deduplicated: each conflicting pair `(A, B)` is reported at most once.
     * - Recurring vs SpecificDate pairs are reported iff `specificDate.jalaliDateInt >= referenceTodayJalaliInt`,
     *   so past historical specific-date sessions do not raise false active conflicts.
     */
    fun findAllActiveConflicts(
        sessions: List<ClassSessionConflictCandidate>,
        referenceTodayJalaliInt: Int
    ): List<ClassSessionConflictPair> {
        val activeSessions = sessions
            .filterNot { it.subjectIsArchived }
            .sortedWith(CANDIDATE_ORDER_COMPARATOR)

        val conflicts = mutableListOf<ClassSessionConflictPair>()
        for (i in activeSessions.indices) {
            val first = activeSessions[i]
            for (j in (i + 1) until activeSessions.size) {
                val second = activeSessions[j]
                if (first.sessionId != null && first.sessionId == second.sessionId) continue

                val kind = evaluateSymmetricActivePairKind(
                    first = first,
                    second = second,
                    referenceTodayJalaliInt = referenceTodayJalaliInt
                ) ?: continue

                conflicts += ClassSessionConflictPair(
                    first = first,
                    second = second,
                    conflictKind = kind,
                    overlapStartMinuteOfDay = maxOf(first.startMinuteOfDay, second.startMinuteOfDay),
                    overlapEndMinuteOfDay = minOf(first.endMinuteOfDay, second.endMinuteOfDay)
                )
            }
        }
        return conflicts
    }

    private fun evaluateCandidateAgainstExistingKind(
        candidate: ClassSessionConflictCandidate,
        existing: ClassSessionConflictCandidate,
        referenceTodayJalaliInt: Int
    ): ClassSessionConflictKind? {
        if (!hasTimeOverlap(
                startA = candidate.startMinuteOfDay,
                endA = candidate.endMinuteOfDay,
                startB = existing.startMinuteOfDay,
                endB = existing.endMinuteOfDay
            )
        ) {
            return null
        }

        return when (val candidateMode = candidate.mode) {
            is ClassSessionScheduleMode.RecurringWeekly -> when (val existingMode = existing.mode) {
                is ClassSessionScheduleMode.RecurringWeekly -> {
                    if (candidateMode.weekday == existingMode.weekday) {
                        ClassSessionConflictKind.RECURRING_VS_RECURRING
                    } else {
                        null
                    }
                }

                is ClassSessionScheduleMode.SpecificDate -> {
                    if (candidateMode.weekday == existingMode.weekday &&
                        existingMode.jalaliDateInt >= referenceTodayJalaliInt
                    ) {
                        ClassSessionConflictKind.RECURRING_VS_SPECIFIC_DATE
                    } else {
                        null
                    }
                }
            }

            is ClassSessionScheduleMode.SpecificDate -> when (val existingMode = existing.mode) {
                is ClassSessionScheduleMode.SpecificDate -> {
                    if (candidateMode.jalaliDateInt == existingMode.jalaliDateInt) {
                        ClassSessionConflictKind.SPECIFIC_DATE_VS_SPECIFIC_DATE
                    } else {
                        null
                    }
                }

                is ClassSessionScheduleMode.RecurringWeekly -> {
                    if (candidateMode.weekday == existingMode.weekday) {
                        ClassSessionConflictKind.SPECIFIC_DATE_VS_RECURRING
                    } else {
                        null
                    }
                }
            }
        }
    }

    private fun evaluateSymmetricActivePairKind(
        first: ClassSessionConflictCandidate,
        second: ClassSessionConflictCandidate,
        referenceTodayJalaliInt: Int
    ): ClassSessionConflictKind? {
        if (!hasTimeOverlap(
                startA = first.startMinuteOfDay,
                endA = first.endMinuteOfDay,
                startB = second.startMinuteOfDay,
                endB = second.endMinuteOfDay
            )
        ) {
            return null
        }

        return when (val firstMode = first.mode) {
            is ClassSessionScheduleMode.RecurringWeekly -> when (val secondMode = second.mode) {
                is ClassSessionScheduleMode.RecurringWeekly -> {
                    if (firstMode.weekday == secondMode.weekday) {
                        ClassSessionConflictKind.RECURRING_VS_RECURRING
                    } else {
                        null
                    }
                }

                is ClassSessionScheduleMode.SpecificDate -> {
                    if (firstMode.weekday == secondMode.weekday &&
                        secondMode.jalaliDateInt >= referenceTodayJalaliInt
                    ) {
                        ClassSessionConflictKind.RECURRING_VS_SPECIFIC_DATE
                    } else {
                        null
                    }
                }
            }

            is ClassSessionScheduleMode.SpecificDate -> when (val secondMode = second.mode) {
                is ClassSessionScheduleMode.SpecificDate -> {
                    if (firstMode.jalaliDateInt == secondMode.jalaliDateInt) {
                        ClassSessionConflictKind.SPECIFIC_DATE_VS_SPECIFIC_DATE
                    } else {
                        null
                    }
                }

                is ClassSessionScheduleMode.RecurringWeekly -> {
                    if (firstMode.weekday == secondMode.weekday &&
                        firstMode.jalaliDateInt >= referenceTodayJalaliInt
                    ) {
                        ClassSessionConflictKind.SPECIFIC_DATE_VS_RECURRING
                    } else {
                        null
                    }
                }
            }
        }
    }

    private val CANDIDATE_ORDER_COMPARATOR: Comparator<ClassSessionConflictCandidate> =
        compareBy<ClassSessionConflictCandidate>(
            { it.weekday.indexFromSaturday },
            { it.startMinuteOfDay },
            { it.endMinuteOfDay },
            { if (it.isRecurringWeekly) 0 else 1 },
            { it.specificDateJalali ?: 0 },
            { it.sessionId ?: Long.MAX_VALUE },
            { it.subjectId }
        )
}
