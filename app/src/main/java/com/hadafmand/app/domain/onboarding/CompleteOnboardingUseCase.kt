package com.hadafmand.app.domain.onboarding

import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.preferences.PendingProfileMutationKind
import com.hadafmand.app.core.preferences.PendingStudyPreferencesJournal
import com.hadafmand.app.core.preferences.StudyPreferences
import com.hadafmand.app.core.preferences.StudyPreferencesRepository
import com.hadafmand.app.data.repository.MetadataRepository
import com.hadafmand.app.data.repository.TimeZoneUpdatePolicy
import com.hadafmand.app.domain.profile.ProfileSyncRecoveryConflictException
import com.hadafmand.app.domain.profile.ProfileSyncRecoveryResult
import com.hadafmand.app.domain.profile.UpdateStudentProfileUseCase
import com.hadafmand.app.ui.onboarding.OnboardingFormInput
import com.hadafmand.app.ui.onboarding.OnboardingValidation
import com.hadafmand.app.ui.onboarding.OnboardingValidationException
import com.hadafmand.app.ui.onboarding.OnboardingValidationResult
import com.hadafmand.app.ui.onboarding.ValidatedOnboardingData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Dynamic defaults computed from live [SchoolClock], `system_metadata`, and [StudyPreferences].
 */
data class OnboardingInitialDefaults(
    val suggestedAcademicYearJalali: Int,
    val authoritativeSchoolTimeZoneId: String,
    val studyPreferences: StudyPreferences
)

/**
 * Clean Architecture UseCase coordinating Onboarding completion across:
 * 1. [OnboardingValidation] (strict pre-write validation),
 * 2. [MetadataRepository] (Room `student_profile` + `system_metadata` + [SchoolClock] atomic sync),
 * 3. [StudyPreferencesRepository] (lightweight DataStore preferences for optional `schoolName`
 *    and preferred study window).
 *
 * Concurrency & Crash-Recovery Guarantees:
 * - Serializes the entire [execute] flow under a dedicated [onboardingMutex] (distinct from
 *   [MetadataRepository]'s internal `timeZoneMutex`, preserving strict lock hierarchy:
 *   `onboardingMutex` -> `timeZoneMutex`).
 * - Shares [UpdateStudentProfileUseCase.reconcilePendingJournal] with authoritative
 *   `student_profile` + `system_metadata.schoolTimeZoneId` transactional fingerprinting,
 *   never converting journal read [java.io.IOException] into `NoPendingTransaction`, never
 *   swallowing [CancellationException], and halting with [ProfileSyncRecoveryConflictException]
 *   on any unresolved conflict.
 */
class CompleteOnboardingUseCase(
    private val metadataRepository: MetadataRepository,
    private val studyPreferencesRepository: StudyPreferencesRepository,
    private val schoolClock: SchoolClock,
    private val onboardingMutex: Mutex = Mutex()
) {

    /**
     * Observes Onboarding completion reactively from Room via [MetadataRepository].
     * Emits only after Room reads the live database, preventing UI flashes during startup.
     */
    fun observeOnboardingCompleted(): Flow<Boolean> =
        metadataRepository.observeStudentProfile()
            .map { profile -> OnboardingValidation.isCompletedProfile(profile) }
            .distinctUntilChanged()

    /**
     * Checks current persisted Onboarding completion status via [MetadataRepository].
     */
    suspend fun isOnboardingCompleted(): Boolean =
        OnboardingValidation.isCompletedProfile(metadataRepository.getStudentProfile())

    /**
     * Loads dynamic, non-hardcoded defaults from [SchoolClock], `system_metadata`, and DataStore.
     */
    suspend fun loadInitialDefaults(): OnboardingInitialDefaults {
        val persistedZone = try {
            metadataRepository.getMetadata()?.schoolTimeZoneId
        } catch (t: Throwable) {
            if (t is CancellationException) {
                currentCoroutineContext().ensureActive()
            }
            null
        }
        val effectiveZone = if (persistedZone != null && SchoolClock.isValidTimeZoneId(persistedZone)) {
            persistedZone
        } else {
            schoolClock.currentTimeZoneId()
        }

        val todayJalali = schoolClock.todayJalaliDate(effectiveZone)
        val suggestedAcademicYear = schoolClock.resolveAcademicYearStart(todayJalali)
        val preferences = try {
            studyPreferencesRepository.getStudyPreferences()
        } catch (t: Throwable) {
            if (t is CancellationException) {
                currentCoroutineContext().ensureActive()
            }
            StudyPreferences()
        }

        return OnboardingInitialDefaults(
            suggestedAcademicYearJalali = suggestedAcademicYear,
            authoritativeSchoolTimeZoneId = effectiveZone,
            studyPreferences = preferences
        )
    }

    /**
     * Validates all Onboarding fields and persists them with strict concurrency serialization
     * ([onboardingMutex]) and crash-recoverable two-store coordination.
     *
     * @throws OnboardingValidationException if any field fails validation (zero writes performed).
     * @throws ProfileSyncRecoveryConflictException if an unresolved recovery conflict blocks writes.
     * @throws IllegalStateException if a valid completed student profile already exists.
     */
    suspend fun execute(input: OnboardingFormInput): ValidatedOnboardingData =
        onboardingMutex.withLock {
            // Step 0: Reconcile any leftover crash journal before evaluating completion state.
            val recovery = UpdateStudentProfileUseCase.reconcilePendingJournal(
                metadataRepository = metadataRepository,
                studyPreferencesRepository = studyPreferencesRepository
            )
            if (recovery is ProfileSyncRecoveryResult.RecoveryConflict) {
                throw ProfileSyncRecoveryConflictException(recovery)
            }

            val persistedZone = try {
                metadataRepository.getMetadata()?.schoolTimeZoneId
            } catch (t: Throwable) {
                if (t is CancellationException) {
                    currentCoroutineContext().ensureActive()
                }
                null
            }
            val effectiveZone = if (persistedZone != null && SchoolClock.isValidTimeZoneId(persistedZone)) {
                persistedZone
            } else {
                schoolClock.currentTimeZoneId()
            }
            val todayJalali = schoolClock.todayJalaliDate(effectiveZone)
            val referenceAcademicYear = schoolClock.resolveAcademicYearStart(todayJalali)

            val validated = when (val result = OnboardingValidation.validateAll(input, referenceAcademicYear)) {
                is OnboardingValidationResult.Valid -> result.data
                is OnboardingValidationResult.Invalid -> throw OnboardingValidationException(result.errors)
            }

            // Atomic guard under onboardingMutex: never overwrite an already completed valid profile.
            val existingProfile = metadataRepository.getStudentProfile()
            if (OnboardingValidation.isCompletedProfile(existingProfile)) {
                throw IllegalStateException("پروفایل دانش‌آموز قبلاً ثبت و تکمیل شده است.")
            }

            // Ensure singleton system_metadata exists before recording pre-commit snapshot so
            // pre-commit authoritative metadata timezone is deterministic across restarts.
            metadataRepository.ensureMetadataInitialized()
            val previousSnapshot = metadataRepository.getRoomProfileStateSnapshot()

            val targetPreferences = StudyPreferences(
                schoolName = validated.schoolName,
                preferredStudyStartMinuteOfDay = validated.preferredStudyStartMinuteOfDay,
                preferredStudyEndMinuteOfDay = validated.preferredStudyEndMinuteOfDay
            )
            val transactionId = UUID.randomUUID().toString()
            val previousFingerprint = StudyPreferencesRepository.computeRoomProfileFingerprint(
                entity = previousSnapshot.profile,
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
            check(expectedFingerprint != previousFingerprint) {
                "Expected and previous Room fingerprints must be strictly distinct for Onboarding write"
            }

            // Phase 1 (PREPARE): Stage target preferences in pending journal without mutating committed keys.
            studyPreferencesRepository.stagePendingMutation(
                PendingStudyPreferencesJournal(
                    transactionId = transactionId,
                    kind = PendingProfileMutationKind.ONBOARDING,
                    targetPreferences = targetPreferences,
                    expectedRoomFingerprint = expectedFingerprint,
                    previousRoomFingerprint = previousFingerprint,
                    previousProfileUpdatedAtUtcMillis = previousSnapshot.profile?.updatedAtUtcMillis
                        ?: PendingStudyPreferencesJournal.NO_PREVIOUS_PROFILE_TIMESTAMP,
                    createdAtUtcMillis = schoolClock.currentEpochUtcMillis()
                )
            )

            // Phase 2 (COMMIT ROOM): Persist authoritative profile + metadata + SchoolClock atomically.
            try {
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
                    // Do NOT speculatively clear pending journal when THIS coroutine was cancelled.
                    currentCoroutineContext().ensureActive()
                }
                // Committed DataStore keys were never touched; clear staged journal safely.
                try {
                    studyPreferencesRepository.clearPendingMutation(transactionId)
                } catch (cleanupError: Throwable) {
                    if (cleanupError is CancellationException) {
                        currentCoroutineContext().ensureActive()
                    }
                    // Even if clearing fails, startup reconciliation discards it cleanly.
                }
                throw t
            }

            // Phase 3 (FINALIZE DATASTORE): Promote staged preferences to committed keys & clear journal.
            studyPreferencesRepository.commitPendingMutation(transactionId)

            validated
        }
}
