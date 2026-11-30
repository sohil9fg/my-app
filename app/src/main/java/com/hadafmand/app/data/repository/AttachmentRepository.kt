package com.hadafmand.app.data.repository

import androidx.room.withTransaction
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.data.local.dao.AttachmentDao
import com.hadafmand.app.data.local.dao.SystemMetadataDao
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.entity.AttachmentEntity
import com.hadafmand.app.data.local.entity.AttachmentLifecycleState
import kotlinx.coroutines.flow.Flow

/**
 * Repository managing local [AttachmentEntity] metadata, strict `attachments/<filename>` path
 * validation (free of path traversal and generation IDs), exact single-owner enforcement on
 * registration (mirrored by SQLite `BEFORE INSERT`/`BEFORE UPDATE` triggers), lifecycle
 * transitions, and path reference counting.
 *
 * Physical background file cleanup workers are intentionally deferred to subsequent phases.
 */
class AttachmentRepository(
    private val database: HadafmandDatabase,
    private val attachmentDao: AttachmentDao,
    private val systemMetadataDao: SystemMetadataDao,
    private val schoolClock: SchoolClock
) {

    fun observeAllAttachments(): Flow<List<AttachmentEntity>> = attachmentDao.observeAllAttachments()

    fun observeAttachmentsForAssignment(assignmentId: Long): Flow<List<AttachmentEntity>> =
        attachmentDao.observeAttachmentsForAssignment(assignmentId)

    fun observeAttachmentsForExam(examId: Long): Flow<List<AttachmentEntity>> =
        attachmentDao.observeAttachmentsForExam(examId)

    fun observeAttachmentsForClassSession(classSessionId: Long): Flow<List<AttachmentEntity>> =
        attachmentDao.observeAttachmentsForClassSession(classSessionId)

    fun observeAttachmentsForStudyPlan(studyPlanId: Long): Flow<List<AttachmentEntity>> =
        attachmentDao.observeAttachmentsForStudyPlan(studyPlanId)

    fun observeAttachmentsByLifecycleState(
        state: AttachmentLifecycleState
    ): Flow<List<AttachmentEntity>> = attachmentDao.observeAttachmentsByLifecycleState(state)

    suspend fun getAttachmentById(id: Long): AttachmentEntity? = attachmentDao.getAttachmentById(id)

    suspend fun validateRelativeFilePath(relativeFilePath: String): String {
        val activeGenId = systemMetadataDao.getMetadata()?.activeAttachmentGenerationId
        return AttachmentEntity.validateRelativeFilePathFormat(
            relativeFilePath = relativeFilePath,
            activeGenerationId = activeGenId
        )
    }

    /**
     * Registers an attachment metadata row after strictly validating:
     * 1. Exactly one owner FK (`assignmentId`, `examId`, `classSessionId`, or `studyPlanId`) is non-null.
     * 2. `relativeFilePath` complies with `attachments/<filename>` security policy and does not
     *    embed the active attachment generation ID stored in `system_metadata`.
     */
    suspend fun registerAttachment(
        relativeFilePath: String,
        mimeType: String,
        fileSizeBytes: Long,
        sha256Hex: String,
        assignmentId: Long? = null,
        examId: Long? = null,
        classSessionId: Long? = null,
        studyPlanId: Long? = null,
        lifecycleState: AttachmentLifecycleState = AttachmentLifecycleState.ACTIVE
    ): AttachmentEntity {
        val ownerCount = AttachmentEntity.countOwners(
            assignmentId = assignmentId,
            examId = examId,
            classSessionId = classSessionId,
            studyPlanId = studyPlanId
        )
        require(ownerCount == 1) {
            "Attachment must reference exactly one owner (assignmentId, examId, classSessionId, or studyPlanId); found $ownerCount"
        }
        require(
            lifecycleState == AttachmentLifecycleState.ACTIVE ||
                lifecycleState == AttachmentLifecycleState.MISSING_FILE
        ) {
            "Owned attachment registration must use lifecycleState ACTIVE or MISSING_FILE, got $lifecycleState"
        }
        return database.withTransaction {
            val activeGenId = systemMetadataDao.getMetadata()?.activeAttachmentGenerationId
            val validatedPath = AttachmentEntity.validateRelativeFilePathFormat(
                relativeFilePath = relativeFilePath,
                activeGenerationId = activeGenId
            )
            val now = schoolClock.currentEpochUtcMillis()
            val entity = AttachmentEntity(
                assignmentId = assignmentId,
                examId = examId,
                classSessionId = classSessionId,
                studyPlanId = studyPlanId,
                relativeFilePath = validatedPath,
                mimeType = mimeType.trim(),
                fileSizeBytes = fileSizeBytes,
                sha256Hex = sha256Hex.trim().lowercase(),
                lifecycleState = lifecycleState,
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now
            )
            val id = attachmentDao.insertAttachment(entity)
            entity.copy(id = id)
        }
    }

    suspend fun updateLifecycleState(
        id: Long,
        newState: AttachmentLifecycleState
    ): Boolean = database.withTransaction {
        val existing = attachmentDao.getAttachmentById(id) ?: return@withTransaction false
        val ownerCount = AttachmentEntity.countOwners(
            assignmentId = existing.assignmentId,
            examId = existing.examId,
            classSessionId = existing.classSessionId,
            studyPlanId = existing.studyPlanId
        )
        if (ownerCount == 0) {
            require(newState == AttachmentLifecycleState.PENDING_DELETE) {
                "Orphaned attachment (0 owners) can only have lifecycleState = PENDING_DELETE, got $newState"
            }
        } else {
            require(
                newState == AttachmentLifecycleState.ACTIVE ||
                    newState == AttachmentLifecycleState.MISSING_FILE
            ) {
                "Owned attachment (1 owner) cannot be transitioned to $newState while still attached to an owner"
            }
        }
        val now = maxOf(schoolClock.currentEpochUtcMillis(), existing.createdAtUtcMillis)
        attachmentDao.updateLifecycleState(
            id = id,
            newState = newState,
            updatedAtUtcMillis = now
        ) > 0
    }

    suspend fun countAllReferencesForPath(relativeFilePath: String): Int {
        val validatedPath = validateRelativeFilePath(relativeFilePath)
        return attachmentDao.countAllReferencesForPath(validatedPath)
    }

    suspend fun countActiveReferencesForPath(relativeFilePath: String): Int {
        val validatedPath = validateRelativeFilePath(relativeFilePath)
        return attachmentDao.countActiveReferencesForPath(validatedPath)
    }

    suspend fun getOrphanedAttachments(): List<AttachmentEntity> =
        attachmentDao.getOrphanedAttachments()

    suspend fun markOrphanedAttachmentsPendingDelete(): Int = database.withTransaction {
        val now = schoolClock.currentEpochUtcMillis()
        attachmentDao.markOrphanedAttachmentsPendingDelete(updatedAtUtcMillis = now)
    }

    suspend fun deleteAttachmentRecord(id: Long): Boolean =
        attachmentDao.deleteAttachmentById(id) > 0
}
