package com.hadafmand.app.domain.profile

import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.preferences.MalformedPendingJournalException
import com.hadafmand.app.core.preferences.PendingProfileMutationKind
import com.hadafmand.app.core.preferences.PendingStudyPreferencesJournal
import com.hadafmand.app.core.preferences.StudyPreferences
import com.hadafmand.app.core.preferences.StudyPreferencesReadState
import com.hadafmand.app.core.preferences.StudyPreferencesRepository
import com.hadafmand.app.data.local.entity.StudentProfileEntity
import com.hadafmand.app.data.repository.MetadataRepository
import com.hadafmand.app.data.repository.TimeZoneUpdatePolicy
import com.hadafmand.app.ui.onboarding.DailyTargetInputUnit
import com.hadafmand.app.ui.onboarding.EducationStage
import com.hadafmand.app.ui.onboarding.OnboardingValidation
import com.hadafmand.app.ui.profile.ProfileEditForm
import com.hadafmand.app.ui.profile.ProfileValidation
import com.hadafmand.app.ui.profile.ProfileValidationException
import com.hadafmand.app.ui.profile.ProfileValidationResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.UUID

/**
 * Combined read-only view of the persisted student profile (Room `student_profile` +
 * `system_metadata`) and supplementary preferences (DataStore `StudyPreferences`).
 */
data class StudentProfileSnapshot(
    val displayName: String,
    val educationStageValue: String,
    val educationStage: EducationStage?,
    val gradeLevel: Int,
    val studyField: String,
    val schoolName: String?,
    val academicYearJalali: Int,
    val dailyStudyTargetMinutes: Int,
    val preferredStudyStartMinuteOfDay: Int,
    val preferredStudyEndMinuteOfDay: Int,
    val schoolTimeZoneId: String,
    val referenceAcademicYear: Int,
    val updatedAtUtcMillis: Long
) {
    fun toEditForm(): ProfileEditForm = ProfileEditForm(
        displayName = displayName,
        educationStage = educationStage,
        gradeLevel = gradeLevel,
        studyField = if (educationStage == EducationStage.LOWER_SECONDARY &&
            studyField == OnboardingValidation.LOWER_SECONDARY_DEFAULT_STUDY_FIELD
        ) {
            ""
        } else {
            studyField
        },
        schoolName = schoolName.orEmpty(),
        academicYearText = academicYearJalali.toString(),
        dailyTargetText = dailyStudyTargetMinutes.toString(),
        dailyTargetUnit = DailyTargetInputUnit.MINUTES,
        preferredStudyStartMinuteOfDay = preferredStudyStartMinuteOfDay,
        preferredStudyEndMinuteOfDay = preferredStudyEndMinuteOfDay,
        schoolTimeZoneId = schoolTimeZoneId
    )
}

/**
 * Explicit reactive observation state of the combined Room + DataStore profile snapshot.
 * Keeps DataStore read failures distinguishable from missing or loaded profiles.
 */
sealed interface ProfileSnapshotObservation {
    data object MissingProfile : ProfileSnapshotObservation
    data class Loaded(val snapshot: StudentProfileSnapshot) : ProfileSnapshotObservation
    data class PreferencesReadError(
        val cause: IOException,
        val attemptsExhausted: Int
    ) : ProfileSnapshotObservation
}

/**
 * Deterministic outcome reported by startup / pre-operation Room+DataStore journal reconciliation.
 */
sealed interface ProfileSyncRecoveryResult {
    data object NoPendingTransaction : ProfileSyncRecoveryResult
    data class RolledForward(
        val transactionId: String,
        val kind: PendingProfileMutationKind
    ) : ProfileSyncRecoveryResult

    data class RolledBack(
        val transactionId: String,
        val kind: PendingProfileMutationKind
    ) : ProfileSyncRecoveryResult

    /**
     * Emitted when live Room state matches NEITHER exact pre-commit NOR exact post-commit state
     * (or the pending journal is malformed/ambiguous). The journal is NEVER deleted or finalized
     * speculatively, and subsequent mutations halt until safe resolution.
     */
    data class RecoveryConflict(
        val transactionId: String?,
        val kind: PendingProfileMutationKind?,
        val reason: String
    ) : ProfileSyncRecoveryResult
}

/**
 * Thrown when a profile read/write operation encounters an unresolved [ProfileSyncRecoveryResult.RecoveryConflict]
 * so subsequent mutations halt safely without destroying or overwriting persisted user data.
 */
class ProfileSyncRecoveryConflictException(
    val conflict: ProfileSyncRecoveryResult.RecoveryConflict
) : IllegalStateException(conflict.reason)

/**
 * Clean Architecture UseCase responsible for:
 * 1. Observing the combined persisted student profile ([StudentProfileSnapshot] / [ProfileSnapshotObservation]),
 * 2. Validating and saving safe student profile updates via [ProfileValidation],
 *    [MetadataRepository] (Room + [SchoolClock]), and [StudyPreferencesRepository] (DataStore),
 * 3. Reconciling any unfinished persistent intent journal left by an abrupt process crash
 *    between Room commit and DataStore finalization (startup recovery).
 *
 * Concurrency & Two-Store Recovery Protocol:
 * - Room and DataStore are separate stores with no shared ACID transaction.
 * - All mutations and recovery checks execute under [profileSyncMutex] (strictly outer to
 *   [MetadataRepository]'s internal `timeZoneMutex` so deadlock cannot occur).
 * - Room state fingerprints combine ALL core `student_profile` columns AND authoritative
 *   `system_metadata.schoolTimeZoneId`, read together in one Room transaction, paired with
 *   strictly monotonic `student_profile.updatedAtUtcMillis`.
 * - When Room fields or authoritative metadata timezone change (`expectedFingerprint != previousFingerprint`):
 *     1. PREPARE: Stage target preferences + previous/expected authoritative Room fingerprints +
 *        previous `updatedAtUtcMillis` in DataStore pending keys WITHOUT touching committed keys.
 *     2. COMMIT ROOM: Update `student_profile` + `system_metadata` transactionally in Room and
 *        sync [SchoolClock] only after commit. On non-cancellation failure, committed DataStore keys
 *        remain intact and the pending journal is cleared safely.
 *     3. FINALIZE DATASTORE: Atomically promote staged preferences to committed keys and clear
 *        the pending journal.
 * - When ONLY DataStore preferences change (`expectedFingerprint == previousFingerprint`):
 *     Writes DataStore directly in a single atomic edit without creating a journal.
 */
class UpdateStudentProfileUseCase(
    private val metadataRepository: MetadataRepository,
    private val studyPreferencesRepository: StudyPreferencesRepository,
    private val schoolClock: SchoolClock,
    private val profileSyncMutex: Mutex = Mutex()
) {

    /**
     * Reactively observes the persisted student profile combined with DataStore study preferences
     * and authoritative `system_metadata.schoolTimeZoneId`.
     */
    fun observeStudentProfileSnapshot(): Flow<StudentProfileSnapshot?> = combine(
        metadataRepository.observeStudentProfile(),
        metadataRepository.observeMetadata(),
        studyPreferencesRepository.studyPreferencesFlow
    ) { profile, metadata, preferences ->
        if (profile == null) {
            null
        } else {
            buildSnapshot(profile, metadata?.schoolTimeZoneId, preferences)
        }
    }

    /**
     * Reactively observes the persisted student profile while preserving explicit DataStore read
     * failure states ([ProfileSnapshotObservation.PreferencesReadError]) rather than pretending
     * defaults are persisted user data.
     */
    fun observeStudentProfileState(): Flow<ProfileSnapshotObservation> = combine(
        metadataRepository.observeStudentProfile(),
        metadataRepository.observeMetadata(),
        studyPreferencesRepository.studyPreferencesStateFlow
    ) { profile, metadata, preferencesState ->
        when (preferencesState) {
            is StudyPreferencesReadState.ReadFailure -> ProfileSnapshotObservation.PreferencesReadError(
                cause = preferencesState.cause,
                attemptsExhausted = preferencesState.attemptsExhausted
            )

            is StudyPreferencesReadState.Loaded -> {
                if (profile == null) {
                    ProfileSnapshotObservation.MissingProfile
                } else {
                    ProfileSnapshotObservation.Loaded(
                        buildSnapshot(profile, metadata?.schoolTimeZoneId, preferencesState.preferences)
                    )
                }
            }
        }
    }

    /**
     * Requests a fresh re-subscription of the underlying DataStore preferences stream after
     * an exhausted transient read error.
     */
    fun requestPreferencesRetry() {
        studyPreferencesRepository.requestPreferencesRetry()
    }

    /**
     * Reads the current persisted snapshot synchronously (suspending) after ensuring any
     * unfinished crash journal has been reconciled.
     *
     * @throws IOException if the pending journal or preferences cannot be read cleanly.
     * @throws ProfileSyncRecoveryConflictException if reconciliation detects an ambiguous conflict.
     */
    suspend fun getStudentProfileSnapshot(): StudentProfileSnapshot? = profileSyncMutex.withLock {
        val recovery = reconcilePendingMutationLocked()
        if (recovery is ProfileSyncRecoveryResult.RecoveryConflict) {
            throw ProfileSyncRecoveryConflictException(recovery)
        }
        val roomSnapshot = metadataRepository.getRoomProfileStateSnapshot()
        val profile = roomSnapshot.profile ?: return@withLock null
        val preferences = studyPreferencesRepository.getStudyPreferences()
        buildSnapshot(profile, roomSnapshot.authoritativeTimeZoneId, preferences)
    }

    /**
     * Reconciles any unfinished Room+DataStore pending intent journal left on disk after a crash
     * or failed rollback cleanup. Safe to invoke idempotently at app startup or on user retry.
     *
     * Never converts [IOException] into [ProfileSyncRecoveryResult.NoPendingTransaction], never
     * deletes a journal when Room state is ambiguous/contradictory, and never swallows
     * [CancellationException].
     */
    suspend fun reconcilePendingMutation(): ProfileSyncRecoveryResult = profileSyncMutex.withLock {
        reconcilePendingMutationLocked()
    }

    /**
     * Validates and persists an update to an already existing completed student profile.
     *
     * Never deletes the existing profile, never clears Onboarding completion state, and preserves
     * legacy 61..80-character display names unless the user actively modifies the name.
     *
     * @throws ProfileValidationException if any field fails validation (zero writes performed).
     * @throws ProfileSyncRecoveryConflictException if an unresolved recovery conflict blocks writes.
     * @throws IllegalStateException if no completed profile exists yet.
     */
    suspend fun execute(form: ProfileEditForm): StudentProfileSnapshot = profileSyncMutex.withLock {
        val recovery = reconcilePendingMutationLocked()
        if (recovery is ProfileSyncRecoveryResult.RecoveryConflict) {
            throw ProfileSyncRecoveryConflictException(recovery)
        }

        val previousSnapshot = metadataRepository.getRoomProfileStateSnapshot()
        val existingProfile = previousSnapshot.profile
        if (existingProfile == null || !OnboardingValidation.isCompletedProfile(existingProfile)) {
            throw IllegalStateException("پروفایل معتبری برای ویرایش یافت نشد.")
        }

        val authoritativeZone = resolveEffectiveZone(
            metadataZoneId = previousSnapshot.authoritativeTimeZoneId,
            profileZoneId = existingProfile.schoolTimeZoneId
        )
        val todayJalali = schoolClock.todayJalaliDate(authoritativeZone)
        val referenceAcademicYear = schoolClock.resolveAcademicYearStart(todayJalali)

        val validated = when (
            val result = ProfileValidation.validateProfileUpdate(
                form = form,
                existingProfile = existingProfile,
                referenceAcademicYear = referenceAcademicYear
            )
        ) {
            is ProfileValidationResult.Valid -> result.data
            is ProfileValidationResult.Invalid -> throw ProfileValidationException(result.errors)
        }

        val targetPreferences = StudyPreferences(
            schoolName = validated.schoolName,
            preferredStudyStartMinuteOfDay = validated.preferredStudyStartMinuteOfDay,
            preferredStudyEndMinuteOfDay = validated.preferredStudyEndMinuteOfDay
        )

        val previousFingerprint = StudyPreferencesRepository.computeRoomProfileFingerprint(
            entity = existingProfile,
            authoritativeMetadataTimeZoneId = previousSnapshot.authoritativeTimeZoneId
        )
        val expectedFingerprint = StudyPreferencesRepository.computeRoomProfileFingerprint(
            displayName = validated.displayName,
            educationStage = validated.educationStage.persistedValue,
            gradeLevel = validated.gradeLevel,
            studyField = validated.studyField,
            academicYearJalali = validated.academicYearJalali,
            dailyStudyTargetMinutes = validated.dailyStudyTargetMinutes,
            schoolTimeZoneId = validated.schoolTimeZoneId,
            authoritativeMetadataTimeZoneId = validated.schoolTimeZoneId
        )

        val savedProfile: StudentProfileEntity = if (expectedFingerprint == previousFingerprint) {
            // Only DataStore preferences changed; BOTH student_profile AND authoritative
            // system_metadata.schoolTimeZoneId are unchanged -> single-store DataStore path.
            studyPreferencesRepository.saveStudyPreferences(targetPreferences)
            existingProfile
        } else {
            check(expectedFingerprint != previousFingerprint) {
                "Expected and previous Room fingerprints must be strictly distinct for journaled writes"
            }
            val transactionId = UUID.randomUUID().toString()
            // Phase 1 (PREPARE): Stage target preferences without overwriting committed keys.
            studyPreferencesRepository.stagePendingMutation(
                PendingStudyPreferencesJournal(
                    transactionId = transactionId,
                    kind = PendingProfileMutationKind.PROFILE_UPDATE,
                    targetPreferences = targetPreferences,
                    expectedRoomFingerprint = expectedFingerprint,
                    previousRoomFingerprint = previousFingerprint,
                    previousProfileUpdatedAtUtcMillis = existingProfile.updatedAtUtcMillis,
                    createdAtUtcMillis = schoolClock.currentEpochUtcMillis()
                )
            )

            // Phase 2 (COMMIT ROOM): Update student_profile + system_metadata + SchoolClock atomically.
            val updatedEntity = try {
                metadataRepository.saveStudentProfile(
                    displayName = validated.displayName,
                    gradeLevel = validated.gradeLevel,
                    educationStage = validated.educationStage.persistedValue,
                    studyField = validated.studyField,
                    academicYearJalali = validated.academicYearJalali,
                    schoolTimeZoneId = validated.schoolTimeZoneId,
                    dailyStudyTargetMinutes = validated.dailyStudyTargetMinutes,
                    timeZonePolicy = TimeZoneUpdatePolicy.UPDATE_SYSTEM_AUTHORITATIVE
                )
            } catch (t: Throwable) {
                if (t is CancellationException) {
                    // Do NOT speculatively delete the journal when THIS coroutine was cancelled
                    // because Room may have committed right before cancellation; let next reconciliation decide.
                    currentCoroutineContext().ensureActive()
                }
                // Room transaction failed/rolled back while caller remained active; committed DataStore keys were never touched.
                try {
                    studyPreferencesRepository.clearPendingMutation(transactionId)
                } catch (cleanupError: Throwable) {
                    if (cleanupError is CancellationException) {
                        currentCoroutineContext().ensureActive()
                    }
                    // Leave journal for deterministic startup rollback if cleanup also fails.
                }
                throw t
            }

            // Phase 3 (FINALIZE DATASTORE): Atomically promote staged preferences and clear journal.
            studyPreferencesRepository.commitPendingMutation(transactionId)
            updatedEntity
        }

        buildSnapshot(
            profile = savedProfile,
            metadataZoneId = savedProfile.schoolTimeZoneId,
            preferences = targetPreferences
        )
    }

    private suspend fun reconcilePendingMutationLocked(): ProfileSyncRecoveryResult =
        reconcilePendingJournal(
            metadataRepository = metadataRepository,
            studyPreferencesRepository = studyPreferencesRepository
        )

    private fun buildSnapshot(
        profile: StudentProfileEntity,
        metadataZoneId: String?,
        preferences: StudyPreferences
    ): StudentProfileSnapshot {
        val authoritativeZone = resolveEffectiveZone(metadataZoneId, profile.schoolTimeZoneId)
        val todayJalali = schoolClock.todayJalaliDate(authoritativeZone)
        val referenceYear = schoolClock.resolveAcademicYearStart(todayJalali)

        return StudentProfileSnapshot(
            displayName = profile.displayName,
            educationStageValue = profile.educationStage,
            educationStage = EducationStage.fromPersistedValue(profile.educationStage),
            gradeLevel = profile.gradeLevel,
            studyField = profile.studyField,
            schoolName = preferences.schoolName,
            academicYearJalali = profile.academicYearJalali,
            dailyStudyTargetMinutes = profile.dailyStudyTargetMinutes,
            preferredStudyStartMinuteOfDay = preferences.preferredStudyStartMinuteOfDay,
            preferredStudyEndMinuteOfDay = preferences.preferredStudyEndMinuteOfDay,
            schoolTimeZoneId = authoritativeZone,
            referenceAcademicYear = referenceYear,
            updatedAtUtcMillis = profile.updatedAtUtcMillis
        )
    }

    private fun resolveEffectiveZone(metadataZoneId: String?, profileZoneId: String): String = when {
        metadataZoneId != null && SchoolClock.isValidTimeZoneId(metadataZoneId) -> metadataZoneId
        SchoolClock.isValidTimeZoneId(profileZoneId) -> profileZoneId
        else -> schoolClock.currentTimeZoneId()
    }

    companion object {
        /**
         * Single shared, conflict-aware reconciliation algorithm used by both
         * [UpdateStudentProfileUseCase] and [com.hadafmand.app.domain.onboarding.CompleteOnboardingUseCase].
         *
         * Guarantees (P3C-MEDIUM-01 & P3C-MEDIUM-02):
         * - Propagates [IOException] and [CancellationException] directly without converting to
         *   [ProfileSyncRecoveryResult.NoPendingTransaction] or clearing the journal.
         * - Returns [ProfileSyncRecoveryResult.RecoveryConflict] (preserving the journal intact)
         *   whenever the journal is malformed, self-ambiguous (`expected == previous`), or live
         *   transactional Room state matches NEITHER exact post-commit NOR exact pre-commit state.
         * - Rolls forward ONLY when live transactional Room state matches exact post-commit
         *   authoritative fingerprint AND strictly advanced `updatedAtUtcMillis` (for updates).
         * - Rolls back ONLY when live transactional Room state matches exact pre-commit
         *   authoritative fingerprint AND exact pre-commit `updatedAtUtcMillis`.
         */
        internal suspend fun reconcilePendingJournal(
            metadataRepository: MetadataRepository,
            studyPreferencesRepository: StudyPreferencesRepository
        ): ProfileSyncRecoveryResult {
            val journal = try {
                studyPreferencesRepository.getPendingMutationJournal()
            } catch (malformed: MalformedPendingJournalException) {
                return ProfileSyncRecoveryResult.RecoveryConflict(
                    transactionId = malformed.transactionId,
                    kind = null,
                    reason = "ژورنال همگام‌سازی نیمه‌تمام معتبر نیست و برای حفظ داده‌ها متوقف شد."
                )
            }
            if (journal == null) {
                return ProfileSyncRecoveryResult.NoPendingTransaction
            }

            if (journal.expectedRoomFingerprint == journal.previousRoomFingerprint) {
                return ProfileSyncRecoveryResult.RecoveryConflict(
                    transactionId = journal.transactionId,
                    kind = journal.kind,
                    reason = "اثر انگشت پیش و پس از تراکنش همگام‌سازی مبهم است؛ برای حفظ یکپارچگی داده‌ها، ژورنال دست‌نخورده باقی ماند."
                )
            }

            val liveSnapshot = metadataRepository.getRoomProfileStateSnapshot()
            val liveProfile = liveSnapshot.profile
            val liveFingerprint = StudyPreferencesRepository.computeRoomProfileFingerprint(
                entity = liveProfile,
                authoritativeMetadataTimeZoneId = liveSnapshot.authoritativeTimeZoneId
            )
            val liveUpdatedAt = liveProfile?.updatedAtUtcMillis
                ?: PendingStudyPreferencesJournal.NO_PREVIOUS_PROFILE_TIMESTAMP

            val matchesPostCommit = liveProfile != null &&
                liveFingerprint == journal.expectedRoomFingerprint &&
                (journal.previousProfileUpdatedAtUtcMillis == PendingStudyPreferencesJournal.NO_PREVIOUS_PROFILE_TIMESTAMP ||
                    liveUpdatedAt > journal.previousProfileUpdatedAtUtcMillis)

            val matchesPreCommit = liveFingerprint == journal.previousRoomFingerprint &&
                liveUpdatedAt == journal.previousProfileUpdatedAtUtcMillis

            return when {
                matchesPostCommit && !matchesPreCommit -> {
                    studyPreferencesRepository.commitPendingMutation(journal.transactionId)
                    ProfileSyncRecoveryResult.RolledForward(
                        transactionId = journal.transactionId,
                        kind = journal.kind
                    )
                }

                matchesPreCommit && !matchesPostCommit -> {
                    studyPreferencesRepository.clearPendingMutation(journal.transactionId)
                    ProfileSyncRecoveryResult.RolledBack(
                        transactionId = journal.transactionId,
                        kind = journal.kind
                    )
                }

                else -> {
                    // Unknown or contradictory Room state: NEVER clear journal, NEVER auto-finalize.
                    ProfileSyncRecoveryResult.RecoveryConflict(
                        transactionId = journal.transactionId,
                        kind = journal.kind,
                        reason = "وضعیت فعلی پایگاه داده با حالت پیش از ذخیره یا پس از ذخیره همگام‌سازی تطابق ندارد؛ برای حفظ داده‌ها عملیات متوقف شد."
                    )
                }
            }
        }
    }
}
