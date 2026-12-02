package com.hadafmand.app.data.repository

import androidx.room.withTransaction
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.data.local.dao.StudentProfileDao
import com.hadafmand.app.data.local.dao.SystemMetadataDao
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.entity.StudentProfileEntity
import com.hadafmand.app.data.local.entity.SystemMetadataEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * Explicit policy controlling how [MetadataRepository.saveStudentProfile] interacts with the
 * authoritative `schoolTimeZoneId` stored in `system_metadata` and synchronized into [SchoolClock].
 */
enum class TimeZoneUpdatePolicy {
    /**
     * Default safe policy: `system_metadata.schoolTimeZoneId` remains the single source of truth.
     * Passing a non-null `schoolTimeZoneId` that differs from `system_metadata.schoolTimeZoneId`
     * is rejected to prevent silent timezone divergence.
     */
    USE_SYSTEM_AUTHORITATIVE,

    /**
     * Explicitly updates the authoritative `system_metadata.schoolTimeZoneId`, `student_profile`,
     * and (only after transaction commit) [SchoolClock] in one coordinated operation.
     */
    UPDATE_SYSTEM_AUTHORITATIVE
}

/**
 * Consistent point-in-time snapshot of Room's singleton `student_profile` and authoritative
 * `system_metadata.schoolTimeZoneId`, read together inside a single SQLite transaction.
 */
data class RoomProfileStateSnapshot(
    val profile: StudentProfileEntity?,
    val authoritativeTimeZoneId: String?
)

/**
 * Repository managing singleton persistent [SystemMetadataEntity] (`id = 1`) and
 * [StudentProfileEntity] (`id = 1`).
 *
 * Uses explicit transactional insert-or-update (never `OnConflictStrategy.REPLACE`),
 * validates timezone IDs against [SchoolClock.validateTimeZoneId], keeps `system_metadata` as the
 * single authoritative source for `schoolTimeZoneId`, and only updates [SchoolClock] after a
 * database transaction commits so failed transactions never leak half-updated in-memory state.
 */
class MetadataRepository(
    private val database: HadafmandDatabase,
    private val systemMetadataDao: SystemMetadataDao,
    private val studentProfileDao: StudentProfileDao,
    private val schoolClock: SchoolClock
) {
    /**
     * Single shared lock serializing all operations that read/write `schoolTimeZoneId` in SQLite
     * and synchronize it into [SchoolClock]. Guarantees commit order in SQLite strictly matches
     * update order in [SchoolClock], while still mutating [SchoolClock] ONLY after commit so
     * rolled-back transactions never leak in-memory state.
     */
    private val timeZoneMutex = Mutex()

    fun observeMetadata(): Flow<SystemMetadataEntity?> = systemMetadataDao.observeMetadata()

    suspend fun getMetadata(): SystemMetadataEntity? = systemMetadataDao.getMetadata()

    suspend fun getMetadataRowCount(): Int = systemMetadataDao.countRows()

    /**
     * Ensures the fixed singleton `system_metadata` row (`id = 1`) exists and returns it.
     */
    suspend fun ensureMetadataInitialized(
        generationId: String = UUID.randomUUID().toString()
    ): SystemMetadataEntity = database.withTransaction {
        val existing = systemMetadataDao.getMetadata()
        if (existing != null) {
            return@withTransaction existing
        }
        val now = schoolClock.currentEpochUtcMillis()
        val initial = SystemMetadataEntity(
            id = SystemMetadataEntity.SINGLETON_ID,
            activeAttachmentGenerationId = generationId,
            schoolTimeZoneId = schoolClock.currentTimeZoneId(),
            activeHolidayPackVersion = null,
            activeHolidayPackSha256 = null,
            leapCalendarSourceVersion = JalaliCalendarEngine.DEFAULT_TABLE_VERSION,
            leapCalendarSourceSha256 = null,
            schemaIntegrityVersion = SystemMetadataEntity.CURRENT_SCHEMA_INTEGRITY_VERSION,
            createdAtUtcMillis = now,
            updatedAtUtcMillis = now
        )
        systemMetadataDao.insertMetadataIfAbsent(initial)
        systemMetadataDao.getMetadata() ?: initial
    }

    /**
     * Restores the persisted authoritative `schoolTimeZoneId` from `system_metadata` into
     * [SchoolClock] (for example, on app restart) and heals `student_profile.schoolTimeZoneId`
     * if it ever drifted out of sync.
     *
     * [SchoolClock] is only mutated after the database transaction succeeds.
     */
    suspend fun restorePersistedSchoolTimeZone(): String = timeZoneMutex.withLock {
        val authoritativeZoneId = database.withTransaction {
            val currentMetadata = ensureMetadataInitialized()
            val validatedZoneId = SchoolClock.validateTimeZoneId(currentMetadata.schoolTimeZoneId)
            val existingProfile = studentProfileDao.getProfile()
            if (existingProfile != null && existingProfile.schoolTimeZoneId != validatedZoneId) {
                val now = maxOf(schoolClock.currentEpochUtcMillis(), existingProfile.createdAtUtcMillis)
                studentProfileDao.updateProfile(
                    existingProfile.copy(
                        schoolTimeZoneId = validatedZoneId,
                        updatedAtUtcMillis = now
                    )
                )
            }
            validatedZoneId
        }
        schoolClock.setSchoolTimeZoneId(authoritativeZoneId)
        authoritativeZoneId
    }

    /**
     * Atomically updates the authoritative `schoolTimeZoneId` in `system_metadata` and, when
     * present, `student_profile` inside a single Room transaction.
     *
     * Serialized via [timeZoneMutex] so concurrent callers can never apply [SchoolClock] updates
     * out of SQLite commit order, and [SchoolClock.setSchoolTimeZoneId] is invoked ONLY after the
     * transaction commits so a rolled-back or failed write never leaks in-memory state.
     */
    suspend fun updateSchoolTimeZone(timeZoneId: String): SystemMetadataEntity {
        val validZoneId = SchoolClock.validateTimeZoneId(timeZoneId)
        return timeZoneMutex.withLock {
            val updatedMetadata = database.withTransaction {
                val current = ensureMetadataInitialized()
                val now = maxOf(
                    schoolClock.currentEpochUtcMillis(),
                    current.createdAtUtcMillis,
                    current.updatedAtUtcMillis + 1L
                )
                val updated = current.copy(
                    schoolTimeZoneId = validZoneId,
                    updatedAtUtcMillis = now
                )
                systemMetadataDao.updateMetadata(updated)

                val existingProfile = studentProfileDao.getProfile()
                if (existingProfile != null && existingProfile.schoolTimeZoneId != validZoneId) {
                    val profileUpdatedAt = maxOf(
                        now,
                        existingProfile.createdAtUtcMillis,
                        existingProfile.updatedAtUtcMillis + 1L
                    )
                    studentProfileDao.updateProfile(
                        existingProfile.copy(
                            schoolTimeZoneId = validZoneId,
                            updatedAtUtcMillis = profileUpdatedAt
                        )
                    )
                }
                updated
            }
            schoolClock.setSchoolTimeZoneId(validZoneId)
            updatedMetadata
        }
    }

    suspend fun updateActiveHolidayPackMetadata(
        packVersion: String?,
        packSha256: String?
    ): SystemMetadataEntity = database.withTransaction {
        val current = ensureMetadataInitialized()
        val now = maxOf(schoolClock.currentEpochUtcMillis(), current.createdAtUtcMillis)
        val updated = current.copy(
            activeHolidayPackVersion = packVersion?.takeIf { it.isNotBlank() },
            activeHolidayPackSha256 = packSha256?.takeIf { it.isNotBlank() },
            updatedAtUtcMillis = now
        )
        systemMetadataDao.updateMetadata(updated)
        updated
    }

    suspend fun updateLeapCalendarMetadata(
        sourceVersion: String,
        sourceSha256: String?
    ): SystemMetadataEntity = database.withTransaction {
        val current = ensureMetadataInitialized()
        val now = maxOf(schoolClock.currentEpochUtcMillis(), current.createdAtUtcMillis)
        val updated = current.copy(
            leapCalendarSourceVersion = sourceVersion.trim(),
            leapCalendarSourceSha256 = sourceSha256?.takeIf { it.isNotBlank() },
            updatedAtUtcMillis = now
        )
        systemMetadataDao.updateMetadata(updated)
        updated
    }

    suspend fun rotateAttachmentGenerationId(newGenerationId: String): SystemMetadataEntity {
        val normalized = newGenerationId.trim()
        require(normalized.isNotBlank()) { "newGenerationId must not be blank" }
        return database.withTransaction {
            val current = ensureMetadataInitialized()
            val now = maxOf(schoolClock.currentEpochUtcMillis(), current.createdAtUtcMillis)
            val updated = current.copy(
                activeAttachmentGenerationId = normalized,
                updatedAtUtcMillis = now
            )
            systemMetadataDao.updateMetadata(updated)
            updated
        }
    }

    fun observeStudentProfile(): Flow<StudentProfileEntity?> = studentProfileDao.observeProfile()

    suspend fun getStudentProfile(): StudentProfileEntity? = studentProfileDao.getProfile()

    /**
     * Reads both `student_profile` and authoritative `system_metadata.schoolTimeZoneId` inside a
     * single Room transaction so journal fingerprinting never observes a split view across queries.
     *
     * Probes Room's connection manager first so an already-closed [HadafmandDatabase] fails fast
     * instead of being silently re-opened by compatibility `withTransaction`.
     */
    suspend fun getRoomProfileStateSnapshot(): RoomProfileStateSnapshot {
        studentProfileDao.getProfile()
        return database.withTransaction {
            val metadata = systemMetadataDao.getMetadata()
            val profile = studentProfileDao.getProfile()
            RoomProfileStateSnapshot(
                profile = profile,
                authoritativeTimeZoneId = metadata?.schoolTimeZoneId
            )
        }
    }

    /**
     * Inserts or updates the single-row student profile (`id = 1`) transactionally using
     * explicit `ABORT` insert or `@Update` (never `REPLACE`), enforcing timezone consistency with
     * `system_metadata` according to [timeZonePolicy].
     *
     * - Under [TimeZoneUpdatePolicy.USE_SYSTEM_AUTHORITATIVE] (default): `student_profile`
     *   inherits `system_metadata.schoolTimeZoneId`; passing a conflicting [schoolTimeZoneId]
     *   throws [IllegalArgumentException] instead of silently creating split-brain timezone state.
     * - Under [TimeZoneUpdatePolicy.UPDATE_SYSTEM_AUTHORITATIVE]: requires a valid non-null
     *   [schoolTimeZoneId], updates both `system_metadata` and `student_profile` atomically in
     *   the same transaction, and updates [SchoolClock] only after commit.
     */
    suspend fun saveStudentProfile(
        displayName: String,
        gradeLevel: Int,
        educationStage: String,
        studyField: String,
        academicYearJalali: Int,
        schoolTimeZoneId: String? = null,
        dailyStudyTargetMinutes: Int,
        timeZonePolicy: TimeZoneUpdatePolicy = TimeZoneUpdatePolicy.USE_SYSTEM_AUTHORITATIVE
    ): StudentProfileEntity {
        val validatedRequestedZone = schoolTimeZoneId?.let { SchoolClock.validateTimeZoneId(it) }
        if (timeZonePolicy == TimeZoneUpdatePolicy.UPDATE_SYSTEM_AUTHORITATIVE) {
            requireNotNull(validatedRequestedZone) {
                "schoolTimeZoneId must be provided when timeZonePolicy is UPDATE_SYSTEM_AUTHORITATIVE"
            }
        }

        return timeZoneMutex.withLock {
            val (savedProfile, resolvedZoneId) = database.withTransaction {
                val currentMetadata = ensureMetadataInitialized()
                val now = schoolClock.currentEpochUtcMillis()

                val effectiveZoneId = when (timeZonePolicy) {
                    TimeZoneUpdatePolicy.USE_SYSTEM_AUTHORITATIVE -> {
                        if (validatedRequestedZone != null &&
                            validatedRequestedZone != currentMetadata.schoolTimeZoneId
                        ) {
                            throw IllegalArgumentException(
                                "StudentProfile schoolTimeZoneId '$validatedRequestedZone' conflicts " +
                                    "with authoritative system_metadata timezone " +
                                    "'${currentMetadata.schoolTimeZoneId}'. Use updateSchoolTimeZone() " +
                                    "or TimeZoneUpdatePolicy.UPDATE_SYSTEM_AUTHORITATIVE."
                            )
                        }
                        currentMetadata.schoolTimeZoneId
                    }

                    TimeZoneUpdatePolicy.UPDATE_SYSTEM_AUTHORITATIVE -> {
                        val targetZone = validatedRequestedZone!!
                        if (currentMetadata.schoolTimeZoneId != targetZone) {
                            systemMetadataDao.updateMetadata(
                                currentMetadata.copy(
                                    schoolTimeZoneId = targetZone,
                                    updatedAtUtcMillis = maxOf(
                                        now,
                                        currentMetadata.createdAtUtcMillis,
                                        currentMetadata.updatedAtUtcMillis + 1L
                                    )
                                )
                            )
                        }
                        targetZone
                    }
                }

                val existing = studentProfileDao.getProfile()
                val persistedProfile = if (existing == null) {
                    val created = StudentProfileEntity(
                        id = StudentProfileEntity.SINGLETON_ID,
                        displayName = displayName.trim(),
                        gradeLevel = gradeLevel,
                        educationStage = educationStage.trim(),
                        studyField = studyField.trim(),
                        academicYearJalali = academicYearJalali,
                        schoolTimeZoneId = effectiveZoneId,
                        dailyStudyTargetMinutes = dailyStudyTargetMinutes,
                        createdAtUtcMillis = now,
                        updatedAtUtcMillis = now
                    )
                    studentProfileDao.insertProfile(created)
                    created
                } else {
                    val monotonicUpdatedAt = maxOf(
                        now,
                        existing.createdAtUtcMillis,
                        existing.updatedAtUtcMillis + 1L
                    )
                    val updated = existing.copy(
                        displayName = displayName.trim(),
                        gradeLevel = gradeLevel,
                        educationStage = educationStage.trim(),
                        studyField = studyField.trim(),
                        academicYearJalali = academicYearJalali,
                        schoolTimeZoneId = effectiveZoneId,
                        dailyStudyTargetMinutes = dailyStudyTargetMinutes,
                        updatedAtUtcMillis = monotonicUpdatedAt
                    )
                    studentProfileDao.updateProfile(updated)
                    updated
                }
                persistedProfile to effectiveZoneId
            }

            if (schoolClock.currentTimeZoneId() != resolvedZoneId) {
                schoolClock.setSchoolTimeZoneId(resolvedZoneId)
            }
            savedProfile
        }
    }
}
