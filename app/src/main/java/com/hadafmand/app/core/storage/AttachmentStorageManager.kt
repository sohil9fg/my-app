package com.hadafmand.app.core.storage

import android.content.Context
import android.net.Uri
import android.os.Build
import com.hadafmand.app.data.local.entity.AttachmentEntity
import com.hadafmand.app.data.local.entity.AttachmentLifecycleState
import com.hadafmand.app.data.repository.AttachmentRepository
import com.hadafmand.app.data.repository.MetadataRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Summary of an idempotent attachment garbage-collection and health-audit pass.
 */
data class AttachmentGcReport(
    val deletedPendingRecords: Int,
    val deletedPhysicalFiles: Int,
    val preservedSharedFiles: Int,
    val markedMissingFiles: Int,
    val sweptOrphanDiskFiles: Int
)

/**
 * Generation-aware, crash-safe local physical storage manager for [AttachmentEntity] files.
 *
 * Security & durability guarantees (v1.5 specification):
 * - Room stores strictly generation-neutral `relativeFilePath = "attachments/<fileName>"`.
 * - Physical files live strictly inside `filesDir/attachments/<activeAttachmentGenerationId>/<fileName>`.
 * - All allocations and GC sweeps share [storageAndGcMutex] so an in-flight attachment import can
 *   never be deleted by a concurrent orphan sweep.
 * - GC NEVER deletes a physical file if ANY `ACTIVE` or `MISSING_FILE` record references that
 *   `relativeFilePath`.
 * - Files are validated by real Magic Bytes (JPEG, PNG, WEBP, PDF), bounded to 1..10 MiB, hashed
 *   with SHA-256 on the fly, flushed + `fd.sync()`ed, and moved atomically.
 */
class AttachmentStorageManager(
    private val filesRootDir: File,
    private val metadataRepository: MetadataRepository,
    private val attachmentRepository: AttachmentRepository,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowUtcMillisProvider: () -> Long = { System.currentTimeMillis() }
) {
    constructor(
        context: Context,
        metadataRepository: MetadataRepository,
        attachmentRepository: AttachmentRepository,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        nowUtcMillisProvider: () -> Long = { System.currentTimeMillis() }
    ) : this(
        filesRootDir = context.applicationContext.filesDir,
        metadataRepository = metadataRepository,
        attachmentRepository = attachmentRepository,
        ioDispatcher = ioDispatcher,
        nowUtcMillisProvider = nowUtcMillisProvider
    )

    private val storageAndGcMutex = Mutex()
    private val secureRandom = SecureRandom()

    suspend fun <T> withStorageLock(block: suspend () -> T): T = storageAndGcMutex.withLock { block() }

    suspend fun getActiveGenerationDir(): File = withContext(ioDispatcher) {
        val metadata = metadataRepository.ensureMetadataInitialized()
        resolveGenerationDir(metadata.activeAttachmentGenerationId)
    }

    fun resolveGenerationDir(generationId: String): File {
        require(generationId.isNotBlank() && !generationId.contains("..") && !generationId.contains('/') && !generationId.contains('\\')) {
            "Invalid attachment generationId: '$generationId'"
        }
        val baseDir = File(filesRootDir, ATTACHMENTS_ROOT_DIR_NAME)
        if (!baseDir.exists()) {
            baseDir.mkdirs()
        }
        val genDir = File(baseDir, generationId)
        if (!genDir.exists()) {
            genDir.mkdirs()
        }
        return genDir.canonicalFile
    }

    suspend fun resolveAttachmentFile(relativeFilePath: String): File = withContext(ioDispatcher) {
        val validated = attachmentRepository.validateRelativeFilePath(relativeFilePath)
        val fileName = validated.removePrefix(AttachmentEntity.REQUIRED_RELATIVE_PREFIX)
        val genDir = getActiveGenerationDir()
        val target = File(genDir, fileName).canonicalFile
        val prefix = genDir.path.trimEnd(File.separatorChar) + File.separator
        if (target.parentFile != genDir || !target.path.startsWith(prefix)) {
            throw SecurityException("Resolved attachment path escapes active generation directory")
        }
        target
    }

    suspend fun importFromUri(
        context: Context,
        uri: Uri,
        assignmentId: Long? = null,
        examId: Long? = null,
        classSessionId: Long? = null,
        studyPlanId: Long? = null
    ): AttachmentEntity = withContext(ioDispatcher) {
        val resolver = context.applicationContext.contentResolver
        val declaredMime = resolver.getType(uri)
        val stream = resolver.openInputStream(uri)
            ?: throw IOException("امکان خواندن فایل انتخاب‌شده وجود ندارد.")
        stream.use { input ->
            importFromStream(
                inputStream = input,
                declaredMimeType = declaredMime,
                assignmentId = assignmentId,
                examId = examId,
                classSessionId = classSessionId,
                studyPlanId = studyPlanId
            )
        }
    }

    suspend fun importFromStream(
        inputStream: InputStream,
        declaredMimeType: String? = null,
        assignmentId: Long? = null,
        examId: Long? = null,
        classSessionId: Long? = null,
        studyPlanId: Long? = null
    ): AttachmentEntity = withContext(ioDispatcher) {
        val ownerCount = AttachmentEntity.countOwners(assignmentId, examId, classSessionId, studyPlanId)
        require(ownerCount == 1) { "Attachment import requires exactly one owner (got $ownerCount)" }

        storageAndGcMutex.withLock {
            val metadata = metadataRepository.ensureMetadataInitialized()
            val genDir = resolveGenerationDir(metadata.activeAttachmentGenerationId)
            val tempFile = File(genDir, "att_tmp_${randomHex16()}.tmp")
            var finalFile: File? = null
            try {
                val headerBuf = ByteArray(12)
                var headerRead = 0
                while (headerRead < headerBuf.size) {
                    val read = inputStream.read(headerBuf, headerRead, headerBuf.size - headerRead)
                    if (read <= 0) break
                    headerRead += read
                }
                if (headerRead == 0) {
                    throw IllegalArgumentException("فایل انتخاب‌شده خالی است.")
                }

                val detected = detectAllowedType(headerBuf, headerRead)
                    ?: throw IllegalArgumentException("فرمت فایل پشتیبانی نمی‌شود. فقط تصاویر JPEG/PNG/WEBP و PDF مجاز هستند.")

                if (!declaredMimeType.isNullOrBlank() &&
                    declaredMimeType != "application/octet-stream" &&
                    !declaredMimeType.equals(detected.mimeType, ignoreCase = true)
                ) {
                    // Allow common image/jpg alias for image/jpeg
                    val jpgAlias = declaredMimeType.equals("image/jpg", ignoreCase = true) &&
                        detected.mimeType == "image/jpeg"
                    if (!jpgAlias) {
                        throw IllegalArgumentException("نوع فایل با محتوای واقعی آن هم‌خوانی ندارد.")
                    }
                }

                val digest = MessageDigest.getInstance("SHA-256")
                var totalBytes = 0L
                val buffer = ByteArray(8 * 1024)
                FileOutputStream(tempFile).use { fos ->
                    fos.write(headerBuf, 0, headerRead)
                    digest.update(headerBuf, 0, headerRead)
                    totalBytes += headerRead

                    while (true) {
                        val count = inputStream.read(buffer)
                        if (count <= 0) break
                        totalBytes += count
                        if (totalBytes > MAX_ATTACHMENT_SIZE_BYTES) {
                            throw IllegalArgumentException("حجم فایل پیوست بیش از ۱۰ مگابایت است.")
                        }
                        fos.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                    }
                    fos.flush()
                    fos.fd.sync()
                }

                val sha256Hex = TimetableImageStore.bytesToLowercaseHex(digest.digest())
                val fileName = "att_${randomHex16()}.${detected.extension}"
                val targetFile = File(genDir, fileName)
                atomicMove(tempFile, targetFile)
                finalFile = targetFile

                val relativePath = "${AttachmentEntity.REQUIRED_RELATIVE_PREFIX}$fileName"
                attachmentRepository.registerAttachment(
                    relativeFilePath = relativePath,
                    mimeType = detected.mimeType,
                    fileSizeBytes = totalBytes,
                    sha256Hex = sha256Hex,
                    assignmentId = assignmentId,
                    examId = examId,
                    classSessionId = classSessionId,
                    studyPlanId = studyPlanId,
                    lifecycleState = AttachmentLifecycleState.ACTIVE
                )
            } catch (ce: CancellationException) {
                tempFile.delete()
                finalFile?.delete()
                throw ce
            } catch (t: Throwable) {
                tempFile.delete()
                finalFile?.delete()
                throw t
            }
        }
    }

    /**
     * Detaches/removes a user-owned attachment safely:
     * marks the DB record deleted and triggers safe reference-checked physical file cleanup.
     */
    suspend fun deleteOwnedAttachment(attachmentId: Long): Boolean = withContext(ioDispatcher) {
        storageAndGcMutex.withLock {
            val existing = attachmentRepository.getAttachmentById(attachmentId) ?: return@withLock false
            val deleted = attachmentRepository.deleteAttachmentRecord(attachmentId)
            if (deleted) {
                val activeRefs = countActiveOrMissingRefs(existing.relativeFilePath)
                if (activeRefs == 0) {
                    runCatching {
                        val physical = resolveAttachmentFile(existing.relativeFilePath)
                        if (physical.exists()) {
                            physical.delete()
                        }
                    }
                }
            }
            deleted
        }
    }

    /**
     * Runs an idempotent, mutex-serialized GC and integrity audit pass:
     * 1. Audits `ACTIVE` attachments and transitions missing physical files to `MISSING_FILE`
     *    (preserving `ownerCount == 1`).
     * 2. Processes `PENDING_DELETE` records: deletes physical file ONLY when zero `ACTIVE` or
     *    `MISSING_FILE` records reference that path, then deletes the `PENDING_DELETE` DB row.
     * 3. Sweeps stale unreferenced files inside the active generation folder older than grace period.
     */
    suspend fun runIdempotentGarbageCollection(
        orphanGracePeriodMillis: Long = DEFAULT_ORPHAN_GRACE_PERIOD_MILLIS
    ): AttachmentGcReport = withContext(ioDispatcher) {
        storageAndGcMutex.withLock {
            val genDir = getActiveGenerationDir()
            var markedMissing = 0
            var deletedPending = 0
            var deletedPhysical = 0
            var preservedShared = 0
            var sweptOrphans = 0

            val allAttachments = attachmentRepository.observeAllAttachments().first()

            // 1. Audit ACTIVE records for missing physical files
            for (att in allAttachments) {
                if (att.lifecycleState == AttachmentLifecycleState.ACTIVE) {
                    val fileName = att.relativeFilePath.removePrefix(AttachmentEntity.REQUIRED_RELATIVE_PREFIX)
                    val file = File(genDir, fileName)
                    if (!file.exists() || !file.isFile) {
                        if (attachmentRepository.updateLifecycleState(att.id, AttachmentLifecycleState.MISSING_FILE)) {
                            markedMissing++
                        }
                    }
                }
            }

            // 2. Process PENDING_DELETE records safely with active+missing reference check
            val refreshed = attachmentRepository.observeAllAttachments().first()
            val protectedPaths = refreshed
                .filter {
                    it.lifecycleState == AttachmentLifecycleState.ACTIVE ||
                        it.lifecycleState == AttachmentLifecycleState.MISSING_FILE
                }
                .map { it.relativeFilePath }
                .toSet()

            val pendingRecords = refreshed.filter { it.lifecycleState == AttachmentLifecycleState.PENDING_DELETE }
            for (pending in pendingRecords) {
                val fileName = pending.relativeFilePath.removePrefix(AttachmentEntity.REQUIRED_RELATIVE_PREFIX)
                val file = File(genDir, fileName)
                if (pending.relativeFilePath in protectedPaths) {
                    preservedShared++
                } else if (file.exists() && file.isFile) {
                    if (file.delete()) {
                        deletedPhysical++
                    }
                }
                if (attachmentRepository.deleteAttachmentRecord(pending.id)) {
                    deletedPending++
                }
            }

            // 3. Sweep unreferenced orphan files older than grace period
            val now = nowUtcMillisProvider()
            val activeFileNames = protectedPaths
                .map { it.removePrefix(AttachmentEntity.REQUIRED_RELATIVE_PREFIX) }
                .toSet()

            genDir.listFiles()?.forEach { candidate ->
                if (!candidate.isFile) return@forEach
                if (candidate.name in activeFileNames) return@forEach
                val age = now - candidate.lastModified()
                if (age >= orphanGracePeriodMillis || candidate.name.endsWith(".tmp")) {
                    if (candidate.delete()) {
                        sweptOrphans++
                    }
                }
            }

            AttachmentGcReport(
                deletedPendingRecords = deletedPending,
                deletedPhysicalFiles = deletedPhysical,
                preservedSharedFiles = preservedShared,
                markedMissingFiles = markedMissing,
                sweptOrphanDiskFiles = sweptOrphans
            )
        }
    }

    private suspend fun countActiveOrMissingRefs(relativeFilePath: String): Int {
        val all = attachmentRepository.observeAllAttachments().first()
        return all.count {
            it.relativeFilePath == relativeFilePath &&
                (it.lifecycleState == AttachmentLifecycleState.ACTIVE ||
                    it.lifecycleState == AttachmentLifecycleState.MISSING_FILE)
        }
    }

    private fun atomicMove(source: File, destination: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                Files.move(source.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
                return
            } catch (_: UnsupportedOperationException) {
                // fallback below
            } catch (_: IOException) {
                // fallback below
            }
        }
        if (!source.renameTo(destination)) {
            throw IOException("Failed to move attachment file atomically")
        }
    }

    private fun randomHex16(): String {
        val bytes = ByteArray(8)
        secureRandom.nextBytes(bytes)
        return TimetableImageStore.bytesToLowercaseHex(bytes)
    }

    private data class AllowedAttachmentType(val mimeType: String, val extension: String)

    private fun detectAllowedType(header: ByteArray, length: Int): AllowedAttachmentType? {
        val imageFormat = TimetableImageStore.detectImageFormatFromMagicBytes(header, length)
        if (imageFormat != null) {
            return AllowedAttachmentType(imageFormat.mimeType, imageFormat.fileExtension)
        }
        // PDF magic bytes: %PDF-
        if (length >= 5 &&
            header[0] == 0x25.toByte() &&
            header[1] == 0x50.toByte() &&
            header[2] == 0x44.toByte() &&
            header[3] == 0x46.toByte() &&
            header[4] == 0x2D.toByte()
        ) {
            return AllowedAttachmentType("application/pdf", "pdf")
        }
        return null
    }

    companion object {
        const val ATTACHMENTS_ROOT_DIR_NAME: String = "attachments"
        const val MAX_ATTACHMENT_SIZE_BYTES: Long = 10L * 1024L * 1024L
        const val DEFAULT_ORPHAN_GRACE_PERIOD_MILLIS: Long = 15L * 60L * 1000L
    }
}
