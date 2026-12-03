package com.hadafmand.app.domain.schedule

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Locale

/**
 * Supported canonical image formats for the student's weekly timetable reference image.
 */
enum class TimetableImageFormat(
    val mimeType: String,
    val fileExtension: String
) {
    JPEG(mimeType = "image/jpeg", fileExtension = "jpg"),
    PNG(mimeType = "image/png", fileExtension = "png"),
    WEBP(mimeType = "image/webp", fileExtension = "webp");

    companion object {
        fun fromMimeType(rawMimeType: String?): TimetableImageFormat? {
            val normalized = normalizeMimeType(rawMimeType) ?: return null
            return entries.firstOrNull { it.mimeType == normalized }
        }

        fun fromFileExtension(rawExtension: String?): TimetableImageFormat? {
            val normalized = rawExtension?.trim()?.lowercase(Locale.ROOT) ?: return null
            return entries.firstOrNull { it.fileExtension == normalized }
        }

        fun normalizeMimeType(rawMimeType: String?): String? =
            rawMimeType
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase(Locale.ROOT)
                ?.takeIf { it.isNotEmpty() }
    }
}

/**
 * Pure, Android-independent contract providing a timetable image byte stream and optional
 * declared MIME type.
 *
 * UI/Android adapters (introduced in a later step) can wrap `ContentResolver` + `Uri` behind this
 * interface without coupling the domain layer to `Context`, `Activity`, `ContentResolver`, or Compose.
 */
interface TimetableImageSource {
    val declaredMimeType: String?

    @Throws(IOException::class)
    fun openInputStream(): InputStream?

    companion object {
        fun fromStream(
            declaredMimeType: String? = null,
            openStream: () -> InputStream?
        ): TimetableImageSource = object : TimetableImageSource {
            override val declaredMimeType: String? = declaredMimeType

            @Throws(IOException::class)
            override fun openInputStream(): InputStream? = openStream()
        }

        fun fromBytes(
            bytes: ByteArray,
            declaredMimeType: String? = null
        ): TimetableImageSource {
            val snapshot = bytes.copyOf()
            return fromStream(declaredMimeType = declaredMimeType) {
                ByteArrayInputStream(snapshot)
            }
        }
    }
}

/**
 * Immutable persisted metadata describing the active weekly timetable reference image.
 *
 * Only the validated simple [fileName] (never an absolute filesystem path) is persisted in DataStore.
 */
data class TimetableImageMetadata(
    val fileName: String,
    val mimeType: String,
    val fileSizeBytes: Long,
    val sha256Hex: String,
    val updatedAtUtcMillis: Long,
    val storageVersion: Int = CURRENT_STORAGE_VERSION
) {
    init {
        require(VALID_FILE_NAME_REGEX.matches(fileName)) {
            "Invalid timetable image fileName: '$fileName'"
        }
        val formatFromMime = TimetableImageFormat.fromMimeType(mimeType)
        require(formatFromMime != null) {
            "Unsupported timetable image mimeType: '$mimeType'"
        }
        val extension = fileName.substringAfterLast('.', missingDelimiterValue = "")
        require(formatFromMime.fileExtension == extension) {
            "Timetable image extension '$extension' does not match mimeType '$mimeType'"
        }
        require(fileSizeBytes in 1L..MAX_IMAGE_SIZE_BYTES) {
            "Timetable image fileSizeBytes $fileSizeBytes must be in 1..$MAX_IMAGE_SIZE_BYTES"
        }
        require(SHA256_LOWERCASE_HEX_REGEX.matches(sha256Hex)) {
            "Invalid SHA-256 hex digest format"
        }
        require(updatedAtUtcMillis > 0L) {
            "updatedAtUtcMillis must be positive, got $updatedAtUtcMillis"
        }
        require(storageVersion >= 1) {
            "storageVersion must be >= 1, got $storageVersion"
        }
    }

    val format: TimetableImageFormat
        get() = TimetableImageFormat.fromMimeType(mimeType)
            ?: throw IllegalStateException("Unexpected unsupported mimeType: $mimeType")

    companion object {
        const val CURRENT_STORAGE_VERSION: Int = 1
        const val MAX_IMAGE_SIZE_BYTES: Long = 10L * 1024L * 1024L
        const val MAX_IMAGE_DIMENSION_PX: Int = 12_000

        val VALID_FILE_NAME_REGEX: Regex = Regex("^timetable_[a-f0-9]{32}\\.(jpg|png|webp)$")
        val SHA256_LOWERCASE_HEX_REGEX: Regex = Regex("^[a-f0-9]{64}$")
    }
}

/**
 * Specific cause when a persisted timetable image file exists on disk but fails integrity checks.
 */
enum class TimetableImageCorruptionReason {
    SIZE_MISMATCH,
    CHECKSUM_MISMATCH,
    INVALID_IMAGE_HEADER_OR_DECODE,
    INVALID_DIMENSIONS,
    UNREADABLE_FILE
}

/**
 * Explicit domain state of the student's stored weekly timetable reference image.
 */
sealed interface TimetableImageState {
    data object NoImage : TimetableImageState

    data class Available(
        val file: File,
        val metadata: TimetableImageMetadata
    ) : TimetableImageState

    data class MissingFile(
        val metadata: TimetableImageMetadata
    ) : TimetableImageState

    data class CorruptFile(
        val metadata: TimetableImageMetadata,
        val reason: TimetableImageCorruptionReason
    ) : TimetableImageState

    data class InvalidMetadata(
        val reason: String
    ) : TimetableImageState

    data class StorageFailure(
        val message: String,
        val cause: Throwable? = null
    ) : TimetableImageState
}

/**
 * Machine-readable domain failure codes for timetable image save/replace operations.
 */
enum class TimetableImageErrorCode {
    UNREADABLE_SOURCE,
    EMPTY_FILE,
    FILE_TOO_LARGE,
    UNSUPPORTED_MIME_TYPE,
    INVALID_MAGIC_BYTES,
    MIME_CONTENT_MISMATCH,
    INVALID_OR_CORRUPT_IMAGE,
    DIMENSIONS_TOO_LARGE,
    INVALID_STORAGE_PATH,
    STORAGE_IO_ERROR
}

/**
 * Explicit result of saving or replacing the timetable reference image.
 */
sealed interface TimetableImageSaveResult {
    data class Success(
        val file: File,
        val metadata: TimetableImageMetadata
    ) : TimetableImageSaveResult

    data class Failure(
        val errorCode: TimetableImageErrorCode,
        val message: String,
        val cause: Throwable? = null
    ) : TimetableImageSaveResult
}

/**
 * Explicit result of removing the timetable reference image and clearing its metadata.
 */
sealed interface TimetableImageRemoveResult {
    data class Removed(
        val deletedFileCount: Int
    ) : TimetableImageRemoveResult

    data object AlreadyEmpty : TimetableImageRemoveResult

    data class Failure(
        val message: String,
        val cause: Throwable? = null
    ) : TimetableImageRemoveResult
}

/**
 * Summary returned by the orphan-file sweeper for observability and testing.
 */
data class TimetableImageSweepReport(
    val deletedTempFiles: Int,
    val deletedOrphanImageFiles: Int,
    val preservedActiveFileName: String?
) {
    val totalDeletedFiles: Int
        get() = deletedTempFiles + deletedOrphanImageFiles
}

/**
 * Pure domain storage port implemented by [com.hadafmand.app.core.storage.TimetableImageStore].
 */
interface TimetableImageStorage {
    fun observeTimetableImageState(): Flow<TimetableImageState>

    suspend fun loadTimetableImageState(): TimetableImageState

    suspend fun saveTimetableImage(source: TimetableImageSource): TimetableImageSaveResult

    suspend fun removeTimetableImage(): TimetableImageRemoveResult

    suspend fun sweepUnreferencedFiles(activeFileName: String?): TimetableImageSweepReport
}

/**
 * Domain UseCase coordinating secure saving, replacement, state inspection, and removal of the
 * student's private weekly timetable reference image.
 *
 * Completely independent of Android `Context`, `Activity`, `ContentResolver`, `Uri`, and Compose.
 * Never swallows [CancellationException].
 */
class ManageTimetableImageUseCase(
    private val storage: TimetableImageStorage
) {

    fun observeTimetableImageState(): Flow<TimetableImageState> =
        storage.observeTimetableImageState()

    /**
     * Loads and verifies the current timetable image state while executing startup orphan cleanup.
     */
    suspend fun loadTimetableImageState(): TimetableImageState {
        return try {
            storage.loadTimetableImageState()
        } catch (ce: CancellationException) {
            throw ce
        } catch (io: IOException) {
            TimetableImageState.StorageFailure(
                message = io.message ?: "Failed to read timetable image state",
                cause = io
            )
        }
    }

    /**
     * Validates and atomically saves (or replaces) the timetable reference image from [source].
     */
    suspend fun saveTimetableImage(source: TimetableImageSource): TimetableImageSaveResult {
        return try {
            storage.saveTimetableImage(source)
        } catch (ce: CancellationException) {
            throw ce
        } catch (io: IOException) {
            TimetableImageSaveResult.Failure(
                errorCode = TimetableImageErrorCode.STORAGE_IO_ERROR,
                message = io.message ?: "I/O failure while saving timetable image",
                cause = io
            )
        }
    }

    /**
     * Removes the stored timetable image metadata and cleans up its backing file(s).
     */
    suspend fun removeTimetableImage(): TimetableImageRemoveResult {
        return try {
            storage.removeTimetableImage()
        } catch (ce: CancellationException) {
            throw ce
        } catch (io: IOException) {
            TimetableImageRemoveResult.Failure(
                message = io.message ?: "I/O failure while removing timetable image",
                cause = io
            )
        }
    }
}
