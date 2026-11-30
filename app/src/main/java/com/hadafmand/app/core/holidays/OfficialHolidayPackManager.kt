package com.hadafmand.app.core.holidays

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

/**
 * Offline, crash-recoverable, thread-safe manager for Iranian official holiday packs.
 *
 * Security & durability guarantees:
 * - Exposes explicit loading lifecycle via [loadStateFlow] ([HolidayPackLoadState.Loading],
 *   [HolidayPackLoadState.Ready], [HolidayPackLoadState.RecoveryPending], [HolidayPackLoadState.Error])
 *   and explicit [queryHoliday] lookup results, preventing silent false-negative holiday answers.
 * - Enforces [LeapYearOverridePolicy.DENY_IMPORTED_OVERRIDES] identically during both import and
 *   startup reload. No plaintext JSON field grants override permission without cryptographic
 *   publisher signature verification.
 * - Inspects and quarantines invalid or unauthorized persisted active files (`.quarantined` +
 *   `.quarantined.meta`) instead of blindly deleting them, while transparently reporting the
 *   diagnostic notice in [HolidayPackLoadState.Ready.notice].
 * - Evaluates all backup candidates (`.bak` and legacy `.bak.<uuid>`) by recency BEFORE deleting
 *   any backup file. Valid backups are NEVER deleted until the active file is durably written and
 *   verified on disk via both raw file SHA-256 and canonical `packPayloadSha256`.
 * - When `rename` fails during backup recovery, automatically executes a Copy + Flush + Sync +
 *   SHA-256 Verify fallback; if durable recovery cannot be confirmed, preserves the healthy backup
 *   and publishes [HolidayPackLoadState.RecoveryPending] (never [HolidayPackLoadState.Ready]).
 */
class OfficialHolidayPackManager(
    private val calendarEngine: JalaliCalendarEngine,
    private val storageDir: File,
    private val bundledPackOpener: () -> InputStream,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val activeFileName: String = DEFAULT_ACTIVE_FILE_NAME,
    private val fileStore: HolidayPackFileStore = DefaultHolidayPackFileStore(),
    private val defaultOverridePolicy: LeapYearOverridePolicy = LeapYearOverridePolicy.DENY_IMPORTED_OVERRIDES
) {

    constructor(
        context: Context,
        calendarEngine: JalaliCalendarEngine,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ) : this(
        calendarEngine = calendarEngine,
        storageDir = File(context.applicationContext.filesDir, DEFAULT_STORAGE_SUBDIR),
        bundledPackOpener = {
            context.applicationContext.assets.open(BUNDLED_ASSET_PATH)
        },
        ioDispatcher = ioDispatcher
    )

    private val updateMutex = Mutex()
    private val activePackRef = AtomicReference<OfficialHolidayPack?>(null)
    private val _activePackFlow = MutableStateFlow<OfficialHolidayPack?>(null)
    val activePackFlow: StateFlow<OfficialHolidayPack?> = _activePackFlow.asStateFlow()

    private val _loadStateFlow = MutableStateFlow<HolidayPackLoadState>(HolidayPackLoadState.Loading)
    val loadStateFlow: StateFlow<HolidayPackLoadState> = _loadStateFlow.asStateFlow()

    fun getActivePackSnapshot(): OfficialHolidayPack? = activePackRef.get()

    /**
     * Explicit, non-silent holiday lookup returning [HolidayLookupResult.Loaded] only when
     * [loadStateFlow] is [HolidayPackLoadState.Ready], or [HolidayLookupResult.Unavailable]
     * during [HolidayPackLoadState.Loading], [HolidayPackLoadState.RecoveryPending], or
     * [HolidayPackLoadState.Error].
     */
    fun queryHoliday(jalaliDateInt: Int): HolidayLookupResult {
        return when (val state = _loadStateFlow.value) {
            is HolidayPackLoadState.Ready -> HolidayLookupResult.Loaded(
                jalaliDateInt = jalaliDateInt,
                entries = state.pack.holidaysOn(jalaliDateInt),
                packVersion = state.pack.packVersion,
                packSource = state.pack.packSource,
                packAuthenticity = state.pack.packAuthenticity
            )
            is HolidayPackLoadState.Loading,
            is HolidayPackLoadState.RecoveryPending,
            is HolidayPackLoadState.Error -> HolidayLookupResult.Unavailable(state)
        }
    }

    /**
     * Returns `true` if [jalaliDateInt] is listed in the active holiday pack.
     * Throws [IllegalStateException] if not in [HolidayPackLoadState.Ready].
     */
    fun isOfficialHoliday(jalaliDateInt: Int): Boolean =
        requireReadyPack().isOfficialHoliday(jalaliDateInt)

    /**
     * Returns all holiday entries on [jalaliDateInt] from the active holiday pack.
     * Throws [IllegalStateException] if not in [HolidayPackLoadState.Ready].
     */
    fun holidaysOn(jalaliDateInt: Int): List<OfficialHolidayEntry> =
        requireReadyPack().holidaysOn(jalaliDateInt)

    /**
     * Loads the active holiday pack on [ioDispatcher] with deterministic, SHA-256-verified
     * crash & corruption recovery:
     * 1. Idempotently cleans uncommitted staging `.tmp`, `.tmp.<uuid>`, and `.journal` files
     *    without touching any `.bak` or `.bak.<uuid>` files.
     * 2. Inspects the persisted active file under the exact same [overridePolicy] used at import.
     *    - If healthy, deletes redundant backup files ONLY now and publishes [HolidayPackLoadState.Ready].
     *    - If corrupted or unauthorized, quarantines the file (`.quarantined`) with its exact reason
     *      instead of blindly deleting it.
     * 3. Inspects ALL backup candidates (`.bak` and `.bak.<uuid>`) sorted by recency before deleting
     *    any backup. Promotes the newest valid backup via `rename`, falling back to
     *    `Copy + Flush + Sync + SHA-256 Verify` if `rename` returns `false`.
     *    - Deletes backup files ONLY after the restored active file passes full SHA-256 verification.
     *    - If durable promotion fails, preserves the valid backup intact, publishes
     *      [HolidayPackLoadState.RecoveryPending] (never [HolidayPackLoadState.Ready]), and throws.
     * 4. Falls back to the bundled APK asset if no valid persisted active or backup pack exists,
     *    preserving any quarantine/rejection [HolidayPackRecoveryNotice] transparently.
     */
    suspend fun loadActivePack(
        overridePolicy: LeapYearOverridePolicy = defaultOverridePolicy
    ): OfficialHolidayPack = withContext(ioDispatcher) {
        updateMutex.withLock {
            if (activePackRef.get() == null) {
                _loadStateFlow.value = HolidayPackLoadState.Loading
            }
            try {
                val paths = resolveStoragePaths()
                // Phase 0: Clean uncommitted staging artifacts only (NEVER delete backups yet)
                cleanupOrphanedStagingFiles(paths)

                var activeRejection: PersistedPackInspection.Invalid? = null
                var quarantinedFileName: String? = null

                // Phase 1: Inspect active persisted imported file
                if (fileStore.exists(paths.activeFile) && fileStore.isFile(paths.activeFile)) {
                    when (val inspection = inspectPersistedPack(paths.activeFile, overridePolicy)) {
                        is PersistedPackInspection.Valid -> {
                            // Active file confirmed healthy on disk -> safe to clean all backups now
                            cleanupAllBackupFiles(paths)
                            fileStore.syncDirectoryBestEffort(storageDir)
                            applyEngineOverrides(inspection.pack)
                            publishReadySnapshot(inspection.pack, notice = null)
                            return@withLock inspection.pack
                        }
                        is PersistedPackInspection.Invalid -> {
                            activeRejection = inspection
                            quarantinedFileName = quarantineInvalidActiveFile(paths, inspection)
                        }
                    }
                }

                // Phase 2: Inspect ALL backup candidates (.bak and .bak.<uuid>) BEFORE any backup deletion
                val backupCandidates = findBackupCandidatesSortedByRecency(paths)
                var selectedBackup: ValidatedBackupCandidate? = null
                val invalidBackups = ArrayList<File>()
                for (candidateFile in backupCandidates) {
                    when (val inspection = inspectPersistedPack(candidateFile, overridePolicy)) {
                        is PersistedPackInspection.Valid -> {
                            selectedBackup = ValidatedBackupCandidate(
                                file = candidateFile,
                                pack = inspection.pack,
                                rawSha256 = inspection.rawSha256
                            )
                            break
                        }
                        is PersistedPackInspection.Invalid -> {
                            invalidBackups.add(candidateFile)
                        }
                    }
                }

                if (selectedBackup != null) {
                    val verifiedPack = promoteBackupDurably(
                        backup = selectedBackup,
                        paths = paths,
                        overridePolicy = overridePolicy
                    )
                    // Active file is now durably on disk and SHA-256 verified -> safe to delete all backups
                    cleanupAllBackupFiles(paths)
                    fileStore.syncDirectoryBestEffort(storageDir)

                    val notice = if (activeRejection != null) {
                        HolidayPackRecoveryNotice(
                            reason = activeRejection.reason,
                            message = "Quarantined invalid active pack (${activeRejection.reason}: ${activeRejection.message}) " +
                                "and recovered verified backup '${selectedBackup.file.name}'",
                            quarantinedFileName = quarantinedFileName,
                            recoveredFromBackup = true
                        )
                    } else {
                        HolidayPackRecoveryNotice(
                            reason = HolidayPackErrorReason.IO_FAILURE,
                            message = "Recovered active holiday pack from verified backup '${selectedBackup.file.name}'",
                            quarantinedFileName = null,
                            recoveredFromBackup = true
                        )
                    }
                    applyEngineOverrides(verifiedPack)
                    publishReadySnapshot(verifiedPack, notice = notice)
                    return@withLock verifiedPack
                }

                // No valid backup exists -> safe to delete only the backups we already verified as invalid
                for (corruptedBackup in invalidBackups) {
                    runCatching { fileStore.delete(corruptedBackup) }
                }
                if (invalidBackups.isNotEmpty()) {
                    fileStore.syncDirectoryBestEffort(storageDir)
                }

                // Phase 3: Bundled APK asset fallback (signed read-only APK resource)
                val bundledPack = loadBundledPackInternal()
                val fallbackNotice = activeRejection?.let { rejection ->
                    HolidayPackRecoveryNotice(
                        reason = rejection.reason,
                        message = "Rejected persisted holiday pack (${rejection.reason}: ${rejection.message}); " +
                            "kept bundled official holiday pack active.",
                        quarantinedFileName = quarantinedFileName,
                        recoveredFromBackup = false
                    )
                }
                applyEngineOverrides(bundledPack)
                publishReadySnapshot(bundledPack, notice = fallbackNotice)
                bundledPack
            } catch (e: RecoveryPendingException) {
                publishRecoveryPendingState(
                    reason = e.reason,
                    message = e.message,
                    backupFileName = e.backupFileName,
                    expectedPayloadSha256 = e.expectedPayloadSha256,
                    cause = e.cause
                )
                throw HolidayPackValidationException(
                    reason = e.reason,
                    message = e.message,
                    cause = e
                )
            } catch (e: HolidayPackValidationException) {
                publishErrorState(e.reason, e.message, e)
                throw e
            } catch (e: Exception) {
                val wrapped = HolidayPackValidationException(
                    reason = HolidayPackErrorReason.IO_FAILURE,
                    message = "Failed to load official holiday pack: ${e.message}",
                    cause = e
                )
                publishErrorState(wrapped.reason, wrapped.message, wrapped)
                throw wrapped
            }
        }
    }

    /**
     * Loads and validates the bundled default asset pack directly without mutating persisted storage.
     */
    suspend fun loadBundledPackReadOnly(): OfficialHolidayPack = withContext(ioDispatcher) {
        loadBundledPackInternal()
    }

    /**
     * Imports a holiday pack from an Android SAF [Uri] using [ContentResolver].
     * Strictly accepts `content://` URIs and enforces [overridePolicy].
     */
    suspend fun importFromSafUri(
        contentResolver: ContentResolver,
        uri: Uri,
        overridePolicy: LeapYearOverridePolicy = defaultOverridePolicy
    ): OfficialHolidayPack = withContext(ioDispatcher) {
        val scheme = uri.scheme?.lowercase()
        if (scheme != ContentResolver.SCHEME_CONTENT) {
            throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.INVALID_STORAGE_PATH,
                message = "Only SAF content:// URIs are permitted for import (received scheme='$scheme')"
            )
        }
        val stream = contentResolver.openInputStream(uri)
            ?: throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.IO_FAILURE,
                message = "Unable to open InputStream for SAF URI: $uri"
            )
        stream.use { input ->
            importFromStream(inputStream = input, overridePolicy = overridePolicy)
        }
    }

    /**
     * Validates and crash-safely installs a new holiday pack from [inputStream].
     *
     * Validation and [overridePolicy] checks execute BEFORE acquiring [updateMutex].
     * The previous healthy pack, persisted active file, and [JalaliCalendarEngine] state remain
     * intact if validation, staging, rename, or post-commit SHA-256 verification fails.
     * Backup files are deleted ONLY after the newly promoted active file passes SHA-256 verification.
     */
    suspend fun importFromStream(
        inputStream: InputStream,
        overridePolicy: LeapYearOverridePolicy = defaultOverridePolicy
    ): OfficialHolidayPack = withContext(ioDispatcher) {
        val rawBytes = fileStore.readBoundedStreamBytes(inputStream, HolidayPackParser.MAX_PACK_SIZE_BYTES)
        val expectedRawSha256 = computeRawSha256(rawBytes)
        val validatedPack = HolidayPackParser.parseAndValidate(
            rawBytes = rawBytes,
            packSource = HolidayPackSource.IMPORTED_STORAGE
        )
        enforceOverridePolicy(validatedPack, overridePolicy)

        updateMutex.withLock {
            val previousPack = activePackRef.get()
            val paths = resolveStoragePaths()
            var movedActiveToBackup = false
            var movedTempToActive = false
            var previousActiveRawSha256: String? = null
            var rollbackFailedToRecoveryPending = false

            try {
                fileStore.ensureDirectory(storageDir)
                if (fileStore.exists(paths.tempFile) && !fileStore.delete(paths.tempFile)) {
                    throw IOException("Failed to remove stale staging file: ${paths.tempFile.name}")
                }

                // Stage 1: Write journal (STAGING), write & fsync candidate payload into .tmp, verify .tmp SHA-256
                fileStore.writeAndSync(paths.journalFile, JOURNAL_STATE_STAGING)
                fileStore.writeAndSync(paths.tempFile, rawBytes)
                val stagedRawSha256 = computeRawSha256(
                    fileStore.readBoundedFileBytes(paths.tempFile, HolidayPackParser.MAX_PACK_SIZE_BYTES)
                )
                if (!constantTimeHexEquals(stagedRawSha256, expectedRawSha256)) {
                    throw IOException("Staged temporary file SHA-256 verification failed before commit")
                }
                fileStore.syncDirectoryBestEffort(storageDir)

                // Stage 2: Move existing active file to deterministic .bak before promoting .tmp
                if (fileStore.exists(paths.activeFile)) {
                    previousActiveRawSha256 = computeRawSha256(
                        fileStore.readBoundedFileBytes(paths.activeFile, HolidayPackParser.MAX_PACK_SIZE_BYTES)
                    )
                    if (fileStore.exists(paths.backupFile) && !fileStore.delete(paths.backupFile)) {
                        throw IOException("Failed to clear stale holiday pack backup file")
                    }
                    fileStore.writeAndSync(paths.journalFile, JOURNAL_STATE_COMMITTING)
                    if (!fileStore.rename(paths.activeFile, paths.backupFile)) {
                        throw IOException("Failed to stage backup of previous active holiday pack")
                    }
                    movedActiveToBackup = true
                } else {
                    fileStore.writeAndSync(paths.journalFile, JOURNAL_STATE_COMMITTING)
                }

                // Stage 3: Promote synced .tmp -> activeFile and verify SHA-256 on disk
                if (!fileStore.rename(paths.tempFile, paths.activeFile)) {
                    throw IOException("Failed to promote temporary holiday pack file to active path")
                }
                movedTempToActive = true
                fileStore.syncDirectoryBestEffort(storageDir)

                val verifiedOnDisk = verifyActiveFileIntegrity(
                    activeFile = paths.activeFile,
                    expectedRawSha256 = expectedRawSha256,
                    expectedPayloadSha256 = validatedPack.packPayloadSha256,
                    overridePolicy = overridePolicy
                )

                // Stage 4: Synchronize JalaliCalendarEngine
                applyEngineOverrides(verifiedOnDisk)

                // Stage 5: Publish Ready state and ONLY THEN delete backups & journal
                publishReadySnapshot(verifiedOnDisk, notice = null)
                cleanupAllBackupFiles(paths)
                if (fileStore.exists(paths.journalFile)) {
                    runCatching { fileStore.delete(paths.journalFile) }
                }
                fileStore.syncDirectoryBestEffort(storageDir)

                verifiedOnDisk
            } catch (e: Exception) {
                // Full atomic rollback: restore active file from .bak with Copy+Sync+Verify fallback
                runCatching {
                    if (fileStore.exists(paths.tempFile)) {
                        fileStore.delete(paths.tempFile)
                    }
                    if (movedTempToActive && fileStore.exists(paths.activeFile)) {
                        fileStore.delete(paths.activeFile)
                    }
                    if (movedActiveToBackup && fileStore.exists(paths.backupFile)) {
                        val restored = restoreBackupDuringRollback(
                            backupFile = paths.backupFile,
                            activeFile = paths.activeFile,
                            expectedRawSha256 = previousActiveRawSha256
                        )
                        if (!restored) {
                            rollbackFailedToRecoveryPending = true
                            publishRecoveryPendingState(
                                reason = HolidayPackErrorReason.IO_FAILURE,
                                message = "Rollback could not durably restore active holiday pack; healthy backup '${paths.backupFile.name}' preserved",
                                backupFileName = paths.backupFile.name,
                                expectedPayloadSha256 = previousPack?.packPayloadSha256.orEmpty(),
                                cause = e
                            )
                        }
                    }
                    if (!rollbackFailedToRecoveryPending && fileStore.exists(paths.journalFile)) {
                        fileStore.delete(paths.journalFile)
                    }
                    fileStore.syncDirectoryBestEffort(storageDir)
                }
                if (!rollbackFailedToRecoveryPending) {
                    runCatching {
                        if (previousPack != null) {
                            applyEngineOverrides(previousPack)
                        } else {
                            calendarEngine.clearLeapYearOverrides()
                        }
                    }
                }
                if (e is HolidayPackValidationException) throw e
                throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.IO_FAILURE,
                    message = "Failed to persist or activate imported holiday pack: ${e.message}",
                    cause = e
                )
            }
        }
    }

    /**
     * Deletes any persisted imported pack (and staging/backup/quarantine artifacts) and cleanly
     * restores the bundled default asset pack.
     */
    suspend fun resetToBundledPack(): OfficialHolidayPack = withContext(ioDispatcher) {
        updateMutex.withLock {
            val paths = resolveStoragePaths()
            val bundledPack = loadBundledPackInternal()
            if (fileStore.exists(paths.activeFile) && !fileStore.delete(paths.activeFile)) {
                throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.IO_FAILURE,
                    message = "Failed to remove imported holiday pack during reset"
                )
            }
            cleanupAllBackupFiles(paths)
            cleanupOrphanedStagingFiles(paths)
            cleanupQuarantineFiles(paths)
            fileStore.syncDirectoryBestEffort(storageDir)

            applyEngineOverrides(bundledPack)
            publishReadySnapshot(bundledPack, notice = null)
            bundledPack
        }
    }

    private fun requireReadyPack(): OfficialHolidayPack {
        return when (val state = _loadStateFlow.value) {
            is HolidayPackLoadState.Ready -> state.pack
            is HolidayPackLoadState.Loading -> throw IllegalStateException(
                "Official holiday pack is still loading. Await loadActivePack() or observe loadStateFlow / queryHoliday() first."
            )
            is HolidayPackLoadState.RecoveryPending -> throw IllegalStateException(
                "Official holiday pack recovery is pending (${state.reason}): ${state.message}",
                state.cause
            )
            is HolidayPackLoadState.Error -> throw IllegalStateException(
                "Official holiday pack is unavailable due to error (${state.reason}): ${state.message}",
                state.cause
            )
        }
    }

    private sealed class PersistedPackInspection {
        data class Valid(
            val pack: OfficialHolidayPack,
            val rawSha256: String
        ) : PersistedPackInspection()

        data class Invalid(
            val reason: HolidayPackErrorReason,
            val message: String,
            val cause: Throwable? = null
        ) : PersistedPackInspection()
    }

    private data class ValidatedBackupCandidate(
        val file: File,
        val pack: OfficialHolidayPack,
        val rawSha256: String
    )

    private class RecoveryPendingException(
        val reason: HolidayPackErrorReason,
        override val message: String,
        val backupFileName: String,
        val expectedPayloadSha256: String,
        cause: Throwable? = null
    ) : RuntimeException(message, cause)

    private fun inspectPersistedPack(
        file: File,
        overridePolicy: LeapYearOverridePolicy
    ): PersistedPackInspection {
        return try {
            val bytes = fileStore.readBoundedFileBytes(file, HolidayPackParser.MAX_PACK_SIZE_BYTES)
            val rawSha256 = computeRawSha256(bytes)
            val parsed = HolidayPackParser.parseAndValidate(
                rawBytes = bytes,
                packSource = HolidayPackSource.IMPORTED_STORAGE
            )
            enforceOverridePolicy(parsed, overridePolicy)
            PersistedPackInspection.Valid(pack = parsed, rawSha256 = rawSha256)
        } catch (e: HolidayPackValidationException) {
            PersistedPackInspection.Invalid(
                reason = e.reason,
                message = e.message,
                cause = e
            )
        } catch (e: Exception) {
            PersistedPackInspection.Invalid(
                reason = HolidayPackErrorReason.IO_FAILURE,
                message = e.message ?: "I/O failure inspecting persisted holiday pack",
                cause = e
            )
        }
    }

    /**
     * Quarantines an inspected invalid/unauthorized active file instead of blindly deleting it,
     * preserving forensic content and rejection metadata while clearing [StoragePaths.activeFile]
     * for backup recovery or bundled fallback.
     */
    private fun quarantineInvalidActiveFile(
        paths: StoragePaths,
        rejection: PersistedPackInspection.Invalid
    ): String {
        cleanupQuarantineFiles(paths)
        val moved = fileStore.rename(paths.activeFile, paths.quarantineFile)
        if (!moved) {
            // Fallback: copy + sync + verify before removing activeFile
            val copiedBytes = fileStore.copyAndSync(
                source = paths.activeFile,
                destination = paths.quarantineFile,
                maxBytes = HolidayPackParser.MAX_PACK_SIZE_BYTES
            )
            val expectedSha = computeRawSha256(copiedBytes)
            val verifiedSha = computeRawSha256(
                fileStore.readBoundedFileBytes(paths.quarantineFile, HolidayPackParser.MAX_PACK_SIZE_BYTES)
            )
            if (!constantTimeHexEquals(verifiedSha, expectedSha)) {
                runCatching { fileStore.delete(paths.quarantineFile) }
                throw IOException("Quarantine file SHA-256 verification failed for ${paths.activeFile.name}")
            }
            if (!fileStore.delete(paths.activeFile)) {
                throw IOException("Failed to clear active holiday pack after quarantine copy")
            }
        }
        runCatching {
            val metadata = "reason=${rejection.reason}\nmessage=${rejection.message}\n"
            fileStore.writeAndSync(paths.quarantineMetaFile, metadata.toByteArray(StandardCharsets.UTF_8))
        }
        fileStore.syncDirectoryBestEffort(storageDir)
        return paths.quarantineFile.name
    }

    /**
     * Promotes a validated backup file to [StoragePaths.activeFile] durably:
     * 1. Attempts `rename(backup, active)`.
     * 2. If `rename` returns `false`, executes Copy + Flush + Sync (`copyAndSync`).
     * 3. Re-reads [StoragePaths.activeFile] from disk and verifies BOTH raw file SHA-256 and
     *    canonical `packPayloadSha256`.
     * 4. On any failure, cleans up partial unverified [StoragePaths.activeFile], preserves the
     *    valid backup untouched on disk, and throws [RecoveryPendingException] so [Ready] is NEVER
     *    published without confirmed disk durability.
     */
    private fun promoteBackupDurably(
        backup: ValidatedBackupCandidate,
        paths: StoragePaths,
        overridePolicy: LeapYearOverridePolicy
    ): OfficialHolidayPack {
        val renamed = runCatching { fileStore.rename(backup.file, paths.activeFile) }.getOrDefault(false)
        if (renamed) {
            fileStore.syncDirectoryBestEffort(storageDir)
            return try {
                verifyActiveFileIntegrity(
                    activeFile = paths.activeFile,
                    expectedRawSha256 = backup.rawSha256,
                    expectedPayloadSha256 = backup.pack.packPayloadSha256,
                    overridePolicy = overridePolicy
                )
            } catch (e: Exception) {
                throw RecoveryPendingException(
                    reason = HolidayPackErrorReason.IO_FAILURE,
                    message = "Post-rename SHA-256 verification failed for recovered backup '${backup.file.name}': ${e.message}",
                    backupFileName = backup.file.name,
                    expectedPayloadSha256 = backup.pack.packPayloadSha256,
                    cause = e
                )
            }
        }

        // Rename failed -> execute fallback Copy + Flush + Sync + SHA-256 Verify
        return try {
            fileStore.copyAndSync(
                source = backup.file,
                destination = paths.activeFile,
                maxBytes = HolidayPackParser.MAX_PACK_SIZE_BYTES
            )
            fileStore.syncDirectoryBestEffort(storageDir)
            verifyActiveFileIntegrity(
                activeFile = paths.activeFile,
                expectedRawSha256 = backup.rawSha256,
                expectedPayloadSha256 = backup.pack.packPayloadSha256,
                overridePolicy = overridePolicy
            )
        } catch (e: Exception) {
            // Remove any partial/corrupted active file while strictly preserving the valid backup on disk
            runCatching {
                if (fileStore.exists(paths.activeFile)) {
                    fileStore.delete(paths.activeFile)
                }
            }
            throw RecoveryPendingException(
                reason = HolidayPackErrorReason.IO_FAILURE,
                message = "Durable backup promotion failed (rename & copy fallback failed) for '${backup.file.name}': ${e.message}",
                backupFileName = backup.file.name,
                expectedPayloadSha256 = backup.pack.packPayloadSha256,
                cause = e
            )
        }
    }

    private fun restoreBackupDuringRollback(
        backupFile: File,
        activeFile: File,
        expectedRawSha256: String?
    ): Boolean {
        val renamed = runCatching { fileStore.rename(backupFile, activeFile) }.getOrDefault(false)
        if (renamed) {
            if (expectedRawSha256 != null) {
                val restoredSha = runCatching {
                    computeRawSha256(fileStore.readBoundedFileBytes(activeFile, HolidayPackParser.MAX_PACK_SIZE_BYTES))
                }.getOrNull()
                return restoredSha != null && constantTimeHexEquals(restoredSha, expectedRawSha256)
            }
            return fileStore.exists(activeFile) && fileStore.isFile(activeFile)
        }

        // Fallback Copy + Flush + Sync + Verify during rollback
        return try {
            val copiedBytes = fileStore.copyAndSync(
                source = backupFile,
                destination = activeFile,
                maxBytes = HolidayPackParser.MAX_PACK_SIZE_BYTES
            )
            val expectedSha = expectedRawSha256 ?: computeRawSha256(copiedBytes)
            val verifiedSha = computeRawSha256(
                fileStore.readBoundedFileBytes(activeFile, HolidayPackParser.MAX_PACK_SIZE_BYTES)
            )
            if (!constantTimeHexEquals(verifiedSha, expectedSha)) {
                runCatching { fileStore.delete(activeFile) }
                false
            } else {
                // Only delete backup after restored active file SHA-256 is verified
                runCatching { fileStore.delete(backupFile) }
                true
            }
        } catch (_: Exception) {
            runCatching {
                if (fileStore.exists(activeFile)) {
                    fileStore.delete(activeFile)
                }
            }
            false
        }
    }

    private fun verifyActiveFileIntegrity(
        activeFile: File,
        expectedRawSha256: String,
        expectedPayloadSha256: String,
        overridePolicy: LeapYearOverridePolicy
    ): OfficialHolidayPack {
        if (!fileStore.exists(activeFile) || !fileStore.isFile(activeFile)) {
            throw IOException("Active holiday pack file is missing after durable write: ${activeFile.name}")
        }
        val persistedBytes = fileStore.readBoundedFileBytes(activeFile, HolidayPackParser.MAX_PACK_SIZE_BYTES)
        val actualRawSha256 = computeRawSha256(persistedBytes)
        if (!constantTimeHexEquals(actualRawSha256, expectedRawSha256)) {
            throw IOException(
                "Persisted active file raw SHA-256 mismatch: expected=$expectedRawSha256, actual=$actualRawSha256"
            )
        }
        val reparsed = HolidayPackParser.parseAndValidate(
            rawBytes = persistedBytes,
            packSource = HolidayPackSource.IMPORTED_STORAGE
        )
        enforceOverridePolicy(reparsed, overridePolicy)
        if (!constantTimeHexEquals(reparsed.packPayloadSha256, expectedPayloadSha256)) {
            throw IOException(
                "Persisted active file canonical payload SHA-256 mismatch: expected=$expectedPayloadSha256, actual=${reparsed.packPayloadSha256}"
            )
        }
        return reparsed
    }

    private fun enforceOverridePolicy(
        pack: OfficialHolidayPack,
        policy: LeapYearOverridePolicy
    ) {
        if (pack.packSource != HolidayPackSource.IMPORTED_STORAGE || pack.leapYearOverrides.isEmpty()) {
            return
        }
        when (policy) {
            LeapYearOverridePolicy.DENY_IMPORTED_OVERRIDES -> {
                throw HolidayPackValidationException(
                    reason = HolidayPackErrorReason.UNAUTHORIZED_LEAP_YEAR_OVERRIDE,
                    message = "Imported holiday pack contains ${pack.leapYearOverrides.size} leapYearOverrides, " +
                        "which are unconditionally blocked under DENY_IMPORTED_OVERRIDES until cryptographic " +
                        "publisher signature verification is provisioned"
                )
            }
        }
    }

    private fun loadBundledPackInternal(): OfficialHolidayPack {
        val rawBytes = try {
            bundledPackOpener().use { stream ->
                fileStore.readBoundedStreamBytes(stream, HolidayPackParser.MAX_PACK_SIZE_BYTES)
            }
        } catch (e: HolidayPackValidationException) {
            throw e
        } catch (e: Exception) {
            throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.IO_FAILURE,
                message = "Failed to read bundled holiday pack asset: ${e.message}",
                cause = e
            )
        }
        return HolidayPackParser.parseAndValidate(
            rawBytes = rawBytes,
            packSource = HolidayPackSource.BUNDLED_ASSET
        )
    }

    private fun applyEngineOverrides(pack: OfficialHolidayPack) {
        if (pack.leapYearOverrides.isEmpty()) {
            calendarEngine.clearLeapYearOverrides()
        } else {
            calendarEngine.applyLeapYearOverrides(
                overrides = pack.leapYearOverrides,
                tableVersion = "holiday-pack-${pack.packVersion}",
                officialSourceDocumentVersion = pack.officialSourceDocumentVersion,
                officialSourceDocumentSha256 = pack.officialSourceDocumentSha256
            )
        }
    }

    private fun publishReadySnapshot(
        pack: OfficialHolidayPack,
        notice: HolidayPackRecoveryNotice?
    ) {
        activePackRef.set(pack)
        _activePackFlow.value = pack
        _loadStateFlow.value = HolidayPackLoadState.Ready(pack = pack, notice = notice)
    }

    private fun publishRecoveryPendingState(
        reason: HolidayPackErrorReason,
        message: String,
        backupFileName: String,
        expectedPayloadSha256: String,
        cause: Throwable?
    ) {
        activePackRef.set(null)
        _activePackFlow.value = null
        _loadStateFlow.value = HolidayPackLoadState.RecoveryPending(
            reason = reason,
            message = message,
            backupFileName = backupFileName,
            expectedPayloadSha256 = expectedPayloadSha256,
            cause = cause
        )
    }

    private fun publishErrorState(
        reason: HolidayPackErrorReason,
        message: String,
        cause: Throwable?
    ) {
        activePackRef.set(null)
        _activePackFlow.value = null
        _loadStateFlow.value = HolidayPackLoadState.Error(reason = reason, message = message, cause = cause)
    }

    private data class StoragePaths(
        val activeFile: File,
        val tempFile: File,
        val backupFile: File,
        val journalFile: File,
        val quarantineFile: File,
        val quarantineMetaFile: File
    )

    private fun resolveStoragePaths(): StoragePaths = StoragePaths(
        activeFile = resolveSafeStorageFile(activeFileName),
        tempFile = resolveSafeStorageFile("$activeFileName$TEMP_SUFFIX"),
        backupFile = resolveSafeStorageFile("$activeFileName$BACKUP_SUFFIX"),
        journalFile = resolveSafeStorageFile("$activeFileName$JOURNAL_SUFFIX"),
        quarantineFile = resolveSafeStorageFile("$activeFileName$QUARANTINE_SUFFIX"),
        quarantineMetaFile = resolveSafeStorageFile("$activeFileName$QUARANTINE_META_SUFFIX")
    )

    /**
     * Discovers all deterministic and legacy `.bak.<uuid>` backup candidates in [storageDir],
     * ordered newest-first so crash recovery always inspects the latest valid backup before
     * any cleanup occurs.
     */
    private fun findBackupCandidatesSortedByRecency(paths: StoragePaths): List<File> {
        val legacyBackupPrefix = "$activeFileName$BACKUP_SUFFIX."
        val candidates = LinkedHashMap<String, File>()
        if (fileStore.exists(paths.backupFile) && fileStore.isFile(paths.backupFile)) {
            candidates[paths.backupFile.name] = paths.backupFile
        }
        fileStore.listFiles(storageDir)
            .filter { file ->
                file.name.startsWith(legacyBackupPrefix) && fileStore.isFile(file)
            }
            .forEach { orphanBackup ->
                candidates[orphanBackup.name] = orphanBackup
            }

        return candidates.values.sortedWith(
            compareByDescending<File> { fileStore.lastModified(it) }
                .thenByDescending { it.name == paths.backupFile.name }
                .thenByDescending { it.name }
        )
    }

    /**
     * Idempotent cleanup of uncommitted staging files (`.tmp`, `.tmp.<uuid>`, `.journal`).
     * Intentionally never deletes `.bak` or `.bak.<uuid>` files.
     */
    private fun cleanupOrphanedStagingFiles(paths: StoragePaths) {
        if (fileStore.exists(paths.tempFile)) {
            runCatching { fileStore.delete(paths.tempFile) }
        }
        if (fileStore.exists(paths.journalFile)) {
            runCatching { fileStore.delete(paths.journalFile) }
        }
        val legacyTempPrefix = "$activeFileName$TEMP_SUFFIX."
        fileStore.listFiles(storageDir)
            .filter { it.name.startsWith(legacyTempPrefix) }
            .forEach { orphan -> runCatching { fileStore.delete(orphan) } }
    }

    /**
     * Idempotent cleanup of all deterministic and legacy `.bak.<uuid>` backup files.
     * MUST only be called after the active file is verified healthy and durable on disk
     * (or during explicit reset to bundled asset).
     */
    private fun cleanupAllBackupFiles(paths: StoragePaths) {
        if (fileStore.exists(paths.backupFile)) {
            runCatching { fileStore.delete(paths.backupFile) }
        }
        val legacyBackupPrefix = "$activeFileName$BACKUP_SUFFIX."
        fileStore.listFiles(storageDir)
            .filter { it.name.startsWith(legacyBackupPrefix) }
            .forEach { orphanBackup -> runCatching { fileStore.delete(orphanBackup) } }
    }

    private fun cleanupQuarantineFiles(paths: StoragePaths) {
        if (fileStore.exists(paths.quarantineFile)) {
            runCatching { fileStore.delete(paths.quarantineFile) }
        }
        if (fileStore.exists(paths.quarantineMetaFile)) {
            runCatching { fileStore.delete(paths.quarantineMetaFile) }
        }
    }

    private fun resolveSafeStorageFile(fileName: String): File {
        if (fileName.isBlank() ||
            fileName.contains('/') ||
            fileName.contains('\\') ||
            fileName.contains("..") ||
            fileName.indexOf('\u0000') >= 0
        ) {
            throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.INVALID_STORAGE_PATH,
                message = "Disallowed storage file name: '$fileName'"
            )
        }
        val canonicalRoot = storageDir.canonicalFile
        val target = File(canonicalRoot, fileName).canonicalFile
        if (target.parentFile != canonicalRoot) {
            throw HolidayPackValidationException(
                reason = HolidayPackErrorReason.INVALID_STORAGE_PATH,
                message = "Resolved file path escapes authorized storage directory"
            )
        }
        return target
    }

    private fun computeRawSha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString(separator = "") { "%02x".format(it) }
    }

    private fun constantTimeHexEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].code xor b[i].code)
        }
        return diff == 0
    }

    companion object {
        const val BUNDLED_ASSET_PATH: String = "holidays/official_holidays_1404_1406_v1.json"
        const val DEFAULT_STORAGE_SUBDIR: String = "holidays"
        const val DEFAULT_ACTIVE_FILE_NAME: String = "active_official_holidays.json"
        const val TEMP_SUFFIX: String = ".tmp"
        const val BACKUP_SUFFIX: String = ".bak"
        const val JOURNAL_SUFFIX: String = ".journal"
        const val QUARANTINE_SUFFIX: String = ".quarantined"
        const val QUARANTINE_META_SUFFIX: String = ".quarantined.meta"

        private val JOURNAL_STATE_STAGING = "STAGING\n".toByteArray(StandardCharsets.UTF_8)
        private val JOURNAL_STATE_COMMITTING = "COMMITTING\n".toByteArray(StandardCharsets.UTF_8)
    }
}
