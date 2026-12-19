package com.hadafmand.app.backup

import android.content.Context
import android.graphics.Bitmap
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.core.backup.BackupArchiveManager
import com.hadafmand.app.core.backup.HdfbakFormat
import com.hadafmand.app.core.backup.KdfParameterPolicy
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.holidays.CalendarOverlayStore
import com.hadafmand.app.core.preferences.StudyPreferencesRepository
import com.hadafmand.app.core.preferences.ThemePreferencesRepository
import com.hadafmand.app.core.storage.AttachmentStorageManager
import com.hadafmand.app.core.storage.OperationAuditStore
import com.hadafmand.app.core.storage.ResearchStore
import com.hadafmand.app.core.storage.TimetableImageStore
import com.hadafmand.app.core.storage.TimetableImageWriteHooks
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.entity.AttachmentLifecycleState
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.AttachmentRepository
import com.hadafmand.app.data.repository.MetadataRepository
import com.hadafmand.app.domain.schedule.TimetableImageSaveResult
import com.hadafmand.app.domain.schedule.TimetableImageSource
import com.hadafmand.app.domain.schedule.TimetableImageState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Stage1BackupRegressionTest {
    private lateinit var root: File
    private lateinit var files: File
    private lateinit var cache: File
    private lateinit var scope: CoroutineScope
    private lateinit var db: HadafmandDatabase
    private lateinit var metadata: MetadataRepository
    private lateinit var academic: AcademicRepository
    private lateinit var attachments: AttachmentRepository
    private lateinit var storage: AttachmentStorageManager
    private lateinit var manager: BackupArchiveManager
    private lateinit var timetable: TimetableImageStore
    private val failTimetableSave = AtomicBoolean(false)
    private val failTimetableRemove = AtomicBoolean(false)
    private val failSettings = AtomicBoolean(false)
    private val password = "Hadafmand#Stage1!Backup".toCharArray()
    private val now = 1_760_000_000_000L

    private class FailingDataStore(
        private val delegate: DataStore<Preferences>,
        private val fail: AtomicBoolean
    ) : DataStore<Preferences> {
        override val data: Flow<Preferences> get() = delegate.data
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            if (fail.get()) throw IOException("Injected settings write failure")
            return delegate.updateData(transform)
        }
    }

    @Before
    fun setUp() = runBlocking(Dispatchers.IO) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        root = File(context.cacheDir, "stage1_backup_${UUID.randomUUID()}").apply { mkdirs() }
        files = File(root, "files").apply { mkdirs() }
        cache = File(root, "cache").apply { mkdirs() }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val calendar = JalaliCalendarEngine()
        val clock = SchoolClock(calendarEngine = calendar, nowUtcMillisProvider = { now })
        db = Room.inMemoryDatabaseBuilder(context, HadafmandDatabase::class.java)
            .addCallback(HadafmandDatabase.createInitialSeedCallback(nowUtcMillisProvider = { now }))
            .build()
        metadata = MetadataRepository(db, db.systemMetadataDao(), db.studentProfileDao(), clock)
        academic = AcademicRepository(db, db.subjectDao(), db.classSessionDao(), db.assignmentDao(), db.examDao(), db.studySessionDao(), calendar, clock)
        attachments = AttachmentRepository(db, db.attachmentDao(), db.systemMetadataDao(), clock)
        storage = AttachmentStorageManager(files, metadata, attachments, nowUtcMillisProvider = { now })
        val studyData = PreferenceDataStoreFactory.create(scope = scope) { File(root, "study.preferences_pb") }
        val imageData = PreferenceDataStoreFactory.create(scope = scope) { File(root, "image.preferences_pb") }
        timetable = TimetableImageStore(
            storageDir = File(files, "timetable_images"), dataStore = imageData,
            nowUtcMillisProvider = { now },
            writeHooks = object : TimetableImageWriteHooks {
                override suspend fun onDuringTempWrite(tempFile: File) {
                    if (failTimetableSave.get()) throw IOException("Injected timetable save failure")
                }
                override suspend fun onAfterMetadataRemoveBeforeFileDelete(removedFileName: String?) {
                    if (failTimetableRemove.get()) throw IOException("Injected timetable removal failure")
                }
            }
        )
        manager = BackupArchiveManager(
            filesRootDir = files, cacheRootDir = cache, database = db,
            metadataRepository = metadata, attachmentStorageManager = storage,
            calendarOverlayStore = CalendarOverlayStore(File(files, "overlays"), calendar),
            operationAuditStore = OperationAuditStore(File(files, "audit")),
            researchStore = ResearchStore(File(files, "research")),
            studyPreferencesRepository = StudyPreferencesRepository(FailingDataStore(studyData, failSettings)),
            themePreferencesRepository = ThemePreferencesRepository(context),
            nowUtcMillisProvider = { now }, timetableImageStore = timetable
        )
        metadata.ensureMetadataInitialized()
        val subject = academic.createSubject("زیست", "#43A047")
        academic.createAssignment(subject.id, "مرور", 14040725)
        Unit
    }

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
        root.deleteRecursively()
    }

    private suspend fun backup(): ByteArray = manager.exportEncryptedBackup(password, KdfParameterPolicy.MINIMUM_RESTORE_FLOOR)

    private fun archive(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip -> entries.forEach { (name, bytes) ->
            zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
        } }
        return HdfbakFormat.encrypt(out.toByteArray(), password, KdfParameterPolicy.MINIMUM_RESTORE_FLOOR)
    }

    private fun mutate(bytes: ByteArray, edit: (MutableMap<String, ByteArray>) -> Unit): ByteArray {
        val entries = manager.unpackAndValidateZipStrict(HdfbakFormat.decrypt(bytes, password).second).toMutableMap()
        edit(entries)
        return archive(entries)
    }

    private fun MutableMap<String, ByteArray>.editJson(name: String, edit: (JSONObject) -> Unit) {
        val value = JSONObject(String(getValue(name), Charsets.UTF_8))
        edit(value)
        this[name] = value.toString().toByteArray(Charsets.UTF_8)
    }

    private suspend fun rejected(block: suspend () -> Unit) {
        var failed = false
        try { block() } catch (ce: CancellationException) { throw ce } catch (_: Exception) { failed = true }
        assertTrue("The operation must reject the invalid/incomplete payload", failed)
    }

    private fun marker(): File = File(File(files, BackupArchiveManager.RESTORE_RECOVERY_DIR), BackupArchiveManager.RECOVERY_MARKER_FILE)
    private fun generation(id: String): File = File(File(files, AttachmentStorageManager.ATTACHMENTS_ROOT_DIR_NAME), id)

    @Test
    fun preflightRejectsMissingTablesColumnsTypesCountsDatesAndReferences_withoutChangingLiveData() = runBlocking(Dispatchers.IO) {
        val original = backup()
        val edits: List<(MutableMap<String, ByteArray>) -> Unit> = listOf(
            { e -> e.editJson(BackupArchiveManager.ENTRY_DATABASE) { it.remove("assignments") } },
            { e -> e.editJson(BackupArchiveManager.ENTRY_DATABASE) { it.put("exams", JSONObject()) } },
            { e -> e.editJson(BackupArchiveManager.ENTRY_DATABASE) { it.getJSONArray("assignments").getJSONObject(0).remove("description") } },
            { e -> e.editJson(BackupArchiveManager.ENTRY_DATABASE) { it.getJSONArray("assignments").getJSONObject(0).put("dueDateJalali", "14040725") } },
            { e -> e.editJson(BackupArchiveManager.ENTRY_DATABASE) { it.getJSONArray("assignments").getJSONObject(0).put("dueDateJalali", 14041301) } },
            { e -> e.editJson(BackupArchiveManager.ENTRY_DATABASE) { it.getJSONArray("assignments").getJSONObject(0).put("subjectId", 999999) } },
            { e -> e.editJson(BackupArchiveManager.ENTRY_DATABASE) { it.getJSONArray("assignments").getJSONObject(0).put("priority", "UNKNOWN") } },
            { e -> e.editJson(BackupArchiveManager.ENTRY_MANIFEST) { it.getJSONObject("tableRowCounts").put("assignments", 9) } }
        )
        val beforeGeneration = metadata.getMetadata()!!.activeAttachmentGenerationId
        for (edit in edits) {
            val malformed = mutate(original, edit)
            rejected { manager.inspectBackup(malformed, password) }
            rejected { manager.restoreBackup(malformed, password) }
            assertEquals(beforeGeneration, metadata.getMetadata()!!.activeAttachmentGenerationId)
            assertEquals("مرور", academic.observeAllAssignments().first().single().title)
            assertFalse(marker().exists())
        }
    }

    @Test
    fun attachmentPayloadAndRowMustMatchChecksumSizeAndOwnership() = runBlocking(Dispatchers.IO) {
        val owner = academic.observeAllAssignments().first().single()
        storage.importFromStream(ByteArrayInputStream("%PDF-1.4\nvalid attachment".toByteArray()), "application/pdf", assignmentId = owner.id)
        val original = backup()
        val corrupt = mutate(original) { entries ->
            val name = entries.keys.first { it.startsWith(BackupArchiveManager.ENTRY_ATTACHMENTS_PREFIX) }
            entries[name] = entries.getValue(name).copyOf().apply { this[lastIndex] = 0 }
        }
        rejected { manager.inspectBackup(corrupt, password) }
        val rowMismatch = mutate(original) { entries -> entries.editJson(BackupArchiveManager.ENTRY_DATABASE) {
            it.getJSONArray("attachments").getJSONObject(0).put("fileSizeBytes", 1)
        } }
        rejected { manager.inspectBackup(rowMismatch, password) }
        val missing = mutate(original) { entries -> entries.keys.filter { it.startsWith(BackupArchiveManager.ENTRY_ATTACHMENTS_PREFIX) }.forEach { entries.remove(it) } }
        rejected { manager.restoreBackup(missing, password) }
    }

    @Test
    fun absentPhysicalAttachmentIsExportedHonestlyAsMissing_andRestoresWithoutInventingBytes() = runBlocking(Dispatchers.IO) {
        val owner = academic.observeAllAssignments().first().single()
        val attachment = storage.importFromStream(ByteArrayInputStream("%PDF-1.4\nmissing later".toByteArray()), "application/pdf", assignmentId = owner.id)
        assertTrue(storage.resolveAttachmentFile(attachment.relativeFilePath).delete())
        val bytes = backup()
        assertEquals(0, manager.inspectBackup(bytes, password).attachmentFileCount)
        val result = manager.restoreBackup(bytes, password)
        assertEquals(0, result.restoredAttachmentCount)
        val restored = attachments.observeAllAttachments().first().single()
        assertEquals(AttachmentLifecycleState.MISSING_FILE, restored.lifecycleState)
        assertFalse(storage.resolveAttachmentFile(restored.relativeFilePath).exists())
    }

    @Test
    fun startupRecoveryDoesNotRecreateMissingCommittedGeneration_orDeleteOldGenerationAndMarker() = runBlocking(Dispatchers.IO) {
        val original = backup()
        val previousId = metadata.getMetadata()!!.activeAttachmentGenerationId
        generation(previousId).mkdirs()
        rejected { manager.restoreBackup(original, password, simulateCrashAfterDbCommitBeforeCleanup = true) }
        val committedId = metadata.getMetadata()!!.activeAttachmentGenerationId
        assertTrue(generation(committedId).deleteRecursively())
        rejected { manager.reconcileInterruptedRestoreOnStartup() }
        assertFalse(generation(committedId).exists())
        assertTrue(generation(previousId).exists())
        assertTrue(marker().exists())
    }

    @Test
    fun startupRecoveryChecksCommittedAttachmentHash_andCanFinishAfterRepair() = runBlocking(Dispatchers.IO) {
        val owner = academic.observeAllAssignments().first().single()
        val content = "%PDF-1.4\nrecovery payload".toByteArray()
        val attachment = storage.importFromStream(ByteArrayInputStream(content), "application/pdf", assignmentId = owner.id)
        val previousId = metadata.getMetadata()!!.activeAttachmentGenerationId
        val original = backup()
        rejected { manager.restoreBackup(original, password, simulateCrashAfterDbCommitBeforeCleanup = true) }
        val restored = storage.resolveAttachmentFile(attachment.relativeFilePath)
        restored.writeBytes(ByteArray(content.size))
        rejected { manager.reconcileInterruptedRestoreOnStartup() }
        assertTrue(generation(previousId).exists())
        assertTrue(marker().exists())
        restored.writeBytes(content)
        assertTrue(manager.reconcileInterruptedRestoreOnStartup().cleanedOldGenerationAfterCommit)
        assertFalse(marker().exists())
        assertArrayEquals(content, restored.readBytes())
    }

    @Test
    fun missingDurableRecoveryManifestPreservesOldGenerationAndMarker() = runBlocking(Dispatchers.IO) {
        val original = backup()
        val previousId = metadata.getMetadata()!!.activeAttachmentGenerationId
        generation(previousId).mkdirs()
        rejected { manager.restoreBackup(original, password, simulateCrashAfterDbCommitBeforeAuxiliary = true) }
        val committedId = metadata.getMetadata()!!.activeAttachmentGenerationId
        val manifest = File(File(File(files, BackupArchiveManager.RESTORE_RECOVERY_DIR), "staged_aux_$committedId"), BackupArchiveManager.ENTRY_MANIFEST)
        assertTrue(manifest.delete())
        rejected { manager.reconcileInterruptedRestoreOnStartup() }
        assertTrue(marker().exists())
        assertTrue(generation(previousId).exists())
    }

    @Test
    fun invalidAuxiliaryStudyWindowFailsDuringInspectionAndBeforeDatabaseCommit() = runBlocking(Dispatchers.IO) {
        val original = backup()
        val malformed = mutate(original) { e -> e.editJson(BackupArchiveManager.ENTRY_AUXILIARY) {
            it.getJSONObject("studyPreferences").put("preferredStudyEndMinuteOfDay", 0)
        } }
        rejected { manager.inspectBackup(malformed, password) }
        rejected { manager.restoreBackup(malformed, password) }
        assertFalse(marker().exists())
    }

    @Test
    fun settingsWriteFailureLeavesAuxiliaryPending_andRecoveryRetriesSuccessfully() = runBlocking(Dispatchers.IO) {
        val original = backup()
        failSettings.set(true)
        rejected { manager.restoreBackup(original, password) }
        assertTrue(marker().exists())
        assertEquals("AUXILIARY_PENDING", JSONObject(marker().readText()).getString("stage"))
        failSettings.set(false)
        assertTrue(manager.reconcileInterruptedRestoreOnStartup().hadInterruptedRestore)
        assertFalse(marker().exists())
    }

    private fun imageBytes(): ByteArray {
        val image = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        return ByteArrayOutputStream().use { out ->
            image.compress(Bitmap.CompressFormat.PNG, 100, out)
            image.recycle()
            out.toByteArray()
        }
    }

    @Test
    fun timetableSaveFailureIsNotFinalized_andReplayCanRecover() = runBlocking(Dispatchers.IO) {
        val image = imageBytes()
        assertTrue(timetable.saveTimetableImage(TimetableImageSource.fromBytes(image, "image/png")) is TimetableImageSaveResult.Success)
        val original = backup()
        failTimetableSave.set(true)
        rejected { manager.restoreBackup(original, password) }
        assertEquals("AUXILIARY_PENDING", JSONObject(marker().readText()).getString("stage"))
        failTimetableSave.set(false)
        manager.reconcileInterruptedRestoreOnStartup()
        assertFalse(marker().exists())
        assertTrue(timetable.loadTimetableImageState() is TimetableImageState.Available)
    }

    @Test
    fun timetableRemovalFailureIsNotFinalized_andReplayCanRecover() = runBlocking(Dispatchers.IO) {
        val original = backup()
        timetable.saveTimetableImage(TimetableImageSource.fromBytes(imageBytes(), "image/png"))
        failTimetableRemove.set(true)
        rejected { manager.restoreBackup(original, password) }
        assertTrue(marker().exists())
        assertEquals("AUXILIARY_PENDING", JSONObject(marker().readText()).getString("stage"))
        failTimetableRemove.set(false)
        manager.reconcileInterruptedRestoreOnStartup()
        assertFalse(marker().exists())
        assertEquals(TimetableImageState.NoImage, timetable.loadTimetableImageState())
    }

    @Test
    fun exportBudgetUsesTheSameEntryCountPerEntryAndTotalLimitsAsImport() = runBlocking(Dispatchers.IO) {
        manager.validateArchiveBudget(mapOf(BackupArchiveManager.ENTRY_DATABASE to BackupArchiveManager.MAX_SINGLE_ENTRY_BYTES))
        rejected { manager.validateArchiveBudget(mapOf(BackupArchiveManager.ENTRY_DATABASE to BackupArchiveManager.MAX_SINGLE_ENTRY_BYTES + 1)) }
        val sixLarge = (1..6).associate { "attachments/file_$it.pdf" to BackupArchiveManager.MAX_SINGLE_ENTRY_BYTES }
        rejected { manager.validateArchiveBudget(sixLarge) }
        val tooMany = (1..BackupArchiveManager.MAX_ZIP_ENTRIES + 1).associate { "attachments/file_$it.pdf" to 1L }
        rejected { manager.validateArchiveBudget(tooMany) }
    }
}
