package com.hadafmand.app

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.core.storage.DecodedImageBounds
import com.hadafmand.app.core.storage.TimetableImageBoundsDecoder
import com.hadafmand.app.core.storage.TimetableImageStore
import com.hadafmand.app.domain.schedule.TimetableImageRemoveResult
import com.hadafmand.app.domain.schedule.TimetableImageSaveResult
import com.hadafmand.app.domain.schedule.TimetableImageSource
import com.hadafmand.app.domain.schedule.TimetableImageState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

/**
 * Closes Phase 3 Sub-phase E debt `P3E2-LOW-02`:
 * Verifies [TimetableImageStore] pre-API-26 (API 24) rename/fallback save, replace, and delete paths.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [24])
class TimetableImageStoreApi24FallbackTest {

    private lateinit var context: Context
    private lateinit var sandboxDir: File
    private lateinit var dsScope: CoroutineScope

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        sandboxDir = File(context.filesDir, "api24_timetable_test_${UUID.randomUUID()}").apply { mkdirs() }
        dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        dsScope.cancel()
        sandboxDir.deleteRecursively()
    }

    @Test
    fun api24Fallback_saveReplaceAndRemove_workWithoutNioAtomicMove() = runBlocking {
        val dataStore = PreferenceDataStoreFactory.create(scope = dsScope) {
            File(sandboxDir, "timetable_api24.preferences_pb")
        }
        val storageDir = File(sandboxDir, TimetableImageStore.TIMETABLE_IMAGES_DIR_NAME)
        val store = TimetableImageStore(
            storageDir = storageDir,
            dataStore = dataStore,
            boundsDecoder = TimetableImageBoundsDecoder { DecodedImageBounds(width = 800, height = 600) }
        )

        // Valid minimal PNG header + payload
        val pngBytes1 = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52, 0x01
        )
        val pngBytes2 = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52, 0x02
        )

        val save1 = store.saveTimetableImage(
            TimetableImageSource.fromBytes(
                bytes = pngBytes1,
                declaredMimeType = "image/png"
            )
        )
        assertTrue(save1 is TimetableImageSaveResult.Success)
        val state1 = store.observeTimetableImageState().first()
        assertTrue(state1 is TimetableImageState.Available)
        assertTrue((state1 as TimetableImageState.Available).file.exists())

        val save2 = store.saveTimetableImage(
            TimetableImageSource.fromBytes(
                bytes = pngBytes2,
                declaredMimeType = "image/png"
            )
        )
        assertTrue(save2 is TimetableImageSaveResult.Success)
        val state2 = store.observeTimetableImageState().first() as TimetableImageState.Available
        assertEquals(pngBytes2.size.toLong(), state2.metadata.fileSizeBytes)

        val removed = store.removeTimetableImage()
        assertTrue(removed is TimetableImageRemoveResult.Removed)
        assertTrue(store.observeTimetableImageState().first() is TimetableImageState.NoImage)
    }
}
