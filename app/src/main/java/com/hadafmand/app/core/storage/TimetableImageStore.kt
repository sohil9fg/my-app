package com.hadafmand.app.core.storage

import android.content.Context
import android.graphics.BitmapFactory
import android.os.Build
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.hadafmand.app.domain.schedule.TimetableImageCorruptionReason
import com.hadafmand.app.domain.schedule.TimetableImageErrorCode
import com.hadafmand.app.domain.schedule.TimetableImageFormat
import com.hadafmand.app.domain.schedule.TimetableImageMetadata
import com.hadafmand.app.domain.schedule.TimetableImageRemoveResult
import com.hadafmand.app.domain.schedule.TimetableImageSaveResult
import com.hadafmand.app.domain.schedule.TimetableImageSource
import com.hadafmand.app.domain.schedule.TimetableImageState
import com.hadafmand.app.domain.schedule.TimetableImageStorage
import com.hadafmand.app.domain.schedule.TimetableImageSweepReport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Decoded pixel dimensions from an image file header without loading the full bitmap into RAM.
 */
data class DecodedImageBounds(
    val width: Int,
    val height: Int
)

/**
 * Abstraction over `BitmapFactory.decodeFile(..., inJustDecodeBounds = true)` allowing production
 * code to use Android's native bounds decoder while tests can additionally inject deterministic
 * extreme dimensions if needed.
 */
fun interface TimetableImageBoundsDecoder {
    fun decodeBounds(file: File): DecodedImageBounds?
}

/**
 * Production bounds decoder using [BitmapFactory.Options.inJustDecodeBounds] so full bitmap pixel
 * buffers are never allocated during validation.
 */
object AndroidBitmapBoundsDecoder : TimetableImageBoundsDecoder {
    override fun decodeBounds(file: File): DecodedImageBounds? {
        val options = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        try {
            BitmapFactory.decodeFile(file.absolutePath, options)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: RuntimeException) {
            return null
        }
        return if (options.outWidth > 0 && options.outHeight > 0) {
            DecodedImageBounds(width = options.outWidth, height = options.outHeight)
        } else {
            null
        }
    }
}

/**
 * Optional instrumentation hooks executed at exact atomic-commit boundaries so crash-recovery
 * tests can deterministically abort between disk write, atomic rename, DataStore commit, and sweep.
 */
interface TimetableImageWriteHooks {
    suspend fun onDuringTempWrite(tempFile: File) = Unit
    suspend fun onAfterAtomicRenameBeforeDataStoreCommit(finalFile: File) = Unit
    suspend fun onAfterDataStoreCommitBeforeSweep(finalFile: File) = Unit
    suspend fun onAfterMetadataRemoveBeforeFileDelete(removedFileName: String?) = Unit

    object NoOp : TimetableImageWriteHooks
}

private val Context.hadafmandTimetableImageDataStore: DataStore<Preferences> by preferencesDataStore(
    name = TimetableImageStore.DATASTORE_NAME,
    corruptionHandler = TimetableImageStore.createCorruptionHandler()
)

/**
 * Secure, offline-only, crash-safe storage engine for the student's single weekly timetable
 * reference image.
 *
 * Architectural & Security Guarantees:
 * 1. **Private isolated directory:** Stores files exclusively inside `filesDir/timetable_images/`,
 *    completely independent of Room's `attachments` table and `attachments/` folder.
 * 2. **Strict filename & path-traversal defense:** Persists only a simple filename matching
 *    `^timetable_[a-f0-9]{32}\.(jpg|png|webp)$` in Preferences DataStore and verifies
 *    `canonicalFile` containment inside `storageDir.canonicalFile` on every access.
 * 3. **Content-first security validation:** Verifies real Magic Bytes (JPEG/PNG/WEBP), rejects
 *    unsupported or mismatched declared MIME types, streams with an 8 KiB buffer enforcing
 *    `1..10 MiB` (`10 * 1024 * 1024` bytes) without loading the image into RAM, calculates
 *    SHA-256 on the fly, and verifies `1..12000 px` bounds via `inJustDecodeBounds`.
 * 4. **Atomic commit protocol:** Streams to a unique `.tmp` file in the same directory, flushes
 *    and `fd.sync()`s, atomically renames to final name, commits all 6 metadata keys in a single
 *    `DataStore.edit`, and only AFTER DataStore commit sweeps the previous image & orphans.
 * 5. **Serialized concurrency:** Serializes `loadTimetableImageState`, `saveTimetableImage`,
 *    `removeTimetableImage`, and `sweepUnreferencedFiles` under a dedicated [Mutex].
 * 6. **Transparent error propagation:** Never masks [IOException] as [TimetableImageState.NoImage]
 *    or fake success, and never swallows [CancellationException].
 */
class TimetableImageStore(
    private val storageDir: File,
    private val dataStore: DataStore<Preferences>,
    private val nowUtcMillisProvider: () -> Long = { System.currentTimeMillis() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val boundsDecoder: TimetableImageBoundsDecoder = AndroidBitmapBoundsDecoder,
    private val writeHooks: TimetableImageWriteHooks = TimetableImageWriteHooks.NoOp
) : TimetableImageStorage {

    constructor(
        context: Context,
        nowUtcMillisProvider: () -> Long = { System.currentTimeMillis() },
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ) : this(
        storageDir = File(context.applicationContext.filesDir, TIMETABLE_IMAGES_DIR_NAME),
        dataStore = context.applicationContext.hadafmandTimetableImageDataStore,
        nowUtcMillisProvider = nowUtcMillisProvider,
        ioDispatcher = ioDispatcher
    )

    private val imageMutex = Mutex()
    private val secureRandom = SecureRandom()

    private object Keys {
        val FILE_NAME = stringPreferencesKey("timetable_image_file_name")
        val MIME_TYPE = stringPreferencesKey("timetable_image_mime_type")
        val FILE_SIZE_BYTES = longPreferencesKey("timetable_image_file_size_bytes")
        val SHA256_HEX = stringPreferencesKey("timetable_image_sha256_hex")
        val UPDATED_AT_UTC_MILLIS = longPreferencesKey("timetable_image_updated_at_utc_millis")
        val STORAGE_VERSION = intPreferencesKey("timetable_image_storage_version")

        val ALL_KEYS: List<Preferences.Key<*>> = listOf(
            FILE_NAME,
            MIME_TYPE,
            FILE_SIZE_BYTES,
            SHA256_HEX,
            UPDATED_AT_UTC_MILLIS,
            STORAGE_VERSION
        )
    }

    private sealed interface DecodedMetadata {
        data object Empty : DecodedMetadata
        data class Valid(val metadata: TimetableImageMetadata) : DecodedMetadata
        data class Invalid(val reason: String) : DecodedMetadata
    }

    /**
     * Reactive stream of verified [TimetableImageState].
     *
     * - Evaluates disk integrity on [ioDispatcher] (never blocking the main thread).
     * - Emits [TimetableImageState.StorageFailure] on [IOException] (never falsely emits [TimetableImageState.NoImage]).
     * - Never swallows [CancellationException] or non-[IOException] fatal errors.
     */
    override fun observeTimetableImageState(): Flow<TimetableImageState> =
        dataStore.data
            .map { prefs ->
                imageMutex.withLock {
                    evaluatePreferencesToState(prefs)
                }
            }
            .flowOn(ioDispatcher)
            .catch { cause ->
                if (cause is CancellationException) throw cause
                if (cause is IOException) {
                    emit(
                        TimetableImageState.StorageFailure(
                            message = cause.message ?: "Failed to read timetable image metadata from DataStore",
                            cause = cause
                        )
                    )
                } else {
                    throw cause
                }
            }

    /**
     * Loads and verifies the current timetable image state under [imageMutex], executing the
     * startup orphan-file sweeper to clean up leftovers from any prior crash.
     */
    override suspend fun loadTimetableImageState(): TimetableImageState = imageMutex.withLock {
        withContext(ioDispatcher) {
            val prefs = try {
                dataStore.data.first()
            } catch (ce: CancellationException) {
                throw ce
            } catch (io: IOException) {
                return@withContext TimetableImageState.StorageFailure(
                    message = io.message ?: "Failed to read timetable image metadata from DataStore",
                    cause = io
                )
            }

            when (val decoded = decodeMetadataStrict(prefs)) {
                is DecodedMetadata.Empty -> {
                    runCatchingNonCancellable { sweepUnreferencedFilesLocked(activeFileName = null) }
                    TimetableImageState.NoImage
                }

                is DecodedMetadata.Valid -> {
                    val activePathSecurityError = try {
                        resolveSafeTimetableFile(decoded.metadata.fileName)
                        null
                    } catch (sec: InvalidTimetablePathException) {
                        sec.message ?: "Stored timetable image path violates directory containment"
                    } catch (io: IOException) {
                        return@withContext TimetableImageState.StorageFailure(
                            message = io.message ?: "Unable to inspect timetable image storage directory",
                            cause = io
                        )
                    }
                    if (activePathSecurityError != null) {
                        runCatchingNonCancellable {
                            sweepUnreferencedFilesLocked(activeFileName = null)
                        }
                        return@withContext TimetableImageState.InvalidMetadata(activePathSecurityError)
                    }
                    runCatchingNonCancellable {
                        sweepUnreferencedFilesLocked(activeFileName = decoded.metadata.fileName)
                    }
                    verifyPersistedFileForMetadata(decoded.metadata)
                }

                is DecodedMetadata.Invalid -> {
                    // Metadata is invalid/corrupted; clean only leftover .tmp files and do not
                    // silently erase image metadata or pretend no image existed.
                    runCatchingNonCancellable { sweepOnlyTempFilesLocked() }
                    TimetableImageState.InvalidMetadata(decoded.reason)
                }
            }
        }
    }

    /**
     * Validates and atomically saves or replaces the timetable reference image.
     *
     * Preserves the previous active image and DataStore metadata intact on ANY validation, I/O,
     * rename, or DataStore commit failure.
     */
    override suspend fun saveTimetableImage(source: TimetableImageSource): TimetableImageSaveResult =
        imageMutex.withLock {
            withContext(ioDispatcher) {
                // Step 1: Validate declared MIME early if explicitly provided
                val declaredMimeValidation = validateDeclaredMime(source.declaredMimeType)
                if (declaredMimeValidation is DeclaredMimeCheck.Unsupported) {
                    return@withContext TimetableImageSaveResult.Failure(
                        errorCode = TimetableImageErrorCode.UNSUPPORTED_MIME_TYPE,
                        message = "Unsupported image MIME type: '${declaredMimeValidation.normalizedMime}'"
                    )
                }
                val declaredFormat = (declaredMimeValidation as? DeclaredMimeCheck.Supported)?.format

                // Step 2: Read & validate current metadata before touching disk
                val currentPrefs = try {
                    dataStore.data.first()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (io: IOException) {
                    return@withContext TimetableImageSaveResult.Failure(
                        errorCode = TimetableImageErrorCode.STORAGE_IO_ERROR,
                        message = io.message ?: "Failed to read current timetable image metadata",
                        cause = io
                    )
                }
                // Decode current metadata (even if Empty or Invalid, we never delete previous valid files until commit)
                val previousValidFileName = (decodeMetadataStrict(currentPrefs) as? DecodedMetadata.Valid)
                    ?.metadata
                    ?.fileName

                // Ensure private storage directory exists
                val canonicalDir = try {
                    ensureStorageDirCanonical()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (io: IOException) {
                    return@withContext TimetableImageSaveResult.Failure(
                        errorCode = TimetableImageErrorCode.STORAGE_IO_ERROR,
                        message = io.message ?: "Unable to prepare timetable image storage directory",
                        cause = io
                    )
                }

                // Step 3: Create unique .tmp file inside timetable_images/
                val tempFileName = generateTempFileName()
                val tempFile = try {
                    resolveSafeFileInsideCanonicalDir(canonicalDir, tempFileName)
                } catch (sec: InvalidTimetablePathException) {
                    return@withContext TimetableImageSaveResult.Failure(
                        errorCode = TimetableImageErrorCode.INVALID_STORAGE_PATH,
                        message = sec.message ?: "Invalid temporary timetable image path",
                        cause = sec
                    )
                }

                var renamedFinalFile: File? = null
                var dataStoreCommitted = false

                try {
                    // Step 4 & 5: Streaming copy with hard 10 MiB cap + live SHA-256 + header capture + flush & fd.sync
                    val streamCopyOutcome = streamCopyValidateAndSync(source = source, tempFile = tempFile)
                    if (streamCopyOutcome is StreamCopyOutcome.Failure) {
                        return@withContext streamCopyOutcome.result
                    }
                    val copied = streamCopyOutcome as StreamCopyOutcome.Success

                    // Step 6: Magic Bytes detection, MIME consistency & inJustDecodeBounds dimensions check
                    val detectedFormat = detectImageFormatFromMagicBytes(
                        header = copied.headerBytes,
                        headerLength = copied.headerLength
                    ) ?: return@withContext TimetableImageSaveResult.Failure(
                        errorCode = TimetableImageErrorCode.INVALID_MAGIC_BYTES,
                        message = "File signature does not match supported JPEG, PNG, or WEBP magic bytes"
                    )

                    if (declaredFormat != null && declaredFormat != detectedFormat) {
                        return@withContext TimetableImageSaveResult.Failure(
                            errorCode = TimetableImageErrorCode.MIME_CONTENT_MISMATCH,
                            message = "Declared MIME '${declaredFormat.mimeType}' conflicts with actual image signature '${detectedFormat.mimeType}'"
                        )
                    }

                    val bounds = boundsDecoder.decodeBounds(tempFile)
                        ?: return@withContext TimetableImageSaveResult.Failure(
                            errorCode = TimetableImageErrorCode.INVALID_OR_CORRUPT_IMAGE,
                            message = "Image file is corrupted or cannot be decoded"
                        )
                    if (bounds.width <= 0 || bounds.height <= 0) {
                        return@withContext TimetableImageSaveResult.Failure(
                            errorCode = TimetableImageErrorCode.INVALID_OR_CORRUPT_IMAGE,
                            message = "Image dimensions are invalid (${bounds.width}x${bounds.height})"
                        )
                    }
                    if (bounds.width > TimetableImageMetadata.MAX_IMAGE_DIMENSION_PX ||
                        bounds.height > TimetableImageMetadata.MAX_IMAGE_DIMENSION_PX
                    ) {
                        return@withContext TimetableImageSaveResult.Failure(
                            errorCode = TimetableImageErrorCode.DIMENSIONS_TOO_LARGE,
                            message = "Image dimensions ${bounds.width}x${bounds.height} exceed maximum allowed ${TimetableImageMetadata.MAX_IMAGE_DIMENSION_PX}px"
                        )
                    }

                    // Step 8: Atomic rename of .tmp file to canonical final name in the same directory
                    var finalFileName = generateCanonicalFileName(detectedFormat)
                    if (finalFileName == previousValidFileName) {
                        finalFileName = generateCanonicalFileName(detectedFormat)
                    }
                    val finalFile = resolveSafeFileInsideCanonicalDir(canonicalDir, finalFileName)
                    atomicMoveWithinSameDirectory(source = tempFile, destination = finalFile)
                    if (!finalFile.exists() || !finalFile.isFile || finalFile.length() != copied.totalBytes) {
                        throw IOException("Post-rename verification failed for '${finalFile.name}'")
                    }
                    renamedFinalFile = finalFile
                    syncDirectoryBestEffort(canonicalDir)

                    // Test hook: simulate crash AFTER atomic rename and BEFORE DataStore.edit
                    writeHooks.onAfterAtomicRenameBeforeDataStoreCommit(finalFile)

                    // Step 9: Atomic single DataStore.edit committing all 6 metadata fields
                    val metadata = TimetableImageMetadata(
                        fileName = finalFileName,
                        mimeType = detectedFormat.mimeType,
                        fileSizeBytes = copied.totalBytes,
                        sha256Hex = copied.sha256Hex,
                        updatedAtUtcMillis = nowUtcMillisProvider().coerceAtLeast(1L),
                        storageVersion = TimetableImageMetadata.CURRENT_STORAGE_VERSION
                    )
                    dataStore.edit { prefs ->
                        writeMetadata(prefs, metadata)
                    }
                    dataStoreCommitted = true

                    // Test hook: simulate crash AFTER DataStore.edit and BEFORE old-file sweep
                    writeHooks.onAfterDataStoreCommitBeforeSweep(finalFile)

                    // Step 10: Sweep previous file & any orphan files ONLY after DataStore commit succeeded
                    runCatchingNonCancellable {
                        sweepUnreferencedFilesLocked(activeFileName = metadata.fileName)
                    }

                    TimetableImageSaveResult.Success(file = finalFile, metadata = metadata)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (sec: InvalidTimetablePathException) {
                    TimetableImageSaveResult.Failure(
                        errorCode = TimetableImageErrorCode.INVALID_STORAGE_PATH,
                        message = sec.message ?: "Invalid timetable image storage path",
                        cause = sec
                    )
                } catch (io: IOException) {
                    TimetableImageSaveResult.Failure(
                        errorCode = TimetableImageErrorCode.STORAGE_IO_ERROR,
                        message = io.message ?: "I/O error while saving timetable image",
                        cause = io
                    )
                } finally {
                    // Always remove temp file if still present
                    deleteFileQuietly(tempFile)
                    // If DataStore commit did NOT succeed, remove the uncommitted renamed file
                    // while leaving any previous active image file completely untouched.
                    if (!dataStoreCommitted) {
                        renamedFinalFile?.let { uncommittedFile ->
                            if (uncommittedFile.name != previousValidFileName) {
                                deleteFileQuietly(uncommittedFile)
                            }
                        }
                    }
                }
            }
        }

    /**
     * Atomically clears timetable image metadata in DataStore first, then sweeps all unreferenced
     * files in `timetable_images/`.
     */
    override suspend fun removeTimetableImage(): TimetableImageRemoveResult = imageMutex.withLock {
        withContext(ioDispatcher) {
            try {
                val currentPrefs = dataStore.data.first()
                val decoded = decodeMetadataStrict(currentPrefs)
                if (decoded is DecodedMetadata.Empty) {
                    sweepUnreferencedFilesLocked(activeFileName = null)
                    return@withContext TimetableImageRemoveResult.AlreadyEmpty
                }

                val removedFileName = (decoded as? DecodedMetadata.Valid)?.metadata?.fileName

                // Clear DataStore metadata FIRST so any crash before physical deletion still leaves
                // state consistent (NoImage) and the file is swept on next startup.
                dataStore.edit { prefs ->
                    clearMetadataKeys(prefs)
                }

                writeHooks.onAfterMetadataRemoveBeforeFileDelete(removedFileName)

                val sweepReport = sweepUnreferencedFilesLocked(activeFileName = null)
                TimetableImageRemoveResult.Removed(deletedFileCount = sweepReport.totalDeletedFiles)
            } catch (ce: CancellationException) {
                throw ce
            } catch (io: IOException) {
                TimetableImageRemoveResult.Failure(
                    message = io.message ?: "I/O error while removing timetable image",
                    cause = io
                )
            }
        }
    }

    /**
     * Sweeps orphan `.tmp` files and unreferenced image files inside `timetable_images/` under
     * [imageMutex], strictly preserving [activeFileName] when valid.
     */
    override suspend fun sweepUnreferencedFiles(activeFileName: String?): TimetableImageSweepReport =
        imageMutex.withLock {
            withContext(ioDispatcher) {
                sweepUnreferencedFilesLocked(activeFileName)
            }
        }

    /**
     * Safely resolves [fileName] strictly inside `timetable_images/`, rejecting any path traversal,
     * absolute external path, invalid naming pattern, or symlink escape.
     *
     * @throws InvalidTimetablePathException if [fileName] violates security rules or escapes [storageDir].
     */
    fun resolveSafeTimetableFile(fileName: String): File {
        if (!isValidTimetableFileName(fileName)) {
            throw InvalidTimetablePathException(
                "Timetable image filename '$fileName' violates strict pattern '${TimetableImageMetadata.VALID_FILE_NAME_REGEX.pattern}'"
            )
        }
        val canonicalDir = ensureStorageDirCanonical()
        return resolveSafeFileInsideCanonicalDir(canonicalDir, fileName)
    }

    private fun sweepUnreferencedFilesLocked(activeFileName: String?): TimetableImageSweepReport {
        val validActiveFileName = activeFileName?.takeIf { isValidTimetableFileName(it) }
        if (!storageDir.exists() || !storageDir.isDirectory) {
            return TimetableImageSweepReport(
                deletedTempFiles = 0,
                deletedOrphanImageFiles = 0,
                preservedActiveFileName = validActiveFileName
            )
        }
        val canonicalDir = storageDir.canonicalFile
        val children = storageDir.listFiles() ?: return TimetableImageSweepReport(
            deletedTempFiles = 0,
            deletedOrphanImageFiles = 0,
            preservedActiveFileName = validActiveFileName
        )

        var deletedTempCount = 0
        var deletedOrphanCount = 0

        for (child in children) {
            if (child.name == validActiveFileName && !isSymbolicLink(child)) {
                val canonicalChild = runCatching { child.canonicalFile }.getOrNull()
                if (canonicalChild != null && isStrictlyInsideCanonicalDir(canonicalDir, canonicalChild)) {
                    continue
                }
            }

            // Never recurse into subdirectories; handle symlinks without following targets
            if (isSymbolicLink(child)) {
                if (deleteEntryWithoutFollowingSymlink(child)) {
                    if (child.name.endsWith(TEMP_FILE_SUFFIX)) {
                        deletedTempCount++
                    } else {
                        deletedOrphanCount++
                    }
                }
                continue
            }

            if (child.isDirectory) {
                continue
            }

            val canonicalChild = runCatching { child.canonicalFile }.getOrNull() ?: continue
            if (!isStrictlyInsideCanonicalDir(canonicalDir, canonicalChild)) {
                continue
            }

            if (child.delete()) {
                if (child.name.endsWith(TEMP_FILE_SUFFIX)) {
                    deletedTempCount++
                } else {
                    deletedOrphanCount++
                }
            }
        }

        return TimetableImageSweepReport(
            deletedTempFiles = deletedTempCount,
            deletedOrphanImageFiles = deletedOrphanCount,
            preservedActiveFileName = validActiveFileName
        )
    }

    private fun sweepOnlyTempFilesLocked(): Int {
        if (!storageDir.exists() || !storageDir.isDirectory) return 0
        val canonicalDir = storageDir.canonicalFile
        val children = storageDir.listFiles() ?: return 0
        var deleted = 0
        for (child in children) {
            if (!child.name.endsWith(TEMP_FILE_SUFFIX)) continue
            if (isSymbolicLink(child)) {
                if (deleteEntryWithoutFollowingSymlink(child)) deleted++
                continue
            }
            if (child.isDirectory) continue
            val canonicalChild = runCatching { child.canonicalFile }.getOrNull() ?: continue
            if (isStrictlyInsideCanonicalDir(canonicalDir, canonicalChild) && child.delete()) {
                deleted++
            }
        }
        return deleted
    }

    private fun evaluatePreferencesToState(prefs: Preferences): TimetableImageState {
        return when (val decoded = decodeMetadataStrict(prefs)) {
            is DecodedMetadata.Empty -> TimetableImageState.NoImage
            is DecodedMetadata.Invalid -> TimetableImageState.InvalidMetadata(decoded.reason)
            is DecodedMetadata.Valid -> verifyPersistedFileForMetadata(decoded.metadata)
        }
    }

    private fun verifyPersistedFileForMetadata(metadata: TimetableImageMetadata): TimetableImageState {
        val file = try {
            resolveSafeTimetableFile(metadata.fileName)
        } catch (sec: InvalidTimetablePathException) {
            return TimetableImageState.InvalidMetadata(
                sec.message ?: "Stored timetable image filename failed path containment check"
            )
        } catch (io: IOException) {
            return TimetableImageState.StorageFailure(
                message = io.message ?: "Unable to inspect timetable image storage directory",
                cause = io
            )
        }

        if (!file.exists()) {
            return TimetableImageState.MissingFile(metadata)
        }
        if (!file.isFile) {
            return TimetableImageState.CorruptFile(
                metadata = metadata,
                reason = TimetableImageCorruptionReason.UNREADABLE_FILE
            )
        }

        val actualLength = file.length()
        if (actualLength != metadata.fileSizeBytes || actualLength <= 0L) {
            return TimetableImageState.CorruptFile(
                metadata = metadata,
                reason = TimetableImageCorruptionReason.SIZE_MISMATCH
            )
        }

        val digestCheck = try {
            computeFileHashAndHeaderBounded(file, TimetableImageMetadata.MAX_IMAGE_SIZE_BYTES)
        } catch (io: IOException) {
            return TimetableImageState.CorruptFile(
                metadata = metadata,
                reason = TimetableImageCorruptionReason.UNREADABLE_FILE
            )
        }

        val detectedFormat = detectImageFormatFromMagicBytes(
            header = digestCheck.headerBytes,
            headerLength = digestCheck.headerLength
        )
        if (detectedFormat == null || detectedFormat.mimeType != metadata.mimeType) {
            return TimetableImageState.CorruptFile(
                metadata = metadata,
                reason = TimetableImageCorruptionReason.INVALID_IMAGE_HEADER_OR_DECODE
            )
        }

        if (digestCheck.sha256Hex != metadata.sha256Hex) {
            return TimetableImageState.CorruptFile(
                metadata = metadata,
                reason = TimetableImageCorruptionReason.CHECKSUM_MISMATCH
            )
        }

        val bounds = boundsDecoder.decodeBounds(file)
            ?: return TimetableImageState.CorruptFile(
                metadata = metadata,
                reason = TimetableImageCorruptionReason.INVALID_IMAGE_HEADER_OR_DECODE
            )
        if (bounds.width <= 0 || bounds.height <= 0 ||
            bounds.width > TimetableImageMetadata.MAX_IMAGE_DIMENSION_PX ||
            bounds.height > TimetableImageMetadata.MAX_IMAGE_DIMENSION_PX
        ) {
            return TimetableImageState.CorruptFile(
                metadata = metadata,
                reason = TimetableImageCorruptionReason.INVALID_DIMENSIONS
            )
        }

        return TimetableImageState.Available(file = file, metadata = metadata)
    }

    private sealed interface DeclaredMimeCheck {
        data object Unspecified : DeclaredMimeCheck
        data class Supported(val format: TimetableImageFormat) : DeclaredMimeCheck
        data class Unsupported(val normalizedMime: String) : DeclaredMimeCheck
    }

    private fun validateDeclaredMime(rawMimeType: String?): DeclaredMimeCheck {
        val normalized = TimetableImageFormat.normalizeMimeType(rawMimeType)
            ?: return DeclaredMimeCheck.Unspecified
        if (normalized == GENERIC_BINARY_MIME) {
            return DeclaredMimeCheck.Unspecified
        }
        val supported = TimetableImageFormat.fromMimeType(normalized)
        return if (supported != null) {
            DeclaredMimeCheck.Supported(supported)
        } else {
            DeclaredMimeCheck.Unsupported(normalized)
        }
    }

    private sealed interface StreamCopyOutcome {
        class Success(
            val totalBytes: Long,
            val sha256Hex: String,
            val headerBytes: ByteArray,
            val headerLength: Int
        ) : StreamCopyOutcome

        data class Failure(
            val result: TimetableImageSaveResult.Failure
        ) : StreamCopyOutcome
    }

    private suspend fun streamCopyValidateAndSync(
        source: TimetableImageSource,
        tempFile: File
    ): StreamCopyOutcome {
        val inputStream = source.openInputStream()
            ?: return StreamCopyOutcome.Failure(
                TimetableImageSaveResult.Failure(
                    errorCode = TimetableImageErrorCode.UNREADABLE_SOURCE,
                    message = "Unable to open input stream for timetable image source"
                )
            )

        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(STREAM_BUFFER_SIZE_BYTES)
        val headerBytes = ByteArray(MAGIC_HEADER_LENGTH)
        var headerFilled = 0
        var totalBytes = 0L

        inputStream.use { input ->
            FileOutputStream(tempFile).use { fos ->
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    if (read == 0) continue

                    totalBytes += read.toLong()
                    if (totalBytes > TimetableImageMetadata.MAX_IMAGE_SIZE_BYTES) {
                        return StreamCopyOutcome.Failure(
                            TimetableImageSaveResult.Failure(
                                errorCode = TimetableImageErrorCode.FILE_TOO_LARGE,
                                message = "Timetable image exceeds maximum allowed size of ${TimetableImageMetadata.MAX_IMAGE_SIZE_BYTES} bytes"
                            )
                        )
                    }

                    if (headerFilled < MAGIC_HEADER_LENGTH) {
                        val toCopy = minOf(read, MAGIC_HEADER_LENGTH - headerFilled)
                        System.arraycopy(buffer, 0, headerBytes, headerFilled, toCopy)
                        headerFilled += toCopy
                    }

                    digest.update(buffer, 0, read)
                    fos.write(buffer, 0, read)
                }

                if (totalBytes == 0L) {
                    return StreamCopyOutcome.Failure(
                        TimetableImageSaveResult.Failure(
                            errorCode = TimetableImageErrorCode.EMPTY_FILE,
                            message = "Timetable image file is empty (0 bytes)"
                        )
                    )
                }

                // Flush & fsync before hook and before closing
                fos.flush()
                fos.fd.sync()
            }
        }

        // Test hook: simulate crash after writing .tmp file and before atomic rename
        writeHooks.onDuringTempWrite(tempFile)

        return StreamCopyOutcome.Success(
            totalBytes = totalBytes,
            sha256Hex = bytesToLowercaseHex(digest.digest()),
            headerBytes = headerBytes,
            headerLength = headerFilled
        )
    }

    private class FileDigestAndHeader(
        val sha256Hex: String,
        val headerBytes: ByteArray,
        val headerLength: Int
    )

    private fun computeFileHashAndHeaderBounded(file: File, maxBytes: Long): FileDigestAndHeader {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(STREAM_BUFFER_SIZE_BYTES)
        val headerBytes = ByteArray(MAGIC_HEADER_LENGTH)
        var headerFilled = 0
        var total = 0L

        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                total += read.toLong()
                if (total > maxBytes) {
                    throw IOException("File size exceeded maximum bound $maxBytes while hashing")
                }
                if (headerFilled < MAGIC_HEADER_LENGTH) {
                    val toCopy = minOf(read, MAGIC_HEADER_LENGTH - headerFilled)
                    System.arraycopy(buffer, 0, headerBytes, headerFilled, toCopy)
                    headerFilled += toCopy
                }
                digest.update(buffer, 0, read)
            }
        }

        return FileDigestAndHeader(
            sha256Hex = bytesToLowercaseHex(digest.digest()),
            headerBytes = headerBytes,
            headerLength = headerFilled
        )
    }

    private fun decodeMetadataStrict(prefs: Preferences): DecodedMetadata {
        val hasAnyKey = Keys.ALL_KEYS.any { key -> prefs.contains(key) }
        if (!hasAnyKey) {
            return DecodedMetadata.Empty
        }

        val fileName = prefs[Keys.FILE_NAME]
            ?: return DecodedMetadata.Invalid("Missing timetable_image_file_name key in DataStore")
        val mimeType = prefs[Keys.MIME_TYPE]
            ?: return DecodedMetadata.Invalid("Missing timetable_image_mime_type key in DataStore")
        val fileSizeBytes = prefs[Keys.FILE_SIZE_BYTES]
            ?: return DecodedMetadata.Invalid("Missing timetable_image_file_size_bytes key in DataStore")
        val sha256Hex = prefs[Keys.SHA256_HEX]
            ?: return DecodedMetadata.Invalid("Missing timetable_image_sha256_hex key in DataStore")
        val updatedAtUtcMillis = prefs[Keys.UPDATED_AT_UTC_MILLIS]
            ?: return DecodedMetadata.Invalid("Missing timetable_image_updated_at_utc_millis key in DataStore")
        val storageVersion = prefs[Keys.STORAGE_VERSION]
            ?: return DecodedMetadata.Invalid("Missing timetable_image_storage_version key in DataStore")

        if (storageVersion != TimetableImageMetadata.CURRENT_STORAGE_VERSION) {
            return DecodedMetadata.Invalid(
                "Unsupported timetable image storageVersion=$storageVersion (expected ${TimetableImageMetadata.CURRENT_STORAGE_VERSION})"
            )
        }
        if (!isValidTimetableFileName(fileName)) {
            return DecodedMetadata.Invalid("Malformed or unsafe timetable image fileName: '$fileName'")
        }
        val format = TimetableImageFormat.fromMimeType(mimeType)
            ?: return DecodedMetadata.Invalid("Unsupported stored timetable image mimeType: '$mimeType'")
        val extension = fileName.substringAfterLast('.', missingDelimiterValue = "")
        if (format.fileExtension != extension) {
            return DecodedMetadata.Invalid(
                "Stored fileName extension '.$extension' does not match stored mimeType '$mimeType'"
            )
        }
        if (fileSizeBytes !in 1L..TimetableImageMetadata.MAX_IMAGE_SIZE_BYTES) {
            return DecodedMetadata.Invalid("Stored fileSizeBytes out of bounds: $fileSizeBytes")
        }
        if (!TimetableImageMetadata.SHA256_LOWERCASE_HEX_REGEX.matches(sha256Hex)) {
            return DecodedMetadata.Invalid("Stored sha256Hex is invalid")
        }
        if (updatedAtUtcMillis <= 0L) {
            return DecodedMetadata.Invalid("Stored updatedAtUtcMillis must be positive: $updatedAtUtcMillis")
        }

        return DecodedMetadata.Valid(
            TimetableImageMetadata(
                fileName = fileName,
                mimeType = format.mimeType,
                fileSizeBytes = fileSizeBytes,
                sha256Hex = sha256Hex,
                updatedAtUtcMillis = updatedAtUtcMillis,
                storageVersion = storageVersion
            )
        )
    }

    private fun writeMetadata(prefs: MutablePreferences, metadata: TimetableImageMetadata) {
        prefs[Keys.FILE_NAME] = metadata.fileName
        prefs[Keys.MIME_TYPE] = metadata.mimeType
        prefs[Keys.FILE_SIZE_BYTES] = metadata.fileSizeBytes
        prefs[Keys.SHA256_HEX] = metadata.sha256Hex
        prefs[Keys.UPDATED_AT_UTC_MILLIS] = metadata.updatedAtUtcMillis
        prefs[Keys.STORAGE_VERSION] = metadata.storageVersion
    }

    private fun clearMetadataKeys(prefs: MutablePreferences) {
        for (key in Keys.ALL_KEYS) {
            prefs.remove(key)
        }
    }

    private fun ensureStorageDirCanonical(): File {
        if (!storageDir.exists() && !storageDir.mkdirs()) {
            throw IOException("Unable to create timetable image storage directory: ${storageDir.path}")
        }
        if (!storageDir.isDirectory) {
            throw IOException("Timetable image storage path is not a directory: ${storageDir.path}")
        }
        return storageDir.canonicalFile
    }

    private fun resolveSafeFileInsideCanonicalDir(canonicalDir: File, fileName: String): File {
        if (fileName.contains('/') || fileName.contains('\\') || fileName.contains("..") || fileName.contains('\u0000')) {
            throw InvalidTimetablePathException("Unsafe filename containing path separators or traversal: '$fileName'")
        }
        val candidate = File(canonicalDir, fileName)
        if (isSymbolicLink(candidate)) {
            throw InvalidTimetablePathException("Symbolic link is forbidden inside timetable image storage: '$fileName'")
        }
        val canonicalCandidate = try {
            candidate.canonicalFile
        } catch (io: IOException) {
            throw InvalidTimetablePathException("Unable to canonicalize path for '$fileName'", io)
        }
        if (!isStrictlyInsideCanonicalDir(canonicalDir, canonicalCandidate)) {
            throw InvalidTimetablePathException(
                "Resolved path '${canonicalCandidate.path}' escapes storage directory '${canonicalDir.path}'"
            )
        }
        return canonicalCandidate
    }

    private fun isStrictlyInsideCanonicalDir(canonicalDir: File, canonicalCandidate: File): Boolean {
        val dirPath = canonicalDir.path
        val prefix = if (dirPath.endsWith(File.separator)) dirPath else dirPath + File.separator
        return canonicalCandidate.parentFile == canonicalDir && canonicalCandidate.path.startsWith(prefix)
    }

    private fun atomicMoveWithinSameDirectory(source: File, destination: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                Files.move(
                    source.toPath(),
                    destination.toPath(),
                    StandardCopyOption.ATOMIC_MOVE
                )
                return
            } catch (_: UnsupportedOperationException) {
                // Fallback below when filesystem does not support ATOMIC_MOVE flag
            } catch (_: IOException) {
                // Fallback to renameTo if ATOMIC_MOVE fails on a virtual/FUSE FS
            }
        }
        if (!source.renameTo(destination)) {
            throw IOException("Failed to atomically move '${source.name}' to '${destination.name}'")
        }
    }

    private fun syncDirectoryBestEffort(dir: File): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return false
        }
        return runCatching {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { channel ->
                channel.force(true)
            }
            true
        }.getOrDefault(false)
    }

    private fun isSymbolicLink(file: File): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return runCatching { Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)
        }
        val canonicalParent = file.parentFile?.let { runCatching { it.canonicalFile }.getOrNull() } ?: return false
        val fileInCanonicalParent = File(canonicalParent, file.name)
        return runCatching {
            fileInCanonicalParent.canonicalFile != fileInCanonicalParent.absoluteFile
        }.getOrDefault(false)
    }

    private fun deleteEntryWithoutFollowingSymlink(file: File): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return runCatching { Files.deleteIfExists(file.toPath()) }.getOrDefault(false)
        }
        return runCatching { file.delete() }.getOrDefault(false)
    }

    private fun deleteFileQuietly(file: File) {
        runCatching {
            if (file.exists() || isSymbolicLink(file)) {
                deleteEntryWithoutFollowingSymlink(file)
            }
        }
    }

    private inline fun runCatchingNonCancellable(block: () -> Unit) {
        try {
            block()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Best-effort post-commit or startup housekeeping; never fails already-committed state.
        }
    }

    private fun generateCanonicalFileName(format: TimetableImageFormat): String =
        "$FILE_NAME_PREFIX${randomHex32()}.${format.fileExtension}"

    private fun generateTempFileName(): String =
        "$TEMP_FILE_PREFIX${randomHex32()}$TEMP_FILE_SUFFIX"

    private fun randomHex32(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return bytesToLowercaseHex(bytes)
    }

    companion object {
        const val DATASTORE_NAME: String = "hadafmand_timetable_image_preferences"
        const val TIMETABLE_IMAGES_DIR_NAME: String = "timetable_images"

        private const val FILE_NAME_PREFIX: String = "timetable_"
        private const val TEMP_FILE_PREFIX: String = "timetable_tmp_"
        private const val TEMP_FILE_SUFFIX: String = ".tmp"
        private const val GENERIC_BINARY_MIME: String = "application/octet-stream"
        private const val STREAM_BUFFER_SIZE_BYTES: Int = 8 * 1024
        private const val MAGIC_HEADER_LENGTH: Int = 12

        fun createCorruptionHandler(): ReplaceFileCorruptionHandler<Preferences> =
            ReplaceFileCorruptionHandler { emptyPreferences() }

        fun isValidTimetableFileName(fileName: String): Boolean =
            TimetableImageMetadata.VALID_FILE_NAME_REGEX.matches(fileName)

        /**
         * Identifies image format strictly from real binary Magic Bytes:
         * - JPEG: `FF D8 FF`
         * - PNG: `89 50 4E 47 0D 0A 1A 0A`
         * - WEBP: `RIFF` at bytes 0..3 AND `WEBP` at bytes 8..11
         */
        fun detectImageFormatFromMagicBytes(
            header: ByteArray,
            headerLength: Int = header.size
        ): TimetableImageFormat? {
            if (headerLength >= 3 &&
                header[0] == 0xFF.toByte() &&
                header[1] == 0xD8.toByte() &&
                header[2] == 0xFF.toByte()
            ) {
                return TimetableImageFormat.JPEG
            }
            if (headerLength >= 8 &&
                header[0] == 0x89.toByte() &&
                header[1] == 0x50.toByte() &&
                header[2] == 0x4E.toByte() &&
                header[3] == 0x47.toByte() &&
                header[4] == 0x0D.toByte() &&
                header[5] == 0x0A.toByte() &&
                header[6] == 0x1A.toByte() &&
                header[7] == 0x0A.toByte()
            ) {
                return TimetableImageFormat.PNG
            }
            if (headerLength >= 12 &&
                header[0] == 0x52.toByte() && // 'R'
                header[1] == 0x49.toByte() && // 'I'
                header[2] == 0x46.toByte() && // 'F'
                header[3] == 0x46.toByte() && // 'F'
                header[8] == 0x57.toByte() && // 'W'
                header[9] == 0x45.toByte() && // 'E'
                header[10] == 0x42.toByte() && // 'B'
                header[11] == 0x50.toByte()    // 'P'
            ) {
                return TimetableImageFormat.WEBP
            }
            return null
        }

        internal fun bytesToLowercaseHex(bytes: ByteArray): String {
            val chars = CharArray(bytes.size * 2)
            val hex = "0123456789abcdef"
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                chars[i * 2] = hex[v ushr 4]
                chars[i * 2 + 1] = hex[v and 0x0F]
            }
            return String(chars)
        }
    }
}

/**
 * Thrown when a timetable image filename or target file violates strict filename rules or attempts
 * to escape `filesDir/timetable_images/`.
 */
class InvalidTimetablePathException(
    message: String,
    cause: Throwable? = null
) : SecurityException(message, cause)
