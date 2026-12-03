package com.hadafmand.app.domain.schedule

import com.hadafmand.app.core.calendar.IranWeekday
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.JalaliDate
import com.hadafmand.app.core.calendar.JalaliDateIntValidator
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.data.local.entity.ClassSessionEntity
import com.hadafmand.app.data.local.entity.SubjectEntity
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.MetadataRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/**
 * Enriched domain projection of an active class session joined with its active [SubjectEntity].
 *
 * Notice [teacherName] is read directly and strictly from [SubjectEntity.teacherName] and is never
 * duplicated into [locationOrRoom].
 */
data class WeeklyScheduleSessionItem(
    val sessionId: Long,
    val subjectId: Long,
    val subjectTitle: String,
    val subjectColorHex: String,
    val teacherName: String?,
    val mode: ClassSessionScheduleMode,
    val startMinuteOfDay: Int,
    val endMinuteOfDay: Int,
    val locationOrRoom: String?,
    val createdAtUtcMillis: Long,
    val isConflicting: Boolean
) {
    val weekday: IranWeekday
        get() = mode.weekday

    val isRecurringWeekly: Boolean
        get() = mode is ClassSessionScheduleMode.RecurringWeekly

    val specificDateJalali: JalaliDate?
        get() = (mode as? ClassSessionScheduleMode.SpecificDate)?.jalaliDate

    fun toConflictCandidate(): ClassSessionConflictCandidate = ClassSessionConflictCandidate(
        sessionId = sessionId,
        subjectId = subjectId,
        subjectTitle = subjectTitle,
        subjectIsArchived = false,
        mode = mode,
        startMinuteOfDay = startMinuteOfDay,
        endMinuteOfDay = endMinuteOfDay,
        locationOrRoom = locationOrRoom
    )
}

/**
 * One day column inside an Iranian Saturday-to-Friday week view.
 */
data class WeeklyScheduleDay(
    val jalaliDate: JalaliDate,
    val weekday: IranWeekday,
    val isToday: Boolean,
    val sessions: List<WeeklyScheduleSessionItem>
) {
    val hasConflict: Boolean
        get() = sessions.any { it.isConflicting }
}

/**
 * Consistent reactive snapshot of the student's active weekly class schedule, active subjects,
 * timezone-aware current date, and any legacy active conflicts (e.g. exposed after unarchiving a subject).
 */
data class WeeklyScheduleSnapshot(
    val schoolTimeZoneId: String,
    val todayJalaliDate: JalaliDate,
    val todayWeekday: IranWeekday,
    val currentWeekStartSaturday: JalaliDate,
    val activeSubjects: List<SubjectEntity>,
    val activeSessions: List<WeeklyScheduleSessionItem>,
    val activeConflicts: List<ClassSessionConflictPair>,
    val conflictingSessionIds: Set<Long>
)

/**
 * Explicit outcome of creating or updating a class session.
 */
sealed interface WeeklyScheduleMutationResult {
    data class Success(val session: ClassSessionEntity) : WeeklyScheduleMutationResult
    data class Conflict(val detail: ScheduleConflictDetail) : WeeklyScheduleMutationResult
    data class ValidationError(val message: String) : WeeklyScheduleMutationResult
    data class NotFound(val message: String) : WeeklyScheduleMutationResult
    data class Failure(val message: String) : WeeklyScheduleMutationResult
}

/**
 * Explicit outcome of deleting a class session.
 */
sealed interface WeeklyScheduleDeleteResult {
    data object Deleted : WeeklyScheduleDeleteResult
    data class NotFound(val message: String) : WeeklyScheduleDeleteResult
    data class Failure(val message: String) : WeeklyScheduleDeleteResult
}

/**
 * Pure domain UseCase coordinating reactive weekly schedule composition, Iranian Saturday-to-Friday
 * week calculations, timezone-aware "today" resolution, active conflict inspection, and transactional
 * class session CRUD without Android or Compose dependencies.
 *
 * Strictly rethrows [CancellationException] across all suspend operations.
 */
class ManageWeeklyScheduleUseCase(
    private val academicRepository: AcademicRepository,
    private val metadataRepository: MetadataRepository,
    private val schoolClock: SchoolClock,
    private val calendarEngine: JalaliCalendarEngine
) {

    /**
     * Observes active class sessions, active subjects, and authoritative `system_metadata.schoolTimeZoneId`
     * together. Any change to `schoolTimeZoneId` recalculates `todayJalaliDate`, `todayWeekday`,
     * `currentWeekStartSaturday`, and the conflict engine's `referenceTodayJalaliInt` without altering
     * any session's local `startMinuteOfDay` or `endMinuteOfDay`.
     */
    fun observeScheduleSnapshot(): Flow<WeeklyScheduleSnapshot> = combine(
        academicRepository.observeAllClassSessions(),
        academicRepository.observeAllSubjects(),
        metadataRepository.observeMetadata()
    ) { allSessions, allSubjects, metadata ->
        val effectiveTimeZoneId = metadata?.schoolTimeZoneId
            ?.takeIf { SchoolClock.isValidTimeZoneId(it) }
            ?: schoolClock.currentTimeZoneId()

        val todayDate = schoolClock.todayJalaliDate(effectiveTimeZoneId)
        val todayWeekday = calendarEngine.weekdayOf(todayDate)
        val currentWeekStart = weekStartSaturdayOf(todayDate)

        val activeSubjects = allSubjects
            .filterNot { it.isArchived }
            .sortedBy { it.title }
        val activeSubjectsById = activeSubjects.associateBy { it.id }

        val activeRawItems = mutableListOf<WeeklyScheduleSessionItem>()
        for (entity in allSessions) {
            val subject = activeSubjectsById[entity.subjectId] ?: continue
            val mode = resolvePersistedMode(entity) ?: continue
            activeRawItems += WeeklyScheduleSessionItem(
                sessionId = entity.id,
                subjectId = subject.id,
                subjectTitle = subject.title,
                subjectColorHex = subject.colorHex,
                teacherName = subject.teacherName,
                mode = mode,
                startMinuteOfDay = entity.startMinuteOfDay,
                endMinuteOfDay = entity.endMinuteOfDay,
                locationOrRoom = entity.locationOrRoom,
                createdAtUtcMillis = entity.createdAtUtcMillis,
                isConflicting = false
            )
        }

        val activeConflicts = ClassSessionConflictChecker.findAllActiveConflicts(
            sessions = activeRawItems.map { it.toConflictCandidate() },
            referenceTodayJalaliInt = todayDate.toInt()
        )
        val conflictingIds = buildSet {
            for (pair in activeConflicts) {
                pair.first.sessionId?.let { add(it) }
                pair.second.sessionId?.let { add(it) }
            }
        }

        val enrichedSessions = activeRawItems
            .map { item ->
                if (item.sessionId in conflictingIds) item.copy(isConflicting = true) else item
            }
            .sortedWith(SESSION_DISPLAY_COMPARATOR)

        WeeklyScheduleSnapshot(
            schoolTimeZoneId = effectiveTimeZoneId,
            todayJalaliDate = todayDate,
            todayWeekday = todayWeekday,
            currentWeekStartSaturday = currentWeekStart,
            activeSubjects = activeSubjects,
            activeSessions = enrichedSessions,
            activeConflicts = activeConflicts,
            conflictingSessionIds = conflictingIds
        )
    }

    /**
     * Builds the ordered 7-day Iranian school week (Saturday..Friday) starting at [weekStartSaturday],
     * matching active recurring weekly sessions for each weekday and active specific-date sessions for
     * each exact Jalali date.
     */
    fun buildWeekDays(
        weekStartSaturday: JalaliDate,
        snapshot: WeeklyScheduleSnapshot
    ): List<WeeklyScheduleDay> {
        val canonicalStart = weekStartSaturdayOf(weekStartSaturday)
        return List(DAYS_IN_WEEK) { offset ->
            val date = calendarEngine.plusDays(canonicalStart, offset)
            val weekday = IranWeekday.fromIndexFromSaturday(offset)
            val dateInt = date.toInt()
            val daySessions = snapshot.activeSessions
                .filter { item ->
                    when (val mode = item.mode) {
                        is ClassSessionScheduleMode.RecurringWeekly -> mode.weekday == weekday
                        is ClassSessionScheduleMode.SpecificDate -> mode.jalaliDateInt == dateInt
                    }
                }
                .sortedWith(SESSION_DISPLAY_COMPARATOR)
            WeeklyScheduleDay(
                jalaliDate = date,
                weekday = weekday,
                isToday = date == snapshot.todayJalaliDate,
                sessions = daySessions
            )
        }
    }

    fun weekStartSaturdayOf(date: JalaliDate): JalaliDate {
        val validated = calendarEngine.validateDate(date)
        val weekday = calendarEngine.weekdayOf(validated)
        return calendarEngine.plusDays(validated, -weekday.indexFromSaturday)
    }

    fun shiftWeek(weekStartSaturday: JalaliDate, weekDelta: Int): JalaliDate {
        val canonicalStart = weekStartSaturdayOf(weekStartSaturday)
        return if (weekDelta == 0) {
            canonicalStart
        } else {
            calendarEngine.plusDays(canonicalStart, weekDelta * DAYS_IN_WEEK)
        }
    }

    fun validateJalaliDate(year: Int, month: Int, day: Int): JalaliDate =
        calendarEngine.createValidatedDate(year, month, day)

    fun weekdayOf(date: JalaliDate): IranWeekday = calendarEngine.weekdayOf(date)

    fun getCalendarEngine(): JalaliCalendarEngine = calendarEngine

    suspend fun createClassSession(
        subjectId: Long,
        mode: ClassSessionScheduleMode,
        startMinuteOfDay: Int,
        endMinuteOfDay: Int,
        locationOrRoom: String?
    ): WeeklyScheduleMutationResult {
        return try {
            val isRecurring = mode is ClassSessionScheduleMode.RecurringWeekly
            val specificDateInt = (mode as? ClassSessionScheduleMode.SpecificDate)?.jalaliDateInt
            val saved = academicRepository.createClassSession(
                subjectId = subjectId,
                weekdayIndex = mode.weekday.indexFromSaturday,
                startMinuteOfDay = startMinuteOfDay,
                endMinuteOfDay = endMinuteOfDay,
                locationOrRoom = locationOrRoom,
                isRecurringWeekly = isRecurring,
                specificDateJalali = specificDateInt
            )
            WeeklyScheduleMutationResult.Success(saved)
        } catch (ce: CancellationException) {
            throw ce
        } catch (conflict: ClassSessionConflictException) {
            WeeklyScheduleMutationResult.Conflict(conflict.conflict)
        } catch (iae: IllegalArgumentException) {
            WeeklyScheduleMutationResult.ValidationError(
                mapValidationExceptionMessage(iae)
            )
        } catch (_: Throwable) {
            WeeklyScheduleMutationResult.Failure(MSG_STORAGE_FAILURE)
        }
    }

    suspend fun updateClassSession(
        sessionId: Long,
        subjectId: Long,
        mode: ClassSessionScheduleMode,
        startMinuteOfDay: Int,
        endMinuteOfDay: Int,
        locationOrRoom: String?
    ): WeeklyScheduleMutationResult {
        return try {
            val existing = academicRepository.getClassSessionById(sessionId)
                ?: return WeeklyScheduleMutationResult.NotFound(MSG_SESSION_NOT_FOUND)

            val isRecurring = mode is ClassSessionScheduleMode.RecurringWeekly
            val specificDateInt = (mode as? ClassSessionScheduleMode.SpecificDate)?.jalaliDateInt

            val updatedEntity = existing.copy(
                subjectId = subjectId,
                weekdayIndex = mode.weekday.indexFromSaturday,
                startMinuteOfDay = startMinuteOfDay,
                endMinuteOfDay = endMinuteOfDay,
                locationOrRoom = locationOrRoom,
                isRecurringWeekly = isRecurring,
                specificDateJalali = specificDateInt
            )
            val saved = academicRepository.updateClassSession(updatedEntity)
            WeeklyScheduleMutationResult.Success(saved)
        } catch (ce: CancellationException) {
            throw ce
        } catch (conflict: ClassSessionConflictException) {
            WeeklyScheduleMutationResult.Conflict(conflict.conflict)
        } catch (iae: IllegalArgumentException) {
            WeeklyScheduleMutationResult.ValidationError(
                mapValidationExceptionMessage(iae)
            )
        } catch (_: Throwable) {
            WeeklyScheduleMutationResult.Failure(MSG_STORAGE_FAILURE)
        }
    }

    suspend fun deleteClassSession(sessionId: Long): WeeklyScheduleDeleteResult {
        return try {
            val deleted = academicRepository.deleteClassSession(sessionId)
            if (deleted) {
                WeeklyScheduleDeleteResult.Deleted
            } else {
                WeeklyScheduleDeleteResult.NotFound(MSG_SESSION_NOT_FOUND)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            WeeklyScheduleDeleteResult.Failure(MSG_STORAGE_FAILURE)
        }
    }

    private fun resolvePersistedMode(entity: ClassSessionEntity): ClassSessionScheduleMode? {
        return if (entity.isRecurringWeekly) {
            runCatching {
                ClassSessionScheduleMode.RecurringWeekly(
                    weekday = IranWeekday.fromIndexFromSaturday(entity.weekdayIndex)
                )
            }.getOrNull()
        } else {
            val dateInt = entity.specificDateJalali ?: return null
            runCatching {
                val parsed = JalaliDateIntValidator.parseOrThrow(dateInt, calendarEngine)
                ClassSessionScheduleMode.SpecificDate(
                    jalaliDate = parsed,
                    weekday = calendarEngine.weekdayOf(parsed)
                )
            }.getOrNull()
        }
    }

    private fun mapValidationExceptionMessage(iae: IllegalArgumentException): String {
        val raw = iae.message.orEmpty()
        return when {
            raw.contains("archived", ignoreCase = true) ->
                "امکان ثبت کلاس برای درس بایگانی‌شده وجود ندارد."
            raw.contains("does not exist", ignoreCase = true) ->
                "درس یا جلسه کلاس انتخاب‌شده دیگر وجود ندارد."
            raw.contains("locationOrRoom", ignoreCase = true) ->
                "طول نام مکان یا کلاس بیش از حد مجاز (${ClassSessionEntity.MAX_LOCATION_LENGTH} نویسه) است."
            else -> MSG_INVALID_INPUT
        }
    }

    companion object {
        const val DAYS_IN_WEEK: Int = 7

        const val MSG_LOAD_FAILURE: String =
            "بارگذاری برنامه هفتگی با خطا مواجه شد. لطفاً دوباره تلاش کنید."
        const val MSG_STORAGE_FAILURE: String =
            "ذخیره‌سازی تغییرات برنامه هفتگی با خطای پایگاه داده مواجه شد."
        const val MSG_SESSION_NOT_FOUND: String =
            "جلسه کلاس مورد نظر پیدا نشد یا قبلاً حذف شده است."
        const val MSG_INVALID_INPUT: String =
            "اطلاعات واردشده برای کلاس معتبر نیست. لطفاً مقادیر را بررسی کنید."

        private val SESSION_DISPLAY_COMPARATOR: Comparator<WeeklyScheduleSessionItem> =
            compareBy<WeeklyScheduleSessionItem>(
                { it.startMinuteOfDay },
                { it.endMinuteOfDay },
                { it.sessionId }
            )
    }
}
