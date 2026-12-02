package com.hadafmand.app.ui.subjects

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.hadafmand.app.data.local.entity.SubjectEntity
import com.hadafmand.app.domain.subject.ManageSubjectsUseCase
import com.hadafmand.app.domain.subject.SubjectOperationResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ViewModel managing Student Subject CRUD, soft-archiving, search, sorting, and detail inspection
 * (Phase 3 Sub-phase D).
 *
 * Strictly decoupled from Android [android.content.Context] and [android.app.Activity], executing
 * all Room and filtering/sorting computations off the main thread.
 */
class SubjectViewModel(
    private val manageSubjectsUseCase: ManageSubjectsUseCase,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : ViewModel() {

    private data class QueryParams(
        val filter: SubjectFilterTab = SubjectFilterTab.ACTIVE,
        val searchQuery: String = "",
        val sortOption: SubjectSortOption = SubjectSortOption.ALPHABETICAL
    )

    private data class ComputedListSnapshot(
        val allSubjects: List<SubjectEntity>,
        val visibleSubjects: List<SubjectEntity>,
        val activeCount: Int,
        val archivedCount: Int
    )

    private val queryParams = MutableStateFlow(QueryParams())
    private val _uiState = MutableStateFlow(SubjectsUiState())
    val uiState: StateFlow<SubjectsUiState> = _uiState.asStateFlow()

    private val mutationInFlight = AtomicBoolean(false)
    private var observationJob: Job? = null

    init {
        startObservingSubjects()
    }

    private fun startObservingSubjects() {
        observationJob?.cancel()
        _uiState.update { current ->
            current.copy(
                status = if (current.allSubjects.isEmpty()) SubjectsLoadStatus.Loading else current.status,
                canRetryLoad = false
            )
        }
        observationJob = viewModelScope.launch {
            combine(
                manageSubjectsUseCase.observeAllSubjects(),
                queryParams
            ) { allSubjects, params ->
                val visible = manageSubjectsUseCase.filterAndSortSubjects(
                    subjects = allSubjects,
                    filter = params.filter,
                    searchQuery = params.searchQuery,
                    sortOption = params.sortOption
                )
                val activeCount = allSubjects.count { !it.isArchived }
                val archivedCount = allSubjects.size - activeCount
                ComputedListSnapshot(
                    allSubjects = allSubjects,
                    visibleSubjects = visible,
                    activeCount = activeCount,
                    archivedCount = archivedCount
                )
            }
                .flowOn(ioDispatcher)
                .catch { cause ->
                    if (cause is CancellationException) currentCoroutineContext().ensureActive()
                    _uiState.update { current ->
                        current.copy(
                            status = SubjectsLoadStatus.Error(ManageSubjectsUseCase.MSG_LOAD_FAILURE),
                            errorMessage = ManageSubjectsUseCase.MSG_LOAD_FAILURE,
                            successMessage = null,
                            canRetryLoad = true
                        )
                    }
                }
                .collect { snapshot ->
                    _uiState.update { current ->
                        val refreshedDetail = current.selectedSubjectDetail?.let { detail ->
                            snapshot.allSubjects.firstOrNull { it.id == detail.id }
                        }
                        val nextStatus = if (snapshot.visibleSubjects.isEmpty()) {
                            SubjectsLoadStatus.Empty
                        } else {
                            SubjectsLoadStatus.Ready
                        }
                        current.copy(
                            status = nextStatus,
                            allSubjects = snapshot.allSubjects,
                            visibleSubjects = snapshot.visibleSubjects,
                            activeCount = snapshot.activeCount,
                            archivedCount = snapshot.archivedCount,
                            selectedSubjectDetail = refreshedDetail,
                            canRetryLoad = false
                        )
                    }
                }
        }
    }

    fun onRetryLoad() {
        _uiState.update { it.copy(errorMessage = null, successMessage = null) }
        startObservingSubjects()
    }

    fun onFilterSelected(filter: SubjectFilterTab) {
        if (queryParams.value.filter == filter) return
        queryParams.update { it.copy(filter = filter) }
        _uiState.update { it.copy(selectedFilter = filter) }
    }

    fun onSearchQueryChanged(query: String) {
        queryParams.update { it.copy(searchQuery = query) }
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun onClearSearch() {
        if (queryParams.value.searchQuery.isEmpty()) return
        queryParams.update { it.copy(searchQuery = "") }
        _uiState.update { it.copy(searchQuery = "") }
    }

    fun onSortOptionSelected(sortOption: SubjectSortOption) {
        if (queryParams.value.sortOption == sortOption) return
        queryParams.update { it.copy(sortOption = sortOption) }
        _uiState.update { it.copy(sortOption = sortOption) }
    }

    fun onOpenSubjectDetail(subjectId: Long) {
        val subject = _uiState.value.allSubjects.firstOrNull { it.id == subjectId } ?: return
        _uiState.update { it.copy(selectedSubjectDetail = subject) }
    }

    fun onCloseSubjectDetail() {
        _uiState.update { it.copy(selectedSubjectDetail = null) }
    }

    fun onStartCreateSubject() {
        if (_uiState.value.isSubmitting) return
        _uiState.update { current ->
            current.copy(
                selectedSubjectDetail = null,
                editorMode = SubjectEditorMode.CREATE,
                editingSubjectId = null,
                form = SubjectFormInput(),
                fieldErrors = SubjectFieldErrors(),
                errorMessage = null,
                successMessage = null
            )
        }
    }

    fun onStartEditSubject(subjectId: Long) {
        if (_uiState.value.isSubmitting) return
        val existing = _uiState.value.allSubjects.firstOrNull { it.id == subjectId } ?: return
        _uiState.update { current ->
            current.copy(
                selectedSubjectDetail = null,
                editorMode = SubjectEditorMode.EDIT,
                editingSubjectId = existing.id,
                form = SubjectValidation.fromEntity(existing),
                fieldErrors = SubjectFieldErrors(),
                errorMessage = null,
                successMessage = null
            )
        }
    }

    fun onCancelEditor() {
        if (_uiState.value.isSubmitting) return
        _uiState.update { current ->
            current.copy(
                editorMode = SubjectEditorMode.CLOSED,
                editingSubjectId = null,
                form = SubjectFormInput(),
                fieldErrors = SubjectFieldErrors(),
                errorMessage = null
            )
        }
    }

    fun onTitleChanged(value: String) {
        _uiState.update { current ->
            current.copy(
                form = current.form.copy(title = value),
                fieldErrors = current.fieldErrors.copy(titleError = null),
                errorMessage = null
            )
        }
    }

    fun onColorSelected(colorHex: String) {
        _uiState.update { current ->
            current.copy(
                form = current.form.copy(colorHex = SubjectValidation.normalizeColorHex(colorHex)),
                fieldErrors = current.fieldErrors.copy(colorError = null),
                errorMessage = null
            )
        }
    }

    fun onTeacherNameChanged(value: String) {
        _uiState.update { current ->
            current.copy(
                form = current.form.copy(teacherName = value),
                fieldErrors = current.fieldErrors.copy(teacherNameError = null),
                errorMessage = null
            )
        }
    }

    fun onImportanceWeightSelected(weight: Int) {
        _uiState.update { current ->
            current.copy(
                form = current.form.copy(importanceWeight = weight),
                fieldErrors = current.fieldErrors.copy(importanceWeightError = null),
                errorMessage = null
            )
        }
    }

    fun onDifficultyLevelSelected(level: Int) {
        _uiState.update { current ->
            current.copy(
                form = current.form.copy(difficultyLevel = level),
                fieldErrors = current.fieldErrors.copy(difficultyLevelError = null),
                errorMessage = null
            )
        }
    }

    fun onSaveSubject() {
        val currentState = _uiState.value
        if (!currentState.isEditorOpen || currentState.isSubmitting) return
        if (!mutationInFlight.compareAndSet(false, true)) return

        val mode = currentState.editorMode
        val editingId = currentState.editingSubjectId
        val formSnapshot = currentState.form

        val validationResult = SubjectValidation.validate(formSnapshot)
        if (validationResult is SubjectValidationResult.Invalid) {
            mutationInFlight.set(false)
            _uiState.update { state ->
                state.copy(
                    fieldErrors = validationResult.errors,
                    errorMessage = validationResult.errors.titleError
                        ?: validationResult.errors.colorError
                        ?: validationResult.errors.teacherNameError
                        ?: validationResult.errors.importanceWeightError
                        ?: validationResult.errors.difficultyLevelError,
                    successMessage = null
                )
            }
            return
        }

        _uiState.update { state ->
            state.copy(
                isSubmitting = true,
                fieldErrors = SubjectFieldErrors(),
                errorMessage = null,
                successMessage = null
            )
        }

        viewModelScope.launch {
            try {
                val result = withContext(ioDispatcher) {
                    when (mode) {
                        SubjectEditorMode.CREATE -> manageSubjectsUseCase.createSubject(formSnapshot)
                        SubjectEditorMode.EDIT -> {
                            val targetId = editingId ?: 0L
                            manageSubjectsUseCase.updateSubject(targetId, formSnapshot)
                        }
                        SubjectEditorMode.CLOSED -> SubjectOperationResult.NotFound(
                            ManageSubjectsUseCase.MSG_SUBJECT_NOT_FOUND
                        )
                    }
                }

                when (result) {
                    is SubjectOperationResult.Success -> {
                        val successMsg = if (mode == SubjectEditorMode.CREATE) {
                            MSG_SUBJECT_CREATED
                        } else {
                            MSG_SUBJECT_UPDATED
                        }
                        _uiState.update { state ->
                            state.copy(
                                editorMode = SubjectEditorMode.CLOSED,
                                editingSubjectId = null,
                                form = SubjectFormInput(),
                                fieldErrors = SubjectFieldErrors(),
                                isSubmitting = false,
                                errorMessage = null,
                                successMessage = successMsg
                            )
                        }
                    }

                    is SubjectOperationResult.ValidationFailure -> {
                        _uiState.update { state ->
                            state.copy(
                                isSubmitting = false,
                                fieldErrors = result.fieldErrors,
                                errorMessage = result.message,
                                successMessage = null
                            )
                        }
                    }

                    is SubjectOperationResult.DuplicateActiveTitle -> {
                        _uiState.update { state ->
                            state.copy(
                                isSubmitting = false,
                                fieldErrors = state.fieldErrors.copy(titleError = result.message),
                                errorMessage = result.message,
                                successMessage = null
                            )
                        }
                    }

                    is SubjectOperationResult.NotFound -> {
                        _uiState.update { state ->
                            state.copy(
                                isSubmitting = false,
                                errorMessage = result.message,
                                successMessage = null
                            )
                        }
                    }

                    is SubjectOperationResult.StorageFailure -> {
                        _uiState.update { state ->
                            state.copy(
                                isSubmitting = false,
                                errorMessage = result.message,
                                successMessage = null
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) currentCoroutineContext().ensureActive()
                _uiState.update { state ->
                    state.copy(
                        isSubmitting = false,
                        errorMessage = ManageSubjectsUseCase.MSG_STORAGE_FAILURE,
                        successMessage = null
                    )
                }
            } finally {
                mutationInFlight.set(false)
            }
        }
    }

    fun onArchiveSubject(subjectId: Long) {
        if (_uiState.value.isSubmitting) return
        if (!mutationInFlight.compareAndSet(false, true)) return

        _uiState.update { it.copy(isSubmitting = true, errorMessage = null, successMessage = null) }

        viewModelScope.launch {
            try {
                val result = withContext(ioDispatcher) {
                    manageSubjectsUseCase.archiveSubject(subjectId)
                }
                when (result) {
                    is SubjectOperationResult.Success -> {
                        _uiState.update { state ->
                            state.copy(
                                isSubmitting = false,
                                selectedSubjectDetail = null,
                                errorMessage = null,
                                successMessage = MSG_SUBJECT_ARCHIVED
                            )
                        }
                    }

                    is SubjectOperationResult.NotFound -> {
                        _uiState.update { state ->
                            state.copy(
                                isSubmitting = false,
                                errorMessage = result.message,
                                successMessage = null
                            )
                        }
                    }

                    is SubjectOperationResult.StorageFailure -> {
                        _uiState.update { state ->
                            state.copy(
                                isSubmitting = false,
                                errorMessage = result.message,
                                successMessage = null
                            )
                        }
                    }

                    is SubjectOperationResult.DuplicateActiveTitle -> {
                        _uiState.update { state ->
                            state.copy(
                                isSubmitting = false,
                                errorMessage = result.message,
                                successMessage = null
                            )
                        }
                    }

                    is SubjectOperationResult.ValidationFailure -> {
                        _uiState.update { state ->
                            state.copy(
                                isSubmitting = false,
                                errorMessage = result.message,
                                successMessage = null
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) currentCoroutineContext().ensureActive()
                _uiState.update { state ->
                    state.copy(
                        isSubmitting = false,
                        errorMessage = ManageSubjectsUseCase.MSG_STORAGE_FAILURE,
                        successMessage = null
                    )
                }
            } finally {
                mutationInFlight.set(false)
            }
        }
    }

    fun onUnarchiveSubject(subjectId: Long) {
        if (_uiState.value.isSubmitting) return
        if (!mutationInFlight.compareAndSet(false, true)) return

        _uiState.update { it.copy(isSubmitting = true, errorMessage = null, successMessage = null) }

        viewModelScope.launch {
            try {
                val result = withContext(ioDispatcher) {
                    manageSubjectsUseCase.unarchiveSubject(subjectId)
                }
                when (result) {
                    is SubjectOperationResult.Success -> {
                        _uiState.update { state ->
                            state.copy(
                                isSubmitting = false,
                                selectedSubjectDetail = null,
                                errorMessage = null,
                                successMessage = MSG_SUBJECT_UNARCHIVED
                            )
                        }
                    }

                    is SubjectOperationResult.DuplicateActiveTitle -> {
                        _uiState.update { state ->
                            state.copy(
                                isSubmitting = false,
                                errorMessage = result.message,
                                successMessage = null
                            )
                        }
                    }

                    is SubjectOperationResult.NotFound -> {
                        _uiState.update { state ->
                            state.copy(
                                isSubmitting = false,
                                errorMessage = result.message,
                                successMessage = null
                            )
                        }
                    }

                    is SubjectOperationResult.StorageFailure -> {
                        _uiState.update { state ->
                            state.copy(
                                isSubmitting = false,
                                errorMessage = result.message,
                                successMessage = null
                            )
                        }
                    }

                    is SubjectOperationResult.ValidationFailure -> {
                        _uiState.update { state ->
                            state.copy(
                                isSubmitting = false,
                                errorMessage = result.message,
                                successMessage = null
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) currentCoroutineContext().ensureActive()
                _uiState.update { state ->
                    state.copy(
                        isSubmitting = false,
                        errorMessage = ManageSubjectsUseCase.MSG_STORAGE_FAILURE,
                        successMessage = null
                    )
                }
            } finally {
                mutationInFlight.set(false)
            }
        }
    }

    fun onDismissFeedback() {
        _uiState.update { current ->
            if (current.canRetryLoad) {
                current
            } else {
                current.copy(errorMessage = null, successMessage = null)
            }
        }
    }

    class Factory(
        private val manageSubjectsUseCase: ManageSubjectsUseCase
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(SubjectViewModel::class.java)) {
                "Unknown ViewModel class: ${modelClass.name}"
            }
            return SubjectViewModel(manageSubjectsUseCase = manageSubjectsUseCase) as T
        }
    }

    companion object {
        const val MSG_SUBJECT_CREATED: String = "درس جدید با موفقیت ثبت شد."
        const val MSG_SUBJECT_UPDATED: String = "تغییرات درس با موفقیت ذخیره شد."
        const val MSG_SUBJECT_ARCHIVED: String = "درس با موفقیت بایگانی شد و سوابق آن حفظ گردید."
        const val MSG_SUBJECT_UNARCHIVED: String = "درس با موفقیت به فهرست دروس فعال بازگردانده شد."
    }
}
