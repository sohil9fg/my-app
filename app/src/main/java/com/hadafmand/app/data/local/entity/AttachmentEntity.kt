package com.hadafmand.app.data.local.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

enum class AttachmentLifecycleState {
    ACTIVE,
    MISSING_FILE,
    PENDING_DELETE
}

/**
 * Local file attachment metadata entity.
 *
 * Security & storage invariants:
 * - All owner foreign keys ([assignmentId], [examId], [classSessionId], [studyPlanId]) are
 *   nullable with `ON DELETE SET NULL`, so deleting an owner marks the attachment orphaned for
 *   controlled future cleanup rather than silently losing file references.
 * - [relativeFilePath] MUST strictly match `attachments/<filename>` without any `../` traversal,
 *   nested directories, or attachment generation ID prefix/segment.
 * - Ownership/lifecycle contract enforced in both Entity and SQLite triggers:
 *   1 owner => `ACTIVE` or `MISSING_FILE`; 0 owners => `PENDING_DELETE`; >1 owners => forbidden.
 */
@Entity(
    tableName = "attachments",
    foreignKeys = [
        ForeignKey(
            entity = AssignmentEntity::class,
            parentColumns = ["id"],
            childColumns = ["assignmentId"],
            onDelete = ForeignKey.SET_NULL
        ),
        ForeignKey(
            entity = ExamEntity::class,
            parentColumns = ["id"],
            childColumns = ["examId"],
            onDelete = ForeignKey.SET_NULL
        ),
        ForeignKey(
            entity = ClassSessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["classSessionId"],
            onDelete = ForeignKey.SET_NULL
        ),
        ForeignKey(
            entity = StudyPlanEntity::class,
            parentColumns = ["id"],
            childColumns = ["studyPlanId"],
            onDelete = ForeignKey.SET_NULL
        )
    ],
    indices = [
        Index(value = ["assignmentId"]),
        Index(value = ["examId"]),
        Index(value = ["classSessionId"]),
        Index(value = ["studyPlanId"]),
        Index(value = ["relativeFilePath"]),
        Index(value = ["lifecycleState"])
    ]
)
data class AttachmentEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val assignmentId: Long? = null,
    val examId: Long? = null,
    val classSessionId: Long? = null,
    val studyPlanId: Long? = null,
    val relativeFilePath: String,
    val mimeType: String,
    val fileSizeBytes: Long,
    val sha256Hex: String,
    val lifecycleState: AttachmentLifecycleState = AttachmentLifecycleState.ACTIVE,
    val createdAtUtcMillis: Long,
    val updatedAtUtcMillis: Long
) {
    init {
        val ownerCount = countOwners(assignmentId, examId, classSessionId, studyPlanId)
        require(ownerCount <= 1) {
            "AttachmentEntity cannot reference multiple owners simultaneously (got $ownerCount)"
        }
        if (ownerCount == 0) {
            require(lifecycleState == AttachmentLifecycleState.PENDING_DELETE) {
                "Orphaned AttachmentEntity (0 owners) must have lifecycleState = PENDING_DELETE, got $lifecycleState"
            }
        } else {
            require(
                lifecycleState == AttachmentLifecycleState.ACTIVE ||
                    lifecycleState == AttachmentLifecycleState.MISSING_FILE
            ) {
                "Owned AttachmentEntity (1 owner) must have lifecycleState ACTIVE or MISSING_FILE, got $lifecycleState"
            }
        }
        validateRelativeFilePathFormat(relativeFilePath)
        require(mimeType.isNotBlank()) { "Attachment mimeType must not be blank" }
        require(fileSizeBytes >= 0L) {
            "Attachment fileSizeBytes must be >= 0, got $fileSizeBytes"
        }
        require(SHA256_REGEX.matches(sha256Hex)) {
            "Attachment sha256Hex must be a valid 64-character hex string"
        }
        require(updatedAtUtcMillis >= createdAtUtcMillis) {
            "updatedAtUtcMillis ($updatedAtUtcMillis) cannot be earlier than createdAtUtcMillis ($createdAtUtcMillis)"
        }
    }

    companion object {
        const val REQUIRED_RELATIVE_PREFIX: String = "attachments/"
        private val SAFE_FILENAME_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
        private val GENERATION_TOKEN_REGEX = Regex("(?i)(^|[_-])(gen|generation)([_-]|\\d)")
        private val SHA256_REGEX = Regex("^[a-fA-F0-9]{64}$")

        fun countOwners(
            assignmentId: Long?,
            examId: Long?,
            classSessionId: Long?,
            studyPlanId: Long?
        ): Int = listOfNotNull(assignmentId, examId, classSessionId, studyPlanId).size

        fun validateRelativeFilePathFormat(
            relativeFilePath: String,
            activeGenerationId: String? = null
        ): String {
            require(relativeFilePath.isNotBlank()) {
                "Attachment relativeFilePath must not be blank"
            }
            require(!relativeFilePath.contains("..")) {
                "Attachment relativeFilePath must not contain path traversal ('..'): '$relativeFilePath'"
            }
            require(!relativeFilePath.contains('\\')) {
                "Attachment relativeFilePath must not contain backslashes: '$relativeFilePath'"
            }
            require(!relativeFilePath.contains('\u0000')) {
                "Attachment relativeFilePath must not contain null bytes"
            }
            require(relativeFilePath.startsWith(REQUIRED_RELATIVE_PREFIX)) {
                "Attachment relativeFilePath must strictly follow 'attachments/<filename>', got '$relativeFilePath'"
            }
            val fileName = relativeFilePath.removePrefix(REQUIRED_RELATIVE_PREFIX)
            require(fileName.isNotEmpty() && !fileName.contains('/')) {
                "Attachment relativeFilePath must be a single file directly under 'attachments/' with no nested directory or generation folder: '$relativeFilePath'"
            }
            require(SAFE_FILENAME_REGEX.matches(fileName)) {
                "Attachment filename '$fileName' contains illegal characters or leading dot"
            }
            require(!GENERATION_TOKEN_REGEX.containsMatchIn(fileName)) {
                "Attachment relativeFilePath must remain independent of generation IDs: '$relativeFilePath'"
            }
            if (!activeGenerationId.isNullOrBlank()) {
                require(!relativeFilePath.contains(activeGenerationId, ignoreCase = true)) {
                    "Attachment relativeFilePath must not embed active attachment generation ID '$activeGenerationId'"
                }
            }
            return relativeFilePath
        }
    }
}
