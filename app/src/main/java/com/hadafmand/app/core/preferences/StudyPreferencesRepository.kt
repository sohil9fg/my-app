package com.hadafmand.app.core.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.hadafmand.app.data.local.entity.StudentProfileEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.retryWhen
import java.io.IOException

/**
 * Lightweight, local-only supplementary study preferences stored in Preferences DataStore.
 *
 * Architectural boundary (zero duplication with Room):
 * - Room (`student_profile` + `system_metadata`) is the single source of truth for core durable
 *   student profile fields (`displayName`, `educationStage`, `gradeLevel`, `studyField`,
 *   `academicYearJalali`, `dailyStudyTargetMinutes`, `schoolTimeZoneId`) and Onboarding completion.
 * - This DataStore holds ONLY optional supplementary preferences absent from Schema v1:
 *   optional `schoolName` and daily preferred study window (`preferredStudyStartMinuteOfDay`,
 *   `preferredStudyEndMinuteOfDay`), plus a transient persistent intent journal used exclusively
 *   to reconcile Room and DataStore cleanly after an abrupt crash mid-save.
 */
data class StudyPreferences(
    val schoolName: String? = null,
    val preferredStudyStartMinuteOfDay: Int = DEFAULT_STUDY_START_MINUTE_OF_DAY,
    val preferredStudyEndMinuteOfDay: Int = DEFAULT_STUDY_END_MINUTE_OF_DAY
) {
    init {
        if (schoolName != null) {
            require(schoolName.length <= MAX_SCHOOL_NAME_LENGTH) {
                "schoolName exceeds max length $MAX_SCHOOL_NAME_LENGTH"
            }
        }
        require(preferredStudyStartMinuteOfDay in MIN_MINUTE_OF_DAY..MAX_MINUTE_OF_DAY) {
            "preferredStudyStartMinuteOfDay $preferredStudyStartMinuteOfDay is out of 0..1439"
        }
        require(preferredStudyEndMinuteOfDay in MIN_MINUTE_OF_DAY..MAX_MINUTE_OF_DAY) {
            "preferredStudyEndMinuteOfDay $preferredStudyEndMinuteOfDay is out of 0..1439"
        }
        require(preferredStudyEndMinuteOfDay > preferredStudyStartMinuteOfDay) {
            "preferredStudyEndMinuteOfDay ($preferredStudyEndMinuteOfDay) must be after start ($preferredStudyStartMinuteOfDay)"
        }
        require((preferredStudyEndMinuteOfDay - preferredStudyStartMinuteOfDay) >= MIN_STUDY_WINDOW_MINUTES) {
            "Preferred study window must be at least $MIN_STUDY_WINDOW_MINUTES minutes"
        }
    }

    companion object {
        const val MIN_MINUTE_OF_DAY: Int = 0
        const val MAX_MINUTE_OF_DAY: Int = 1_439
        const val DEFAULT_STUDY_START_MINUTE_OF_DAY: Int = 16 * 60 // 16:00
        const val DEFAULT_STUDY_END_MINUTE_OF_DAY: Int = 21 * 60 // 21:00
        const val MIN_STUDY_WINDOW_MINUTES: Int = 30
        const val MAX_SCHOOL_NAME_LENGTH: Int = 100
    }
}

/**
 * Explicit reactive state of reading supplementary [StudyPreferences] from DataStore.
 *
 * Unlike silently substituting `emptyPreferences()` on persistent `IOException`, this sealed state
 * keeps transient/persistent read failures distinguishable from real persisted user preferences
 * while keeping the outer stream alive for explicit re-subscription via
 * [StudyPreferencesRepository.requestPreferencesRetry].
 */
sealed interface StudyPreferencesReadState {
    data class Loaded(val preferences: StudyPreferences) : StudyPreferencesReadState
    data class ReadFailure(
        val cause: IOException,
        val attemptsExhausted: Int
    ) : StudyPreferencesReadState
}

enum class PendingProfileMutationKind(val persistedValue: String) {
    ONBOARDING("ONBOARDING"),
    PROFILE_UPDATE("PROFILE_UPDATE");

    companion object {
        fun fromPersistedValue(value: String?): PendingProfileMutationKind? =
            entries.firstOrNull { it.persistedValue == value }
    }
}

/**
 * Raised when pending intent-journal keys are present on disk in DataStore but are incomplete or
 * malformed, so reconciliation halts cleanly with a conflict instead of guessing or deleting data.
 */
class MalformedPendingJournalException(
    val transactionId: String?,
    message: String
) : IllegalStateException(message)

/**
 * Persistent intent journal written to DataStore BEFORE committing a coordinated Room+DataStore
 * mutation so startup recovery can deterministically roll forward (if Room committed), roll back
 * (if Room clearly remained on pre-commit state), or halt with [RecoveryConflict] if Room is in
 * an unknown/contradictory state without ever deleting valid data.
 */
data class PendingStudyPreferencesJournal(
    val transactionId: String,
    val kind: PendingProfileMutationKind,
    val targetPreferences: StudyPreferences,
    val expectedRoomFingerprint: String,
    val previousRoomFingerprint: String,
    val previousProfileUpdatedAtUtcMillis: Long = NO_PREVIOUS_PROFILE_TIMESTAMP,
    val createdAtUtcMillis: Long
) {
    companion object {
        const val NO_PREVIOUS_PROFILE_TIMESTAMP: Long = -1L
    }
}

private val Context.hadafmandStudyPreferencesDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "hadafmand_study_preferences",
    corruptionHandler = StudyPreferencesRepository.createCorruptionHandler()
)

/**
 * Offline DataStore repository for lightweight supplementary study preferences with:
 * - [ReplaceFileCorruptionHandler] recovering corrupted protobuf files to [emptyPreferences],
 * - Separate critical journal read path ([getPendingMutationJournal]) that NEVER converts
 *   [IOException] to `emptyPreferences()` or `null`,
 * - Resilient UI preferences stream ([studyPreferencesStateFlow]) with controlled `retryWhen`
 *   backoff, distinguishable [StudyPreferencesReadState.ReadFailure] state (never masking errors
 *   as real persisted defaults), and live re-subscription via [requestPreferencesRetry],
 * - Never swallowing [CancellationException], non-[IOException] errors, or write failures,
 * - Strict 30-minute minimum study window decoding parity with domain validation,
 * - Authoritative Room state fingerprinting combining `student_profile` AND
 *   `system_metadata.schoolTimeZoneId`.
 */
class StudyPreferencesRepository(
    private val dataStore: DataStore<Preferences>,
    private val maxReadRetries: Int = DEFAULT_MAX_READ_RETRIES,
    private val initialRetryBackoffMillis: Long = DEFAULT_INITIAL_RETRY_BACKOFF_MILLIS
) {
    constructor(context: Context) : this(context.applicationContext.hadafmandStudyPreferencesDataStore)

    init {
        require(maxReadRetries >= 0) { "maxReadRetries must be >= 0, got $maxReadRetries" }
        require(initialRetryBackoffMillis >= 0L) {
            "initialRetryBackoffMillis must be >= 0, got $initialRetryBackoffMillis"
        }
    }

    private object Keys {
        // Committed preference keys (active state observed by UI)
        val SCHOOL_NAME = stringPreferencesKey("student_school_name")
        val PREFERRED_STUDY_START_MINUTE = intPreferencesKey("preferred_study_start_minute")
        val PREFERRED_STUDY_END_MINUTE = intPreferencesKey("preferred_study_end_minute")

        // Pending intent-journal keys (never overwrite committed keys until finalized)
        val PENDING_TX_ID = stringPreferencesKey("pending_profile_tx_id")
        val PENDING_TX_KIND = stringPreferencesKey("pending_profile_tx_kind")
        val PENDING_TARGET_SCHOOL_PRESENT = booleanPreferencesKey("pending_target_school_present")
        val PENDING_TARGET_SCHOOL_NAME = stringPreferencesKey("pending_target_school_name")
        val PENDING_TARGET_START_MINUTE = intPreferencesKey("pending_target_start_minute")
        val PENDING_TARGET_END_MINUTE = intPreferencesKey("pending_target_end_minute")
        val PENDING_EXPECTED_ROOM_FINGERPRINT = stringPreferencesKey("pending_expected_room_fingerprint")
        val PENDING_PREV_ROOM_FINGERPRINT = stringPreferencesKey("pending_prev_room_fingerprint")
        val PENDING_PREV_PROFILE_UPDATED_AT_UTC = longPreferencesKey("pending_prev_profile_updated_at_utc")
        val PENDING_CREATED_AT_UTC = longPreferencesKey("pending_tx_created_at_utc")

        val ALL_PENDING_KEYS: List<Preferences.Key<*>> = listOf(
            PENDING_TX_ID,
            PENDING_TX_KIND,
            PENDING_TARGET_SCHOOL_PRESENT,
            PENDING_TARGET_SCHOOL_NAME,
            PENDING_TARGET_START_MINUTE,
            PENDING_TARGET_END_MINUTE,
            PENDING_EXPECTED_ROOM_FINGERPRINT,
            PENDING_PREV_ROOM_FINGERPRINT,
            PENDING_PREV_PROFILE_UPDATED_AT_UTC,
            PENDING_CREATED_AT_UTC
        )
    }

    private val retryTrigger = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /**
     * Requests a fresh re-subscription of [studyPreferencesStateFlow] (and [studyPreferencesFlow])
     * to the underlying DataStore after a persistent read error or external recovery.
     */
    fun requestPreferencesRetry() {
        retryTrigger.tryEmit(Unit)
    }

    /**
     * Resilient reactive stream of supplementary study preferences for UI observation.
     *
     * - Retries transient [IOException] up to [maxReadRetries] times with bounded exponential backoff.
     * - If retries are exhausted on [IOException], emits [StudyPreferencesReadState.ReadFailure]
     *   rather than falsely emitting default preferences as persisted data, while keeping the outer
     *   stream alive for re-subscription via [requestPreferencesRetry].
     * - Non-[IOException] errors and [CancellationException] are NEVER swallowed and always rethrown.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val studyPreferencesStateFlow: Flow<StudyPreferencesReadState> = retryTrigger
        .onStart { emit(Unit) }
        .flatMapLatest {
            dataStore.data
                .retryWhen { cause, attempt ->
                    if (cause is CancellationException) throw cause
                    if (cause is IOException && attempt < maxReadRetries.toLong()) {
                        val backoffMs = computeRetryBackoffMillis(attempt)
                        if (backoffMs > 0L) {
                            delay(backoffMs)
                        }
                        true
                    } else {
                        false
                    }
                }
                .map<Preferences, StudyPreferencesReadState> { prefs ->
                    StudyPreferencesReadState.Loaded(decodePreferences(prefs))
                }
                .catch { cause ->
                    if (cause is CancellationException) throw cause
                    if (cause is IOException) {
                        emit(
                            StudyPreferencesReadState.ReadFailure(
                                cause = cause,
                                attemptsExhausted = maxReadRetries + 1
                            )
                        )
                    } else {
                        throw cause
                    }
                }
        }

    /**
     * Direct stream of decoded [StudyPreferences]. Retries transient [IOException] with backoff
     * and propagates [IOException] if all retries are exhausted (never misrepresenting default
     * preferences as persisted values).
     */
    val studyPreferencesFlow: Flow<StudyPreferences> = studyPreferencesStateFlow.map { state ->
        when (state) {
            is StudyPreferencesReadState.Loaded -> state.preferences
            is StudyPreferencesReadState.ReadFailure -> throw state.cause
        }
    }

    /**
     * Reads current persisted [StudyPreferences], retrying transient [IOException] with backoff
     * and throwing [IOException] if reading still fails.
     */
    suspend fun getStudyPreferences(): StudyPreferences = studyPreferencesFlow.first()

    /**
     * Critical journal read path for crash recovery (P3C-MEDIUM-01).
     *
     * Reads directly from `dataStore.data.first()` WITHOUT catching or converting [IOException]
     * into `emptyPreferences()`, so a transient disk read failure is NEVER misinterpreted as
     * `null` / `NoPendingTransaction`.
     *
     * @throws IOException if DataStore cannot be read cleanly.
     * @throws MalformedPendingJournalException if partial or corrupted journal keys exist on disk.
     */
    suspend fun getPendingMutationJournal(): PendingStudyPreferencesJournal? {
        val rawPreferences = dataStore.data.first()
        return decodePendingJournalStrict(rawPreferences)
    }

    /**
     * Atomically writes committed study preferences and clears any stale pending journal.
     * Write errors (including [IOException]) are NEVER swallowed and propagate to the caller.
     */
    suspend fun saveStudyPreferences(preferences: StudyPreferences) {
        val normalizedSchool = normalizeSchoolName(preferences.schoolName)
        dataStore.edit { prefs ->
            writeCommittedPreferences(prefs, normalizedSchool, preferences)
            removePendingJournalKeys(prefs)
        }
    }

    /**
     * Phase 1 (PREPARE) of the two-store crash-recovery protocol.
     *
     * Persists the intent journal in DataStore WITHOUT modifying the committed preference keys.
     * If Room fails or the app is killed before Room commits, committed preferences remain 100%
     * intact on their previous values.
     */
    suspend fun stagePendingMutation(journal: PendingStudyPreferencesJournal) {
        val normalizedSchool = normalizeSchoolName(journal.targetPreferences.schoolName)
        dataStore.edit { prefs ->
            prefs[Keys.PENDING_TX_ID] = journal.transactionId
            prefs[Keys.PENDING_TX_KIND] = journal.kind.persistedValue
            prefs[Keys.PENDING_TARGET_SCHOOL_PRESENT] = normalizedSchool != null
            if (normalizedSchool == null) {
                prefs.remove(Keys.PENDING_TARGET_SCHOOL_NAME)
            } else {
                prefs[Keys.PENDING_TARGET_SCHOOL_NAME] = normalizedSchool
            }
            prefs[Keys.PENDING_TARGET_START_MINUTE] = journal.targetPreferences.preferredStudyStartMinuteOfDay
            prefs[Keys.PENDING_TARGET_END_MINUTE] = journal.targetPreferences.preferredStudyEndMinuteOfDay
            prefs[Keys.PENDING_EXPECTED_ROOM_FINGERPRINT] = journal.expectedRoomFingerprint
            prefs[Keys.PENDING_PREV_ROOM_FINGERPRINT] = journal.previousRoomFingerprint
            prefs[Keys.PENDING_PREV_PROFILE_UPDATED_AT_UTC] = journal.previousProfileUpdatedAtUtcMillis
            prefs[Keys.PENDING_CREATED_AT_UTC] = journal.createdAtUtcMillis
        }
    }

    /**
     * Phase 3 (FINALIZE) of the two-store crash-recovery protocol.
     *
     * Atomically promotes the staged target preferences for [transactionId] into the committed
     * keys and clears all pending journal keys in a single DataStore edit.
     *
     * @return `true` if the matching journal was found and committed; `false` otherwise.
     */
    suspend fun commitPendingMutation(transactionId: String): Boolean {
        var committed = false
        dataStore.edit { prefs ->
            val currentJournal = decodePendingJournalStrict(prefs)
            if (currentJournal != null && currentJournal.transactionId == transactionId) {
                val normalizedSchool = normalizeSchoolName(currentJournal.targetPreferences.schoolName)
                writeCommittedPreferences(prefs, normalizedSchool, currentJournal.targetPreferences)
                removePendingJournalKeys(prefs)
                committed = true
            }
        }
        return committed
    }

    /**
     * Clears the pending intent journal without altering committed preferences.
     * When [expectedTransactionId] is non-null, clears only if the stored transaction ID matches.
     */
    suspend fun clearPendingMutation(expectedTransactionId: String? = null): Boolean {
        var cleared = false
        dataStore.edit { prefs ->
            val currentId = prefs[Keys.PENDING_TX_ID]
            if (currentId != null && (expectedTransactionId == null || currentId == expectedTransactionId)) {
                removePendingJournalKeys(prefs)
                cleared = true
            }
        }
        return cleared
    }

    private fun computeRetryBackoffMillis(attempt: Long): Long {
        if (initialRetryBackoffMillis <= 0L) return 0L
        val multiplier = 1L shl attempt.toInt().coerceIn(0, 4)
        return (initialRetryBackoffMillis * multiplier).coerceAtMost(MAX_RETRY_BACKOFF_MILLIS)
    }

    private fun writeCommittedPreferences(
        prefs: MutablePreferences,
        normalizedSchool: String?,
        preferences: StudyPreferences
    ) {
        if (normalizedSchool == null) {
            prefs.remove(Keys.SCHOOL_NAME)
        } else {
            prefs[Keys.SCHOOL_NAME] = normalizedSchool
        }
        prefs[Keys.PREFERRED_STUDY_START_MINUTE] = preferences.preferredStudyStartMinuteOfDay
        prefs[Keys.PREFERRED_STUDY_END_MINUTE] = preferences.preferredStudyEndMinuteOfDay
    }

    private fun removePendingJournalKeys(prefs: MutablePreferences) {
        prefs.remove(Keys.PENDING_TX_ID)
        prefs.remove(Keys.PENDING_TX_KIND)
        prefs.remove(Keys.PENDING_TARGET_SCHOOL_PRESENT)
        prefs.remove(Keys.PENDING_TARGET_SCHOOL_NAME)
        prefs.remove(Keys.PENDING_TARGET_START_MINUTE)
        prefs.remove(Keys.PENDING_TARGET_END_MINUTE)
        prefs.remove(Keys.PENDING_EXPECTED_ROOM_FINGERPRINT)
        prefs.remove(Keys.PENDING_PREV_ROOM_FINGERPRINT)
        prefs.remove(Keys.PENDING_PREV_PROFILE_UPDATED_AT_UTC)
        prefs.remove(Keys.PENDING_CREATED_AT_UTC)
    }

    private fun normalizeSchoolName(raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= StudyPreferences.MAX_SCHOOL_NAME_LENGTH }

    private fun decodePreferences(prefs: Preferences): StudyPreferences {
        val rawSchool = normalizeSchoolName(prefs[Keys.SCHOOL_NAME])
        val rawStart = prefs[Keys.PREFERRED_STUDY_START_MINUTE]
        val rawEnd = prefs[Keys.PREFERRED_STUDY_END_MINUTE]

        return if (isValidStudyWindow(rawStart, rawEnd)) {
            StudyPreferences(
                schoolName = rawSchool,
                preferredStudyStartMinuteOfDay = rawStart!!,
                preferredStudyEndMinuteOfDay = rawEnd!!
            )
        } else {
            StudyPreferences(
                schoolName = rawSchool,
                preferredStudyStartMinuteOfDay = StudyPreferences.DEFAULT_STUDY_START_MINUTE_OF_DAY,
                preferredStudyEndMinuteOfDay = StudyPreferences.DEFAULT_STUDY_END_MINUTE_OF_DAY
            )
        }
    }

    private fun decodePendingJournalStrict(prefs: Preferences): PendingStudyPreferencesJournal? {
        val hasAnyPendingKey = Keys.ALL_PENDING_KEYS.any { key -> prefs.contains(key) }
        if (!hasAnyPendingKey) return null

        val txId = prefs[Keys.PENDING_TX_ID]?.takeIf { it.isNotBlank() }
            ?: throw MalformedPendingJournalException(
                transactionId = null,
                message = "Pending mutation journal is missing a valid transactionId"
            )
        val kind = PendingProfileMutationKind.fromPersistedValue(prefs[Keys.PENDING_TX_KIND])
            ?: throw MalformedPendingJournalException(
                transactionId = txId,
                message = "Pending mutation journal '$txId' has missing or unknown kind"
            )
        val rawStart = prefs[Keys.PENDING_TARGET_START_MINUTE]
        val rawEnd = prefs[Keys.PENDING_TARGET_END_MINUTE]
        if (!isValidStudyWindow(rawStart, rawEnd)) {
            throw MalformedPendingJournalException(
                transactionId = txId,
                message = "Pending mutation journal '$txId' has an invalid target study window ($rawStart..$rawEnd)"
            )
        }

        val schoolPresent = prefs[Keys.PENDING_TARGET_SCHOOL_PRESENT]
            ?: throw MalformedPendingJournalException(
                transactionId = txId,
                message = "Pending mutation journal '$txId' is missing school presence flag"
            )
        val targetSchool = if (schoolPresent) {
            normalizeSchoolName(prefs[Keys.PENDING_TARGET_SCHOOL_NAME])
                ?: throw MalformedPendingJournalException(
                    transactionId = txId,
                    message = "Pending mutation journal '$txId' expects a school name but value is missing/invalid"
                )
        } else {
            null
        }
        val expectedFingerprint = prefs[Keys.PENDING_EXPECTED_ROOM_FINGERPRINT]?.takeIf { it.isNotBlank() }
            ?: throw MalformedPendingJournalException(
                transactionId = txId,
                message = "Pending mutation journal '$txId' is missing expectedRoomFingerprint"
            )
        val prevFingerprint = prefs[Keys.PENDING_PREV_ROOM_FINGERPRINT]?.takeIf { it.isNotBlank() }
            ?: throw MalformedPendingJournalException(
                transactionId = txId,
                message = "Pending mutation journal '$txId' is missing previousRoomFingerprint"
            )
        val prevProfileUpdatedAt = prefs[Keys.PENDING_PREV_PROFILE_UPDATED_AT_UTC]
            ?: PendingStudyPreferencesJournal.NO_PREVIOUS_PROFILE_TIMESTAMP
        val createdAt = prefs[Keys.PENDING_CREATED_AT_UTC] ?: 0L

        return PendingStudyPreferencesJournal(
            transactionId = txId,
            kind = kind,
            targetPreferences = StudyPreferences(
                schoolName = targetSchool,
                preferredStudyStartMinuteOfDay = rawStart!!,
                preferredStudyEndMinuteOfDay = rawEnd!!
            ),
            expectedRoomFingerprint = expectedFingerprint,
            previousRoomFingerprint = prevFingerprint,
            previousProfileUpdatedAtUtcMillis = prevProfileUpdatedAt,
            createdAtUtcMillis = createdAt
        )
    }

    private fun isValidStudyWindow(startMinute: Int?, endMinute: Int?): Boolean {
        if (startMinute == null || endMinute == null) return false
        if (startMinute !in StudyPreferences.MIN_MINUTE_OF_DAY..StudyPreferences.MAX_MINUTE_OF_DAY) return false
        if (endMinute !in StudyPreferences.MIN_MINUTE_OF_DAY..StudyPreferences.MAX_MINUTE_OF_DAY) return false
        if (endMinute <= startMinute) return false
        return (endMinute - startMinute) >= StudyPreferences.MIN_STUDY_WINDOW_MINUTES
    }

    companion object {
        const val DEFAULT_MAX_READ_RETRIES: Int = 3
        const val DEFAULT_INITIAL_RETRY_BACKOFF_MILLIS: Long = 50L
        const val MAX_RETRY_BACKOFF_MILLIS: Long = 1_000L

        private const val FINGERPRINT_SEPARATOR: String = "\u001F"
        private const val FINGERPRINT_ABSENT_PREFIX: String = "ABSENT"
        private const val FINGERPRINT_PRESENT_PREFIX: String = "PRESENT"

        /**
         * Shared corruption handler replacing corrupted DataStore protobuf files with
         * [emptyPreferences] so the app never crashes on corrupted local preferences.
         */
        fun createCorruptionHandler(): ReplaceFileCorruptionHandler<Preferences> =
            ReplaceFileCorruptionHandler { emptyPreferences() }

        /**
         * Deterministic canonical fingerprint covering ALL core Room `student_profile` columns AND
         * the authoritative `system_metadata.schoolTimeZoneId` (P3C-MEDIUM-02).
         *
         * Including both `profileTimeZoneId` and `authoritativeMetadataTimeZoneId` guarantees that
         * even when a prior timezone split existed between `system_metadata` and `student_profile`,
         * pre-commit and post-commit Room fingerprints are strictly distinct and unambiguous.
         */
        fun computeRoomProfileFingerprint(
            displayName: String,
            educationStage: String,
            gradeLevel: Int,
            studyField: String,
            academicYearJalali: Int,
            dailyStudyTargetMinutes: Int,
            schoolTimeZoneId: String,
            authoritativeMetadataTimeZoneId: String = schoolTimeZoneId
        ): String = listOf(
            FINGERPRINT_PRESENT_PREFIX,
            displayName.trim(),
            educationStage.trim(),
            gradeLevel.toString(),
            studyField.trim(),
            academicYearJalali.toString(),
            dailyStudyTargetMinutes.toString(),
            schoolTimeZoneId.trim(),
            authoritativeMetadataTimeZoneId.trim()
        ).joinToString(separator = FINGERPRINT_SEPARATOR)

        /**
         * Computes the canonical Room state fingerprint from a consistent transactional snapshot
         * of [entity] and authoritative [authoritativeMetadataTimeZoneId].
         */
        fun computeRoomProfileFingerprint(
            entity: StudentProfileEntity?,
            authoritativeMetadataTimeZoneId: String? = entity?.schoolTimeZoneId
        ): String {
            val normalizedMetaZone = authoritativeMetadataTimeZoneId?.trim().orEmpty()
            if (entity == null) {
                return listOf(FINGERPRINT_ABSENT_PREFIX, normalizedMetaZone)
                    .joinToString(separator = FINGERPRINT_SEPARATOR)
            }
            return computeRoomProfileFingerprint(
                displayName = entity.displayName,
                educationStage = entity.educationStage,
                gradeLevel = entity.gradeLevel,
                studyField = entity.studyField,
                academicYearJalali = entity.academicYearJalali,
                dailyStudyTargetMinutes = entity.dailyStudyTargetMinutes,
                schoolTimeZoneId = entity.schoolTimeZoneId,
                authoritativeMetadataTimeZoneId = normalizedMetaZone
            )
        }
    }
}
