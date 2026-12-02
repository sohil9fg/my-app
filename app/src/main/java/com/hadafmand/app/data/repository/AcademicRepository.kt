package com.hadafmand.app.data.repository

import androidx.room.withTransaction
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.JalaliDateIntValidator
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.data.local.dao.AssignmentDao
import com.hadafmand.app.data.local.dao.ClassSessionDao
import com.hadafmand.app.data.local.dao.ExamDao
import com.hadafmand.app.data.local.dao.StudySessionDao
import com.hadafmand.app.data.local.dao.SubjectDao
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.entity.AssignmentEntity
import com.hadafmand.app.data.local.entity.AssignmentPriority
import com.hadafmand.app.data.local.entity.AssignmentStatus
import com.hadafmand.app.data.local.entity.ClassSessionEntity
import com.hadafmand.app.data.local.entity.ExamEntity
import com.hadafmand.app.data.local.entity.ExamType
import com.hadafmand.app.data.local.entity.StudySessionEntity
import com.hadafmand.app.data.local.entity.SubjectEntity
import kotlinx.coroutines.flow.Flow
import java.util.Locale

/**
 * Thrown when attempting to create, rename, or unarchive an active subject whose normalized title
 * collides with another active subject. Extends [IllegalArgumentException] for full backward
 * compatibility with existing repository contracts and tests.
 */
class DuplicateActiveSubjectException(message: String) : IllegalArgumentException(message)

/**
 * Repository managing core academic entities: Subjects, ClassSessions, Assignments, Exams,
 * and actual StudySessions.
 *
 * Enforces:
 * - Strict Jalali date validation via [JalaliCalendarEngine] on every insert/update.
 * - Active-subject normalized title deduplication enforced at both Repository level and SQLite
 *   Partial Unique Index (`idx_subjects_unique_active_normalized_title`), while allowing archived
 *   duplicates.
 * - Snapshot preservation so permanent subject deletion never erases assignment, exam, or
 *   study session history.
 */
class AcademicRepository(
    private val database: HadafmandDatabase,
    private val subjectDao: SubjectDao,
    private val classSessionDao: ClassSessionDao,
    private val assignmentDao: AssignmentDao,
    private val examDao: ExamDao,
    private val studySessionDao: StudySessionDao,
    private val calendarEngine: JalaliCalendarEngine,
    private val schoolClock: SchoolClock
) {

    // region Subjects

    fun observeActiveSubjects(): Flow<List<SubjectEntity>> = subjectDao.observeActiveSubjects()

    fun observeAllSubjects(): Flow<List<SubjectEntity>> = subjectDao.observeAllSubjects()

    suspend fun getSubjectById(id: Long): SubjectEntity? = subjectDao.getSubjectById(id)

    suspend fun createSubject(
        title: String,
        colorHex: String,
        teacherName: String? = null,
        importanceWeight: Int = 3,
        difficultyLevel: Int = 3
    ): SubjectEntity {
        val cleanedTitle = title.trim()
        require(normalizeSubjectTitle(cleanedTitle).isNotBlank()) { "Subject title must not be blank" }
        require(cleanedTitle.length <= SubjectEntity.MAX_TITLE_LENGTH) {
            "Subject title length ${cleanedTitle.length} exceeds maximum allowed ${SubjectEntity.MAX_TITLE_LENGTH} characters"
        }
        // Fail fast if Room database is closed before entering Room's TransactionExecutor
        subjectDao.getActiveSubjects()
        return database.withTransaction {
            ensureUniqueActiveSubjectTitle(candidateTitle = cleanedTitle, excludingSubjectId = null)
            val now = schoolClock.currentEpochUtcMillis()
            val entity = SubjectEntity(
                title = cleanedTitle,
                colorHex = colorHex.trim(),
                teacherName = teacherName?.trim()?.takeIf { it.isNotEmpty() },
                importanceWeight = importanceWeight,
                difficultyLevel = difficultyLevel,
                isArchived = false,
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now
            )
            val id = subjectDao.insertSubject(entity)
            entity.copy(id = id)
        }
    }

    suspend fun updateSubject(subject: SubjectEntity): SubjectEntity {
        val cleanedTitle = subject.title.trim()
        require(subject.id > 0L) { "Subject id must be positive for update" }
        require(normalizeSubjectTitle(cleanedTitle).isNotBlank()) { "Subject title must not be blank" }
        require(cleanedTitle.length <= SubjectEntity.MAX_TITLE_LENGTH) {
            "Subject title length ${cleanedTitle.length} exceeds maximum allowed ${SubjectEntity.MAX_TITLE_LENGTH} characters"
        }
        // Fail fast if Room database is closed before entering Room's TransactionExecutor
        subjectDao.getSubjectById(subject.id)
        return database.withTransaction {
            val existing = subjectDao.getSubjectById(subject.id)
                ?: throw IllegalArgumentException("Subject with id=${subject.id} does not exist")
            if (!subject.isArchived) {
                ensureUniqueActiveSubjectTitle(
                    candidateTitle = cleanedTitle,
                    excludingSubjectId = subject.id
                )
            }
            val now = maxOf(schoolClock.currentEpochUtcMillis(), existing.createdAtUtcMillis)
            val updated = subject.copy(
                title = cleanedTitle,
                colorHex = subject.colorHex.trim(),
                teacherName = subject.teacherName?.trim()?.takeIf { it.isNotEmpty() },
                createdAtUtcMillis = existing.createdAtUtcMillis,
                updatedAtUtcMillis = now
            )
            subjectDao.updateSubject(updated)
            updated
        }
    }

    suspend fun archiveSubject(id: Long): Boolean {
        subjectDao.getSubjectById(id)
        return database.withTransaction {
            val existing = subjectDao.getSubjectById(id) ?: return@withTransaction false
            if (existing.isArchived) {
                return@withTransaction true
            }
            val now = maxOf(schoolClock.currentEpochUtcMillis(), existing.createdAtUtcMillis)
            subjectDao.updateArchiveStatus(id = id, isArchived = true, updatedAtUtcMillis = now) > 0
        }
    }

    suspend fun unarchiveSubject(id: Long): Boolean {
        subjectDao.getSubjectById(id)
        return database.withTransaction {
            val existing = subjectDao.getSubjectById(id) ?: return@withTransaction false
            if (!existing.isArchived) {
                return@withTransaction true
            }
            ensureUniqueActiveSubjectTitle(candidateTitle = existing.title, excludingSubjectId = existing.id)
            val now = maxOf(schoolClock.currentEpochUtcMillis(), existing.createdAtUtcMillis)
            subjectDao.updateArchiveStatus(id = id, isArchived = false, updatedAtUtcMillis = now) > 0
        }
    }

    /**
     * Permanently deletes a subject. Room FK policies automatically:
     * - CASCADE delete weekly `class_sessions` owned by this subject.
     * - SET NULL `subjectId` on `assignments`, `exams`, `plan_items`, and `study_sessions`
     *   while preserving their historical snapshots.
     */
    suspend fun deleteSubjectPermanently(id: Long): Boolean =
        subjectDao.deleteSubjectById(id) > 0

    private suspend fun ensureUniqueActiveSubjectTitle(
        candidateTitle: String,
        excludingSubjectId: Long?
    ) {
        val normalizedCandidate = normalizeSubjectTitle(candidateTitle)
        val conflict = subjectDao.getActiveSubjects().any { existing ->
            existing.id != excludingSubjectId &&
                normalizeSubjectTitle(existing.title) == normalizedCandidate
        }
        if (conflict) {
            throw DuplicateActiveSubjectException(
                "An active subject with title '$candidateTitle' already exists"
            )
        }
    }

    // endregion

    // region ClassSessions

    fun observeAllClassSessions(): Flow<List<ClassSessionEntity>> =
        classSessionDao.observeAllClassSessions()

    fun observeClassSessionsByWeekday(weekdayIndex: Int): Flow<List<ClassSessionEntity>> {
        require(weekdayIndex in 0..6) {
            "weekdayIndex $weekdayIndex is invalid (expected 0..6)"
        }
        return classSessionDao.observeClassSessionsByWeekday(weekdayIndex)
    }

    fun observeClassSessionsForSubject(subjectId: Long): Flow<List<ClassSessionEntity>> =
        classSessionDao.observeClassSessionsForSubject(subjectId)

    suspend fun createClassSession(
        subjectId: Long,
        weekdayIndex: Int,
        startMinuteOfDay: Int,
        endMinuteOfDay: Int,
        locationOrRoom: String? = null,
        isRecurringWeekly: Boolean = true,
        specificDateJalali: Int? = null
    ): ClassSessionEntity {
        if (specificDateJalali != null) {
            JalaliDateIntValidator.requireValid(specificDateJalali, calendarEngine)
        }
        return database.withTransaction {
            val now = schoolClock.currentEpochUtcMillis()
            val entity = ClassSessionEntity(
                subjectId = subjectId,
                weekdayIndex = weekdayIndex,
                startMinuteOfDay = startMinuteOfDay,
                endMinuteOfDay = endMinuteOfDay,
                locationOrRoom = locationOrRoom?.trim()?.takeIf { it.isNotEmpty() },
                isRecurringWeekly = isRecurringWeekly,
                specificDateJalali = specificDateJalali,
                createdAtUtcMillis = now
            )
            val id = classSessionDao.insertClassSession(entity)
            entity.copy(id = id)
        }
    }

    suspend fun updateClassSession(session: ClassSessionEntity): ClassSessionEntity {
        require(session.id > 0L) { "ClassSession id must be positive for update" }
        if (session.specificDateJalali != null) {
            JalaliDateIntValidator.requireValid(session.specificDateJalali, calendarEngine)
        }
        classSessionDao.updateClassSession(session)
        return session
    }

    suspend fun deleteClassSession(id: Long): Boolean =
        classSessionDao.deleteClassSessionById(id) > 0

    // endregion

    // region Assignments

    fun observeAllAssignments(): Flow<List<AssignmentEntity>> = assignmentDao.observeAllAssignments()

    fun observeAssignmentsByDate(dueDateJalali: Int): Flow<List<AssignmentEntity>> {
        JalaliDateIntValidator.requireValid(dueDateJalali, calendarEngine)
        return assignmentDao.observeAssignmentsByDate(dueDateJalali)
    }

    fun observeAssignmentsByStatus(status: AssignmentStatus): Flow<List<AssignmentEntity>> =
        assignmentDao.observeAssignmentsByStatus(status)

    suspend fun getAssignmentById(id: Long): AssignmentEntity? = assignmentDao.getAssignmentById(id)

    suspend fun createAssignment(
        subjectId: Long?,
        title: String,
        dueDateJalali: Int,
        subjectNameSnapshot: String? = null,
        description: String? = null,
        dueMinuteOfDay: Int? = null,
        priority: AssignmentPriority = AssignmentPriority.MEDIUM,
        status: AssignmentStatus = AssignmentStatus.PENDING,
        estimatedMinutes: Int? = null
    ): AssignmentEntity {
        JalaliDateIntValidator.requireValid(dueDateJalali, calendarEngine)
        return database.withTransaction {
            val resolvedSnapshot = resolveSubjectSnapshot(subjectId, subjectNameSnapshot)
            val now = schoolClock.currentEpochUtcMillis()
            val entity = AssignmentEntity(
                subjectId = subjectId,
                subjectNameSnapshot = resolvedSnapshot,
                title = title.trim(),
                description = description?.trim()?.takeIf { it.isNotEmpty() },
                dueDateJalali = dueDateJalali,
                dueMinuteOfDay = dueMinuteOfDay,
                priority = priority,
                status = status,
                estimatedMinutes = estimatedMinutes,
                actualMinutes = null,
                completedAtUtcMillis = if (status == AssignmentStatus.COMPLETED) now else null,
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now
            )
            val id = assignmentDao.insertAssignment(entity)
            entity.copy(id = id)
        }
    }

    suspend fun updateAssignment(assignment: AssignmentEntity): AssignmentEntity {
        require(assignment.id > 0L) { "Assignment id must be positive for update" }
        JalaliDateIntValidator.requireValid(assignment.dueDateJalali, calendarEngine)
        return database.withTransaction {
            val existing = assignmentDao.getAssignmentById(assignment.id)
                ?: throw IllegalArgumentException("Assignment with id=${assignment.id} does not exist")
            val now = maxOf(schoolClock.currentEpochUtcMillis(), existing.createdAtUtcMillis)
            val updated = assignment.copy(
                title = assignment.title.trim(),
                subjectNameSnapshot = assignment.subjectNameSnapshot.trim(),
                createdAtUtcMillis = existing.createdAtUtcMillis,
                updatedAtUtcMillis = now
            )
            assignmentDao.updateAssignment(updated)
            updated
        }
    }

    suspend fun updateAssignmentStatus(
        id: Long,
        status: AssignmentStatus,
        actualMinutes: Int? = null
    ): Boolean {
        if (actualMinutes != null) {
            require(actualMinutes >= 0) { "actualMinutes must be >= 0, got $actualMinutes" }
        }
        return database.withTransaction {
            val existing = assignmentDao.getAssignmentById(id) ?: return@withTransaction false
            val now = maxOf(schoolClock.currentEpochUtcMillis(), existing.createdAtUtcMillis)
            val completedAt = when (status) {
                AssignmentStatus.COMPLETED -> existing.completedAtUtcMillis ?: now
                else -> null
            }
            assignmentDao.updateAssignmentStatus(
                id = id,
                status = status,
                actualMinutes = actualMinutes ?: existing.actualMinutes,
                completedAtUtcMillis = completedAt,
                updatedAtUtcMillis = now
            ) > 0
        }
    }

    suspend fun deleteAssignment(id: Long): Boolean = assignmentDao.deleteAssignmentById(id) > 0

    // endregion

    // region Exams

    fun observeAllExams(): Flow<List<ExamEntity>> = examDao.observeAllExams()

    fun observeExamsByDate(examDateJalali: Int): Flow<List<ExamEntity>> {
        JalaliDateIntValidator.requireValid(examDateJalali, calendarEngine)
        return examDao.observeExamsByDate(examDateJalali)
    }

    fun observeUpcomingExams(fromDateJalali: Int): Flow<List<ExamEntity>> {
        JalaliDateIntValidator.requireValid(fromDateJalali, calendarEngine)
        return examDao.observeUpcomingExams(fromDateJalali)
    }

    suspend fun getExamById(id: Long): ExamEntity? = examDao.getExamById(id)

    suspend fun createExam(
        subjectId: Long?,
        title: String,
        examDateJalali: Int,
        subjectNameSnapshot: String? = null,
        syllabusNotes: String? = null,
        startMinuteOfDay: Int? = null,
        durationMinutes: Int? = null,
        examType: ExamType = ExamType.CLASS_EXAM,
        scoreObtained: Double? = null,
        maxScore: Double? = null
    ): ExamEntity {
        JalaliDateIntValidator.requireValid(examDateJalali, calendarEngine)
        return database.withTransaction {
            val resolvedSnapshot = resolveSubjectSnapshot(subjectId, subjectNameSnapshot)
            val now = schoolClock.currentEpochUtcMillis()
            val entity = ExamEntity(
                subjectId = subjectId,
                subjectNameSnapshot = resolvedSnapshot,
                title = title.trim(),
                syllabusNotes = syllabusNotes?.trim()?.takeIf { it.isNotEmpty() },
                examDateJalali = examDateJalali,
                startMinuteOfDay = startMinuteOfDay,
                durationMinutes = durationMinutes,
                examType = examType,
                scoreObtained = scoreObtained,
                maxScore = maxScore,
                createdAtUtcMillis = now,
                updatedAtUtcMillis = now
            )
            val id = examDao.insertExam(entity)
            entity.copy(id = id)
        }
    }

    suspend fun updateExam(exam: ExamEntity): ExamEntity {
        require(exam.id > 0L) { "Exam id must be positive for update" }
        JalaliDateIntValidator.requireValid(exam.examDateJalali, calendarEngine)
        return database.withTransaction {
            val existing = examDao.getExamById(exam.id)
                ?: throw IllegalArgumentException("Exam with id=${exam.id} does not exist")
            val now = maxOf(schoolClock.currentEpochUtcMillis(), existing.createdAtUtcMillis)
            val updated = exam.copy(
                title = exam.title.trim(),
                subjectNameSnapshot = exam.subjectNameSnapshot.trim(),
                createdAtUtcMillis = existing.createdAtUtcMillis,
                updatedAtUtcMillis = now
            )
            examDao.updateExam(updated)
            updated
        }
    }

    suspend fun recordExamScore(id: Long, scoreObtained: Double, maxScore: Double): Boolean {
        require(scoreObtained >= 0.0) { "scoreObtained must be >= 0.0" }
        require(maxScore > 0.0) { "maxScore must be > 0.0" }
        require(scoreObtained <= maxScore) { "scoreObtained ($scoreObtained) cannot exceed maxScore ($maxScore)" }
        return database.withTransaction {
            val existing = examDao.getExamById(id) ?: return@withTransaction false
            val now = maxOf(schoolClock.currentEpochUtcMillis(), existing.createdAtUtcMillis)
            examDao.updateExamScore(
                id = id,
                scoreObtained = scoreObtained,
                maxScore = maxScore,
                updatedAtUtcMillis = now
            ) > 0
        }
    }

    suspend fun deleteExam(id: Long): Boolean = examDao.deleteExamById(id) > 0

    // endregion

    // region StudySessions

    fun observeAllStudySessions(): Flow<List<StudySessionEntity>> =
        studySessionDao.observeAllStudySessions()

    fun observeStudySessionsByDate(sessionDateJalali: Int): Flow<List<StudySessionEntity>> {
        JalaliDateIntValidator.requireValid(sessionDateJalali, calendarEngine)
        return studySessionDao.observeStudySessionsByDate(sessionDateJalali)
    }

    suspend fun getStudySessionsByDate(sessionDateJalali: Int): List<StudySessionEntity> {
        JalaliDateIntValidator.requireValid(sessionDateJalali, calendarEngine)
        return studySessionDao.getStudySessionsByDate(sessionDateJalali)
    }

    suspend fun getStudySessionById(id: Long): StudySessionEntity? =
        studySessionDao.getStudySessionById(id)

    suspend fun logStudySession(
        sessionDateJalali: Int,
        startedAtUtcMillis: Long,
        endedAtUtcMillis: Long,
        focusedMinutes: Int,
        subjectId: Long? = null,
        planItemId: Long? = null,
        assignmentId: Long? = null,
        subjectNameSnapshot: String? = null,
        selfFocusRating: Int? = null,
        notes: String? = null
    ): StudySessionEntity {
        JalaliDateIntValidator.requireValid(sessionDateJalali, calendarEngine)
        return database.withTransaction {
            val resolvedSnapshot = resolveSubjectSnapshot(subjectId, subjectNameSnapshot)
            val entity = StudySessionEntity(
                subjectId = subjectId,
                planItemId = planItemId,
                assignmentId = assignmentId,
                sessionDateJalali = sessionDateJalali,
                subjectNameSnapshot = resolvedSnapshot,
                startedAtUtcMillis = startedAtUtcMillis,
                endedAtUtcMillis = endedAtUtcMillis,
                focusedMinutes = focusedMinutes,
                selfFocusRating = selfFocusRating,
                notes = notes?.trim()?.takeIf { it.isNotEmpty() }
            )
            val id = studySessionDao.insertStudySession(entity)
            entity.copy(id = id)
        }
    }

    suspend fun updateStudySession(session: StudySessionEntity): StudySessionEntity {
        require(session.id > 0L) { "StudySession id must be positive for update" }
        JalaliDateIntValidator.requireValid(session.sessionDateJalali, calendarEngine)
        studySessionDao.updateStudySession(session)
        return session
    }

    suspend fun deleteStudySession(id: Long): Boolean =
        studySessionDao.deleteStudySessionById(id) > 0

    // endregion

    private suspend fun resolveSubjectSnapshot(
        subjectId: Long?,
        explicitSnapshot: String?
    ): String {
        val cleanedExplicit = explicitSnapshot?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanedExplicit != null) {
            return cleanedExplicit
        }
        if (subjectId != null) {
            val subject = subjectDao.getSubjectById(subjectId)
                ?: throw IllegalArgumentException("Referenced Subject id=$subjectId does not exist")
            return subject.title
        }
        throw IllegalArgumentException(
            "subjectNameSnapshot must be provided when subjectId is null"
        )
    }

    companion object {
        internal fun normalizeSubjectTitle(rawTitle: String): String =
            rawTitle
                .replace('\u064A', '\u06CC') // Arabic Yeh -> Persian Yeh
                .replace('\u0643', '\u06A9') // Arabic Kaf -> Persian Kaf
                .replace('\u00A0', ' ')      // Non-breaking space -> ASCII space
                .replace('\u000B', ' ')      // Vertical tab -> ASCII space
                .replace('\u000C', ' ')      // Form feed -> ASCII space
                .replace(Regex("[ \\t\\n\\r]+"), " ")
                .trim()
                .lowercase(Locale.ROOT)
    }
}
