package com.hadafmand.app.core.backup

import android.content.Context
import android.database.Cursor
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.hadafmand.app.core.holidays.CalendarDayOverlay
import com.hadafmand.app.core.holidays.CalendarHolidayLayer
import com.hadafmand.app.core.holidays.CalendarOverlayStore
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
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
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
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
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
        ioDispatcher = ioDispatcher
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
            val studyPrefs = runCatching { studyPreferencesRepository.getStudyPreferences() }
                .getOrDefault(StudyPreferences())
            val themeMode = runCatching { themePreferencesRepository.themeModeFlow.first() }
                .getOrDefault(AppThemeMode.SYSTEM)

            // Collect physical files for ACTIVE attachments
            val attachmentFilesToPack = LinkedHashMap<String, ByteArray>()
            val attachmentChecksums = LinkedHashMap<String, String>()
            val attachmentsArray = dbDump.getJSONArray("attachments")
            for (i in 0 until attachmentsArray.length()) {
                val row = attachmentsArray.getJSONObject(i)
                val relPath = row.getString("relativeFilePath")
                val fileName = relPath.removePrefix(AttachmentEntity.REQUIRED_RELATIVE_PREFIX)
                if (fileName !in attachmentFilesToPack) {
                    val physical = File(activeGenDir, fileName)
                    if (physical.exists() && physical.isFile) {
                        val bytes = physical.readBytes()
                        attachmentFilesToPack[fileName] = bytes
                        attachmentChecksums[fileName] = sha256Hex(bytes)
                    }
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
            }

            val zipOutBytes = ByteArrayOutputStream()
            ZipOutputStream(zipOutBytes).use { zos ->
                writeZipEntry(zos, ENTRY_MANIFEST, manifest.toString().toByteArray(StandardCharsets.UTF_8))
                writeZipEntry(zos, ENTRY_DATABASE, dbDump.toString().toByteArray(StandardCharsets.UTF_8))
                writeZipEntry(zos, ENTRY_AUXILIARY, auxiliaryJson.toString().toByteArray(StandardCharsets.UTF_8))
                for ((fileName, bytes) in attachmentFilesToPack) {
                    writeZipEntry(zos, "$ENTRY_ATTACHMENTS_PREFIX$fileName", bytes)
                }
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
        val manifest = JSONObject(String(unpacked.getValue(ENTRY_MANIFEST), StandardCharsets.UTF_8))
        validateManifestCompatibility(manifest)

        val countsObj = manifest.getJSONObject("tableRowCounts")
        val countsMap = LinkedHashMap<String, Int>()
        for (tableName in EXPORT_TABLE_ORDER) {
            countsMap[tableName] = countsObj.optInt(tableName, 0)
        }
        val checksumsObj = manifest.optJSONObject("attachmentChecksums") ?: JSONObject()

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
        simulateCrashAfterDbCommitBeforeCleanup: Boolean = false
    ): BackupRestoreResult = withContext(ioDispatcher) {
        val (_, zipBytes) = HdfbakFormat.decrypt(encryptedBytes, passphrase)
        val unpacked = unpackAndValidateZipStrict(zipBytes)
        val manifest = JSONObject(String(unpacked.getValue(ENTRY_MANIFEST), StandardCharsets.UTF_8))
        validateManifestCompatibility(manifest)
        val dbDump = JSONObject(String(unpacked.getValue(ENTRY_DATABASE), StandardCharsets.UTF_8))
        val auxiliary = JSONObject(String(unpacked.getValue(ENTRY_AUXILIARY), StandardCharsets.UTF_8))
        val checksumsObj = manifest.optJSONObject("attachmentChecksums") ?: JSONObject()

        attachmentStorageManager.withStorageLock {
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

                if (simulateCrashBeforeDbCommit) {
                    throw SimulatedRestoreCrashException("Simulated crash before Room DB commit")
                }

                // 3. Atomic Room transaction replacing all 11 tables + activeAttachmentGenerationId + Integrity + FK check
                val restoredCounts = restoreAllTablesAtomically(
                    dbDump = dbDump,
                    targetGenerationId = targetGenerationId
                )

                // 4. Restore auxiliary stores
                restoreAuxiliaryStores(auxiliary)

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
                stagingDir.deleteRecursively()
                deleteRecoveryMarker()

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
                val committedGen = runCatching { metadataRepository.getMetadata()?.activeAttachmentGenerationId }.getOrNull()
                if (committedGen != targetGenerationId) {
                    runCatching { targetGenDir.deleteRecursively() }
                    runCatching { stagingDir.deleteRecursively() }
                    runCatching { deleteRecoveryMarker() }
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
            stagingDir.deleteRecursively()

            if (liveGenId == marker.targetGenerationId) {
                // DB commit succeeded before crash -> verify live generation before removing previous generation
                val liveDir = attachmentStorageManager.resolveGenerationDir(liveGenId)
                val liveHealthy = liveDir.exists() && liveDir.isDirectory
                val cleanedOld = if (liveHealthy) {
                    cleanupOldGenerationIfSafe(
                        previousGenerationId = marker.previousGenerationId,
                        committedGenerationId = liveGenId
                    )
                } else {
                    false
                }
                deleteRecoveryMarker()
                RestoreRecoveryReport(
                    hadInterruptedRestore = true,
                    cleanedOldGenerationAfterCommit = cleanedOld,
                    messageFa = "بازیابی ناتمام پس از ثبت دیتابیس با موفقیت نهایی و پاک‌سازی شد."
                )
            } else {
                // Crash happened BEFORE DB commit -> remove uncommitted target generation, preserve live generation
                val uncommittedDir = File(
                    File(filesRootDir, AttachmentStorageManager.ATTACHMENTS_ROOT_DIR_NAME),
                    marker.targetGenerationId
                )
                val cleaned = if (uncommittedDir.exists()) uncommittedDir.deleteRecursively() else true
                deleteRecoveryMarker()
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
            val rows = dbDump.optJSONArray(table) ?: JSONArray()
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
            if (table == "system_metadata" && insertedCount == 0) {
                val now = nowUtcMillisProvider()
                db.execSQL(
                    insertSql,
                    arrayOf<Any?>(
                        SystemMetadataEntity.SINGLETON_ID,
                        targetGenerationId,
                        com.hadafmand.app.core.calendar.SchoolClock.DEFAULT_SCHOOL_TIMEZONE_ID,
                        null,
                        null,
                        com.hadafmand.app.core.calendar.JalaliCalendarEngine.DEFAULT_TABLE_VERSION,
                        null,
                        SystemMetadataEntity.CURRENT_SCHEMA_INTEGRITY_VERSION,
                        now,
                        now
                    )
                )
                insertedCount = 1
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

    private suspend fun restoreAuxiliaryStores(auxiliary: JSONObject) {
        val themeStr = auxiliary.optString("themeMode", AppThemeMode.SYSTEM.storageValue)
        themePreferencesRepository.setThemeMode(AppThemeMode.fromStorageValue(themeStr))

        auxiliary.optJSONObject("studyPreferences")?.let { sp ->
            val schoolName = sp.optString("schoolName").takeIf { sp.has("schoolName") && !sp.isNull("schoolName") && it.isNotBlank() }
            val startMin = sp.optInt("preferredStudyStartMinuteOfDay", StudyPreferences.DEFAULT_STUDY_START_MINUTE_OF_DAY)
            val endMin = sp.optInt("preferredStudyEndMinuteOfDay", StudyPreferences.DEFAULT_STUDY_END_MINUTE_OF_DAY)
            runCatching {
                studyPreferencesRepository.saveStudyPreferences(
                    StudyPreferences(
                        schoolName = schoolName,
                        preferredStudyStartMinuteOfDay = startMin,
                        preferredStudyEndMinuteOfDay = endMin
                    )
                )
            }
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
    }

    private fun verifyCommittedGenerationHealth(
        targetGenerationId: String,
        expectedFiles: Map<String, String>
    ) {
        val dir = attachmentStorageManager.resolveGenerationDir(targetGenerationId)
        for ((fileName, expectedSha) in expectedFiles) {
            val file = File(dir, fileName)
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
        val oldDir = File(
            File(filesRootDir, AttachmentStorageManager.ATTACHMENTS_ROOT_DIR_NAME),
            previousGenerationId
        )
        return if (oldDir.exists() && oldDir.isDirectory) {
            oldDir.deleteRecursively()
        } else {
            true
        }
    }

    private fun validateManifestCompatibility(manifest: JSONObject) {
        val formatVersion = manifest.optInt("formatVersion", -1)
        if (formatVersion != HdfbakHeader.CURRENT_FORMAT_VERSION.toInt()) {
            throw IllegalArgumentException("نسخه قالب پشتیبان ($formatVersion) پشتیبانی نمی‌شود.")
        }
        val schemaVersion = manifest.optInt("schemaVersion", -1)
        if (schemaVersion != HadafmandDatabase.SCHEMA_VERSION) {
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
            FileOutputStream(file).use { fos ->
                fos.write(payload)
                fos.flush()
                fos.fd.sync()
            }
            tmp.delete()
        }
    }

    private fun readRecoveryMarker(): PendingRestoreMarker? {
        val file = recoveryMarkerFile()
        if (!file.exists() || !file.isFile) return null
        return try {
            val obj = JSONObject(file.readText(StandardCharsets.UTF_8))
            PendingRestoreMarker(
                previousGenerationId = obj.optString("previousGenerationId").takeIf { obj.has("previousGenerationId") && !obj.isNull("previousGenerationId") && it.isNotBlank() },
                targetGenerationId = obj.getString("targetGenerationId"),
                stage = RestoreMarkerStage.valueOf(obj.getString("stage")),
                createdAtUtcMillis = obj.optLong("createdAtUtcMillis", 0L)
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun deleteRecoveryMarker() {
        val file = recoveryMarkerFile()
        if (file.exists()) {
            file.delete()
        }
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
        const val ENTRY_MANIFEST: String = "manifest.json"
        const val ENTRY_DATABASE: String = "database_v1.json"
        const val ENTRY_AUXILIARY: String = "auxiliary.json"
        const val ENTRY_ATTACHMENTS_PREFIX: String = "attachments/"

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
