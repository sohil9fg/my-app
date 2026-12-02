package com.hadafmand.app.ui.subjects

import com.hadafmand.app.data.local.entity.SubjectEntity

enum class SubjectFilterTab {
    ACTIVE,
    ARCHIVED
}

enum class SubjectSortOption {
    ALPHABETICAL,
    DIFFICULTY_DESC,
    IMPORTANCE_DESC
}

enum class SubjectEditorMode {
    CLOSED,
    CREATE,
    EDIT
}

sealed interface SubjectsLoadStatus {
    data object Loading : SubjectsLoadStatus
    data object Empty : SubjectsLoadStatus
    data object Ready : SubjectsLoadStatus
    data class Error(val message: String) : SubjectsLoadStatus
}

data class SubjectsUiState(
    val status: SubjectsLoadStatus = SubjectsLoadStatus.Loading,
    val allSubjects: List<SubjectEntity> = emptyList(),
    val visibleSubjects: List<SubjectEntity> = emptyList(),
    val activeCount: Int = 0,
    val archivedCount: Int = 0,
    val selectedFilter: SubjectFilterTab = SubjectFilterTab.ACTIVE,
    val searchQuery: String = "",
    val sortOption: SubjectSortOption = SubjectSortOption.ALPHABETICAL,
    val selectedSubjectDetail: SubjectEntity? = null,
    val editorMode: SubjectEditorMode = SubjectEditorMode.CLOSED,
    val editingSubjectId: Long? = null,
    val form: SubjectFormInput = SubjectFormInput(),
    val fieldErrors: SubjectFieldErrors = SubjectFieldErrors(),
    val isSubmitting: Boolean = false,
    val errorMessage: String? = null,
    val successMessage: String? = null,
    val canRetryLoad: Boolean = false
) {
    val isEditorOpen: Boolean
        get() = editorMode != SubjectEditorMode.CLOSED
}
