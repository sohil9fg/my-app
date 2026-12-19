package com.hadafmand.app.core.backup

import android.content.Context
import android.database.Cursor
import android.graphics.BitmapFactory
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.JalaliDateIntValidator
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.holidays.HolidayPackParser
import com.hadafmand.app.core.holidays.HolidayPackSource
import com.hadafmand.app.data.local.entity.*
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.domain.schedule.TimetableImageFormat
import com.hadafmand.app.domain.schedule.TimetableImageMetadata
import com.hadafmand.app.domain.schedule.TimetableImageRemoveResult
import com.hadafmand.app.domain.schedule.TimetableImageSaveResult
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.hadafmand.app.core.holidays.CalendarDayOverlay
import com.hadafmand.app.core.holidays.CalendarHolidayLayer
import com.hadafmand.app.core.holidays.CalendarOverlayStore
import com.hadafmand.app.core.holidays.MonthlyCalendarCheckManager
import com.hadafmand.app.core.holidays.MonthlyCalendarCheckSettings
import com.hadafmand.app.core.holidays.OfficialHolidayPackManager
import com.hadafmand.app.domain.schedule.TimetableImageSource
import com.hadafmand.app.domain.schedule.TimetableImageState
import com.hadafmand.app.core.preferences.AppThemeMode
import com.hadafmand.app.core.preferences.StudyPreferences
import com.hadafmand.app.core.preferences.StudyPreferencesRepository
import com.hadafmand.app.core.preferences.ThemePreferencesRepository
import com.hadafmand.app.core.storage.AttachmentStorageManager
import com.hadafmand.app.core.storage.AuditActorSource
import com.hadafmand.app.core.storage.AuditExecutionStatus
import com.hadafmand.app.core.storage.FindingConfidenceLevel
import com.hadafmand.app.core.storage.OperationAuditEntry
import com.hadafmand.app.core.storage.OperationAuditStore
import com.hadafmand.app.core.storage.ResearchApprovalStatus
import com.hadafmand.app.core.storage.ResearchFinding
import com.hadafmand.app.core.storage.ResearchProject
import com.hadafmand.app.core.storage.ResearchSource
import com.hadafmand.app.core.storage.ResearchStore
import com.hadafmand.app.core.storage.TimetableImageStore
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.db.HadafmandDatabaseIntegrity
import com.hadafmand.app.data.local.entity.AttachmentEntity
import com.hadafmand.app.data.local.entity.SystemMetadataEntity
import com.hadafmand.app.data.repository.MetadataRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class BackupPreview(
    val formatVersion: Int,
    val schemaVersion: Int,
    val createdAtUtcMillis: Long,
    val kdfIterations: Int,
    val tableRowCounts: Map<String, Int>,
    val attachmentFileCount: Int,
    val overlayCount: Int,
    val researchProjectCount: Int,
    val auditEntryCount: Int
)

data class BackupRestoreResult(
    val restoredGenerationId: String,
    val previousGenerationId: String?,
    val restoredTableRowCounts: Map<String, Int>,
    val restoredAttachmentCount: Int,
    val previousGenerationCleaned: Boolean
)

data class RestoreRecoveryReport(
    val hadInterruptedRestore: Boolean,
    val cleanedUncommittedGeneration: Boolean = false,
    val cleanedOldGenerationAfterCommit: Boolean = false,
    val messageFa: String = "نیازی به بازیابی نیمه‌تمام نبود."
)

/**
 * Full offline encrypted `.hdfbak` backup, inspection, generational restore, and crash-recovery manager.
 *
 * Security & durability guarantees:
 * - AES-256-GCM + PBKDF2-HMAC-SHA256 (`KdfParameterPolicy.PROJECT_TARGET_ITERATIONS = 600_000`)
 *   with exact 45-byte binary header bound as AES-GCM AAD (`HdfbakFormat`).
 * - Strict ZIP security guards: ZIP Slip rejection, strict entry whitelist, duplicate-entry rejection,
 *   and Zip-Bomb limits (max uncompressed bytes & entry count).
 * - Non-destructive preview via [inspectBackup] before user approves destructive restore.
 * - Generational restore: extracts to `cacheDir/restore_staging/<targetGenId>/`, copies to
 *   `filesDir/attachments/<targetGenId>/` with `fd.sync()`, re-hashes every copied file via SHA-256,
 *   commits all 11 Room tables + `activeAttachmentGenerationId` atomically inside a single transaction,
 *   re-installs triggers/indexes + runs `PRAGMA foreign_key_check`, and deletes the old generation ONLY
 *   after verifying committed generation health.
 * - [reconcileInterruptedRestoreOnStartup] deterministically recovers from crashes before or after
 *   Room commit without deleting the live committed generation.
 */
class BackupArchiveManager(
    private val filesRootDir: File,
    private val cacheRootDir: File,
    private val database: HadafmandDatabase,
    private val metadataRepository: MetadataRepository,
    private val attachmentStorageManager: AttachmentStorageManager,
    private val calendarOverlayStore: CalendarOverlayStore,
    private val operationAuditStore: OperationAuditStore,
    private val researchStore: ResearchStore,
    private val studyPreferencesRepository: StudyPreferencesRepository,
    private val themePreferencesRepository: ThemePreferencesRepository,
    private val nowUtcMillisProvider: () -> Long = { System.currentTimeMillis() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val timetableImageStore: TimetableImageStore? = null,
    private val officialHolidayPackManager: OfficialHolidayPackManager? = null,
    private val monthlyCalendarCheckManager: MonthlyCalendarCheckManager? = null
) {
    constructor(
        context: Context,
        database: HadafmandDatabase,
        metadataRepository: MetadataRepository,
        attachmentStorageManager: AttachmentStorageManager,
        calendarOverlayStore: CalendarOverlayStore,
        operationAuditStore: OperationAuditStore,
        researchStore: ResearchStore,
        studyPreferencesRepository: StudyPreferencesRepository,
        themePreferencesRepository: ThemePreferencesRepository,
        nowUtcMillisProvider: () -> Long = { System.currentTimeMillis() },
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        timetableImageStore: TimetableImageStore? = null,
        officialHolidayPackManager: OfficialHolidayPackManager? = null,
        monthlyCalendarCheckManager: MonthlyCalendarCheckManager? = null
    ) : this(
        filesRootDir = context.applicationContext.filesDir,
        cacheRootDir = context.applicationContext.cacheDir,
        database = database,
        metadataRepository = metadataRepository,
        attachmentStorageManager = attachmentStorageManager,
        calendarOverlayStore = calendarOverlayStore,
        operationAuditStore = operationAuditStore,
        researchStore = researchStore,
        studyPreferencesRepository = studyPreferencesRepository,
        themePreferencesRepository = themePreferencesRepository,
        nowUtcMillisProvider = nowUtcMillisProvider,
        ioDispatcher = ioDispatcher,
        timetableImageStore = timetableImageStore,
        officialHolidayPackManager = officialHolidayPackManager,
        monthlyCalendarCheckManager = monthlyCalendarCheckManager
    )

    suspend fun exportEncryptedBackup(
        passphrase: CharArray,
        kdfIterations: Int = KdfParameterPolicy.PROJECT_TARGET_ITERATIONS
    ): ByteArray = withContext(ioDispatcher) {
        val validation = KdfParameterPolicy.validatePassphraseForExport(passphrase)
        require(validation.isValid) { validation.errorMessageFa ?: "گذرواژه پشتیبان معتبر نیست." }

        attachmentStorageManager.withStorageLock {
            val metadata = metadataRepository.ensureMetadataInitialized()
            val activeGenDir = attachmentStorageManager.resolveGenerationDir(metadata.activeAttachmentGenerationId)

            val dbDump = dumpAllTablesInTransaction()
            val overlays = calendarOverlayStore.getAllOverlays()
            val auditEntries = operationAuditStore.exportAll()
            val researchProjects = researchStore.exportAll()
            val studyPrefs = studyPreferencesRepository.getStudyPreferences()
            val themeMode = themePreferencesRepository.themeModeFlow.first()
            val monthlyCheckSettings = monthlyCalendarCheckManager?.settingsFlow?.first()
            val timetableImageExport: Pair<TimetableImageState.Available, ByteArray>? = timetableImageStore?.let { store ->
                when (val state = store.loadTimetableImageState()) {
                    is TimetableImageState.Available -> state to readArchiveFileBounded(state.file)
                    TimetableImageState.NoImage -> null
                    else -> throw IOException("تصویر برنامهٔ هفتگی قابل پشتیبان‌گیری معتبر نیست.")
                }
            }
            val activeHolidayPackFile = File(
                File(filesRootDir, OfficialHolidayPackManager.DEFAULT_STORAGE_SUBDIR),
                OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME
            )
            val activeHolidayPackBytes: ByteArray? = if (activeHolidayPackFile.exists() && activeHolidayPackFile.isFile) {
                readArchiveFileBounded(activeHolidayPackFile)
            } else {
                null
            }

            // Collect physical files for ACTIVE attachments
            val attachmentFilesToPack = LinkedHashMap<String, ByteArray>()
            val attachmentChecksums = LinkedHashMap<String, String>()
            val attachmentsArray = dbDump.getJSONArray("attachments")
            for (i in 0 until attachmentsArray.length()) {
                val row = attachmentsArray.getJSONObject(i)
                val relPath = row.getString("relativeFilePath")
                val fileName = relPath.removePrefix(AttachmentEntity.REQUIRED_RELATIVE_PREFIX)
                val physical = File(activeGenDir, fileName)
                if (!physical.exists()) {
                    // Preserve a known missing attachment honestly, without changing the live database.
                    row.put("lifecycleState", AttachmentLifecycleState.MISSING_FILE.name)
                    continue
                }
                if (fileName !in attachmentFilesToPack) {
                    val length = physical.length()
                    require(length <= MAX_TOTAL_UNCOMPRESSED_BYTES - attachmentFilesToPack.values.sumOf { it.size.toLong() }) {
                        "حجم پیوست‌های پشتیبان بیش از سقف قابل‌بازیابی است."
                    }
                    val bytes = readArchiveFileBounded(physical)
                    attachmentFilesToPack[fileName] = bytes
                    attachmentChecksums[fileName] = sha256Hex(bytes)
                }
            }

            val rowCounts = JSONObject()
            for (tableName in EXPORT_TABLE_ORDER) {
                rowCounts.put(tableName, dbDump.getJSONArray(tableName).length())
            }

            val manifest = JSONObject().apply {
                put("formatVersion", HdfbakHeader.CURRENT_FORMAT_VERSION.toInt())
                put("schemaVersion", HadafmandDatabase.SCHEMA_VERSION)
                put("createdAtUtcMillis", nowUtcMillisProvider())
                put("sourceGenerationId", metadata.activeAttachmentGenerationId)
                put("tableRowCounts", rowCounts)
                put("overlayCount", overlays.size)
                put("researchProjectCount", researchProjects.size)
                put("auditEntryCount", auditEntries.size)
                put("attachmentChecksums", JSONObject(attachmentChecksums as Map<*, *>))
                timetableImageExport?.let { (present, bytes) ->
                    put("timetableImageFileName", present.metadata.fileName)
                    put("timetableImageSha256", sha256Hex(bytes))
                }
                activeHolidayPackBytes?.let { bytes ->
                    put("officialHolidayPackSha256", sha256Hex(bytes))
                }
            }

            val auxiliaryJson = JSONObject().apply {
                put("themeMode", themeMode.storageValue)
                put("studyPreferences", JSONObject().apply {
                    put("schoolName", studyPrefs.schoolName ?: JSONObject.NULL)
                    put("preferredStudyStartMinuteOfDay", studyPrefs.preferredStudyStartMinuteOfDay)
                    put("preferredStudyEndMinuteOfDay", studyPrefs.preferredStudyEndMinuteOfDay)
                })
                put("calendarOverlays", JSONArray().apply {
                    overlays.forEach { o ->
                        put(
                            JSONObject().apply {
                                put("id", o.id)
                                put("jalaliDateInt", o.jalaliDateInt)
                                put("layer", o.layer.name)
                                put("title", o.title)
                                put("notes", o.notes ?: JSONObject.NULL)
                                put("createdAtUtcMillis", o.createdAtUtcMillis)
                            }
                        )
                    }
                })
                put("auditEntries", JSONArray().apply {
                    auditEntries.forEach { a ->
                        put(
                            JSONObject().apply {
                                put("id", a.id)
                                put("operationType", a.operationType)
                                put("entityType", a.entityType)
                                put("entityId", a.entityId ?: JSONObject.NULL)
                                put("summaryFa", a.summaryFa)
                                put("beforeStateJson", a.beforeStateJson ?: JSONObject.NULL)
                                put("afterStateJson", a.afterStateJson ?: JSONObject.NULL)
                                put("actorSource", a.actorSource.name)
                                put("executionStatus", a.executionStatus.name)
                                put("createdAtUtcMillis", a.createdAtUtcMillis)
                                put("undoneAtUtcMillis", a.undoneAtUtcMillis ?: JSONObject.NULL)
                            }
                        )
                    }
                })
                put("researchProjects", JSONArray().apply {
                    researchProjects.forEach { p ->
                        put(JSONObject(researchStore.exportProjectPackJson(p)).getJSONObject("project"))
                    }
                })
                monthlyCheckSettings?.let { mcs ->
                    put("monthlyCalendarCheck", JSONObject().apply {
                        put("isEnabled", mcs.isEnabled)
                        put("lastCheckedAtUtcMillis", mcs.lastCheckedAtUtcMillis ?: JSONObject.NULL)
                        put("lastCheckSummary", mcs.lastCheckSummary ?: JSONObject.NULL)
                    })
                }
                timetableImageExport?.let { (available, _) ->
                    put("timetableImage", JSONObject().apply {
                        put("fileName", available.metadata.fileName)
                        put("mimeType", available.metadata.mimeType)
                        put("sha256Hex", available.metadata.sha256Hex)
                    })
                }
                put("hasOfficialHolidayPack", activeHolidayPackBytes != null)
            }

            val entries = linkedMapOf(
                ENTRY_MANIFEST to manifest.toString().toByteArray(StandardCharsets.UTF_8),
                ENTRY_DATABASE to dbDump.toString().toByteArray(StandardCharsets.UTF_8),
                ENTRY_AUXILIARY to auxiliaryJson.toString().toByteArray(StandardCharsets.UTF_8)
            )
            attachmentFilesToPack.forEach { (name, bytes) -> entries["$ENTRY_ATTACHMENTS_PREFIX$name"] = bytes }
            timetableImageExport?.let { (present, bytes) -> entries["$ENTRY_TIMETABLE_PREFIX${present.metadata.fileName}"] = bytes }
            activeHolidayPackBytes?.let { entries[ENTRY_OFFICIAL_HOLIDAY_PACK] = it }
            validateArchiveBudget(entries.mapValues { it.value.size.toLong() })
            preflightArchive(entries)
            val zipOutBytes = ByteArrayOutputStream()
            ZipOutputStream(zipOutBytes).use { zos ->
                entries.forEach { (name, bytes) -> writeZipEntry(zos, name, bytes) }
            }

            HdfbakFormat.encrypt(
                plaintextZipBytes = zipOutBytes.toByteArray(),
                passphrase = passphrase,
                iterations = kdfIterations
            )
        }
    }

    /**
     * Non-destructive inspection & security validation of a `.hdfbak` archive.
     * Displays manifest summary to the student BEFORE any destructive restore occurs.
     */
    suspend fun inspectBackup(
        encryptedBytes: ByteArray,
        passphrase: CharArray
    ): BackupPreview = withContext(ioDispatcher) {
        val (header, zipBytes) = HdfbakFormat.decrypt(encryptedBytes, passphrase)
        val unpacked = unpackAndValidateZipStrict(zipBytes)
        val validated = preflightArchive(unpacked)
        val manifest = validated.manifest
        val countsMap = validated.rowCounts
        val checksumsObj = manifest.getJSONObject("attachmentChecksums")

        BackupPreview(
            formatVersion = manifest.getInt("formatVersion"),
            schemaVersion = manifest.getInt("schemaVersion"),
            createdAtUtcMillis = manifest.getLong("createdAtUtcMillis"),
            kdfIterations = header.iterations,
            tableRowCounts = countsMap,
            attachmentFileCount = checksumsObj.length(),
            overlayCount = manifest.optInt("overlayCount", 0),
            researchProjectCount = manifest.optInt("researchProjectCount", 0),
            auditEntryCount = manifest.optInt("auditEntryCount", 0)
        )
    }

    /**
     * Generational, crash-safe restore of a verified `.hdfbak` archive.
     */
    suspend fun restoreBackup(
        encryptedBytes: ByteArray,
        passphrase: CharArray,
        simulateCrashBeforeDbCommit: Boolean = false,
        simulateCrashAfterDbCommitBeforeAuxiliary: Boolean = false,
        simulateCrashAfterDbCommitBeforeCleanup: Boolean = false
    ): BackupRestoreResult = withContext(ioDispatcher) {
        val (_, zipBytes) = HdfbakFormat.decrypt(encryptedBytes, passphrase)
        val unpacked = unpackAndValidateZipStrict(zipBytes)
        val validated = preflightArchive(unpacked)
        val manifest = validated.manifest
        val dbDump = validated.database
        val auxiliary = validated.auxiliary
        val checksumsObj = manifest.getJSONObject("attachmentChecksums")

        attachmentStorageManager.withStorageLock {
            check(!recoveryMarkerFile().exists()) { "بازیابی قبلی هنوز نهایی نشده است؛ ابتدا بررسی سلامت را اجرا کنید." }
            val previousGenerationId = metadataRepository.getMetadata()?.activeAttachmentGenerationId
            val targetGenerationId = UUID.randomUUID().toString()
            val stagingDir = File(File(cacheRootDir, RESTORE_STAGING_DIR), targetGenerationId)
            val targetGenDir = attachmentStorageManager.resolveGenerationDir(targetGenerationId)

            writeRecoveryMarker(
                PendingRestoreMarker(
                    previousGenerationId = previousGenerationId,
                    targetGenerationId = targetGenerationId,
                    stage = RestoreMarkerStage.PRE_DB_COMMIT,
                    createdAtUtcMillis = nowUtcMillisProvider()
                )
            )

            try {
                // 1. Stage attachments to cacheDir/restore_staging/<targetGenId> and verify manifest SHA-256
                if (stagingDir.exists()) stagingDir.deleteRecursively()
                stagingDir.mkdirs()

                val expectedFiles = LinkedHashMap<String, String>()
                val keys = checksumsObj.keys()
                while (keys.hasNext()) {
                    val fileName = keys.next()
                    AttachmentEntity.validateRelativeFilePathFormat(
                        relativeFilePath = "${AttachmentEntity.REQUIRED_RELATIVE_PREFIX}$fileName",
                        activeGenerationId = targetGenerationId
                    )
                    val expectedSha = checksumsObj.getString(fileName).lowercase()
                    val entryBytes = unpacked["$ENTRY_ATTACHMENTS_PREFIX$fileName"]
                        ?: throw IOException("فایل پیوست '$fileName' در آرشیو یافت نشد.")
                    val actualSha = sha256Hex(entryBytes)
                    if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                        throw IOException("عدم تطابق SHA-256 فایل پیوست '$fileName' در مرحله استخراج.")
                    }
                    val stagedFile = File(stagingDir, fileName)
                    FileOutputStream(stagedFile).use { fos ->
                        fos.write(entryBytes)
                        fos.flush()
                        fos.fd.sync()
                    }
                    expectedFiles[fileName] = expectedSha
                }

                // 2. Copy staged attachments -> filesDir/attachments/<targetGenId> with fd.sync() + POST-COPY SHA-256 RE-HASH
                for ((fileName, expectedSha) in expectedFiles) {
                    val src = File(stagingDir, fileName)
                    val dst = File(targetGenDir, fileName)
                    FileInputStream(src).use { fis ->
                        FileOutputStream(dst).use { fos ->
                            fis.copyTo(fos)
                            fos.flush()
                            fos.fd.sync()
                        }
                    }
                    val copiedSha = sha256FileHex(dst)
                    if (!copiedSha.equals(expectedSha, ignoreCase = true)) {
                        throw IOException("تأیید مجدد SHA-256 فایل کپی‌شده '$fileName' ناموفق بود.")
                    }
                }

                // 2b. Verify & durably stage auxiliary payload (auxiliary.json, timetable image, holiday pack)
                // inside filesDir/restore_recovery/ BEFORE Room commit so crashes between DB commit and
                // auxiliary restore can be deterministically replayed on startup (HIGH-02).
                val timetableBytes = extractAndVerifyTimetableImageBytes(manifest, unpacked)
                val holidayPackBytes = extractAndVerifyHolidayPackBytes(manifest, unpacked)
                val durableAuxDir = stageDurableAuxiliaryPayload(
                    targetGenerationId = targetGenerationId,
                    auxiliaryBytes = unpacked.getValue(ENTRY_AUXILIARY),
                    timetableImageFileName = manifest.optString("timetableImageFileName").takeIf { it.isNotBlank() },
                    timetableBytes = timetableBytes,
                    holidayPackBytes = holidayPackBytes,
                    manifestBytes = unpacked.getValue(ENTRY_MANIFEST)
                )

                if (simulateCrashBeforeDbCommit) {
                    throw SimulatedRestoreCrashException("Simulated crash before Room DB commit")
                }

                // 3. Atomic Room transaction replacing all 11 tables + activeAttachmentGenerationId + Integrity + FK check
                val restoredCounts = restoreAllTablesAtomically(
                    dbDump = dbDump,
                    targetGenerationId = targetGenerationId
                )

                // 3b. Immediately record AUXILIARY_PENDING marker after DB commit so crash recovery replays auxiliary stores
                writeRecoveryMarker(
                    PendingRestoreMarker(
                        previousGenerationId = previousGenerationId,
                        targetGenerationId = targetGenerationId,
                        stage = RestoreMarkerStage.AUXILIARY_PENDING,
                        createdAtUtcMillis = nowUtcMillisProvider()
                    )
                )

                if (simulateCrashAfterDbCommitBeforeAuxiliary) {
                    throw SimulatedRestoreCrashException("Simulated crash after Room DB commit before auxiliary restore")
                }

                // 4. Restore auxiliary stores (DataStores, overlays, research, audit, timetable image, holiday pack)
                //    and immediately synchronize SchoolClock with the restored system_metadata.schoolTimeZoneId.
                restoreAuxiliaryStores(
                    auxiliary = auxiliary,
                    timetableImageBytes = timetableBytes,
                    holidayPackBytes = holidayPackBytes
                )
                metadataRepository.restorePersistedSchoolTimeZone()

                // 5. Mark POST_DB_COMMIT before deleting old generation
                writeRecoveryMarker(
                    PendingRestoreMarker(
                        previousGenerationId = previousGenerationId,
                        targetGenerationId = targetGenerationId,
                        stage = RestoreMarkerStage.POST_DB_COMMIT,
                        createdAtUtcMillis = nowUtcMillisProvider()
                    )
                )

                if (simulateCrashAfterDbCommitBeforeCleanup) {
                    throw SimulatedRestoreCrashException("Simulated crash after Room DB commit before cleanup")
                }

                // 6. Verify committed generation health BEFORE deleting old generation
                verifyCommittedGenerationHealth(targetGenerationId, expectedFiles)
                val cleanedPrevious = cleanupOldGenerationIfSafe(
                    previousGenerationId = previousGenerationId,
                    committedGenerationId = targetGenerationId
                )
                check(previousGenerationId == null || previousGenerationId == targetGenerationId || cleanedPrevious) {
                    "حذف نسل قبلی کامل نشد؛ نشانگر بازیابی حفظ شد."
                }
                stagingDir.deleteRecursively()
                deleteRecoveryMarker()
                durableAuxDir.deleteRecursively()

                BackupRestoreResult(
                    restoredGenerationId = targetGenerationId,
                    previousGenerationId = previousGenerationId,
                    restoredTableRowCounts = restoredCounts,
                    restoredAttachmentCount = expectedFiles.size,
                    previousGenerationCleaned = cleanedPrevious
                )
            } catch (e: SimulatedRestoreCrashException) {
                throw e
            } catch (e: Throwable) {
                // Roll back uncommitted target generation if DB did NOT switch to it
                val committedGen = metadataRepository.getMetadata()?.activeAttachmentGenerationId
                if (committedGen == previousGenerationId) {
                    val targetDeleted = !targetGenDir.exists() || targetGenDir.deleteRecursively()
                    if (targetDeleted) {
                        stagingDir.deleteRecursively()
                        durableAuxiliaryStagingDir(targetGenerationId).deleteRecursively()
                        deleteRecoveryMarker()
                    }
                }
                throw e
            }
        }
    }

    /**
     * Deterministic startup crash-recovery routine for interrupted restores.
     * - If DB still points to `previousGenerationId`: safely deletes uncommitted `targetGenerationId` + staging.
     * - If DB points to `targetGenerationId`: verifies target generation health before deleting `previousGenerationId`.
     */
    suspend fun reconcileInterruptedRestoreOnStartup(): RestoreRecoveryReport = withContext(ioDispatcher) {
        attachmentStorageManager.withStorageLock {
            val marker = readRecoveryMarker() ?: return@withStorageLock RestoreRecoveryReport(
                hadInterruptedRestore = false
            )
            val liveGenId = metadataRepository.getMetadata()?.activeAttachmentGenerationId
            val stagingDir = File(File(cacheRootDir, RESTORE_STAGING_DIR), marker.targetGenerationId)
            val durableAuxDir = durableAuxiliaryStagingDir(marker.targetGenerationId)
            if (liveGenId == marker.targetGenerationId) {
                // Any missing/corrupt payload or store failure must leave the marker and old generation intact.
                val payload = readDurableRecoveryPayload(durableAuxDir)
                verifyCommittedGenerationHealth(liveGenId, payload.attachmentChecksums)
                if (marker.stage != RestoreMarkerStage.POST_DB_COMMIT) {
                    restoreAuxiliaryStores(payload.auxiliary, payload.timetableBytes, payload.holidayBytes)
                    metadataRepository.restorePersistedSchoolTimeZone()
                    writeRecoveryMarker(marker.copy(stage = RestoreMarkerStage.POST_DB_COMMIT))
                } else {
                    metadataRepository.restorePersistedSchoolTimeZone()
                }
                verifyCommittedGenerationHealth(liveGenId, payload.attachmentChecksums)
                val cleanedOld = cleanupOldGenerationIfSafe(marker.previousGenerationId, liveGenId)
                check(marker.previousGenerationId == null || marker.previousGenerationId == liveGenId || cleanedOld) {
                    "پاک‌سازی نسل قبلی کامل نشد؛ اطلاعات بازیابی حفظ شد."
                }
                stagingDir.deleteRecursively()
                deleteRecoveryMarker()
                durableAuxDir.deleteRecursively()
                RestoreRecoveryReport(
                    hadInterruptedRestore = true,
                    cleanedOldGenerationAfterCommit = cleanedOld,
                    messageFa = "بازیابی ناتمام پس از بررسی هش فایل‌ها و ثبت موفق تنظیمات نهایی شد."
                )
            } else {
                check(liveGenId == marker.previousGenerationId) { "نسل فعال با نشانگر بازیابی سازگار نیست؛ هیچ فایلی حذف نشد." }
                val uncommittedDir = generationDirWithoutCreating(marker.targetGenerationId)
                val cleaned = !uncommittedDir.exists() || uncommittedDir.deleteRecursively()
                check(cleaned) { "حذف نسل ثبت‌نشده ممکن نشد؛ نشانگر بازیابی حفظ شد." }
                stagingDir.deleteRecursively()
                deleteRecoveryMarker()
                durableAuxDir.deleteRecursively()
                RestoreRecoveryReport(
                    hadInterruptedRestore = true,
                    cleanedUncommittedGeneration = cleaned,
                    messageFa = "فایل‌های نیمه‌تمام بازیابی ناموفق قبلی پاک‌سازی شد و داده‌های فعلی دست‌نخورده ماندند."
                )
            }
        }
    }

    private suspend fun dumpAllTablesInTransaction(): JSONObject = database.withTransaction {
        val db = database.openHelper.readableDatabase
        val root = JSONObject()
        for (table in EXPORT_TABLE_ORDER) {
            val query = when (table) {
                "attachments" -> """
                    SELECT * FROM attachments
                    WHERE lifecycleState IN ('ACTIVE', 'MISSING_FILE')
                      AND ((CASE WHEN assignmentId IS NOT NULL THEN 1 ELSE 0 END) +
                           (CASE WHEN examId IS NOT NULL THEN 1 ELSE 0 END) +
                           (CASE WHEN classSessionId IS NOT NULL THEN 1 ELSE 0 END) +
                           (CASE WHEN studyPlanId IS NOT NULL THEN 1 ELSE 0 END)) = 1
                """.trimIndent()
                "reminders" -> """
                    SELECT * FROM reminders
                    WHERE ((CASE WHEN assignmentId IS NOT NULL THEN 1 ELSE 0 END) +
                           (CASE WHEN examId IS NOT NULL THEN 1 ELSE 0 END) +
                           (CASE WHEN planItemId IS NOT NULL THEN 1 ELSE 0 END)) = 1
                """.trimIndent()
                else -> "SELECT * FROM $table"
            }
            root.put(table, queryTableToJsonArray(db, query))
        }
        root
    }

    private fun queryTableToJsonArray(db: SupportSQLiteDatabase, sql: String): JSONArray {
        val arr = JSONArray()
        db.query(sql).use { cursor ->
            val colCount = cursor.columnCount
            val colNames = Array(colCount) { cursor.getColumnName(it) }
            while (cursor.moveToNext()) {
                val obj = JSONObject()
                for (i in 0 until colCount) {
                    when (cursor.getType(i)) {
                        Cursor.FIELD_TYPE_NULL -> obj.put(colNames[i], JSONObject.NULL)
                        Cursor.FIELD_TYPE_INTEGER -> obj.put(colNames[i], cursor.getLong(i))
                        Cursor.FIELD_TYPE_FLOAT -> obj.put(colNames[i], cursor.getDouble(i))
                        Cursor.FIELD_TYPE_STRING -> obj.put(colNames[i], cursor.getString(i))
                        Cursor.FIELD_TYPE_BLOB -> obj.put(
                            colNames[i],
                            TimetableImageStore.bytesToLowercaseHex(cursor.getBlob(i))
                        )
                    }
                }
                arr.put(obj)
            }
        }
        return arr
    }

    private suspend fun restoreAllTablesAtomically(
        dbDump: JSONObject,
        targetGenerationId: String
    ): Map<String, Int> = database.withTransaction {
        val db = database.openHelper.writableDatabase
        val counts = LinkedHashMap<String, Int>()

        // Clear tables in strict child-to-parent order
        for (table in DELETE_TABLE_ORDER) {
            db.execSQL("DELETE FROM $table")
        }

        // Insert tables in strict parent-to-child order
        for (table in EXPORT_TABLE_ORDER) {
            val rows = dbDump.getJSONArray(table)
            val columns = TABLE_COLUMNS.getValue(table)
            val placeholders = columns.joinToString(",") { "?" }
            val colList = columns.joinToString(",")
            val insertSql = "INSERT INTO $table ($colList) VALUES ($placeholders)"

            var insertedCount = 0
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val args = Array<Any?>(columns.size) { idx ->
                    val col = columns[idx]
                    if (table == "system_metadata" && col == "activeAttachmentGenerationId") {
                        targetGenerationId
                    } else if (!row.has(col) || row.isNull(col)) {
                        null
                    } else {
                        row.get(col)
                    }
                }
                db.execSQL(insertSql, args)
                insertedCount++
            }
            counts[table] = insertedCount
        }

        // Re-install all 18 triggers & 2 partial unique indexes idempotently and verify FK integrity
        HadafmandDatabaseIntegrity.install(db)
        db.query("PRAGMA foreign_key_check").use { cursor ->
            if (cursor.moveToFirst()) {
                throw IllegalStateException("خطای یکپارچگی کلید خارجی پس از بازیابی پایگاه داده.")
            }
        }
        counts
    }

    private suspend fun restoreAuxiliaryStores(
        auxiliary: JSONObject,
        timetableImageBytes: ByteArray? = null,
        holidayPackBytes: ByteArray? = null
    ) {
        val themeStr = auxiliary.optString("themeMode", AppThemeMode.SYSTEM.storageValue)
        themePreferencesRepository.setThemeMode(AppThemeMode.fromStorageValue(themeStr))

        auxiliary.optJSONObject("studyPreferences")?.let { sp ->
            val schoolName = sp.optString("schoolName").takeIf { sp.has("schoolName") && !sp.isNull("schoolName") && it.isNotBlank() }
            val startMin = sp.optInt("preferredStudyStartMinuteOfDay", StudyPreferences.DEFAULT_STUDY_START_MINUTE_OF_DAY)
            val endMin = sp.optInt("preferredStudyEndMinuteOfDay", StudyPreferences.DEFAULT_STUDY_END_MINUTE_OF_DAY)
            studyPreferencesRepository.saveStudyPreferences(
                StudyPreferences(
                    schoolName = schoolName,
                    preferredStudyStartMinuteOfDay = startMin,
                    preferredStudyEndMinuteOfDay = endMin
                )
            )
        }

        val overlaysArr = auxiliary.optJSONArray("calendarOverlays")
        val overlays = buildList {
            if (overlaysArr != null) {
                for (i in 0 until overlaysArr.length()) {
                    val obj = overlaysArr.optJSONObject(i) ?: continue
                    val layer = runCatching { CalendarHolidayLayer.valueOf(obj.optString("layer")) }.getOrNull() ?: continue
                    if (layer == CalendarHolidayLayer.NATIONAL_OFFICIAL) continue
                    add(
                        CalendarDayOverlay(
                            id = obj.optString("id").ifBlank { "ovl_${UUID.randomUUID().toString().replace("-", "").take(16)}" },
                            jalaliDateInt = obj.getInt("jalaliDateInt"),
                            layer = layer,
                            title = obj.optString("title").ifBlank { obj.optString("titleFa") },
                            notes = obj.optString("notes").takeIf { obj.has("notes") && !obj.isNull("notes") && it.isNotBlank() }
                                ?: obj.optString("noteFa").takeIf { obj.has("noteFa") && !obj.isNull("noteFa") && it.isNotBlank() },
                            createdAtUtcMillis = obj.optLong("createdAtUtcMillis", nowUtcMillisProvider())
                        )
                    )
                }
            }
        }
        calendarOverlayStore.replaceAllOverlaysForRestore(overlays)

        val auditArr = auxiliary.optJSONArray("auditEntries")
        val audits = buildList {
            if (auditArr != null) {
                for (i in 0 until auditArr.length()) {
                    val obj = auditArr.optJSONObject(i) ?: continue
                    add(
                        OperationAuditEntry(
                            id = obj.optString("id", UUID.randomUUID().toString()),
                            operationType = obj.optString("operationType"),
                            entityType = obj.optString("entityType"),
                            entityId = if (obj.has("entityId") && !obj.isNull("entityId")) obj.optLong("entityId") else null,
                            summaryFa = obj.optString("summaryFa"),
                            beforeStateJson = obj.optString("beforeStateJson").takeIf { obj.has("beforeStateJson") && !obj.isNull("beforeStateJson") },
                            afterStateJson = obj.optString("afterStateJson").takeIf { obj.has("afterStateJson") && !obj.isNull("afterStateJson") },
                            actorSource = runCatching { AuditActorSource.valueOf(obj.optString("actorSource")) }.getOrDefault(AuditActorSource.USER_UI),
                            executionStatus = runCatching { AuditExecutionStatus.valueOf(obj.optString("executionStatus")) }.getOrDefault(AuditExecutionStatus.COMMITTED),
                            createdAtUtcMillis = obj.optLong("createdAtUtcMillis"),
                            undoneAtUtcMillis = if (obj.has("undoneAtUtcMillis") && !obj.isNull("undoneAtUtcMillis")) obj.optLong("undoneAtUtcMillis") else null
                        )
                    )
                }
            }
        }
        operationAuditStore.replaceAll(audits)

        val researchArr = auxiliary.optJSONArray("researchProjects")
        val projects = buildList {
            if (researchArr != null) {
                for (i in 0 until researchArr.length()) {
                    val obj = researchArr.optJSONObject(i) ?: continue
                    val wrapper = JSONObject().apply {
                        put("packType", "hadafmand_research_pack_v1")
                        put("project", obj)
                    }
                    runCatching { researchStore.parseProjectPackJson(wrapper.toString()) }.getOrNull()?.let(::add)
                }
            }
        }
        researchStore.replaceAll(projects)

        // Restore MonthlyCalendarCheckManager DataStore settings if present
        val monthlyObj = auxiliary.optJSONObject("monthlyCalendarCheck")
        if (monthlyObj != null && monthlyCalendarCheckManager != null) {
            val restoredSettings = MonthlyCalendarCheckSettings(
                isEnabled = monthlyObj.optBoolean("isEnabled", false),
                lastCheckedAtUtcMillis = if (monthlyObj.has("lastCheckedAtUtcMillis") && !monthlyObj.isNull("lastCheckedAtUtcMillis")) {
                    monthlyObj.optLong("lastCheckedAtUtcMillis")
                } else {
                    null
                },
                lastCheckSummary = monthlyObj.optString("lastCheckSummary").takeIf {
                    monthlyObj.has("lastCheckSummary") && !monthlyObj.isNull("lastCheckSummary") && it.isNotBlank()
                }
            )
            monthlyCalendarCheckManager.restoreSettingsForBackup(restoredSettings)
        }

        // Restore TimetableImageStore asset & metadata
        val ttStore = timetableImageStore
        if (ttStore != null) {
            val ttMeta = auxiliary.optJSONObject("timetableImage")
            if (timetableImageBytes != null && ttMeta != null) {
                val mimeType = ttMeta.optString("mimeType", "image/jpeg").ifBlank { "image/jpeg" }
                val source = TimetableImageSource.fromBytes(
                    bytes = timetableImageBytes,
                    declaredMimeType = mimeType
                )
                when (val result = ttStore.saveTimetableImage(source)) {
                    is TimetableImageSaveResult.Success -> Unit
                    is TimetableImageSaveResult.Failure -> throw IOException(result.message, result.cause)
                }
            } else if (!auxiliary.has("timetableImage")) {
                when (val result = ttStore.removeTimetableImage()) {
                    is TimetableImageRemoveResult.Failure -> throw IOException(result.message, result.cause)
                    else -> Unit
                }
            }
        }

        // Restore official_holidays_active.json atomically and reload OfficialHolidayPackManager
        val holidaysDir = File(filesRootDir, OfficialHolidayPackManager.DEFAULT_STORAGE_SUBDIR)
        val activeHolidayFile = File(holidaysDir, OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME)
        if (holidayPackBytes != null) {
            if (!holidaysDir.exists()) holidaysDir.mkdirs()
            val tmpFile = File(holidaysDir, "${OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME}.restore.tmp")
            FileOutputStream(tmpFile).use { fos ->
                fos.write(holidayPackBytes)
                fos.flush()
                fos.fd.sync()
            }
            if (!tmpFile.renameTo(activeHolidayFile)) {
                FileOutputStream(activeHolidayFile).use { fos ->
                    fos.write(holidayPackBytes)
                    fos.flush()
                    fos.fd.sync()
                }
                tmpFile.delete()
            }
            officialHolidayPackManager?.loadActivePack()
        } else if (auxiliary.has("hasOfficialHolidayPack") && !auxiliary.optBoolean("hasOfficialHolidayPack", false)) {
            if (activeHolidayFile.exists()) {
                activeHolidayFile.delete()
            }
            officialHolidayPackManager?.loadActivePack()
        }
    }

    private fun extractAndVerifyTimetableImageBytes(
        manifest: JSONObject,
        unpacked: Map<String, ByteArray>
    ): ByteArray? {
        val fileName = manifest.optString("timetableImageFileName", "")
        if (fileName.isBlank()) return null
        if (!TimetableImageStore.isValidTimetableFileName(fileName)) {
            throw SecurityException("نام فایل تصویر برنامه هفتگی در آرشیو نامعتبر است: '$fileName'")
        }
        val expectedSha = strictString(manifest, "timetableImageSha256").lowercase()
        require(SHA256_REGEX.matches(expectedSha)) { "هش تصویر برنامه نامعتبر است." }
        val bytes = unpacked["$ENTRY_TIMETABLE_PREFIX$fileName"]
            ?: throw IOException("فایل تصویر برنامه هفتگی '$fileName' در آرشیو یافت نشد.")
        if (!sha256Hex(bytes).equals(expectedSha, ignoreCase = true)) {
            throw IOException("عدم تطابق SHA-256 تصویر برنامه هفتگی در آرشیو پشتیبان.")
        }
        return bytes
    }

    private fun extractAndVerifyHolidayPackBytes(
        manifest: JSONObject,
        unpacked: Map<String, ByteArray>
    ): ByteArray? {
        val bytes = unpacked[ENTRY_OFFICIAL_HOLIDAY_PACK]
        if (bytes == null) {
            require(!manifest.has("officialHolidayPackSha256")) { "فایل بسته تعطیلات اعلام‌شده در پشتیبان وجود ندارد." }
            return null
        }
        val expectedSha = strictString(manifest, "officialHolidayPackSha256").lowercase()
        require(SHA256_REGEX.matches(expectedSha)) { "هش بسته تعطیلات نامعتبر است." }
        if (!sha256Hex(bytes).equals(expectedSha, ignoreCase = true)) {
            throw IOException("عدم تطابق SHA-256 بسته تعطیلات رسمی در آرشیو پشتیبان.")
        }
        return bytes
    }

    private fun durableAuxiliaryStagingDir(targetGenerationId: String): File {
        val root = File(filesRootDir, RESTORE_RECOVERY_DIR)
        return File(root, "staged_aux_$targetGenerationId")
    }

    private fun stageDurableAuxiliaryPayload(
        targetGenerationId: String,
        auxiliaryBytes: ByteArray,
        timetableImageFileName: String?,
        timetableBytes: ByteArray?,
        holidayPackBytes: ByteArray?,
        manifestBytes: ByteArray
    ): File {
        val dir = durableAuxiliaryStagingDir(targetGenerationId)
        check(!dir.exists()) { "مسیر بازیابی از قبل وجود دارد." }
        check(dir.mkdirs()) { "ایجاد مسیر پایدار بازیابی ممکن نشد." }
        val files = linkedMapOf(ENTRY_AUXILIARY to auxiliaryBytes, ENTRY_MANIFEST to manifestBytes)
        if (timetableBytes != null && !timetableImageFileName.isNullOrBlank()) files["timetable_image.bin"] = timetableBytes
        if (holidayPackBytes != null) files[OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME] = holidayPackBytes
        val hashes = JSONObject()
        files.forEach { (name, bytes) ->
            writeBytesDurable(File(dir, name), bytes)
            hashes.put(name, sha256Hex(bytes))
        }
        writeBytesDurable(File(dir, RECOVERY_INTEGRITY_FILE), hashes.toString().toByteArray(StandardCharsets.UTF_8))
        return dir
    }

    private data class RecoveryPayload(
        val auxiliary: JSONObject,
        val timetableBytes: ByteArray?,
        val holidayBytes: ByteArray?,
        val attachmentChecksums: Map<String, String>
    )

    private fun readDurableRecoveryPayload(dir: File): RecoveryPayload {
        require(dir.isDirectory) { "فایل‌های پایدار بازیابی در دسترس نیستند؛ نسل قبلی حفظ شد." }
        val hashes = JSONObject(String(readArchiveFileBounded(File(dir, RECOVERY_INTEGRITY_FILE)), StandardCharsets.UTF_8))
        val allowed = setOf(ENTRY_AUXILIARY, ENTRY_MANIFEST, "timetable_image.bin", OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME)
        val names = hashes.keys().asSequence().toSet()
        require(names.all { it in allowed } && ENTRY_AUXILIARY in names && ENTRY_MANIFEST in names)
        val bytes = names.associateWith { name ->
            val content = readArchiveFileBounded(File(dir, name))
            val hash = strictString(hashes, name)
            require(SHA256_REGEX.matches(hash) && sha256Hex(content).equals(hash, true)) { "فایل پایدار بازیابی آسیب دیده است؛ نسل قبلی حفظ شد." }
            content
        }
        val manifest = JSONObject(String(bytes.getValue(ENTRY_MANIFEST), StandardCharsets.UTF_8))
        validateManifestCompatibility(manifest)
        val auxiliary = JSONObject(String(bytes.getValue(ENTRY_AUXILIARY), StandardCharsets.UTF_8))
        val timetable = bytes["timetable_image.bin"]
        val holiday = bytes[OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME]
        val recoveryEntries = mutableMapOf<String, ByteArray>()
        if (timetable != null) recoveryEntries["$ENTRY_TIMETABLE_PREFIX${strictString(manifest, "timetableImageFileName")}"] = timetable
        if (holiday != null) recoveryEntries[ENTRY_OFFICIAL_HOLIDAY_PACK] = holiday
        extractAndVerifyTimetableImageBytes(manifest, recoveryEntries)
        extractAndVerifyHolidayPackBytes(manifest, recoveryEntries)
        if (holiday != null) {
            require(HolidayPackParser.parseAndValidate(holiday, HolidayPackSource.IMPORTED_STORAGE).leapYearOverrides.isEmpty())
        }
        validateAuxiliaryPayload(auxiliary, manifest, JalaliCalendarEngine(), timetable, holiday)
        val checksums = requireObject(manifest, "attachmentChecksums")
        val expected = checksums.keys().asSequence().associateWith { name ->
            AttachmentEntity.validateRelativeFilePathFormat("${AttachmentEntity.REQUIRED_RELATIVE_PREFIX}$name")
            strictString(checksums, name).also { require(SHA256_REGEX.matches(it)) }
        }
        return RecoveryPayload(auxiliary, timetable, holiday, expected)
    }

    private fun writeBytesDurable(target: File, bytes: ByteArray) {
        FileOutputStream(target).use { fos ->
            fos.write(bytes)
            fos.flush()
            fos.fd.sync()
        }
    }

    private fun verifyCommittedGenerationHealth(
        targetGenerationId: String,
        expectedFiles: Map<String, String>
    ) {
        val dir = generationDirWithoutCreating(targetGenerationId)
        require(dir.isDirectory) { "نسل ثبت‌شدهٔ پیوست‌ها وجود ندارد؛ نسل قبلی حفظ شد." }
        for ((fileName, expectedSha) in expectedFiles) {
            AttachmentEntity.validateRelativeFilePathFormat("${AttachmentEntity.REQUIRED_RELATIVE_PREFIX}$fileName", targetGenerationId)
            val file = File(dir, fileName).canonicalFile
            require(file.parentFile == dir) { "مسیر پیوست از نسل فعال خارج شده است." }
            if (!file.exists() || !file.isFile) {
                throw IOException("فایل پیوست '$fileName' پس از ثبت دیتابیس در نسل فعال وجود ندارد.")
            }
            if (!sha256FileHex(file).equals(expectedSha, ignoreCase = true)) {
                throw IOException("عدم تطابق یکپارچگی فایل '$fileName' در بررسی سلامت نسل فعال.")
            }
        }
    }

    private fun cleanupOldGenerationIfSafe(
        previousGenerationId: String?,
        committedGenerationId: String
    ): Boolean {
        if (previousGenerationId.isNullOrBlank() || previousGenerationId == committedGenerationId) {
            return false
        }
        val oldDir = generationDirWithoutCreating(previousGenerationId)
        return if (oldDir.exists() && oldDir.isDirectory) {
            oldDir.deleteRecursively()
        } else {
            !oldDir.exists()
        }
    }

    private fun generationDirWithoutCreating(generationId: String): File {
        validateGenerationId(generationId)
        val root = File(filesRootDir, AttachmentStorageManager.ATTACHMENTS_ROOT_DIR_NAME).canonicalFile
        val dir = File(root, generationId).canonicalFile
        require(dir.parentFile == root) { "مسیر نسل پیوست نامعتبر است." }
        return dir
    }

    private data class ValidatedArchive(
        val manifest: JSONObject,
        val database: JSONObject,
        val auxiliary: JSONObject,
        val rowCounts: Map<String, Int>
    )

    /** No live writes: inspection, export and restore must accept exactly the same payload. */
    private fun preflightArchive(entries: Map<String, ByteArray>): ValidatedArchive {
        validateArchiveBudget(entries.mapValues { it.value.size.toLong() })
        val manifest = JSONObject(String(entries.getValue(ENTRY_MANIFEST), StandardCharsets.UTF_8))
        validateManifestCompatibility(manifest)
        val dump = JSONObject(String(entries.getValue(ENTRY_DATABASE), StandardCharsets.UTF_8))
        val auxiliary = JSONObject(String(entries.getValue(ENTRY_AUXILIARY), StandardCharsets.UTF_8))
        require(dump.keys().asSequence().toSet() == EXPORT_TABLE_ORDER.toSet()) { "جداول پشتیبان کامل یا معتبر نیستند." }
        val countsObject = requireObject(manifest, "tableRowCounts")
        require(countsObject.keys().asSequence().toSet() == EXPORT_TABLE_ORDER.toSet()) { "فهرست تعداد ردیف‌های پشتیبان نامعتبر است." }
        val holidayBytes = extractAndVerifyHolidayPackBytes(manifest, entries)
        val calendar = if (holidayBytes != null) {
            val pack = HolidayPackParser.parseAndValidate(holidayBytes, HolidayPackSource.IMPORTED_STORAGE).also {
                require(it.leapYearOverrides.isEmpty()) { "پشتیبان وارداتی اجازهٔ تغییر سال‌های کبیسه را ندارد." }
            }
            JalaliCalendarEngine(initialOverrides = pack.leapYearOverrides)
        } else JalaliCalendarEngine()
        val tables = EXPORT_TABLE_ORDER.associateWith { table ->
            val array = requireArray(dump, table)
            require(strictLong(countsObject, table) == array.length().toLong()) { "تعداد ردیف‌های جدول $table با manifest مطابقت ندارد." }
            (0 until array.length()).map { index ->
                val row = array.optJSONObject(index) ?: throw IllegalArgumentException("ردیف $table/$index باید شیء باشد.")
                require(row.keys().asSequence().toSet() == TABLE_COLUMNS.getValue(table).toSet()) { "ستون‌های ردیف $table/$index کامل یا معتبر نیستند." }
                validateEntityRow(table, BackupRow(row), calendar)
                row
            }
        }
        require(tables.getValue("system_metadata").size == 1) { "پشتیبان باید دقیقاً یک ردیف system_metadata داشته باشد." }
        require(tables.getValue("student_profile").size <= 1) { "پروفایل تکراری در پشتیبان مجاز نیست." }
        val ids = tables.mapValues { (table, rows) ->
            val values = rows.map { strictLong(it, "id") }
            require(values.all { it > 0L } && values.distinct().size == values.size) { "شناسهٔ نامعتبر یا تکراری در $table." }
            values.toSet()
        }
        val references = mapOf(
            "class_sessions" to mapOf("subjectId" to "subjects"),
            "assignments" to mapOf("subjectId" to "subjects"),
            "exams" to mapOf("subjectId" to "subjects"),
            "plan_items" to mapOf("studyPlanId" to "study_plans", "subjectId" to "subjects", "assignmentId" to "assignments", "examId" to "exams"),
            "study_sessions" to mapOf("subjectId" to "subjects", "planItemId" to "plan_items", "assignmentId" to "assignments"),
            "reminders" to mapOf("assignmentId" to "assignments", "examId" to "exams", "planItemId" to "plan_items"),
            "attachments" to mapOf("assignmentId" to "assignments", "examId" to "exams", "classSessionId" to "class_sessions", "studyPlanId" to "study_plans")
        )
        references.forEach { (table, columns) ->
            tables.getValue(table).forEach { row -> columns.forEach { (column, parent) ->
                if (!row.isNull(column)) require(strictLong(row, column) in ids.getValue(parent)) { "مرجع $table.$column در پشتیبان وجود ندارد." }
            } }
        }
        fun requireUnique(values: List<Any>) {
            require(values.distinct().size == values.size) { "قید یکتایی داده‌های پشتیبان نقض شده است." }
        }
        requireUnique(tables.getValue("subjects").filter { strictLong(it, "isArchived") == 0L }.map { AcademicRepository.normalizeSubjectTitle(strictString(it, "title")) })
        requireUnique(tables.getValue("study_plans").map { strictLong(it, "planDateJalali") to strictLong(it, "versionNumber") })
        requireUnique(tables.getValue("study_plans").filter { strictString(it, "planStatus") == StudyPlanStatus.ACTIVE.name }.map { strictLong(it, "planDateJalali") })
        requireUnique(tables.getValue("reminders").map { strictString(it, "workRequestName") })

        val checksums = requireObject(manifest, "attachmentChecksums")
        val payloadNames = entries.keys.filter { it.startsWith(ENTRY_ATTACHMENTS_PREFIX) }.map { it.removePrefix(ENTRY_ATTACHMENTS_PREFIX) }.toSet()
        require(checksums.keys().asSequence().toSet() == payloadNames) { "فهرست فایل‌ها و هش‌های پیوست مطابقت ندارد." }
        val attachmentRows = tables.getValue("attachments")
        val referencedNames = attachmentRows.map { strictString(it, "relativeFilePath").removePrefix(AttachmentEntity.REQUIRED_RELATIVE_PREFIX) }.toSet()
        require(payloadNames.all { it in referencedNames }) { "پیوست بدون رکورد در پشتیبان مجاز نیست." }
        val generation = strictString(tables.getValue("system_metadata").single(), "activeAttachmentGenerationId")
        require(strictString(manifest, "sourceGenerationId") == generation) { "شناسهٔ نسل manifest و دیتابیس مطابقت ندارد." }
        attachmentRows.forEach { row ->
            val path = AttachmentEntity.validateRelativeFilePathFormat(strictString(row, "relativeFilePath"), generation)
            val name = path.removePrefix(AttachmentEntity.REQUIRED_RELATIVE_PREFIX)
            val bytes = entries["$ENTRY_ATTACHMENTS_PREFIX$name"]
            if (bytes == null) {
                require(strictString(row, "lifecycleState") == AttachmentLifecycleState.MISSING_FILE.name) { "پیوست فعال بدون فایل معتبر استرداد نمی‌شود." }
            } else {
                val hash = strictString(checksums, name)
                require(SHA256_REGEX.matches(hash) && sha256Hex(bytes).equals(hash, true)) { "هش پیوست پشتیبان نامعتبر است." }
                require(strictString(row, "sha256Hex").equals(hash, true) && strictLong(row, "fileSizeBytes") == bytes.size.toLong()) { "اندازه یا هش رکورد پیوست با فایل مطابقت ندارد." }
            }
        }
        val timetableBytes = extractAndVerifyTimetableImageBytes(manifest, entries)
        val timetableNames = entries.keys.filter { it.startsWith(ENTRY_TIMETABLE_PREFIX) }.toSet()
        val expectedTimetableNames = if (timetableBytes == null) emptySet() else setOf("$ENTRY_TIMETABLE_PREFIX${strictString(manifest, "timetableImageFileName")}")
        require(timetableNames == expectedTimetableNames) { "فایل تصویر برنامهٔ هفتگی با manifest مطابقت ندارد." }
        validateAuxiliaryPayload(auxiliary, manifest, calendar, timetableBytes, holidayBytes)
        return ValidatedArchive(manifest, dump, auxiliary, tables.mapValues { it.value.size })
    }

    private class BackupRow(val json: JSONObject) {
        fun l(key: String): Long = strictLong(json, key)
        fun i(key: String): Int = l(key).also { require(it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) { "مقدار $key خارج از محدوده است." } }.toInt()
        fun s(key: String): String = strictString(json, key)
        fun ns(key: String): String? = if (json.isNull(key)) null else s(key)
        fun nl(key: String): Long? = if (json.isNull(key)) null else l(key)
        fun ni(key: String): Int? = if (json.isNull(key)) null else i(key)
        fun nd(key: String): Double? {
            if (json.isNull(key)) return null
            val value = json.get(key)
            require(value is Number && value.toDouble().isFinite()) { "مقدار عددی $key نامعتبر است." }
            return value.toDouble()
        }
        fun b(key: String): Boolean = l(key).also { require(it == 0L || it == 1L) { "مقدار بولی $key باید صفر یا یک باشد." } } == 1L
    }

    private fun validateEntityRow(table: String, r: BackupRow, calendar: JalaliCalendarEngine) {
        fun date(key: String) { r.ni(key)?.let { JalaliDateIntValidator.requireValid(it, calendar) } }
        when (table) {
            "system_metadata" -> {
                SystemMetadataEntity(r.i("id"), r.s("activeAttachmentGenerationId"), r.s("schoolTimeZoneId"), r.ns("activeHolidayPackVersion"), r.ns("activeHolidayPackSha256"), r.s("leapCalendarSourceVersion"), r.ns("leapCalendarSourceSha256"), r.i("schemaIntegrityVersion"), r.l("createdAtUtcMillis"), r.l("updatedAtUtcMillis"))
                validateGenerationId(r.s("activeAttachmentGenerationId"))
                SchoolClock.validateTimeZoneId(r.s("schoolTimeZoneId"))
            }
            "student_profile" -> {
                StudentProfileEntity(r.i("id"), r.s("displayName"), r.i("gradeLevel"), r.s("educationStage"), r.s("studyField"), r.i("academicYearJalali"), r.s("schoolTimeZoneId"), r.i("dailyStudyTargetMinutes"), r.l("createdAtUtcMillis"), r.l("updatedAtUtcMillis"))
                SchoolClock.validateTimeZoneId(r.s("schoolTimeZoneId"))
            }
            "subjects" -> SubjectEntity(r.l("id"), r.s("title"), r.s("colorHex"), r.ns("teacherName"), r.i("importanceWeight"), r.i("difficultyLevel"), r.b("isArchived"), r.l("createdAtUtcMillis"), r.l("updatedAtUtcMillis"))
            "class_sessions" -> {
                ClassSessionEntity(r.l("id"), r.l("subjectId"), r.i("weekdayIndex"), r.i("startMinuteOfDay"), r.i("endMinuteOfDay"), r.ns("locationOrRoom"), r.b("isRecurringWeekly"), r.ni("specificDateJalali"), r.l("createdAtUtcMillis"))
                date("specificDateJalali")
            }
            "assignments" -> {
                AssignmentEntity(r.l("id"), r.nl("subjectId"), r.s("subjectNameSnapshot"), r.s("title"), r.ns("description"), r.i("dueDateJalali"), r.ni("dueMinuteOfDay"), AssignmentPriority.valueOf(r.s("priority")), AssignmentStatus.valueOf(r.s("status")), r.ni("estimatedMinutes"), r.ni("actualMinutes"), r.nl("completedAtUtcMillis"), r.l("createdAtUtcMillis"), r.l("updatedAtUtcMillis"))
                date("dueDateJalali")
            }
            "exams" -> {
                ExamEntity(r.l("id"), r.nl("subjectId"), r.s("subjectNameSnapshot"), r.s("title"), r.ns("syllabusNotes"), r.i("examDateJalali"), r.ni("startMinuteOfDay"), r.ni("durationMinutes"), ExamType.valueOf(r.s("examType")), r.nd("scoreObtained"), r.nd("maxScore"), r.l("createdAtUtcMillis"), r.l("updatedAtUtcMillis"))
                date("examDateJalali")
            }
            "study_plans" -> {
                StudyPlanEntity(r.l("id"), r.i("planDateJalali"), r.i("versionNumber"), StudyPlanType.valueOf(r.s("planType")), StudyPlanStatus.valueOf(r.s("planStatus")), r.ns("generationReason"), r.i("totalPlannedMinutes"), r.l("createdAtUtcMillis"), r.l("updatedAtUtcMillis"))
                date("planDateJalali")
            }
            "plan_items" -> PlanItemEntity(r.l("id"), r.l("studyPlanId"), r.nl("subjectId"), r.nl("assignmentId"), r.nl("examId"), r.s("titleSnapshot"), r.i("startMinuteOfDay"), r.i("durationMinutes"), r.i("itemOrder"), PlanItemStatus.valueOf(r.s("itemStatus")), r.ns("notes"))
            "study_sessions" -> {
                StudySessionEntity(r.l("id"), r.nl("subjectId"), r.nl("planItemId"), r.nl("assignmentId"), r.i("sessionDateJalali"), r.s("subjectNameSnapshot"), r.l("startedAtUtcMillis"), r.l("endedAtUtcMillis"), r.i("focusedMinutes"), r.ni("selfFocusRating"), r.ns("notes"))
                date("sessionDateJalali")
            }
            "reminders" -> {
                ReminderEntity(r.l("id"), r.nl("assignmentId"), r.nl("examId"), r.nl("planItemId"), r.s("title"), r.i("triggerDateJalali"), r.l("triggerAtUtcMillis"), r.s("workRequestName"), r.b("isEnabled"), r.b("isDelivered"), r.b("pendingWorkCancel"), r.l("createdAtUtcMillis"), r.l("updatedAtUtcMillis"))
                require(ReminderEntity.countOwners(r.nl("assignmentId"), r.nl("examId"), r.nl("planItemId")) == 1)
                date("triggerDateJalali")
            }
            "attachments" -> {
                AttachmentEntity(r.l("id"), r.nl("assignmentId"), r.nl("examId"), r.nl("classSessionId"), r.nl("studyPlanId"), r.s("relativeFilePath"), r.s("mimeType"), r.l("fileSizeBytes"), r.s("sha256Hex"), AttachmentLifecycleState.valueOf(r.s("lifecycleState")), r.l("createdAtUtcMillis"), r.l("updatedAtUtcMillis"))
                require(AttachmentEntity.countOwners(r.nl("assignmentId"), r.nl("examId"), r.nl("classSessionId"), r.nl("studyPlanId")) == 1)
            }
        }
    }

    private fun validateAuxiliaryPayload(auxiliary: JSONObject, manifest: JSONObject, calendar: JalaliCalendarEngine, timetable: ByteArray?, holiday: ByteArray?) {
        require(AppThemeMode.entries.any { it.storageValue == strictString(auxiliary, "themeMode") }) { "حالت نمایش پشتیبان نامعتبر است." }
        val sp = BackupRow(requireObject(auxiliary, "studyPreferences"))
        StudyPreferences(sp.ns("schoolName"), sp.i("preferredStudyStartMinuteOfDay"), sp.i("preferredStudyEndMinuteOfDay"))
        fun objects(key: String, countKey: String): List<JSONObject> {
            val a = requireArray(auxiliary, key)
            require(strictLong(manifest, countKey) == a.length().toLong()) { "تعداد $key با manifest مطابقت ندارد." }
            val rows = (0 until a.length()).map { a.optJSONObject(it) ?: throw IllegalArgumentException("ساختار $key نامعتبر است.") }
            val ids = rows.map { strictString(it, "id").also { id -> require(id.isNotBlank()) } }
            require(ids.distinct().size == ids.size) { "شناسهٔ تکراری در $key." }
            return rows
        }
        objects("calendarOverlays", "overlayCount").forEach { row ->
            val r = BackupRow(row)
            JalaliDateIntValidator.requireValid(r.i("jalaliDateInt"), calendar)
            require(CalendarHolidayLayer.valueOf(r.s("layer")) != CalendarHolidayLayer.NATIONAL_OFFICIAL)
            require(r.s("title").isNotBlank())
            r.ns("notes"); r.l("createdAtUtcMillis")
        }
        objects("auditEntries", "auditEntryCount").forEach { row ->
            val r = BackupRow(row)
            r.s("operationType"); r.s("entityType"); r.nl("entityId"); r.s("summaryFa")
            r.ns("beforeStateJson"); r.ns("afterStateJson"); r.l("createdAtUtcMillis"); r.nl("undoneAtUtcMillis")
            AuditActorSource.valueOf(r.s("actorSource")); AuditExecutionStatus.valueOf(r.s("executionStatus"))
        }
        objects("researchProjects", "researchProjectCount").forEach { row ->
            val r = BackupRow(row)
            r.s("topic"); r.s("researchQuestion"); r.s("scopeDescription"); r.ns("approvalDecisionNote"); r.s("structuredReportMarkdown")
            ResearchApprovalStatus.valueOf(r.s("approvalStatus"))
            require(r.l("updatedAtUtcMillis") >= r.l("createdAtUtcMillis"))
            val sources = requireArray(row, "sources")
            val sourceIds = (0 until sources.length()).map { index ->
                val s = BackupRow(sources.getJSONObject(index))
                s.s("title"); s.s("authorOrPublisher"); s.ns("year"); s.ns("referenceOrUrl"); s.ns("credibilityNote")
                s.s("id").also { require(it.isNotBlank()) }
            }
            require(sourceIds.distinct().size == sourceIds.size)
            val findings = requireArray(row, "findings")
            val findingIds = (0 until findings.length()).map { index ->
                val f = BackupRow(findings.getJSONObject(index))
                f.s("claim"); f.s("evidenceSummary"); FindingConfidenceLevel.valueOf(f.s("confidenceLevel"))
                val links = requireArray(f.json, "linkedSourceIds")
                for (j in 0 until links.length()) require(links.get(j) is String && links.getString(j) in sourceIds)
                f.s("id").also { require(it.isNotBlank()) }
            }
            require(findingIds.distinct().size == findingIds.size)
            val uncertainties = requireArray(row, "uncertainties")
            for (i in 0 until uncertainties.length()) require(uncertainties.get(i) is String)
        }
        if (auxiliary.has("monthlyCalendarCheck")) {
            val monthly = requireObject(auxiliary, "monthlyCalendarCheck")
            require(monthly.get("isEnabled") is Boolean)
            BackupRow(monthly).nl("lastCheckedAtUtcMillis"); BackupRow(monthly).ns("lastCheckSummary")
        }
        require(auxiliary.has("timetableImage") == (timetable != null)) { "متادیتای تصویر برنامه با فایل آن مطابقت ندارد." }
        if (timetable != null) {
            val meta = BackupRow(requireObject(auxiliary, "timetableImage"))
            require(meta.s("fileName") == strictString(manifest, "timetableImageFileName"))
            require(meta.s("sha256Hex").equals(sha256Hex(timetable), true))
            validateTimetableBytes(meta.s("fileName"), meta.s("mimeType"), timetable)
        }
        if (auxiliary.has("hasOfficialHolidayPack")) {
            require(auxiliary.get("hasOfficialHolidayPack") is Boolean)
            require(auxiliary.getBoolean("hasOfficialHolidayPack") == (holiday != null)) { "بسته تعطیلات پشتیبان ناقص است." }
        }
    }

    private fun validateTimetableBytes(name: String, mime: String, bytes: ByteArray) {
        val expected = TimetableImageFormat.fromMimeType(mime) ?: throw IllegalArgumentException("نوع تصویر برنامه نامعتبر است.")
        val format = when {
            bytes.size >= 3 && bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte() -> TimetableImageFormat.JPEG
            bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 13, 10, 26, 10)) -> TimetableImageFormat.PNG
            bytes.size >= 12 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" && String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP" -> TimetableImageFormat.WEBP
            else -> throw IllegalArgumentException("سرآیند تصویر برنامه نامعتبر است.")
        }
        require(format == expected && name.endsWith(".${format.fileExtension}"))
        require(bytes.size.toLong() in 1L..TimetableImageMetadata.MAX_IMAGE_SIZE_BYTES)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth in 1..TimetableImageMetadata.MAX_IMAGE_DIMENSION_PX && bounds.outHeight in 1..TimetableImageMetadata.MAX_IMAGE_DIMENSION_PX) { "تصویر برنامه خراب است یا ابعاد غیرمجاز دارد." }
    }

    private fun readArchiveFileBounded(file: File): ByteArray {
        require(file.isFile && file.length() <= MAX_SINGLE_ENTRY_BYTES) { "فایل پشتیبان از سقف امن بیشتر است یا قابل خواندن نیست." }
        return file.inputStream().use { input ->
            com.hadafmand.app.core.storage.BoundedStreamReader.readBytesBounded(input, MAX_SINGLE_ENTRY_BYTES, "فایل پشتیبان بیش از سقف امن است.")
        }
    }

    internal fun validateArchiveBudget(sizes: Map<String, Long>) {
        require(sizes.size <= MAX_ZIP_ENTRIES) { "تعداد فایل‌های پشتیبان بیش از سقف امن است." }
        var total = 0L
        sizes.forEach { (name, bytes) ->
            validateZipEntryName(name)
            require(bytes in 0L..MAX_SINGLE_ENTRY_BYTES && bytes <= MAX_TOTAL_UNCOMPRESSED_BYTES - total) { "حجم پشتیبان بیش از سقف قابل‌بازیابی است." }
            total += bytes
        }
    }

    private fun validateManifestCompatibility(manifest: JSONObject) {
        strictLong(manifest, "createdAtUtcMillis")
        val formatVersion = strictLong(manifest, "formatVersion")
        if (formatVersion != HdfbakHeader.CURRENT_FORMAT_VERSION.toLong()) {
            throw IllegalArgumentException("نسخه قالب پشتیبان ($formatVersion) پشتیبانی نمی‌شود.")
        }
        val schemaVersion = strictLong(manifest, "schemaVersion")
        if (schemaVersion != HadafmandDatabase.SCHEMA_VERSION.toLong()) {
            throw IllegalArgumentException("نسخه اسکیمای دیتابیس پشتیبان ($schemaVersion) با نسخه فعلی (${HadafmandDatabase.SCHEMA_VERSION}) ناسازگار است.")
        }
    }

    internal fun unpackAndValidateZipStrict(zipBytes: ByteArray): Map<String, ByteArray> {
        val entries = LinkedHashMap<String, ByteArray>()
        var totalUncompressed = 0L
        var entryCount = 0

        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                entryCount++
                if (entryCount > MAX_ZIP_ENTRIES) {
                    throw SecurityException("تعداد فایل‌های داخل آرشیو بیش از حد مجاز است (محافظت Zip-Bomb).")
                }
                val name = entry.name
                validateZipEntryName(name)
                if (entry.isDirectory) {
                    throw SecurityException("دایرکتوری غیرمجاز در آرشیو پشتیبان: '$name'")
                }
                if (name in entries) {
                    throw SecurityException("ورودی تکراری در آرشیو پشتیبان: '$name'")
                }

                val out = ByteArrayOutputStream()
                val buf = ByteArray(8 * 1024)
                var entryBytes = 0L
                while (true) {
                    val read = zis.read(buf)
                    if (read <= 0) break
                    entryBytes += read
                    totalUncompressed += read
                    if (entryBytes > MAX_SINGLE_ENTRY_BYTES || totalUncompressed > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                        throw SecurityException("حجم استخراج‌شده آرشیو بیش از سقف امن مجاز است (محافظت Zip-Bomb).")
                    }
                    out.write(buf, 0, read)
                }
                entries[name] = out.toByteArray()
                zis.closeEntry()
            }
        }

        if (ENTRY_MANIFEST !in entries || ENTRY_DATABASE !in entries || ENTRY_AUXILIARY !in entries) {
            throw IllegalArgumentException("فایل‌های اصلی manifest یا database در آرشیو پشتیبان وجود ندارند.")
        }
        return entries
    }

    private fun validateZipEntryName(name: String) {
        if (name.isBlank() || name.startsWith("/") || name.startsWith("\\") ||
            name.contains("..") || name.contains('\\') || name.indexOf('\u0000') >= 0
        ) {
            throw SecurityException("مسیر غیرمجاز یا حمله ZIP Slip در آرشیو شناسایی شد: '$name'")
        }
        val isCoreAllowed = name == ENTRY_MANIFEST || name == ENTRY_DATABASE || name == ENTRY_AUXILIARY
        if (isCoreAllowed) return

        if (name.startsWith(ENTRY_ATTACHMENTS_PREFIX)) {
            val fileName = name.removePrefix(ENTRY_ATTACHMENTS_PREFIX)
            AttachmentEntity.validateRelativeFilePathFormat(
                relativeFilePath = "${AttachmentEntity.REQUIRED_RELATIVE_PREFIX}$fileName"
            )
            return
        }
        if (name.startsWith(ENTRY_TIMETABLE_PREFIX)) {
            val fileName = name.removePrefix(ENTRY_TIMETABLE_PREFIX)
            if (!TimetableImageStore.isValidTimetableFileName(fileName)) {
                throw SecurityException("نام فایل تصویر برنامه هفتگی در آرشیو نامعتبر است: '$name'")
            }
            return
        }
        if (name == ENTRY_OFFICIAL_HOLIDAY_PACK) {
            return
        }
        throw SecurityException("فایل خارج از فهرست مجاز در آرشیو پشتیبان: '$name'")
    }

    private fun writeZipEntry(zos: ZipOutputStream, name: String, bytes: ByteArray) {
        val entry = ZipEntry(name)
        zos.putNextEntry(entry)
        zos.write(bytes)
        zos.closeEntry()
    }

    private enum class RestoreMarkerStage {
        PRE_DB_COMMIT,
        AUXILIARY_PENDING,
        POST_DB_COMMIT
    }

    private data class PendingRestoreMarker(
        val previousGenerationId: String?,
        val targetGenerationId: String,
        val stage: RestoreMarkerStage,
        val createdAtUtcMillis: Long
    )

    private fun recoveryMarkerFile(): File {
        val dir = File(filesRootDir, RESTORE_RECOVERY_DIR)
        if (!dir.exists()) dir.mkdirs()
        return File(dir, RECOVERY_MARKER_FILE)
    }

    private fun writeRecoveryMarker(marker: PendingRestoreMarker) {
        val file = recoveryMarkerFile()
        val payload = JSONObject().apply {
            put("previousGenerationId", marker.previousGenerationId ?: JSONObject.NULL)
            put("targetGenerationId", marker.targetGenerationId)
            put("stage", marker.stage.name)
            put("createdAtUtcMillis", marker.createdAtUtcMillis)
        }.toString().toByteArray(StandardCharsets.UTF_8)
        val tmp = File(file.parentFile, "$RECOVERY_MARKER_FILE.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(payload)
            fos.flush()
            fos.fd.sync()
        }
        if (!tmp.renameTo(file)) {
            throw IOException("ثبت اتمیک نشانگر بازیابی ناموفق بود؛ نشانگر قبلی حفظ شد.")
        }
    }

    private fun readRecoveryMarker(): PendingRestoreMarker? {
        val file = recoveryMarkerFile()
        if (!file.exists() || !file.isFile) return null
        val obj = JSONObject(String(readArchiveFileBounded(file), StandardCharsets.UTF_8))
        val previousId = if (obj.isNull("previousGenerationId")) null else strictString(obj, "previousGenerationId")
        previousId?.let(::validateGenerationId)
        val targetId = strictString(obj, "targetGenerationId").also(::validateGenerationId)
        require(previousId != targetId) { "نشانگر بازیابی نسل یکسان و نامعتبر دارد." }
        return PendingRestoreMarker(
            previousGenerationId = previousId,
            targetGenerationId = targetId,
            stage = RestoreMarkerStage.valueOf(strictString(obj, "stage")),
            createdAtUtcMillis = strictLong(obj, "createdAtUtcMillis")
        )
    }

    private fun deleteRecoveryMarker() {
        val file = recoveryMarkerFile()
        check(!file.exists() || file.delete()) { "حذف نشانگر بازیابی کامل نشد؛ اطلاعات بازیابی حفظ شد." }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        TimetableImageStore.bytesToLowercaseHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun sha256FileHex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buf = ByteArray(8 * 1024)
            while (true) {
                val read = fis.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return TimetableImageStore.bytesToLowercaseHex(digest.digest())
    }

    class SimulatedRestoreCrashException(message: String) : RuntimeException(message)

    companion object {
        private val SHA256_REGEX = Regex("^[a-fA-F0-9]{64}$")
        private const val RECOVERY_INTEGRITY_FILE = "recovery_integrity_v1.json"

        private fun strictLong(obj: JSONObject, key: String): Long {
            val value = obj.get(key)
            require(value is Int || value is Long) { "فیلد $key باید عدد صحیح باشد." }
            return (value as Number).toLong()
        }

        private fun strictString(obj: JSONObject, key: String): String {
            val value = obj.get(key)
            require(value is String) { "فیلد $key باید متن باشد." }
            return value
        }

        private fun requireObject(obj: JSONObject, key: String): JSONObject =
            obj.optJSONObject(key) ?: throw IllegalArgumentException("فیلد $key باید شیء باشد.")

        private fun requireArray(obj: JSONObject, key: String): JSONArray =
            obj.optJSONArray(key) ?: throw IllegalArgumentException("فیلد $key باید آرایه باشد.")

        private fun validateGenerationId(value: String) {
            require(value.isNotBlank() && value != "." && !value.contains("..") && !value.contains('/') && !value.contains('\\') && !value.contains('\u0000')) { "شناسهٔ نسل نامعتبر است." }
        }

        const val ENTRY_MANIFEST: String = "manifest.json"
        const val ENTRY_DATABASE: String = "database_v1.json"
        const val ENTRY_AUXILIARY: String = "auxiliary.json"
        const val ENTRY_ATTACHMENTS_PREFIX: String = "attachments/"
        const val ENTRY_TIMETABLE_PREFIX: String = "timetable/"
        const val ENTRY_OFFICIAL_HOLIDAY_PACK: String = "holidays/active_official_holidays.json"

        const val RESTORE_STAGING_DIR: String = "restore_staging"
        const val RESTORE_RECOVERY_DIR: String = "restore_recovery"
        const val RECOVERY_MARKER_FILE: String = "pending_restore.json"

        const val MAX_ZIP_ENTRIES: Int = 5_000
        const val MAX_SINGLE_ENTRY_BYTES: Long = 20L * 1024L * 1024L
        const val MAX_TOTAL_UNCOMPRESSED_BYTES: Long = 100L * 1024L * 1024L

        val EXPORT_TABLE_ORDER: List<String> = listOf(
            "system_metadata",
            "student_profile",
            "subjects",
            "class_sessions",
            "assignments",
            "exams",
            "study_plans",
            "plan_items",
            "study_sessions",
            "reminders",
            "attachments"
        )

        val DELETE_TABLE_ORDER: List<String> = EXPORT_TABLE_ORDER.reversed()

        val TABLE_COLUMNS: Map<String, List<String>> = mapOf(
            "system_metadata" to listOf(
                "id", "activeAttachmentGenerationId", "schoolTimeZoneId",
                "activeHolidayPackVersion", "activeHolidayPackSha256",
                "leapCalendarSourceVersion", "leapCalendarSourceSha256",
                "schemaIntegrityVersion", "createdAtUtcMillis", "updatedAtUtcMillis"
            ),
            "student_profile" to listOf(
                "id", "displayName", "gradeLevel", "educationStage", "studyField",
                "academicYearJalali", "schoolTimeZoneId", "dailyStudyTargetMinutes",
                "createdAtUtcMillis", "updatedAtUtcMillis"
            ),
            "subjects" to listOf(
                "id", "title", "colorHex", "teacherName", "importanceWeight",
                "difficultyLevel", "isArchived", "createdAtUtcMillis", "updatedAtUtcMillis"
            ),
            "class_sessions" to listOf(
                "id", "subjectId", "weekdayIndex", "startMinuteOfDay", "endMinuteOfDay",
                "locationOrRoom", "isRecurringWeekly", "specificDateJalali", "createdAtUtcMillis"
            ),
            "assignments" to listOf(
                "id", "subjectId", "subjectNameSnapshot", "title", "description",
                "dueDateJalali", "dueMinuteOfDay", "priority", "status",
                "estimatedMinutes", "actualMinutes", "completedAtUtcMillis",
                "createdAtUtcMillis", "updatedAtUtcMillis"
            ),
            "exams" to listOf(
                "id", "subjectId", "subjectNameSnapshot", "title", "syllabusNotes",
                "examDateJalali", "startMinuteOfDay", "durationMinutes", "examType",
                "scoreObtained", "maxScore", "createdAtUtcMillis", "updatedAtUtcMillis"
            ),
            "study_plans" to listOf(
                "id", "planDateJalali", "versionNumber", "planType", "planStatus",
                "generationReason", "totalPlannedMinutes", "createdAtUtcMillis", "updatedAtUtcMillis"
            ),
            "plan_items" to listOf(
                "id", "studyPlanId", "subjectId", "assignmentId", "examId",
                "titleSnapshot", "startMinuteOfDay", "durationMinutes", "itemOrder",
                "itemStatus", "notes"
            ),
            "study_sessions" to listOf(
                "id", "subjectId", "planItemId", "assignmentId", "sessionDateJalali",
                "subjectNameSnapshot", "startedAtUtcMillis", "endedAtUtcMillis",
                "focusedMinutes", "selfFocusRating", "notes"
            ),
            "reminders" to listOf(
                "id", "assignmentId", "examId", "planItemId", "title",
                "triggerDateJalali", "triggerAtUtcMillis", "workRequestName",
                "isEnabled", "isDelivered", "pendingWorkCancel",
                "createdAtUtcMillis", "updatedAtUtcMillis"
            ),
            "attachments" to listOf(
                "id", "assignmentId", "examId", "classSessionId", "studyPlanId",
                "relativeFilePath", "mimeType", "fileSizeBytes", "sha256Hex",
                "lifecycleState", "createdAtUtcMillis", "updatedAtUtcMillis"
            )
        )
    }
}
