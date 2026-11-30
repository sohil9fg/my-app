package com.hadafmand.app.data.local.db

import androidx.sqlite.db.SupportSQLiteDatabase
import com.hadafmand.app.data.local.entity.SubjectEntity

/**
 * Central, idempotent, upgrade-safe installer for SQLite-level data integrity constraints in
 * `hadafmand.db` (Phase 2 Sub-phase F).
 *
 * Installation semantics:
 * - Invoked in both `RoomDatabase.Callback.onCreate` and `RoomDatabase.Callback.onOpen`.
 * - Runs atomically inside a transaction (reusing any active Room transaction) so no reader or
 *   writer ever observes a partial trigger/index state.
 * - Upgrades existing v1 databases safely by replacing only Hadafmand-owned trigger definitions
 *   (leaving unrelated triggers untouched) and rebuilding a partial index only if missing or
 *   definition-drifted.
 * - Designed to operate identically with SQLite's default `PRAGMA recursive_triggers = OFF`
 *   (no dependency on enabling `recursive_triggers`): both direct owner deletes and cascade
 *   ancestor deletes (`subjects -> class_sessions`, `study_plans -> plan_items`) have dedicated
 *   `BEFORE DELETE` triggers that transition affected attachments and reminders atomically in the
 *   same transaction.
 *
 * Enforced SQLite invariants (active even if Repository layer is bypassed via direct DAO or SQL):
 * 1. Singleton row enforcement (`id = 1`) on `system_metadata` and `student_profile` (INSERT & UPDATE).
 * 2. Partial Unique Index on active (`isArchived = 0`) normalized subject titles (Arabic/Persian
 *    Yeh & Kaf folding, NBSP/tab/CR/LF/VT/FF -> space, 8-pass space collapsing covering up to
 *    256 consecutive spaces matching [SubjectEntity.MAX_TITLE_LENGTH], trim, ASCII lowercase).
 * 3. Partial Unique Index guaranteeing at most one `ACTIVE` study plan per `planDateJalali`.
 * 4. Strict Attachment ownership + lifecycle contract:
 *    - `1` owner  <=> `lifecycleState IN ('ACTIVE', 'MISSING_FILE')`
 *    - `0` owners <=> `lifecycleState = 'PENDING_DELETE'`
 *    - `> 1` owners: ALWAYS forbidden.
 *    - Owner deletion (Repository, DAO, raw SQL, or FK cascade) automatically sets owner FK = `NULL`
 *      and `lifecycleState = 'PENDING_DELETE'` atomically inside the same transaction.
 * 5. Strict Attachment `relativeFilePath` SQLite guard matching `AttachmentEntity.validateRelativeFilePathFormat`
 *    1-to-1: case-sensitive `attachments/` prefix, length 1..128, `^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$`,
 *    no `..`, no NUL bytes, no leading or mid-filename generation tokens, and no embedding of
 *    `system_metadata.activeAttachmentGenerationId`.
 * 6. Strict Reminder ownership + auto-cancellation contract:
 *    - `INSERT`: strictly `1` owner (`assignmentId`, `examId`, or `planItemId`).
 *    - `UPDATE`: forbids `> 1` owners, forbids enabling (`isEnabled = 1`) a `0`-owner reminder,
 *      and forbids detaching an owned reminder to `0` owners unless `isEnabled = 0` and
 *      `pendingWorkCancel = 1`.
 *    - Owner deletion (Repository, DAO, raw SQL, or `StudyPlan -> PlanItem` cascade) automatically
 *      sets owner FK = `NULL`, `isEnabled = 0`, `pendingWorkCancel = 1`, preserving `workRequestName`.
 * 7. Non-blank and length-bounded (`<= 256`) `subjects.title` SQLite guard.
 */
object HadafmandDatabaseIntegrity {

    // Partial Unique Index names (2)
    const val IDX_SUBJECTS_UNIQUE_ACTIVE_NORMALIZED_TITLE: String =
        "idx_subjects_unique_active_normalized_title"
    const val IDX_STUDY_PLANS_UNIQUE_ACTIVE_PER_DATE: String =
        "idx_study_plans_unique_active_per_date"

    // Core table constraint triggers (12)
    const val TRG_SYSTEM_METADATA_SINGLETON_INSERT: String =
        "trg_system_metadata_singleton_insert"
    const val TRG_SYSTEM_METADATA_SINGLETON_UPDATE: String =
        "trg_system_metadata_singleton_update"
    const val TRG_STUDENT_PROFILE_SINGLETON_INSERT: String =
        "trg_student_profile_singleton_insert"
    const val TRG_STUDENT_PROFILE_SINGLETON_UPDATE: String =
        "trg_student_profile_singleton_update"
    const val TRG_SUBJECTS_TITLE_NON_BLANK_INSERT: String =
        "trg_subjects_title_non_blank_insert"
    const val TRG_SUBJECTS_TITLE_NON_BLANK_UPDATE: String =
        "trg_subjects_title_non_blank_update"
    const val TRG_ATTACHMENTS_OWNER_INSERT: String =
        "trg_attachments_owner_insert"
    const val TRG_ATTACHMENTS_OWNER_UPDATE: String =
        "trg_attachments_owner_update"
    const val TRG_ATTACHMENTS_PATH_INSERT: String =
        "trg_attachments_path_insert"
    const val TRG_ATTACHMENTS_PATH_UPDATE: String =
        "trg_attachments_path_update"
    const val TRG_REMINDERS_OWNER_INSERT: String =
        "trg_reminders_owner_insert"
    const val TRG_REMINDERS_OWNER_UPDATE: String =
        "trg_reminders_owner_update"

    // Owner-deletion automatic orphan transition triggers (6)
    const val TRG_ASSIGNMENTS_BEFORE_DELETE_ORPHAN_CLEANUP: String =
        "trg_assignments_before_delete_orphan_cleanup"
    const val TRG_EXAMS_BEFORE_DELETE_ORPHAN_CLEANUP: String =
        "trg_exams_before_delete_orphan_cleanup"
    const val TRG_CLASS_SESSIONS_BEFORE_DELETE_ORPHAN_CLEANUP: String =
        "trg_class_sessions_before_delete_orphan_cleanup"
    const val TRG_SUBJECTS_BEFORE_DELETE_CASCADE_ATTACHMENTS: String =
        "trg_subjects_before_delete_cascade_attachments"
    const val TRG_PLAN_ITEMS_BEFORE_DELETE_ORPHAN_REMINDERS: String =
        "trg_plan_items_before_delete_orphan_reminders"
    const val TRG_STUDY_PLANS_BEFORE_DELETE_ORPHAN_CLEANUP: String =
        "trg_study_plans_before_delete_orphan_cleanup"

    val ALL_PARTIAL_INDEX_NAMES: Set<String> = setOf(
        IDX_SUBJECTS_UNIQUE_ACTIVE_NORMALIZED_TITLE,
        IDX_STUDY_PLANS_UNIQUE_ACTIVE_PER_DATE
    )

    val ALL_TRIGGER_NAMES: Set<String> = setOf(
        TRG_SYSTEM_METADATA_SINGLETON_INSERT,
        TRG_SYSTEM_METADATA_SINGLETON_UPDATE,
        TRG_STUDENT_PROFILE_SINGLETON_INSERT,
        TRG_STUDENT_PROFILE_SINGLETON_UPDATE,
        TRG_SUBJECTS_TITLE_NON_BLANK_INSERT,
        TRG_SUBJECTS_TITLE_NON_BLANK_UPDATE,
        TRG_ATTACHMENTS_OWNER_INSERT,
        TRG_ATTACHMENTS_OWNER_UPDATE,
        TRG_ATTACHMENTS_PATH_INSERT,
        TRG_ATTACHMENTS_PATH_UPDATE,
        TRG_REMINDERS_OWNER_INSERT,
        TRG_REMINDERS_OWNER_UPDATE,
        TRG_ASSIGNMENTS_BEFORE_DELETE_ORPHAN_CLEANUP,
        TRG_EXAMS_BEFORE_DELETE_ORPHAN_CLEANUP,
        TRG_CLASS_SESSIONS_BEFORE_DELETE_ORPHAN_CLEANUP,
        TRG_SUBJECTS_BEFORE_DELETE_CASCADE_ATTACHMENTS,
        TRG_PLAN_ITEMS_BEFORE_DELETE_ORPHAN_REMINDERS,
        TRG_STUDY_PLANS_BEFORE_DELETE_ORPHAN_CLEANUP
    )

    private val SUBJECT_NORMALIZED_INDEX_DDL: String =
        """
        CREATE UNIQUE INDEX $IDX_SUBJECTS_UNIQUE_ACTIVE_NORMALIZED_TITLE
        ON subjects (
            lower(trim(
                replace(replace(replace(replace(
                replace(replace(replace(replace(
                    replace(replace(replace(replace(replace(replace(replace(replace(
                        title,
                        'ي', 'ی'),
                        'ك', 'ک'),
                        char(160), ' '),
                        char(9), ' '),
                        char(10), ' '),
                        char(11), ' '),
                        char(12), ' '),
                        char(13), ' '),
                    '  ', ' '), '  ', ' '), '  ', ' '), '  ', ' '),
                    '  ', ' '), '  ', ' '), '  ', ' '), '  ', ' ')
            ))
        )
        WHERE isArchived = 0
        """.trimIndent()

    private val STUDY_PLANS_ACTIVE_INDEX_DDL: String =
        """
        CREATE UNIQUE INDEX $IDX_STUDY_PLANS_UNIQUE_ACTIVE_PER_DATE
        ON study_plans (planDateJalali)
        WHERE planStatus = 'ACTIVE'
        """.trimIndent()

    /**
     * Installs or upgrades all Hadafmand-owned partial unique indexes and SQLite triggers
     * atomically and idempotently. Safe to invoke during both `onCreate` and `onOpen` on new
     * and existing v1 databases without affecting any unrelated database objects.
     */
    fun install(db: SupportSQLiteDatabase) {
        if (db.isReadOnly) return
        val startedTransaction = !db.inTransaction()
        if (startedTransaction) {
            db.beginTransaction()
        }
        try {
            installPartialUniqueIndexes(db)
            installSingletonTriggers(db)
            installSubjectTriggers(db)
            installAttachmentTriggers(db)
            installReminderTriggers(db)
            installOwnerDeleteOrphanTriggers(db)
            if (startedTransaction) {
                db.setTransactionSuccessful()
            }
        } finally {
            if (startedTransaction) {
                db.endTransaction()
            }
        }
    }

    private fun installPartialUniqueIndexes(db: SupportSQLiteDatabase) {
        // 1. Active subjects unique normalized title (8 nested space collapses -> handles up to
        //    2^8 = 256 consecutive spaces, matching SubjectEntity.MAX_TITLE_LENGTH = 256).
        ensureIndexMatchesDefinition(
            db = db,
            indexName = IDX_SUBJECTS_UNIQUE_ACTIVE_NORMALIZED_TITLE,
            createSql = SUBJECT_NORMALIZED_INDEX_DDL
        )

        // 2. At most one ACTIVE daily study plan per planDateJalali.
        ensureIndexMatchesDefinition(
            db = db,
            indexName = IDX_STUDY_PLANS_UNIQUE_ACTIVE_PER_DATE,
            createSql = STUDY_PLANS_ACTIVE_INDEX_DDL
        )
    }

    private fun ensureIndexMatchesDefinition(
        db: SupportSQLiteDatabase,
        indexName: String,
        createSql: String
    ) {
        val existingSql = db.query(
            "SELECT sql FROM sqlite_master WHERE type = 'index' AND name = ?",
            arrayOf(indexName)
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }

        if (existingSql != null && normalizeDdlForComparison(existingSql) == normalizeDdlForComparison(createSql)) {
            return
        }
        if (existingSql != null) {
            db.execSQL("DROP INDEX IF EXISTS $indexName")
        }
        db.execSQL(createSql)
    }

    private fun replaceTrigger(db: SupportSQLiteDatabase, triggerName: String, createSql: String) {
        db.execSQL("DROP TRIGGER IF EXISTS $triggerName")
        db.execSQL(createSql)
    }

    private fun normalizeDdlForComparison(ddl: String): String =
        ddl.replace(Regex("\\s+"), " ").trim()

    private fun installSingletonTriggers(db: SupportSQLiteDatabase) {
        replaceTrigger(
            db,
            TRG_SYSTEM_METADATA_SINGLETON_INSERT,
            """
            CREATE TRIGGER $TRG_SYSTEM_METADATA_SINGLETON_INSERT
            BEFORE INSERT ON system_metadata
            FOR EACH ROW
            WHEN NEW.id != 1
            BEGIN
                SELECT RAISE(ABORT, 'system_metadata must have fixed singleton id = 1');
            END
            """.trimIndent()
        )

        replaceTrigger(
            db,
            TRG_SYSTEM_METADATA_SINGLETON_UPDATE,
            """
            CREATE TRIGGER $TRG_SYSTEM_METADATA_SINGLETON_UPDATE
            BEFORE UPDATE ON system_metadata
            FOR EACH ROW
            WHEN NEW.id != 1
            BEGIN
                SELECT RAISE(ABORT, 'system_metadata id cannot be modified from 1');
            END
            """.trimIndent()
        )

        replaceTrigger(
            db,
            TRG_STUDENT_PROFILE_SINGLETON_INSERT,
            """
            CREATE TRIGGER $TRG_STUDENT_PROFILE_SINGLETON_INSERT
            BEFORE INSERT ON student_profile
            FOR EACH ROW
            WHEN NEW.id != 1
            BEGIN
                SELECT RAISE(ABORT, 'student_profile must have fixed singleton id = 1');
            END
            """.trimIndent()
        )

        replaceTrigger(
            db,
            TRG_STUDENT_PROFILE_SINGLETON_UPDATE,
            """
            CREATE TRIGGER $TRG_STUDENT_PROFILE_SINGLETON_UPDATE
            BEFORE UPDATE ON student_profile
            FOR EACH ROW
            WHEN NEW.id != 1
            BEGIN
                SELECT RAISE(ABORT, 'student_profile id cannot be modified from 1');
            END
            """.trimIndent()
        )
    }

    private fun installSubjectTriggers(db: SupportSQLiteDatabase) {
        val invalidSubjectTitleCondition = """
            length(NEW.title) > ${SubjectEntity.MAX_TITLE_LENGTH}
            OR length(trim(
                replace(replace(replace(replace(replace(replace(
                    NEW.title,
                    char(160), ' '),
                    char(9), ' '),
                    char(10), ' '),
                    char(11), ' '),
                    char(12), ' '),
                    char(13), ' ')
            )) = 0
        """.trimIndent()

        replaceTrigger(
            db,
            TRG_SUBJECTS_TITLE_NON_BLANK_INSERT,
            """
            CREATE TRIGGER $TRG_SUBJECTS_TITLE_NON_BLANK_INSERT
            BEFORE INSERT ON subjects
            FOR EACH ROW
            WHEN $invalidSubjectTitleCondition
            BEGIN
                SELECT RAISE(ABORT, 'Subject title must be non-blank and at most ${SubjectEntity.MAX_TITLE_LENGTH} characters');
            END
            """.trimIndent()
        )

        replaceTrigger(
            db,
            TRG_SUBJECTS_TITLE_NON_BLANK_UPDATE,
            """
            CREATE TRIGGER $TRG_SUBJECTS_TITLE_NON_BLANK_UPDATE
            BEFORE UPDATE ON subjects
            FOR EACH ROW
            WHEN $invalidSubjectTitleCondition
            BEGIN
                SELECT RAISE(ABORT, 'Subject title must be non-blank and at most ${SubjectEntity.MAX_TITLE_LENGTH} characters');
            END
            """.trimIndent()
        )
    }

    private fun installAttachmentTriggers(db: SupportSQLiteDatabase) {
        val attachmentOwnerCountExpr = """
            (
                (CASE WHEN NEW.assignmentId IS NOT NULL THEN 1 ELSE 0 END) +
                (CASE WHEN NEW.examId IS NOT NULL THEN 1 ELSE 0 END) +
                (CASE WHEN NEW.classSessionId IS NOT NULL THEN 1 ELSE 0 END) +
                (CASE WHEN NEW.studyPlanId IS NOT NULL THEN 1 ELSE 0 END)
            )
        """.trimIndent()

        // INSERT contract: strictly 1 owner AND lifecycleState IN ('ACTIVE', 'MISSING_FILE').
        replaceTrigger(
            db,
            TRG_ATTACHMENTS_OWNER_INSERT,
            """
            CREATE TRIGGER $TRG_ATTACHMENTS_OWNER_INSERT
            BEFORE INSERT ON attachments
            FOR EACH ROW
            WHEN $attachmentOwnerCountExpr != 1
              OR NEW.lifecycleState NOT IN ('ACTIVE', 'MISSING_FILE')
            BEGIN
                SELECT RAISE(ABORT, 'Attachment INSERT requires exactly one owner and lifecycleState ACTIVE or MISSING_FILE');
            END
            """.trimIndent()
        )

        // UPDATE contract:
        // - 1 owner  <=> lifecycleState IN ('ACTIVE', 'MISSING_FILE')
        // - 0 owners <=> lifecycleState = 'PENDING_DELETE'
        // - > 1 owners or any mismatched state: REJECTED.
        replaceTrigger(
            db,
            TRG_ATTACHMENTS_OWNER_UPDATE,
            """
            CREATE TRIGGER $TRG_ATTACHMENTS_OWNER_UPDATE
            BEFORE UPDATE ON attachments
            FOR EACH ROW
            WHEN NOT (
                ($attachmentOwnerCountExpr = 1 AND NEW.lifecycleState IN ('ACTIVE', 'MISSING_FILE'))
                OR
                ($attachmentOwnerCountExpr = 0 AND NEW.lifecycleState = 'PENDING_DELETE')
            )
            BEGIN
                SELECT RAISE(ABORT, 'Attachment violates ownership/lifecycle contract (1 owner => ACTIVE|MISSING_FILE, 0 owners => PENDING_DELETE)');
            END
            """.trimIndent()
        )

        // Path validation guards matching AttachmentEntity.validateRelativeFilePathFormat 1-to-1:
        // 1. Exact case-sensitive 'attachments/' prefix
        // 2. No embedded NUL byte (inspected via BLOB cast so NUL cannot truncate text checks)
        // 3. No '..' traversal or backslashes
        // 4. Filename length in 1..128, starting with [A-Za-z0-9], all chars strictly in [A-Za-z0-9._-]
        // 5. No leading or mid-filename generation tokens matching (?i)(^|[_-])(gen|generation)([_-]|\d)
        // 6. Does not embed system_metadata.activeAttachmentGenerationId
        val invalidPathCondition = """
            NEW.relativeFilePath IS NULL
            OR instr(CAST(NEW.relativeFilePath AS BLOB), X'00') > 0
            OR substr(NEW.relativeFilePath, 1, 12) != 'attachments/'
            OR length(substr(NEW.relativeFilePath, 13)) < 1
            OR length(substr(NEW.relativeFilePath, 13)) > 128
            OR instr(NEW.relativeFilePath, '..') > 0
            OR instr(NEW.relativeFilePath, '\') > 0
            OR instr(substr(NEW.relativeFilePath, 13), '/') > 0
            OR substr(NEW.relativeFilePath, 13, 1) NOT GLOB '[A-Za-z0-9]'
            OR substr(NEW.relativeFilePath, 13) GLOB '*[^A-Za-z0-9._-]*'
            OR lower(substr(NEW.relativeFilePath, 13)) GLOB 'gen[0-9_-]*'
            OR lower(substr(NEW.relativeFilePath, 13)) GLOB 'generation[0-9_-]*'
            OR lower(substr(NEW.relativeFilePath, 13)) GLOB '*[_-]gen[0-9_-]*'
            OR lower(substr(NEW.relativeFilePath, 13)) GLOB '*[_-]generation[0-9_-]*'
        """.trimIndent()

        val activeGenCheckBody = """
            SELECT CASE
                WHEN $invalidPathCondition
                THEN RAISE(ABORT, 'Attachment relativeFilePath violates attachments/<filename> security policy')
            END;
            SELECT CASE
                WHEN EXISTS (
                    SELECT 1 FROM system_metadata sm
                    WHERE sm.id = 1
                      AND length(trim(sm.activeAttachmentGenerationId)) > 0
                      AND instr(lower(NEW.relativeFilePath), lower(sm.activeAttachmentGenerationId)) > 0
                )
                THEN RAISE(ABORT, 'Attachment relativeFilePath must not embed active attachment generation ID')
            END;
        """.trimIndent()

        replaceTrigger(
            db,
            TRG_ATTACHMENTS_PATH_INSERT,
            """
            CREATE TRIGGER $TRG_ATTACHMENTS_PATH_INSERT
            BEFORE INSERT ON attachments
            FOR EACH ROW
            BEGIN
                $activeGenCheckBody
            END
            """.trimIndent()
        )

        replaceTrigger(
            db,
            TRG_ATTACHMENTS_PATH_UPDATE,
            """
            CREATE TRIGGER $TRG_ATTACHMENTS_PATH_UPDATE
            BEFORE UPDATE OF relativeFilePath ON attachments
            FOR EACH ROW
            BEGIN
                $activeGenCheckBody
            END
            """.trimIndent()
        )
    }

    private fun installReminderTriggers(db: SupportSQLiteDatabase) {
        val newReminderOwnerCountExpr = """
            (
                (CASE WHEN NEW.assignmentId IS NOT NULL THEN 1 ELSE 0 END) +
                (CASE WHEN NEW.examId IS NOT NULL THEN 1 ELSE 0 END) +
                (CASE WHEN NEW.planItemId IS NOT NULL THEN 1 ELSE 0 END)
            )
        """.trimIndent()

        val oldReminderOwnerCountExpr = """
            (
                (CASE WHEN OLD.assignmentId IS NOT NULL THEN 1 ELSE 0 END) +
                (CASE WHEN OLD.examId IS NOT NULL THEN 1 ELSE 0 END) +
                (CASE WHEN OLD.planItemId IS NOT NULL THEN 1 ELSE 0 END)
            )
        """.trimIndent()

        // INSERT: strictly 1 non-null owner among assignmentId, examId, planItemId.
        replaceTrigger(
            db,
            TRG_REMINDERS_OWNER_INSERT,
            """
            CREATE TRIGGER $TRG_REMINDERS_OWNER_INSERT
            BEFORE INSERT ON reminders
            FOR EACH ROW
            WHEN $newReminderOwnerCountExpr != 1
            BEGIN
                SELECT RAISE(ABORT, 'Reminder must reference exactly one owner on INSERT');
            END
            """.trimIndent()
        )

        // UPDATE:
        // 1. Forbids multi-ownership (> 1).
        // 2. Forbids an orphaned reminder (0 owners) from being enabled (isEnabled != 0).
        // 3. Forbids detaching an owned reminder (1 -> 0) unless isEnabled = 0 AND pendingWorkCancel = 1.
        // 4. Allows confirmWorkCancelled (0 -> 0 with isEnabled = 0, pendingWorkCancel = 0).
        replaceTrigger(
            db,
            TRG_REMINDERS_OWNER_UPDATE,
            """
            CREATE TRIGGER $TRG_REMINDERS_OWNER_UPDATE
            BEFORE UPDATE ON reminders
            FOR EACH ROW
            WHEN $newReminderOwnerCountExpr > 1
              OR ($newReminderOwnerCountExpr = 0 AND NEW.isEnabled != 0)
              OR ($oldReminderOwnerCountExpr = 1 AND $newReminderOwnerCountExpr = 0 AND (NEW.isEnabled != 0 OR NEW.pendingWorkCancel != 1))
            BEGIN
                SELECT RAISE(ABORT, 'Reminder violates ownership/cancellation contract');
            END
            """.trimIndent()
        )
    }

    /**
     * Installs `BEFORE DELETE` triggers on all owner tables and cascade ancestors so that deleting
     * an owner via Repository, direct DAO, raw SQL, or FK cascade atomically transitions:
     * - owned `attachments` -> owner FK = `NULL`, `lifecycleState = 'PENDING_DELETE'`
     * - owned `reminders` -> owner FK = `NULL`, `isEnabled = 0`, `pendingWorkCancel = 1`
     *   (keeping `workRequestName` intact).
     *
     * Because cascade ancestors (`subjects -> class_sessions`, `study_plans -> plan_items`) have
     * explicit triggers, this works identically regardless of `PRAGMA recursive_triggers`.
     */
    private fun installOwnerDeleteOrphanTriggers(db: SupportSQLiteDatabase) {
        replaceTrigger(
            db,
            TRG_ASSIGNMENTS_BEFORE_DELETE_ORPHAN_CLEANUP,
            """
            CREATE TRIGGER $TRG_ASSIGNMENTS_BEFORE_DELETE_ORPHAN_CLEANUP
            BEFORE DELETE ON assignments
            FOR EACH ROW
            BEGIN
                UPDATE attachments
                SET assignmentId = NULL,
                    lifecycleState = 'PENDING_DELETE'
                WHERE assignmentId = OLD.id;

                UPDATE reminders
                SET assignmentId = NULL,
                    isEnabled = 0,
                    pendingWorkCancel = 1
                WHERE assignmentId = OLD.id;
            END
            """.trimIndent()
        )

        replaceTrigger(
            db,
            TRG_EXAMS_BEFORE_DELETE_ORPHAN_CLEANUP,
            """
            CREATE TRIGGER $TRG_EXAMS_BEFORE_DELETE_ORPHAN_CLEANUP
            BEFORE DELETE ON exams
            FOR EACH ROW
            BEGIN
                UPDATE attachments
                SET examId = NULL,
                    lifecycleState = 'PENDING_DELETE'
                WHERE examId = OLD.id;

                UPDATE reminders
                SET examId = NULL,
                    isEnabled = 0,
                    pendingWorkCancel = 1
                WHERE examId = OLD.id;
            END
            """.trimIndent()
        )

        replaceTrigger(
            db,
            TRG_CLASS_SESSIONS_BEFORE_DELETE_ORPHAN_CLEANUP,
            """
            CREATE TRIGGER $TRG_CLASS_SESSIONS_BEFORE_DELETE_ORPHAN_CLEANUP
            BEFORE DELETE ON class_sessions
            FOR EACH ROW
            BEGIN
                UPDATE attachments
                SET classSessionId = NULL,
                    lifecycleState = 'PENDING_DELETE'
                WHERE classSessionId = OLD.id;
            END
            """.trimIndent()
        )

        replaceTrigger(
            db,
            TRG_SUBJECTS_BEFORE_DELETE_CASCADE_ATTACHMENTS,
            """
            CREATE TRIGGER $TRG_SUBJECTS_BEFORE_DELETE_CASCADE_ATTACHMENTS
            BEFORE DELETE ON subjects
            FOR EACH ROW
            BEGIN
                UPDATE attachments
                SET classSessionId = NULL,
                    lifecycleState = 'PENDING_DELETE'
                WHERE classSessionId IN (
                    SELECT id FROM class_sessions WHERE subjectId = OLD.id
                );
            END
            """.trimIndent()
        )

        replaceTrigger(
            db,
            TRG_PLAN_ITEMS_BEFORE_DELETE_ORPHAN_REMINDERS,
            """
            CREATE TRIGGER $TRG_PLAN_ITEMS_BEFORE_DELETE_ORPHAN_REMINDERS
            BEFORE DELETE ON plan_items
            FOR EACH ROW
            BEGIN
                UPDATE reminders
                SET planItemId = NULL,
                    isEnabled = 0,
                    pendingWorkCancel = 1
                WHERE planItemId = OLD.id;
            END
            """.trimIndent()
        )

        replaceTrigger(
            db,
            TRG_STUDY_PLANS_BEFORE_DELETE_ORPHAN_CLEANUP,
            """
            CREATE TRIGGER $TRG_STUDY_PLANS_BEFORE_DELETE_ORPHAN_CLEANUP
            BEFORE DELETE ON study_plans
            FOR EACH ROW
            BEGIN
                UPDATE attachments
                SET studyPlanId = NULL,
                    lifecycleState = 'PENDING_DELETE'
                WHERE studyPlanId = OLD.id;

                UPDATE reminders
                SET planItemId = NULL,
                    isEnabled = 0,
                    pendingWorkCancel = 1
                WHERE planItemId IN (
                    SELECT id FROM plan_items WHERE studyPlanId = OLD.id
                );
            END
            """.trimIndent()
        )
    }
}
