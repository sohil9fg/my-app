package com.hadafmand.app.domain.subject

import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteException
import com.hadafmand.app.data.local.db.HadafmandDatabaseIntegrity
import com.hadafmand.app.data.local.entity.SubjectEntity
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.DuplicateActiveSubjectException
import com.hadafmand.app.ui.subjects.SubjectFieldErrors
import com.hadafmand.app.ui.subjects.SubjectFilterTab
import com.hadafmand.app.ui.subjects.SubjectFormInput
import com.hadafmand.app.ui.subjects.SubjectSortOption
import com.hadafmand.app.ui.subjects.SubjectValidation
import com.hadafmand.app.ui.subjects.SubjectValidationResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import java.text.Collator
import java.util.Locale

sealed interface SubjectOperationResult<out T> {
    data class Success<T>(val data: T) : SubjectOperationResult<T>
    data class ValidationFailure(val fieldErrors: SubjectFieldErrors, val message: String) :
        SubjectOperationResult<Nothing>
    data class DuplicateActiveTitle(val message: String) : SubjectOperationResult<Nothing>
    data class NotFound(val message: String) : SubjectOperationResult<Nothing>
    data class StorageFailure(val message: String, val cause: Throwable? = null) :
        SubjectOperationResult<Nothing>
}

/**
 * Domain UseCase coordinating Student Subject Management (Phase 3 Sub-phase D) cleanly over
 * [AcademicRepository] without duplicating repository or SQLite invariants.
 *
 * Guarantees:
 * - Single-source title normalization via [AcademicRepository.normalizeSubjectTitle].
 * - Soft-archive only (`archiveSubject` / `unarchiveSubject`); never invokes permanent deletion.
 * - Deterministic translation of both Repository duplicate exceptions and SQLite
 *   [SQLiteConstraintException] (from concurrent races or triggers) into clear Persian messages.
 * - Clean coroutine cancellation propagation.
 */
class ManageSubjectsUseCase(
    private val academicRepository: AcademicRepository
) {

    fun observeAllSubjects(): Flow<List<SubjectEntity>> = academicRepository.observeAllSubjects()

    fun observeActiveSubjects(): Flow<List<SubjectEntity>> = academicRepository.observeActiveSubjects()

    suspend fun getSubjectById(id: Long): SubjectEntity? = academicRepository.getSubjectById(id)

    suspend fun createSubject(input: SubjectFormInput): SubjectOperationResult<SubjectEntity> {
        val validated = when (val result = SubjectValidation.validate(input)) {
            is SubjectValidationResult.Invalid -> {
                return SubjectOperationResult.ValidationFailure(
                    fieldErrors = result.errors,
                    message = firstFieldError(result.errors)
                )
            }
            is SubjectValidationResult.Valid -> result.validated
        }

        return try {
            val created = academicRepository.createSubject(
                title = validated.title,
                colorHex = validated.colorHex,
                teacherName = validated.teacherName,
                importanceWeight = validated.importanceWeight,
                difficultyLevel = validated.difficultyLevel
            )
            SubjectOperationResult.Success(created)
        } catch (t: Throwable) {
            if (t is CancellationException) currentCoroutineContext().ensureActive()
            mapSubjectWriteException(t, isUnarchive = false)
        }
    }

    suspend fun updateSubject(
        subjectId: Long,
        input: SubjectFormInput
    ): SubjectOperationResult<SubjectEntity> {
        if (subjectId <= 0L) {
            return SubjectOperationResult.NotFound(MSG_SUBJECT_NOT_FOUND)
        }
        val validated = when (val result = SubjectValidation.validate(input)) {
            is SubjectValidationResult.Invalid -> {
                return SubjectOperationResult.ValidationFailure(
                    fieldErrors = result.errors,
                    message = firstFieldError(result.errors)
                )
            }
            is SubjectValidationResult.Valid -> result.validated
        }

        return try {
            val existing = academicRepository.getSubjectById(subjectId)
                ?: return SubjectOperationResult.NotFound(MSG_SUBJECT_NOT_FOUND)
            val updated = academicRepository.updateSubject(
                existing.copy(
                    title = validated.title,
                    colorHex = validated.colorHex,
                    teacherName = validated.teacherName,
                    importanceWeight = validated.importanceWeight,
                    difficultyLevel = validated.difficultyLevel
                )
            )
            SubjectOperationResult.Success(updated)
        } catch (t: Throwable) {
            if (t is CancellationException) currentCoroutineContext().ensureActive()
            mapSubjectWriteException(t, isUnarchive = false)
        }
    }

    suspend fun archiveSubject(subjectId: Long): SubjectOperationResult<Boolean> {
        if (subjectId <= 0L) {
            return SubjectOperationResult.NotFound(MSG_SUBJECT_NOT_FOUND)
        }
        return try {
            val archived = academicRepository.archiveSubject(subjectId)
            if (archived) {
                SubjectOperationResult.Success(true)
            } else {
                SubjectOperationResult.NotFound(MSG_SUBJECT_NOT_FOUND)
            }
        } catch (t: Throwable) {
            if (t is CancellationException) currentCoroutineContext().ensureActive()
            mapSubjectWriteException(t, isUnarchive = false)
        }
    }

    suspend fun unarchiveSubject(subjectId: Long): SubjectOperationResult<Boolean> {
        if (subjectId <= 0L) {
            return SubjectOperationResult.NotFound(MSG_SUBJECT_NOT_FOUND)
        }
        return try {
            val restored = academicRepository.unarchiveSubject(subjectId)
            if (restored) {
                SubjectOperationResult.Success(true)
            } else {
                SubjectOperationResult.NotFound(MSG_SUBJECT_NOT_FOUND)
            }
        } catch (t: Throwable) {
            if (t is CancellationException) currentCoroutineContext().ensureActive()
            mapSubjectWriteException(t, isUnarchive = true)
        }
    }

    /**
     * Filters and sorts subjects deterministically using [AcademicRepository.normalizeSubjectTitle]
     * for search matching across both subject title and optional teacher name (Arabic/Persian
     * Yeh & Kaf + whitespace folding) and Persian collation for alphabetical ordering.
     */
    fun filterAndSortSubjects(
        subjects: List<SubjectEntity>,
        filter: SubjectFilterTab,
        searchQuery: String,
        sortOption: SubjectSortOption
    ): List<SubjectEntity> {
        val wantArchived = filter == SubjectFilterTab.ARCHIVED
        val normalizedQuery = AcademicRepository.normalizeSubjectTitle(searchQuery)

        val filtered = subjects.filter { subject ->
            if (subject.isArchived != wantArchived) {
                return@filter false
            }
            if (normalizedQuery.isEmpty()) {
                true
            } else {
                val titleMatches = AcademicRepository.normalizeSubjectTitle(subject.title)
                    .contains(normalizedQuery)
                val teacherMatches = subject.teacherName
                    ?.let { AcademicRepository.normalizeSubjectTitle(it).contains(normalizedQuery) }
                    ?: false
                titleMatches || teacherMatches
            }
        }

        val persianCollator = Collator.getInstance(Locale("fa", "IR")).apply {
            strength = Collator.SECONDARY
        }

        val titleComparator = Comparator<SubjectEntity> { a, b ->
            val cmp = persianCollator.compare(
                AcademicRepository.normalizeSubjectTitle(a.title),
                AcademicRepository.normalizeSubjectTitle(b.title)
            )
            if (cmp != 0) cmp else a.id.compareTo(b.id)
        }

        return when (sortOption) {
            SubjectSortOption.ALPHABETICAL -> filtered.sortedWith(titleComparator)
            SubjectSortOption.DIFFICULTY_DESC -> filtered.sortedWith(
                compareByDescending<SubjectEntity> { it.difficultyLevel }
                    .thenComparator { a, b -> titleComparator.compare(a, b) }
            )
            SubjectSortOption.IMPORTANCE_DESC -> filtered.sortedWith(
                compareByDescending<SubjectEntity> { it.importanceWeight }
                    .thenComparator { a, b -> titleComparator.compare(a, b) }
            )
        }
    }

    companion object {
        const val MSG_DUPLICATE_ACTIVE_TITLE: String =
            "درس فعال دیگری با این عنوان قبلاً ثبت شده است. لطفاً عنوان متفاوتی انتخاب کنید."
        const val MSG_DUPLICATE_ON_UNARCHIVE: String =
            "بازگرداندن این درس ممکن نیست؛ هم‌اکنون درس فعال دیگری با همین عنوان وجود دارد."
        const val MSG_INVALID_TITLE_CONSTRAINT: String =
            "عنوان درس معتبر نیست یا از حد مجاز ۲۵۶ نویسه بیشتر است."
        const val MSG_SUBJECT_NOT_FOUND: String =
            "درس مورد نظر یافت نشد."
        const val MSG_STORAGE_FAILURE: String =
            "خطا در ذخیره‌سازی اطلاعات درس در پایگاه داده محلی رخ داد. لطفاً دوباره تلاش کنید."
        const val MSG_LOAD_FAILURE: String =
            "خطا در خواندن فهرست دروس از پایگاه داده محلی رخ داد. لطفاً دوباره تلاش کنید."

        fun mapSubjectWriteException(
            throwable: Throwable,
            isUnarchive: Boolean
        ): SubjectOperationResult<Nothing> {
            val duplicateMsg = if (isUnarchive) MSG_DUPLICATE_ON_UNARCHIVE else MSG_DUPLICATE_ACTIVE_TITLE
            return when (throwable) {
                is DuplicateActiveSubjectException -> {
                    SubjectOperationResult.DuplicateActiveTitle(duplicateMsg)
                }

                is SQLiteConstraintException -> {
                    val rawMsg = throwable.message.orEmpty()
                    when {
                        rawMsg.contains("UNIQUE", ignoreCase = true) ||
                            rawMsg.contains(
                                HadafmandDatabaseIntegrity.IDX_SUBJECTS_UNIQUE_ACTIVE_NORMALIZED_TITLE,
                                ignoreCase = true
                            ) -> {
                            SubjectOperationResult.DuplicateActiveTitle(duplicateMsg)
                        }

                        rawMsg.contains("Subject title", ignoreCase = true) -> {
                            SubjectOperationResult.ValidationFailure(
                                fieldErrors = SubjectFieldErrors(titleError = MSG_INVALID_TITLE_CONSTRAINT),
                                message = MSG_INVALID_TITLE_CONSTRAINT
                            )
                        }

                        else -> {
                            SubjectOperationResult.StorageFailure(MSG_STORAGE_FAILURE, throwable)
                        }
                    }
                }

                is IllegalArgumentException -> {
                    val rawMsg = throwable.message.orEmpty()
                    when {
                        rawMsg.contains("already exists", ignoreCase = true) -> {
                            SubjectOperationResult.DuplicateActiveTitle(duplicateMsg)
                        }
                        rawMsg.contains("does not exist", ignoreCase = true) -> {
                            SubjectOperationResult.NotFound(MSG_SUBJECT_NOT_FOUND)
                        }
                        rawMsg.contains("Subject title", ignoreCase = true) -> {
                            SubjectOperationResult.ValidationFailure(
                                fieldErrors = SubjectFieldErrors(titleError = MSG_INVALID_TITLE_CONSTRAINT),
                                message = MSG_INVALID_TITLE_CONSTRAINT
                            )
                        }
                        else -> {
                            SubjectOperationResult.StorageFailure(MSG_STORAGE_FAILURE, throwable)
                        }
                    }
                }

                is SQLiteException, is IllegalStateException -> {
                    SubjectOperationResult.StorageFailure(MSG_STORAGE_FAILURE, throwable)
                }

                else -> {
                    SubjectOperationResult.StorageFailure(MSG_STORAGE_FAILURE, throwable)
                }
            }
        }

        private fun firstFieldError(errors: SubjectFieldErrors): String =
            errors.titleError
                ?: errors.colorError
                ?: errors.teacherNameError
                ?: errors.importanceWeightError
                ?: errors.difficultyLevelError
                ?: "لطفاً اطلاعات واردشده را بررسی کنید."
    }
}
