package com.hadafmand.app.domain.analytics

import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.data.local.entity.PlanItemStatus
import com.hadafmand.app.data.local.entity.StudySessionEntity
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.BaselineVsActivePlanComparison
import com.hadafmand.app.data.repository.MetadataRepository
import com.hadafmand.app.data.repository.StudyPlanRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.roundToInt

data class SubjectStudySummary(
    val subjectName: String,
    val totalMinutes: Int,
    val sessionCount: Int,
    val averageFocusRating: Double?
)

data class DailyStudyPoint(
    val jalaliDateInt: Int,
    val shortLabelFa: String,
    val focusedMinutes: Int,
    val targetMinutes: Int
)

data class LearningMemorySummary(
    val hasSufficientData: Boolean,
    val totalSessionsObserved: Int,
    val distinctDaysObserved: Int,
    val minSessionsRequired: Int = MIN_SESSIONS_THRESHOLD,
    val minDaysRequired: Int = MIN_DISTINCT_DAYS_THRESHOLD,
    val recommendedBlockMinutes: Int?,
    val bestTimeWindowFa: String?,
    val averageFocusRating: Double?,
    val insightsFa: List<String>
) {
    companion object {
        const val MIN_SESSIONS_THRESHOLD: Int = 5
        const val MIN_DISTINCT_DAYS_THRESHOLD: Int = 3
    }
}

data class StudyAnalyticsSnapshot(
    val todayJalaliInt: Int,
    val todayFocusedMinutes: Int,
    val dailyTargetMinutes: Int,
    val weeklyFocusedMinutes: Int,
    val weeklyAverageMinutesPerDay: Int,
    val streakDays: Int,
    val last7DaysTrend: List<DailyStudyPoint>,
    val subjectBreakdown: List<SubjectStudySummary>,
    val todayBaselineComparison: BaselineVsActivePlanComparison?,
    val learningMemory: LearningMemorySummary,
    val recentSessions: List<StudySessionEntity>
)

/**
 * Pure-Kotlin Analytics & Honest Learning Memory Engine (Stages 8 & 9).
 *
 * Guarantees:
 * - Zero fake metrics or fabricated insights.
 * - Strict minimum-data threshold ([LearningMemorySummary.MIN_SESSIONS_THRESHOLD] = 5 sessions
 *   across >= [LearningMemorySummary.MIN_DISTINCT_DAYS_THRESHOLD] = 3 distinct days) before
 *   emitting personalized Learning Memory recommendations.
 */
class StudyAnalyticsEngine(
    private val academicRepository: AcademicRepository,
    private val studyPlanRepository: StudyPlanRepository,
    private val metadataRepository: MetadataRepository,
    private val calendarEngine: JalaliCalendarEngine,
    private val schoolClock: SchoolClock
) {

    fun observeAnalyticsSnapshot(): Flow<StudyAnalyticsSnapshot> = combine(
        academicRepository.observeAllStudySessions(),
        metadataRepository.observeStudentProfile(),
        studyPlanRepository.observePlansForDate(schoolClock.todayJalaliDateInt())
    ) { sessions, profile, _ ->
        val today = schoolClock.todayJalaliDate()
        val todayInt = today.toInt()
        val dailyTarget = profile?.dailyStudyTargetMinutes ?: 180
        val timeZone = TimeZone.getTimeZone(schoolClock.currentTimeZoneId())

        val last7Dates = (6 downTo 0).map { offset ->
            calendarEngine.plusDays(today, -offset)
        }
        val last7Ints = last7Dates.map { it.toInt() }.toSet()

        val sessionsByDate = sessions.groupBy { it.sessionDateJalali }
        val todayMinutes = sessionsByDate[todayInt]?.sumOf { it.focusedMinutes } ?: 0
        val weeklySessions = sessions.filter { it.sessionDateJalali in last7Ints }
        val weeklyTotal = weeklySessions.sumOf { it.focusedMinutes }

        val trend = last7Dates.map { date ->
            val dInt = date.toInt()
            val weekday = calendarEngine.weekdayOf(date)
            DailyStudyPoint(
                jalaliDateInt = dInt,
                shortLabelFa = "${weekday.shortPersianName} ${date.day}",
                focusedMinutes = sessionsByDate[dInt]?.sumOf { it.focusedMinutes } ?: 0,
                targetMinutes = dailyTarget
            )
        }

        // Compute consecutive study streak ending today (or yesterday if today not logged yet)
        var streak = 0
        var cursor = today
        if ((sessionsByDate[todayInt]?.sumOf { it.focusedMinutes } ?: 0) == 0) {
            cursor = calendarEngine.plusDays(today, -1)
        }
        while ((sessionsByDate[cursor.toInt()]?.sumOf { it.focusedMinutes } ?: 0) > 0 && streak < 365) {
            streak++
            cursor = calendarEngine.plusDays(cursor, -1)
        }

        val subjectBreakdown = sessions
            .groupBy { it.subjectNameSnapshot }
            .map { (name, list) ->
                val ratings = list.mapNotNull { it.selfFocusRating }
                SubjectStudySummary(
                    subjectName = name,
                    totalMinutes = list.sumOf { it.focusedMinutes },
                    sessionCount = list.size,
                    averageFocusRating = if (ratings.isNotEmpty()) ratings.average() else null
                )
            }
            .sortedByDescending { it.totalMinutes }

        val baselineComparison = runCatching {
            studyPlanRepository.compareBaselineWithActive(todayInt)
        }.getOrNull()

        val learningMemory = computeLearningMemory(sessions, timeZone)

        StudyAnalyticsSnapshot(
            todayJalaliInt = todayInt,
            todayFocusedMinutes = todayMinutes,
            dailyTargetMinutes = dailyTarget,
            weeklyFocusedMinutes = weeklyTotal,
            weeklyAverageMinutesPerDay = (weeklyTotal / 7.0).roundToInt(),
            streakDays = streak,
            last7DaysTrend = trend,
            subjectBreakdown = subjectBreakdown,
            todayBaselineComparison = baselineComparison,
            learningMemory = learningMemory,
            recentSessions = sessions.sortedByDescending { it.startedAtUtcMillis }.take(15)
        )
    }

    suspend fun logStudySession(
        subjectId: Long?,
        subjectNameSnapshot: String?,
        focusedMinutes: Int,
        selfFocusRating: Int?,
        notes: String?,
        planItemId: Long? = null,
        assignmentId: Long? = null,
        sessionDateJalali: Int = schoolClock.todayJalaliDateInt()
    ): StudySessionEntity {
        require(focusedMinutes in 1..600) { "مدت مطالعه باید بین ۱ تا ۶۰۰ دقیقه باشد." }
        if (selfFocusRating != null) {
            require(selfFocusRating in 1..5) { "امتیاز تمرکز باید بین ۱ تا ۵ باشد." }
        }
        val endedAt = schoolClock.currentEpochUtcMillis()
        val startedAt = (endedAt - focusedMinutes * 60_000L).coerceAtLeast(0L)
        val saved = academicRepository.logStudySession(
            sessionDateJalali = sessionDateJalali,
            startedAtUtcMillis = startedAt,
            endedAtUtcMillis = endedAt,
            focusedMinutes = focusedMinutes,
            subjectId = subjectId,
            planItemId = planItemId,
            assignmentId = assignmentId,
            subjectNameSnapshot = subjectNameSnapshot,
            selfFocusRating = selfFocusRating,
            notes = notes
        )
        if (planItemId != null) {
            studyPlanRepository.updatePlanItemStatus(planItemId, PlanItemStatus.DONE)
        }
        return saved
    }

    companion object {
        fun computeLearningMemory(
            sessions: List<StudySessionEntity>,
            timeZone: TimeZone = TimeZone.getTimeZone(SchoolClock.DEFAULT_SCHOOL_TIMEZONE_ID)
        ): LearningMemorySummary {
            val distinctDays = sessions.map { it.sessionDateJalali }.toSet().size
            val totalCount = sessions.size

            if (totalCount < LearningMemorySummary.MIN_SESSIONS_THRESHOLD ||
                distinctDays < LearningMemorySummary.MIN_DISTINCT_DAYS_THRESHOLD
            ) {
                return LearningMemorySummary(
                    hasSufficientData = false,
                    totalSessionsObserved = totalCount,
                    distinctDaysObserved = distinctDays,
                    recommendedBlockMinutes = null,
                    bestTimeWindowFa = null,
                    averageFocusRating = null,
                    insightsFa = listOf(
                        "داده کافی برای تحلیل الگوی یادگیری ثبت نشده است (حداقل ${LearningMemorySummary.MIN_SESSIONS_THRESHOLD} جلسه در ${LearningMemorySummary.MIN_DISTINCT_DAYS_THRESHOLD} روز متفاوت نیاز است؛ وضعیت فعلی: $totalCount جلسه در $distinctDays روز)."
                    )
                )
            }

            val ratings = sessions.mapNotNull { it.selfFocusRating }
            val avgRating = if (ratings.isNotEmpty()) ratings.average() else null

            // Recommend block length from high-focus sessions (rating >= 4) or overall median
            val highFocusSessions = sessions.filter { (it.selfFocusRating ?: 3) >= 4 }
            val sourceForDuration = if (highFocusSessions.size >= 3) highFocusSessions else sessions
            val avgDuration = sourceForDuration.map { it.focusedMinutes }.average()
            val recommendedBlock = ((avgDuration / 5.0).roundToInt() * 5).coerceIn(25, 60)

            // Best time-of-day window (API 24-safe Calendar)
            val bucketScores = mutableMapOf<String, MutableList<Double>>()
            val cal = Calendar.getInstance(timeZone)
            for (s in sessions) {
                cal.timeInMillis = s.startedAtUtcMillis
                val hour = cal.get(Calendar.HOUR_OF_DAY)
                val bucket = when (hour) {
                    in 5..11 -> "صبح (۰۵ تا ۱۲)"
                    in 12..16 -> "بعدازظهر (۱۲ تا ۱۷)"
                    in 17..20 -> "عصر (۱۷ تا ۲۱)"
                    else -> "شب (۲۱ تا ۰۵)"
                }
                val score = (s.selfFocusRating ?: 3).toDouble() * (s.focusedMinutes.coerceAtMost(90) / 45.0)
                bucketScores.getOrPut(bucket) { mutableListOf() }.add(score)
            }
            val bestWindow = bucketScores.maxByOrNull { (_, scores) -> scores.average() }?.key

            val insights = mutableListOf<String>()
            insights += "بازه پیشنهادی هر بلوک مطالعه بر اساس جلسات واقعی شما: حدود $recommendedBlock دقیقه."
            if (bestWindow != null) {
                insights += "بهترین بازه بازدهی مشاهده‌شده تاکنون: $bestWindow."
            }
            if (avgRating != null) {
                insights += "میانگین تمرکز ثبت‌شده: ${"%.1f".format(avgRating)} از ۵ در $totalCount جلسه."
            }

            return LearningMemorySummary(
                hasSufficientData = true,
                totalSessionsObserved = totalCount,
                distinctDaysObserved = distinctDays,
                recommendedBlockMinutes = recommendedBlock,
                bestTimeWindowFa = bestWindow,
                averageFocusRating = avgRating,
                insightsFa = insights
            )
        }
    }
}
