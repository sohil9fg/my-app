package com.hadafmand.app.schedule

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.core.storage.AndroidBitmapBoundsDecoder
import com.hadafmand.app.core.storage.DecodedImageBounds
import com.hadafmand.app.core.storage.InvalidTimetablePathException
import com.hadafmand.app.core.storage.TimetableImageBoundsDecoder
import com.hadafmand.app.core.storage.TimetableImageStore
import com.hadafmand.app.core.storage.TimetableImageWriteHooks
import com.hadafmand.app.domain.schedule.ManageTimetableImageUseCase
import com.hadafmand.app.domain.schedule.TimetableImageCorruptionReason
import com.hadafmand.app.domain.schedule.TimetableImageErrorCode
import com.hadafmand.app.domain.schedule.TimetableImageFormat
import com.hadafmand.app.domain.schedule.TimetableImageMetadata
import com.hadafmand.app.domain.schedule.TimetableImageRemoveResult
import com.hadafmand.app.domain.schedule.TimetableImageSaveResult
import com.hadafmand.app.domain.schedule.TimetableImageSource
import com.hadafmand.app.domain.schedule.TimetableImageState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32
import java.util.zip.Deflater

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TimetableImageStoreTest {

    private lateinit var context: Context
    private lateinit var testRootDir: File
    private lateinit var storageDir: File
    private lateinit var dataStoreFile: File
    private val activeScopes = mutableListOf<CoroutineScope>()
    private val clockMillis = AtomicLong(1_735_000_000_000L)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val uniqueId = UUID.randomUUID().toString()
        testRootDir = File(context.filesDir, "test_timetable_sandbox_$uniqueId").apply {
            mkdirs()
        }
        storageDir = File(testRootDir, TimetableImageStore.TIMETABLE_IMAGES_DIR_NAME)
        dataStoreFile = File(testRootDir, "ds_$uniqueId.preferences_pb")
    }

    @After
    fun tearDown() {
        activeScopes.forEach { it.cancel() }
        activeScopes.clear()
        testRootDir.deleteRecursively()
    }

    private fun createIsolatedDataStore(file: File = dataStoreFile): DataStore<Preferences> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        activeScopes.add(scope)
        return PreferenceDataStoreFactory.create(
            corruptionHandler = TimetableImageStore.createCorruptionHandler(),
            scope = scope,
            produceFile = { file }
        )
    }

    private fun createStore(
        dataStore: DataStore<Preferences> = createIsolatedDataStore(),
        dir: File = storageDir,
        boundsDecoder: TimetableImageBoundsDecoder = AndroidBitmapBoundsDecoder,
        writeHooks: TimetableImageWriteHooks = TimetableImageWriteHooks.NoOp
    ): TimetableImageStore = TimetableImageStore(
        storageDir = dir,
        dataStore = dataStore,
        nowUtcMillisProvider = { clockMillis.addAndGet(1_000L) },
        ioDispatcher = Dispatchers.IO,
        boundsDecoder = boundsDecoder,
        writeHooks = writeHooks
    )

    // -------------------------------------------------------------------------
    // 1, 2, 3: Save valid PNG, JPEG, WEBP
    // -------------------------------------------------------------------------

    @Test
    fun scenario01_saveValidPng_persistsInIsolatedDirWithCanonicalNameAndEmitsAvailable() = runBlocking {
        val store = createStore()
        val useCase = ManageTimetableImageUseCase(store)
        val pngBytes = createRealImageBytes(TimetableImageFormat.PNG, width = 32, height = 24, color = Color.BLUE)

        assertEquals(TimetableImageState.NoImage, useCase.loadTimetableImageState())

        val result = useCase.saveTimetableImage(
            TimetableImageSource.fromBytes(pngBytes, declaredMimeType = "image/png")
        )

        assertTrue("Expected Success, got $result", result is TimetableImageSaveResult.Success)
        val success = result as TimetableImageSaveResult.Success
        assertTrue(TimetableImageMetadata.VALID_FILE_NAME_REGEX.matches(success.metadata.fileName))
        assertTrue(success.metadata.fileName.endsWith(".png"))
        assertEquals("image/png", success.metadata.mimeType)
        assertEquals(TimetableImageMetadata.CURRENT_STORAGE_VERSION, success.metadata.storageVersion)
        assertEquals(storageDir.canonicalFile, success.file.parentFile?.canonicalFile)
        assertFalse(success.file.absolutePath.contains("attachments"))
        assertTrue(success.file.exists())

        val loaded = useCase.loadTimetableImageState()
        assertTrue("Expected Available, got $loaded", loaded is TimetableImageState.Available)
        assertEquals(success.metadata, (loaded as TimetableImageState.Available).metadata)

        val observed = useCase.observeTimetableImageState().first()
        assertTrue("Expected observed Available, got $observed", observed is TimetableImageState.Available)
        assertEquals(success.metadata, (observed as TimetableImageState.Available).metadata)
    }

    @Test
    fun scenario02_saveValidJpeg_acceptsExplicitNullAndOctetStreamDeclaredMime() = runBlocking {
        val store = createStore()
        val jpegBytes = createRealImageBytes(TimetableImageFormat.JPEG, width = 40, height = 20, color = Color.RED)

        val explicitResult = store.saveTimetableImage(
            TimetableImageSource.fromBytes(jpegBytes, declaredMimeType = "image/jpeg; charset=binary")
        )
        assertTrue("Expected Success for explicit JPEG, got $explicitResult", explicitResult is TimetableImageSaveResult.Success)
        val explicitMeta = (explicitResult as TimetableImageSaveResult.Success).metadata
        assertEquals("image/jpeg", explicitMeta.mimeType)
        assertTrue(explicitMeta.fileName.endsWith(".jpg"))

        val nullMimeResult = store.saveTimetableImage(
            TimetableImageSource.fromBytes(jpegBytes, declaredMimeType = null)
        )
        assertTrue("Expected Success for null MIME, got $nullMimeResult", nullMimeResult is TimetableImageSaveResult.Success)
        assertEquals("image/jpeg", (nullMimeResult as TimetableImageSaveResult.Success).metadata.mimeType)

        val octetStreamResult = store.saveTimetableImage(
            TimetableImageSource.fromBytes(jpegBytes, declaredMimeType = "application/octet-stream")
        )
        assertTrue("Expected Success for octet-stream MIME, got $octetStreamResult", octetStreamResult is TimetableImageSaveResult.Success)
        val finalSuccess = octetStreamResult as TimetableImageSaveResult.Success
        assertEquals("image/jpeg", finalSuccess.metadata.mimeType)
        assertTrue(finalSuccess.metadata.fileName.endsWith(".jpg"))
        assertEquals(1, storageDir.listFiles()?.size)
    }

    @Test
    fun scenario03_saveValidWebp_persistsWebpWithRealMagicBytesAndBounds() = runBlocking {
        val store = createStore()
        val webpBytes = createRealImageBytes(TimetableImageFormat.WEBP, width = 28, height = 28, color = Color.GREEN)

        assertEquals(
            TimetableImageFormat.WEBP,
            TimetableImageStore.detectImageFormatFromMagicBytes(webpBytes, minOf(12, webpBytes.size))
        )

        val result = store.saveTimetableImage(
            TimetableImageSource.fromBytes(webpBytes, declaredMimeType = "image/webp")
        )
        assertTrue("Expected Success for WEBP, got $result", result is TimetableImageSaveResult.Success)
        val success = result as TimetableImageSaveResult.Success
        assertEquals("image/webp", success.metadata.mimeType)
        assertTrue(success.metadata.fileName.endsWith(".webp"))
        assertTrue(TimetableImageMetadata.VALID_FILE_NAME_REGEX.matches(success.metadata.fileName))

        val state = store.loadTimetableImageState()
        assertTrue(state is TimetableImageState.Available)
        assertEquals(success.metadata, (state as TimetableImageState.Available).metadata)
    }

    // -------------------------------------------------------------------------
    // 4 & 5: Exact SHA-256 and exact fileSizeBytes verification
    // -------------------------------------------------------------------------

    @Test
    fun scenario04_05_sha256AndFileSizeBytesMatchPersistedFileExactly() = runBlocking {
        val store = createStore()
        val pngBytes = createRealImageBytes(TimetableImageFormat.PNG, width = 64, height = 48, color = Color.MAGENTA)
        val expectedSha256 = sha256Hex(pngBytes)
        val expectedSize = pngBytes.size.toLong()

        val result = store.saveTimetableImage(
            TimetableImageSource.fromBytes(pngBytes, declaredMimeType = "image/png")
        ) as TimetableImageSaveResult.Success

        assertEquals(expectedSha256, result.metadata.sha256Hex)
        assertEquals(expectedSize, result.metadata.fileSizeBytes)
        assertEquals(expectedSize, result.file.length())
        assertEquals(expectedSha256, sha256Hex(result.file.readBytes()))
    }

    // -------------------------------------------------------------------------
    // 6 & 7: Reject 0-byte file and > 10 MiB streaming file
    // -------------------------------------------------------------------------

    @Test
    fun scenario06_rejectEmptyFileAndLeaveNoTempArtifacts() = runBlocking {
        val store = createStore()

        val result = store.saveTimetableImage(
            TimetableImageSource.fromBytes(ByteArray(0), declaredMimeType = "image/png")
        )

        assertTrue("Expected Failure, got $result", result is TimetableImageSaveResult.Failure)
        assertEquals(
            TimetableImageErrorCode.EMPTY_FILE,
            (result as TimetableImageSaveResult.Failure).errorCode
        )
        assertEquals(0, storageDir.listFiles()?.size ?: 0)
        assertEquals(TimetableImageState.NoImage, store.loadTimetableImageState())
    }

    @Test
    fun scenario07_rejectFileLargerThan10MiBStreamingWithoutAllocatingFullBufferAndPreservePrevious() = runBlocking {
        val store = createStore()
        val existingPng = createRealImageBytes(TimetableImageFormat.PNG, width = 20, height = 20, color = Color.CYAN)
        val initial = store.saveTimetableImage(
            TimetableImageSource.fromBytes(existingPng, declaredMimeType = "image/png")
        ) as TimetableImageSaveResult.Success

        val oversizedBytes = TimetableImageMetadata.MAX_IMAGE_SIZE_BYTES + 1L
        val pngPrefix = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val streamingSource = TimetableImageSource.fromStream(declaredMimeType = "image/png") {
            SyntheticPrefixStream(prefix = pngPrefix, totalLength = oversizedBytes)
        }

        val result = store.saveTimetableImage(streamingSource)
        assertTrue("Expected Failure, got $result", result is TimetableImageSaveResult.Failure)
        assertEquals(
            TimetableImageErrorCode.FILE_TOO_LARGE,
            (result as TimetableImageSaveResult.Failure).errorCode
        )

        val remainingFiles = storageDir.listFiles()?.map { it.name } ?: emptyList()
        assertEquals(listOf(initial.metadata.fileName), remainingFiles)

        val state = store.loadTimetableImageState()
        assertTrue(state is TimetableImageState.Available)
        assertEquals(initial.metadata, (state as TimetableImageState.Available).metadata)
    }

    // -------------------------------------------------------------------------
    // 8, 9, 10: Reject disguised text, invalid magic bytes, unsupported & mismatched MIME
    // -------------------------------------------------------------------------

    @Test
    fun scenario08_rejectPlainTextDisguisedAsJpeg() = runBlocking {
        val store = createStore()
        val fakeJpegBytes = "This is plain text pretending to be timetable.jpg".toByteArray(Charsets.UTF_8)

        val result = store.saveTimetableImage(
            TimetableImageSource.fromBytes(fakeJpegBytes, declaredMimeType = "image/jpeg")
        )

        assertTrue("Expected Failure, got $result", result is TimetableImageSaveResult.Failure)
        assertEquals(
            TimetableImageErrorCode.INVALID_MAGIC_BYTES,
            (result as TimetableImageSaveResult.Failure).errorCode
        )
        assertEquals(0, storageDir.listFiles()?.size ?: 0)
    }

    @Test
    fun scenario09_rejectInvalidRandomAndTruncatedMagicBytes() = runBlocking {
        val store = createStore()
        val payloads = listOf(
            "GIF89a\u0001\u0000\u0001\u0000\u0000\u0000\u0000;".toByteArray(Charsets.ISO_8859_1),
            "%PDF-1.7\n1 0 obj\n".toByteArray(Charsets.US_ASCII),
            "RIFF\u0020\u0000\u0000\u0000WAVEfmt ".toByteArray(Charsets.ISO_8859_1),
            byteArrayOf(0xFF.toByte(), 0xD8.toByte()), // truncated JPEG header (only 2 bytes)
            byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B, 0x0C)
        )

        for (payload in payloads) {
            val result = store.saveTimetableImage(
                TimetableImageSource.fromBytes(payload, declaredMimeType = null)
            )
            assertTrue("Expected Failure for payload, got $result", result is TimetableImageSaveResult.Failure)
            assertEquals(
                TimetableImageErrorCode.INVALID_MAGIC_BYTES,
                (result as TimetableImageSaveResult.Failure).errorCode
            )
        }
        assertEquals(0, storageDir.listFiles()?.size ?: 0)
    }

    @Test
    fun scenario10_rejectUnsupportedMimeAndMimeContentMismatch() = runBlocking {
        val store = createStore()
        val pngBytes = createRealImageBytes(TimetableImageFormat.PNG, width = 16, height = 16, color = Color.BLACK)
        val jpegBytes = createRealImageBytes(TimetableImageFormat.JPEG, width = 16, height = 16, color = Color.WHITE)

        val unsupportedGif = store.saveTimetableImage(
            TimetableImageSource.fromBytes(pngBytes, declaredMimeType = "image/gif")
        )
        assertEquals(
            TimetableImageErrorCode.UNSUPPORTED_MIME_TYPE,
            (unsupportedGif as TimetableImageSaveResult.Failure).errorCode
        )

        val unsupportedSvg = store.saveTimetableImage(
            TimetableImageSource.fromBytes(pngBytes, declaredMimeType = "image/svg+xml")
        )
        assertEquals(
            TimetableImageErrorCode.UNSUPPORTED_MIME_TYPE,
            (unsupportedSvg as TimetableImageSaveResult.Failure).errorCode
        )

        val pngClaimingJpeg = store.saveTimetableImage(
            TimetableImageSource.fromBytes(pngBytes, declaredMimeType = "image/jpeg")
        )
        assertEquals(
            TimetableImageErrorCode.MIME_CONTENT_MISMATCH,
            (pngClaimingJpeg as TimetableImageSaveResult.Failure).errorCode
        )

        val jpegClaimingPng = store.saveTimetableImage(
            TimetableImageSource.fromBytes(jpegBytes, declaredMimeType = "image/png")
        )
        assertEquals(
            TimetableImageErrorCode.MIME_CONTENT_MISMATCH,
            (jpegClaimingPng as TimetableImageSaveResult.Failure).errorCode
        )

        val pngClaimingWebp = store.saveTimetableImage(
            TimetableImageSource.fromBytes(pngBytes, declaredMimeType = "image/webp")
        )
        assertEquals(
            TimetableImageErrorCode.MIME_CONTENT_MISMATCH,
            (pngClaimingWebp as TimetableImageSaveResult.Failure).errorCode
        )

        assertEquals(0, storageDir.listFiles()?.size ?: 0)
    }

    // -------------------------------------------------------------------------
    // 11: Reject corrupt/undecodable image and dimensions > 12000 px
    // -------------------------------------------------------------------------

    @Test
    fun scenario11_rejectCorruptUndecodableImageAndOversizedDimensions() = runBlocking {
        val store = createStore()

        // Valid PNG magic header followed by garbage bytes -> BitmapFactory returns outWidth=-1
        val corruptPngBytes = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte(),
            0x00, 0x11, 0x22, 0x33
        )
        val corruptResult = store.saveTimetableImage(
            TimetableImageSource.fromBytes(corruptPngBytes, declaredMimeType = "image/png")
        )
        assertTrue("Expected Failure for corrupt PNG, got $corruptResult", corruptResult is TimetableImageSaveResult.Failure)
        assertEquals(
            TimetableImageErrorCode.INVALID_OR_CORRUPT_IMAGE,
            (corruptResult as TimetableImageSaveResult.Failure).errorCode
        )

        // Genuine crafted PNG binary with valid IHDR declaring 12001 x 100 px -> decoded natively via inJustDecodeBounds
        val hugeHeaderPng = buildMinimalPngWithDimensions(width = 12_001, height = 100)
        val hugeDimensionResult = store.saveTimetableImage(
            TimetableImageSource.fromBytes(hugeHeaderPng, declaredMimeType = "image/png")
        )
        assertTrue("Expected Failure for >12000px PNG, got $hugeDimensionResult", hugeDimensionResult is TimetableImageSaveResult.Failure)
        assertEquals(
            TimetableImageErrorCode.DIMENSIONS_TOO_LARGE,
            (hugeDimensionResult as TimetableImageSaveResult.Failure).errorCode
        )

        // Exact boundary check: 12000x12000 accepted vs 12000x12001 rejected
        val validPng = createRealImageBytes(TimetableImageFormat.PNG, width = 8, height = 8, color = Color.YELLOW)
        val boundaryPassStore = createStore(
            dataStore = createIsolatedDataStore(File(testRootDir, "ds_boundary_pass.preferences_pb")),
            boundsDecoder = TimetableImageBoundsDecoder { DecodedImageBounds(12_000, 12_000) }
        )
        val passResult = boundaryPassStore.saveTimetableImage(
            TimetableImageSource.fromBytes(validPng, declaredMimeType = "image/png")
        )
        assertTrue("12000x12000 should pass, got $passResult", passResult is TimetableImageSaveResult.Success)

        val boundaryFailStore = createStore(
            dataStore = createIsolatedDataStore(File(testRootDir, "ds_boundary_fail.preferences_pb")),
            boundsDecoder = TimetableImageBoundsDecoder { DecodedImageBounds(12_000, 12_001) }
        )
        val failResult = boundaryFailStore.saveTimetableImage(
            TimetableImageSource.fromBytes(validPng, declaredMimeType = "image/png")
        )
        assertEquals(
            TimetableImageErrorCode.DIMENSIONS_TOO_LARGE,
            (failResult as TimetableImageSaveResult.Failure).errorCode
        )
    }

    // -------------------------------------------------------------------------
    // 12: Replace existing image cleanly & preserve previous on DataStore commit failure
    // -------------------------------------------------------------------------

    @Test
    fun scenario12_replaceImageDeletesOldAfterCommitAndPreservesOldIfDataStoreEditFails() = runBlocking {
        val realDs = createIsolatedDataStore()
        val controllableDs = FaultInjectingDataStore(realDs)
        val store = createStore(dataStore = controllableDs)

        val firstPng = createRealImageBytes(TimetableImageFormat.PNG, width = 20, height = 20, color = Color.RED)
        val secondJpeg = createRealImageBytes(TimetableImageFormat.JPEG, width = 30, height = 30, color = Color.GREEN)
        val thirdWebp = createRealImageBytes(TimetableImageFormat.WEBP, width = 25, height = 25, color = Color.BLUE)

        val first = store.saveTimetableImage(
            TimetableImageSource.fromBytes(firstPng, "image/png")
        ) as TimetableImageSaveResult.Success

        // Successful replacement
        val second = store.saveTimetableImage(
            TimetableImageSource.fromBytes(secondJpeg, "image/jpeg")
        ) as TimetableImageSaveResult.Success

        assertNotEquals(first.metadata.fileName, second.metadata.fileName)
        assertFalse("Old file must be deleted after commit", first.file.exists())
        assertTrue("New file must exist", second.file.exists())
        assertEquals(listOf(second.metadata.fileName), storageDir.listFiles()?.map { it.name })

        // Inject IOException on next DataStore.edit while replacing with third image
        controllableDs.updateFailure = IOException("Simulated disk full during DataStore commit")
        val failedReplace = store.saveTimetableImage(
            TimetableImageSource.fromBytes(thirdWebp, "image/webp")
        )
        controllableDs.updateFailure = null

        assertTrue("Expected Failure on DataStore IOException", failedReplace is TimetableImageSaveResult.Failure)
        val failure = failedReplace as TimetableImageSaveResult.Failure
        assertEquals(TimetableImageErrorCode.STORAGE_IO_ERROR, failure.errorCode)
        assertTrue(failure.cause is IOException)

        // Previous image and metadata MUST remain 100% intact with zero leftover files
        assertTrue("Previous active file must still exist", second.file.exists())
        assertEquals(listOf(second.metadata.fileName), storageDir.listFiles()?.map { it.name })
        val state = store.loadTimetableImageState()
        assertTrue(state is TimetableImageState.Available)
        assertEquals(second.metadata, (state as TimetableImageState.Available).metadata)
    }

    // -------------------------------------------------------------------------
    // 13: Remove image cleanly
    // -------------------------------------------------------------------------

    @Test
    fun scenario13_removeImageClearsDataStoreDeletesFileAndIsIdempotent() = runBlocking {
        val store = createStore()
        val pngBytes = createRealImageBytes(TimetableImageFormat.PNG, width = 18, height = 18, color = Color.DKGRAY)
        val saved = store.saveTimetableImage(
            TimetableImageSource.fromBytes(pngBytes, "image/png")
        ) as TimetableImageSaveResult.Success

        assertTrue(saved.file.exists())

        val removeResult = store.removeTimetableImage()
        assertTrue("Expected Removed, got $removeResult", removeResult is TimetableImageRemoveResult.Removed)
        assertEquals(1, (removeResult as TimetableImageRemoveResult.Removed).deletedFileCount)
        assertFalse(saved.file.exists())
        assertEquals(0, storageDir.listFiles()?.size ?: 0)
        assertEquals(TimetableImageState.NoImage, store.loadTimetableImageState())
        assertEquals(TimetableImageState.NoImage, store.observeTimetableImageState().first())

        val secondRemove = store.removeTimetableImage()
        assertEquals(TimetableImageRemoveResult.AlreadyEmpty, secondRemove)
    }

    // -------------------------------------------------------------------------
    // 14: Detect MissingFile and CorruptFile without silently wiping metadata
    // -------------------------------------------------------------------------

    @Test
    fun scenario14_detectMissingFileAndCorruptFileWithoutSilentlyWipingMetadata() = runBlocking {
        val dataStore = createIsolatedDataStore()
        val store = createStore(dataStore = dataStore)
        val pngBytes = createRealImageBytes(TimetableImageFormat.PNG, width = 24, height = 24, color = Color.BLUE)
        val saved = store.saveTimetableImage(
            TimetableImageSource.fromBytes(pngBytes, "image/png")
        ) as TimetableImageSaveResult.Success

        // Tamper 1: flip a single byte in the middle -> same size, valid PNG header, CHECKSUM_MISMATCH
        val tamperedSameSize = saved.file.readBytes()
        tamperedSameSize[tamperedSameSize.lastIndex] = (tamperedSameSize[tamperedSameSize.lastIndex].toInt() xor 0xFF).toByte()
        saved.file.writeBytes(tamperedSameSize)

        val checksumCorruptState = store.loadTimetableImageState()
        assertTrue("Expected CorruptFile, got $checksumCorruptState", checksumCorruptState is TimetableImageState.CorruptFile)
        val corruptChecksum = checksumCorruptState as TimetableImageState.CorruptFile
        assertEquals(saved.metadata, corruptChecksum.metadata)
        assertEquals(TimetableImageCorruptionReason.CHECKSUM_MISMATCH, corruptChecksum.reason)
        // Metadata must NOT be silently wiped
        assertNotNull(dataStore.data.first()[stringPreferencesKey("timetable_image_file_name")])

        // Tamper 2: truncate file -> SIZE_MISMATCH
        saved.file.writeBytes(tamperedSameSize.copyOf(tamperedSameSize.size - 3))
        val sizeCorruptState = store.loadTimetableImageState()
        assertTrue("Expected CorruptFile(SIZE_MISMATCH), got $sizeCorruptState", sizeCorruptState is TimetableImageState.CorruptFile)
        assertEquals(
            TimetableImageCorruptionReason.SIZE_MISMATCH,
            (sizeCorruptState as TimetableImageState.CorruptFile).reason
        )

        // Manual deletion -> MissingFile (no crash, metadata preserved)
        assertTrue(saved.file.delete())
        val missingState = store.loadTimetableImageState()
        assertTrue("Expected MissingFile, got $missingState", missingState is TimetableImageState.MissingFile)
        assertEquals(saved.metadata, (missingState as TimetableImageState.MissingFile).metadata)
        assertNotNull(dataStore.data.first()[stringPreferencesKey("timetable_image_file_name")])

        // Explicit remove still cleans metadata properly even from MissingFile
        val removed = store.removeTimetableImage()
        assertTrue(removed is TimetableImageRemoveResult.Removed)
        assertEquals(TimetableImageState.NoImage, store.loadTimetableImageState())
    }

    // -------------------------------------------------------------------------
    // 15: Detect InvalidMetadata (partial/corrupted/mismatched keys)
    // -------------------------------------------------------------------------

    @Test
    fun scenario15_detectInvalidMetadataCasesNeverMasqueradeAsNoImageOrAvailable() = runBlocking {
        val dataStore = createIsolatedDataStore()
        val store = createStore(dataStore = dataStore)

        val kFileName = stringPreferencesKey("timetable_image_file_name")
        val kMime = stringPreferencesKey("timetable_image_mime_type")
        val kSize = longPreferencesKey("timetable_image_file_size_bytes")
        val kSha = stringPreferencesKey("timetable_image_sha256_hex")
        val kUpdated = longPreferencesKey("timetable_image_updated_at_utc_millis")
        val kVersion = intPreferencesKey("timetable_image_storage_version")

        val validSha = "a".repeat(64)
        val validName = "timetable_${"1".repeat(32)}.png"

        // Case A: Partial keys only
        dataStore.edit { it[kFileName] = validName }
        assertTrue(store.loadTimetableImageState() is TimetableImageState.InvalidMetadata)

        // Case B: Extension / MIME mismatch (.png with image/jpeg)
        dataStore.edit {
            it[kFileName] = validName
            it[kMime] = "image/jpeg"
            it[kSize] = 1024L
            it[kSha] = validSha
            it[kUpdated] = 1_735_000_000_000L
            it[kVersion] = 1
        }
        assertTrue(store.loadTimetableImageState() is TimetableImageState.InvalidMetadata)

        // Case C: Invalid SHA-256 format
        dataStore.edit {
            it[kMime] = "image/png"
            it[kSha] = "not-a-valid-sha"
        }
        assertTrue(store.loadTimetableImageState() is TimetableImageState.InvalidMetadata)

        // Case D: Unsupported storageVersion
        dataStore.edit {
            it[kSha] = validSha
            it[kVersion] = 99
        }
        assertTrue(store.loadTimetableImageState() is TimetableImageState.InvalidMetadata)

        // Case E: Out-of-range fileSizeBytes
        dataStore.edit {
            it[kVersion] = 1
            it[kSize] = TimetableImageMetadata.MAX_IMAGE_SIZE_BYTES + 10L
        }
        assertTrue(store.loadTimetableImageState() is TimetableImageState.InvalidMetadata)

        // Case F: Observer also reports InvalidMetadata
        assertTrue(store.observeTimetableImageState().first() is TimetableImageState.InvalidMetadata)
    }

    // -------------------------------------------------------------------------
    // 16: Path Traversal & Symlink Escape defense
    // -------------------------------------------------------------------------

    @Test
    fun scenario16_blockPathTraversalAndSymlinkEscapeWithoutTouchingExternalTarget() = runBlocking {
        val dataStore = createIsolatedDataStore()
        val store = createStore(dataStore = dataStore)

        val unsafeNames = listOf(
            "../secret.png",
            "../../etc/passwd",
            "/etc/passwd",
            "subdir/timetable_${"a".repeat(32)}.png",
            "timetable_${"A".repeat(32)}.png",
            "timetable_${"a".repeat(32)}.gif",
            "timetable_${"a".repeat(31)}.png",
            "timetable_${"a".repeat(32)}.png\u0000.jpg",
            "timetable_${"a".repeat(32)}.png\\..\\evil.png"
        )

        for (unsafe in unsafeNames) {
            try {
                store.resolveSafeTimetableFile(unsafe)
                fail("Expected InvalidTimetablePathException for '$unsafe'")
            } catch (_: InvalidTimetablePathException) {
                // expected
            }
        }

        // Poisoned DataStore with path traversal filename -> InvalidMetadata
        dataStore.edit {
            it[stringPreferencesKey("timetable_image_file_name")] = "../outside.png"
            it[stringPreferencesKey("timetable_image_mime_type")] = "image/png"
            it[longPreferencesKey("timetable_image_file_size_bytes")] = 100L
            it[stringPreferencesKey("timetable_image_sha256_hex")] = "b".repeat(64)
            it[longPreferencesKey("timetable_image_updated_at_utc_millis")] = 1_735_000_000_000L
            it[intPreferencesKey("timetable_image_storage_version")] = 1
        }
        assertTrue(store.loadTimetableImageState() is TimetableImageState.InvalidMetadata)

        // Symlink escape test (API 26+, Robolectric SDK 36)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val externalTarget = File(testRootDir, "external_secret.png").apply {
                writeBytes(createRealImageBytes(TimetableImageFormat.PNG, 12, 12, Color.RED))
            }
            storageDir.mkdirs()
            val symlinkName = "timetable_${"c".repeat(32)}.png"
            val symlinkFile = File(storageDir, symlinkName)
            Files.createSymbolicLink(symlinkFile.toPath(), externalTarget.toPath())

            try {
                store.resolveSafeTimetableFile(symlinkName)
                fail("Expected InvalidTimetablePathException for symlink escape")
            } catch (_: InvalidTimetablePathException) {
                // expected
            }

            // Point DataStore metadata to that valid-looking filename which is actually an escaping symlink
            val externalBytes = externalTarget.readBytes()
            dataStore.edit {
                it[stringPreferencesKey("timetable_image_file_name")] = symlinkName
                it[stringPreferencesKey("timetable_image_mime_type")] = "image/png"
                it[longPreferencesKey("timetable_image_file_size_bytes")] = externalBytes.size.toLong()
                it[stringPreferencesKey("timetable_image_sha256_hex")] = sha256Hex(externalBytes)
                it[longPreferencesKey("timetable_image_updated_at_utc_millis")] = 1_735_000_000_000L
                it[intPreferencesKey("timetable_image_storage_version")] = 1
            }

            val state = store.loadTimetableImageState()
            assertTrue("Expected InvalidMetadata on symlink escape, got $state", state is TimetableImageState.InvalidMetadata)
            assertFalse("Escaping symlink itself must be unlinked", Files.isSymbolicLink(symlinkFile.toPath()))
            assertTrue("External target file must NEVER be deleted", externalTarget.exists())
        }
    }

    // -------------------------------------------------------------------------
    // 17, 18, 19, 20: Sweeper tests (.tmp, orphans, preserve active, cleanup after remove)
    // -------------------------------------------------------------------------

    @Test
    fun scenario17_18_19_20_sweeperDeletesTmpAndOrphansPreservesActiveAndCleansAfterRemove() = runBlocking {
        val store = createStore()
        val pngBytes = createRealImageBytes(TimetableImageFormat.PNG, width = 20, height = 20, color = Color.GREEN)
        val saved = store.saveTimetableImage(
            TimetableImageSource.fromBytes(pngBytes, "image/png")
        ) as TimetableImageSaveResult.Success

        // Seed orphan .tmp files and orphan unreferenced image files
        val tmp1 = File(storageDir, "timetable_tmp_${"1".repeat(32)}.tmp").apply { writeText("partial") }
        val tmp2 = File(storageDir, "timetable_tmp_${"2".repeat(32)}.tmp").apply { writeText("partial2") }
        val orphan1 = File(storageDir, "timetable_${"3".repeat(32)}.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val orphan2 = File(storageDir, "timetable_${"4".repeat(32)}.webp").apply { writeBytes(byteArrayOf(4, 5, 6)) }

        val sweepReport = store.sweepUnreferencedFiles(activeFileName = saved.metadata.fileName)
        assertEquals(2, sweepReport.deletedTempFiles)
        assertEquals(2, sweepReport.deletedOrphanImageFiles)
        assertEquals(saved.metadata.fileName, sweepReport.preservedActiveFileName)
        assertFalse(tmp1.exists())
        assertFalse(tmp2.exists())
        assertFalse(orphan1.exists())
        assertFalse(orphan2.exists())
        assertTrue("Active file must be preserved", saved.file.exists())

        // Seed another orphan before remove and verify remove sweeps both active & orphan
        val orphanBeforeRemove = File(storageDir, "timetable_${"5".repeat(32)}.png").apply { writeBytes(byteArrayOf(9, 9)) }
        val removeResult = store.removeTimetableImage() as TimetableImageRemoveResult.Removed
        assertEquals(2, removeResult.deletedFileCount)
        assertFalse(saved.file.exists())
        assertFalse(orphanBeforeRemove.exists())
        assertEquals(0, storageDir.listFiles()?.size ?: 0)
    }

    // -------------------------------------------------------------------------
    // 21: DataStore Corruption Recovery via ReplaceFileCorruptionHandler
    // -------------------------------------------------------------------------

    @Test
    fun scenario21_corruptedDataStoreProtobufRecoversViaReplaceFileCorruptionHandler() = runBlocking {
        // First save a valid image so the .preferences_pb file exists on disk
        val firstDsFile = File(testRootDir, "ds_corrupt_recovery.preferences_pb")
        val initialScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val initialDs = PreferenceDataStoreFactory.create(
            corruptionHandler = TimetableImageStore.createCorruptionHandler(),
            scope = initialScope,
            produceFile = { firstDsFile }
        )
        val initialStore = createStore(dataStore = initialDs)
        val pngBytes = createRealImageBytes(TimetableImageFormat.PNG, width = 20, height = 20, color = Color.CYAN)
        val saved = initialStore.saveTimetableImage(
            TimetableImageSource.fromBytes(pngBytes, "image/png")
        ) as TimetableImageSaveResult.Success
        assertTrue(saved.file.exists())
        assertTrue(firstDsFile.exists())

        // Close first DataStore instance cleanly before corrupting the file on disk
        initialScope.cancel()
        // Wait briefly for DataStore actor shutdown before rewriting file
        Thread.sleep(100L)

        // Corrupt the protobuf file with invalid wire bytes
        firstDsFile.writeBytes(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x00, 0x7F, 0xFE.toByte(), 0x01))

        // Re-open with a fresh DataStore instance using TimetableImageStore.createCorruptionHandler()
        val recoveredDs = createIsolatedDataStore(firstDsFile)
        val recoveredStore = createStore(dataStore = recoveredDs)

        val state = recoveredStore.loadTimetableImageState()
        assertEquals(TimetableImageState.NoImage, state)
        assertFalse("Orphan image from before corruption must be swept", saved.file.exists())
        assertEquals(0, storageDir.listFiles()?.size ?: 0)

        // Verify store remains fully usable after recovery
        val freshSave = recoveredStore.saveTimetableImage(
            TimetableImageSource.fromBytes(pngBytes, "image/png")
        )
        assertTrue("Expected Success after corruption recovery, got $freshSave", freshSave is TimetableImageSaveResult.Success)
    }

    // -------------------------------------------------------------------------
    // 22: Transparent IOException & CancellationException never swallowed
    // -------------------------------------------------------------------------

    @Test
    fun scenario22_ioExceptionReportedExplicitlyAndCancellationExceptionNeverSwallowed() = runBlocking {
        val realDs = createIsolatedDataStore()
        val faultDs = FaultInjectingDataStore(realDs)
        val store = createStore(dataStore = faultDs)
        val useCase = ManageTimetableImageUseCase(store)
        val pngBytes = createRealImageBytes(TimetableImageFormat.PNG, width = 16, height = 16, color = Color.RED)

        // A. IOException on DataStore read -> StorageFailure (NEVER NoImage)
        faultDs.readFailure = IOException("Simulated DataStore read failure")
        val loadState = useCase.loadTimetableImageState()
        assertTrue("Expected StorageFailure on IOException, got $loadState", loadState is TimetableImageState.StorageFailure)
        assertTrue((loadState as TimetableImageState.StorageFailure).cause is IOException)

        val observedState = useCase.observeTimetableImageState().first()
        assertTrue("Expected observed StorageFailure, got $observedState", observedState is TimetableImageState.StorageFailure)
        assertTrue((observedState as TimetableImageState.StorageFailure).cause is IOException)

        val saveDuringReadFailure = useCase.saveTimetableImage(TimetableImageSource.fromBytes(pngBytes, "image/png"))
        assertTrue(saveDuringReadFailure is TimetableImageSaveResult.Failure)
        assertEquals(
            TimetableImageErrorCode.STORAGE_IO_ERROR,
            (saveDuringReadFailure as TimetableImageSaveResult.Failure).errorCode
        )

        val removeDuringReadFailure = useCase.removeTimetableImage()
        assertTrue(removeDuringReadFailure is TimetableImageRemoveResult.Failure)
        assertTrue((removeDuringReadFailure as TimetableImageRemoveResult.Failure).cause is IOException)
        faultDs.readFailure = null

        // B. IOException thrown by source InputStream -> STORAGE_IO_ERROR
        val failingSource = TimetableImageSource.fromStream("image/png") {
            object : InputStream() {
                override fun read(): Int = throw IOException("Source stream broke mid-read")
                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    throw IOException("Source stream broke mid-read")
            }
        }
        val sourceIoResult = useCase.saveTimetableImage(failingSource)
        assertEquals(
            TimetableImageErrorCode.STORAGE_IO_ERROR,
            (sourceIoResult as TimetableImageSaveResult.Failure).errorCode
        )
        assertTrue(sourceIoResult.cause is IOException)

        // C. CancellationException MUST be rethrown directly (never converted to Failure/StorageFailure)
        faultDs.readFailure = CancellationException("Simulated coroutine cancellation on read")
        assertThrowsCancellation { useCase.loadTimetableImageState() }
        assertThrowsCancellation { useCase.observeTimetableImageState().first() }
        assertThrowsCancellation { useCase.saveTimetableImage(TimetableImageSource.fromBytes(pngBytes, "image/png")) }
        assertThrowsCancellation { useCase.removeTimetableImage() }
        faultDs.readFailure = null

        // Cancellation during DataStore.edit must also rethrow CancellationException
        faultDs.updateFailure = CancellationException("Simulated cancellation on commit")
        assertThrowsCancellation { useCase.saveTimetableImage(TimetableImageSource.fromBytes(pngBytes, "image/png")) }
        faultDs.updateFailure = null
    }

    // -------------------------------------------------------------------------
    // 23: Concurrency (Mutex + Dispatchers.IO)
    // -------------------------------------------------------------------------

    @Test
    fun scenario23_concurrentSaveRemoveLoadAndSweepMaintainStrictConsistency() = runBlocking {
        val store = createStore()
        val pngA = createRealImageBytes(TimetableImageFormat.PNG, width = 20, height = 20, color = Color.RED)
        val jpegB = createRealImageBytes(TimetableImageFormat.JPEG, width = 24, height = 24, color = Color.BLUE)
        val webpC = createRealImageBytes(TimetableImageFormat.WEBP, width = 22, height = 22, color = Color.GREEN)

        // 23a. Two concurrent saveTimetableImage calls
        val gate1 = CompletableDeferred<Unit>()
        val save1 = async(Dispatchers.IO) {
            gate1.await()
            store.saveTimetableImage(TimetableImageSource.fromBytes(pngA, "image/png"))
        }
        val save2 = async(Dispatchers.IO) {
            gate1.await()
            store.saveTimetableImage(TimetableImageSource.fromBytes(jpegB, "image/jpeg"))
        }
        gate1.complete(Unit)
        val r1 = save1.await()
        val r2 = save2.await()
        assertTrue(r1 is TimetableImageSaveResult.Success)
        assertTrue(r2 is TimetableImageSaveResult.Success)
        assertConsistentDiskAndState(store)

        // 23b. Concurrent saveTimetableImage + removeTimetableImage
        val gate2 = CompletableDeferred<Unit>()
        val concurrentSave = async(Dispatchers.IO) {
            gate2.await()
            store.saveTimetableImage(TimetableImageSource.fromBytes(webpC, "image/webp"))
        }
        val concurrentRemove = async(Dispatchers.IO) {
            gate2.await()
            store.removeTimetableImage()
        }
        gate2.complete(Unit)
        assertTrue(concurrentSave.await() is TimetableImageSaveResult.Success)
        val removeOutcome = concurrentRemove.await()
        assertTrue(
            removeOutcome is TimetableImageRemoveResult.Removed ||
                removeOutcome is TimetableImageRemoveResult.AlreadyEmpty
        )
        assertConsistentDiskAndState(store)

        // 23c. Two concurrent removeTimetableImage calls
        store.saveTimetableImage(TimetableImageSource.fromBytes(pngA, "image/png"))
        val gate3 = CompletableDeferred<Unit>()
        val rem1 = async(Dispatchers.IO) {
            gate3.await()
            store.removeTimetableImage()
        }
        val rem2 = async(Dispatchers.IO) {
            gate3.await()
            store.removeTimetableImage()
        }
        gate3.complete(Unit)
        val remOutcomes = listOf(rem1.await(), rem2.await())
        assertEquals(1, remOutcomes.count { it is TimetableImageRemoveResult.Removed })
        assertEquals(1, remOutcomes.count { it is TimetableImageRemoveResult.AlreadyEmpty })
        assertEquals(TimetableImageState.NoImage, store.loadTimetableImageState())
        assertEquals(0, storageDir.listFiles()?.size ?: 0)

        // 23d. Concurrent save + load + sweep wave
        val gate4 = CompletableDeferred<Unit>()
        val jobs = listOf(
            async(Dispatchers.IO) {
                gate4.await()
                store.saveTimetableImage(TimetableImageSource.fromBytes(pngA, "image/png"))
            },
            async(Dispatchers.IO) {
                gate4.await()
                store.loadTimetableImageState()
            },
            async(Dispatchers.IO) {
                gate4.await()
                store.saveTimetableImage(TimetableImageSource.fromBytes(jpegB, "image/jpeg"))
            },
            async(Dispatchers.IO) {
                gate4.await()
                store.loadTimetableImageState()
            }
        )
        gate4.complete(Unit)
        jobs.forEach { it.await() }
        val finalState = assertConsistentDiskAndState(store)
        assertTrue("Expected Available after concurrent saves, got $finalState", finalState is TimetableImageState.Available)
    }

    // -------------------------------------------------------------------------
    // 24: Crash Recovery across all 4 commit points
    // -------------------------------------------------------------------------

    @Test
    fun scenario24_crashRecoveryAcrossAllFourCommitPoints() = runBlocking {
        val sharedDataStore = createIsolatedDataStore()
        val oldPng = createRealImageBytes(TimetableImageFormat.PNG, width = 20, height = 20, color = Color.RED)
        val newJpeg = createRealImageBytes(TimetableImageFormat.JPEG, width = 24, height = 24, color = Color.BLUE)

        val baselineStore = createStore(dataStore = sharedDataStore)
        val oldSaved = baselineStore.saveTimetableImage(
            TimetableImageSource.fromBytes(oldPng, "image/png")
        ) as TimetableImageSaveResult.Success

        // Crash Point 1: Hard crash during .tmp write (partial .tmp file left behind)
        val leakedTmpFile = File(storageDir, "timetable_tmp_${"a".repeat(32)}.tmp").apply {
            writeBytes(newJpeg.copyOf(newJpeg.size / 2))
        }
        val afterCrash1 = createStore(dataStore = sharedDataStore).loadTimetableImageState()
        assertTrue(afterCrash1 is TimetableImageState.Available)
        assertEquals(oldSaved.metadata, (afterCrash1 as TimetableImageState.Available).metadata)
        assertFalse("Partial .tmp file must be swept on startup", leakedTmpFile.exists())
        assertEquals(listOf(oldSaved.metadata.fileName), storageDir.listFiles()?.map { it.name })

        // Crash Point 2: Hard crash AFTER atomic rename and BEFORE DataStore.edit
        // Simulate SIGKILL right after rename by leaving an uncommitted renamed file on disk while DataStore still points to oldSaved
        val uncommittedRenamed = File(storageDir, "timetable_${"b".repeat(32)}.jpg").apply {
            writeBytes(newJpeg)
        }
        assertEquals(2, storageDir.listFiles()?.size)
        val afterCrash2 = createStore(dataStore = sharedDataStore).loadTimetableImageState()
        assertTrue(afterCrash2 is TimetableImageState.Available)
        assertEquals(oldSaved.metadata, (afterCrash2 as TimetableImageState.Available).metadata)
        assertFalse("Uncommitted renamed file must be swept on startup", uncommittedRenamed.exists())
        assertEquals(listOf(oldSaved.metadata.fileName), storageDir.listFiles()?.map { it.name })

        // Crash Point 3: Crash AFTER DataStore.edit and BEFORE old-file sweep
        var committedNewFileName: String? = null
        val crashAfterCommitStore = createStore(
            dataStore = sharedDataStore,
            writeHooks = object : TimetableImageWriteHooks {
                override suspend fun onAfterDataStoreCommitBeforeSweep(finalFile: File) {
                    committedNewFileName = finalFile.name
                    throw SimulatedProcessCrashException("Crash after DataStore.edit before old-file sweep")
                }
            }
        )
        try {
            crashAfterCommitStore.saveTimetableImage(TimetableImageSource.fromBytes(newJpeg, "image/jpeg"))
            fail("Expected SimulatedProcessCrashException")
        } catch (_: SimulatedProcessCrashException) {
            // expected simulated process death before step 10
        }
        val newFileName = requireNotNull(committedNewFileName)
        // Both old and new files exist right after the crash!
        assertTrue(oldSaved.file.exists())
        assertTrue(File(storageDir, newFileName).exists())
        assertEquals(2, storageDir.listFiles()?.size)

        // Next startup loadTimetableImageState() must serve new image AND sweep old file
        val afterCrash3 = createStore(dataStore = sharedDataStore).loadTimetableImageState()
        assertTrue(afterCrash3 is TimetableImageState.Available)
        assertEquals(newFileName, (afterCrash3 as TimetableImageState.Available).metadata.fileName)
        assertFalse("Old replaced file must be swept on recovery", oldSaved.file.exists())
        assertEquals(listOf(newFileName), storageDir.listFiles()?.map { it.name })

        // Crash Point 4: Crash AFTER clearing metadata in DataStore and BEFORE deleting file
        val crashAfterRemoveCommitStore = createStore(
            dataStore = sharedDataStore,
            writeHooks = object : TimetableImageWriteHooks {
                override suspend fun onAfterMetadataRemoveBeforeFileDelete(removedFileName: String?) {
                    throw SimulatedProcessCrashException("Crash after metadata removal before file delete")
                }
            }
        )
        try {
            crashAfterRemoveCommitStore.removeTimetableImage()
            fail("Expected SimulatedProcessCrashException")
        } catch (_: SimulatedProcessCrashException) {
            // expected simulated process death before file deletion
        }
        // File still exists on disk right after crash, while DataStore is already cleared
        assertTrue(File(storageDir, newFileName).exists())

        // Next startup loadTimetableImageState() must return NoImage AND sweep the unreferenced file
        val afterCrash4 = createStore(dataStore = sharedDataStore).loadTimetableImageState()
        assertEquals(TimetableImageState.NoImage, afterCrash4)
        assertFalse("Orphaned file after remove crash must be swept", File(storageDir, newFileName).exists())
        assertEquals(0, storageDir.listFiles()?.size ?: 0)
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private suspend fun assertConsistentDiskAndState(store: TimetableImageStore): TimetableImageState {
        val state = store.loadTimetableImageState()
        val files = storageDir.listFiles()?.toList() ?: emptyList()
        when (state) {
            is TimetableImageState.NoImage -> {
                assertEquals("Expected zero files when NoImage", 0, files.size)
            }
            is TimetableImageState.Available -> {
                assertEquals("Expected exactly 1 file when Available", 1, files.size)
                assertEquals(state.metadata.fileName, files.single().name)
                assertEquals(state.metadata.fileSizeBytes, files.single().length())
                assertEquals(state.metadata.sha256Hex, sha256Hex(files.single().readBytes()))
            }
            else -> fail("Expected consistent NoImage or Available state, got $state")
        }
        return state
    }

    private suspend fun assertThrowsCancellation(block: suspend () -> Unit) {
        try {
            block()
            fail("Expected CancellationException to be propagated")
        } catch (_: CancellationException) {
            // expected
        }
    }

    private fun createRealImageBytes(
        format: TimetableImageFormat,
        width: Int,
        height: Int,
        color: Int
    ): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).drawColor(color)
        val out = ByteArrayOutputStream()
        val compressFormat = when (format) {
            TimetableImageFormat.PNG -> Bitmap.CompressFormat.PNG
            TimetableImageFormat.JPEG -> Bitmap.CompressFormat.JPEG
            TimetableImageFormat.WEBP -> Bitmap.CompressFormat.WEBP_LOSSY
        }
        assertTrue("Bitmap.compress failed for $format", bitmap.compress(compressFormat, 90, out))
        bitmap.recycle()
        return out.toByteArray()
    }

    /**
     * Constructs a standards-compliant minimal PNG binary whose IHDR declares [width] x [height]
     * without allocating pixel buffers in memory. `BitmapFactory.decodeFile(..., inJustDecodeBounds=true)`
     * reads IHDR directly and reports exact dimensions.
     */
    private fun buildMinimalPngWithDimensions(width: Int, height: Int): ByteArray {
        val out = ByteArrayOutputStream()
        // 8-byte PNG signature
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))

        // IHDR chunk (13 bytes)
        val ihdr = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(width)
            putInt(height)
            put(8) // bit depth
            put(2) // color type: Truecolor RGB
            put(0) // compression
            put(0) // filter
            put(0) // interlace
        }.array()
        writePngChunk(out, "IHDR", ihdr)

        // Minimal zlib-compressed IDAT chunk (tiny payload, only header bounds are decoded)
        val deflater = Deflater()
        deflater.setInput(byteArrayOf(0, 0, 0, 0))
        deflater.finish()
        val compressed = ByteArray(64)
        val len = deflater.deflate(compressed)
        deflater.end()
        writePngChunk(out, "IDAT", compressed.copyOf(len))

        // IEND chunk
        writePngChunk(out, "IEND", ByteArray(0))
        return out.toByteArray()
    }

    private fun writePngChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        val lengthBytes = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(data.size).array()
        val crc = CRC32().apply {
            update(typeBytes)
            update(data)
        }.value.toInt()
        val crcBytes = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(crc).array()
        out.write(lengthBytes)
        out.write(typeBytes)
        out.write(data)
        out.write(crcBytes)
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * Streaming InputStream emitting [prefix] followed by zeroes up to [totalLength] without
     * allocating large byte arrays in memory.
     */
    private class SyntheticPrefixStream(
        private val prefix: ByteArray,
        private val totalLength: Long
    ) : InputStream() {
        private var position: Long = 0L

        override fun read(): Int {
            if (position >= totalLength) return -1
            val value = if (position < prefix.size) prefix[position.toInt()].toInt() and 0xFF else 0
            position++
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (position >= totalLength) return -1
            val remaining = totalLength - position
            val count = minOf(len.toLong(), remaining).toInt()
            var written = 0
            while (written < count && position < prefix.size) {
                b[off + written] = prefix[position.toInt()]
                written++
                position++
            }
            if (written < count) {
                b.fill(0, off + written, off + count)
                position += (count - written).toLong()
            }
            return count
        }
    }

    /**
     * Delegates to a real Preferences [DataStore] while allowing deterministic injection of
     * [IOException] or [CancellationException] on reads or commits.
     */
    private class FaultInjectingDataStore(
        private val delegate: DataStore<Preferences>
    ) : DataStore<Preferences> {
        @Volatile
        var readFailure: Throwable? = null

        @Volatile
        var updateFailure: Throwable? = null

        override val data: Flow<Preferences> = flow {
            readFailure?.let { throw it }
            delegate.data.collect { prefs ->
                readFailure?.let { throw it }
                emit(prefs)
            }
        }

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            updateFailure?.let { throw it }
            return delegate.updateData(transform)
        }
    }

    private class SimulatedProcessCrashException(message: String) : RuntimeException(message)
}
