package com.hadafmand.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.hadafmand.app.R
import com.hadafmand.app.ui.subjects.SubjectFilterTab
import com.hadafmand.app.ui.subjects.SubjectSortOption
import com.hadafmand.app.ui.subjects.SubjectsLoadStatus
import com.hadafmand.app.ui.subjects.SubjectsUiState

/**
 * Callbacks connecting [SubjectsScreen] cleanly to [com.hadafmand.app.ui.subjects.SubjectViewModel]
 * without exposing Repository or DAO references to Compose UI.
 */
data class SubjectsCallbacks(
    val onFilterSelected: (SubjectFilterTab) -> Unit,
    val onSearchQueryChanged: (String) -> Unit,
    val onClearSearch: () -> Unit,
    val onSortOptionSelected: (SubjectSortOption) -> Unit,
    val onOpenSubjectDetail: (Long) -> Unit,
    val onCloseSubjectDetail: () -> Unit,
    val onStartCreateSubject: () -> Unit,
    val onStartEditSubject: (Long) -> Unit,
    val onCancelEditor: () -> Unit,
    val onTitleChanged: (String) -> Unit,
    val onColorSelected: (String) -> Unit,
    val onTeacherNameChanged: (String) -> Unit,
    val onImportanceWeightSelected: (Int) -> Unit,
    val onDifficultyLevelSelected: (Int) -> Unit,
    val onSaveSubject: () -> Unit,
    val onArchiveSubject: (Long) -> Unit,
    val onUnarchiveSubject: (Long) -> Unit,
    val onDismissFeedback: () -> Unit,
    val onRetryLoad: () -> Unit
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SubjectsScreen(
    uiState: SubjectsUiState,
    callbacks: SubjectsCallbacks,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    // Handle system Back cleanly: close editor/detail first, otherwise navigate back to Profile.
    BackHandler(enabled = uiState.isEditorOpen || uiState.selectedSubjectDetail != null) {
        when {
            uiState.isSubmitting -> Unit
            uiState.isEditorOpen -> callbacks.onCancelEditor()
            uiState.selectedSubjectDetail != null -> callbacks.onCloseSubjectDetail()
        }
    }

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .imePadding()
            .testTag("screen_subjects"),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.subjects_title),
                            style = MaterialTheme.typography.titleLarge
                        )
                        Text(
                            text = stringResource(
                                R.string.subjects_subtitle_counts,
                                uiState.activeCount,
                                uiState.archivedCount
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("subjects_header_counts")
                        )
                    }
                },
                navigationIcon = {
                    IconButton(
                        onClick = {
                            if (uiState.isEditorOpen) {
                                if (!uiState.isSubmitting) callbacks.onCancelEditor()
                            } else {
                                onNavigateBack()
                            }
                        },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("subjects_btn_back")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.subjects_back_cd)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        },
        floatingActionButton = {
            if (!uiState.isEditorOpen &&
                !uiState.canRetryLoad &&
                uiState.selectedFilter == SubjectFilterTab.ACTIVE
            ) {
                ExtendedFloatingActionButton(
                    onClick = callbacks.onStartCreateSubject,
                    icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                    text = { Text(stringResource(R.string.subjects_fab_add)) },
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.testTag("subjects_fab_add")
                )
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 600.dp)
                    .testTag("subjects_list"),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 12.dp,
                    bottom = 112.dp
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (uiState.successMessage != null) {
                    item(key = "subjects_success_banner") {
                        SubjectFeedbackBanner(
                            message = uiState.successMessage,
                            isError = false,
                            bannerTag = "subjects_success_banner",
                            onDismiss = callbacks.onDismissFeedback
                        )
                    }
                }

                if (uiState.errorMessage != null) {
                    item(key = "subjects_error_banner") {
                        SubjectFeedbackBanner(
                            message = uiState.errorMessage,
                            isError = true,
                            bannerTag = "subjects_error_banner",
                            showRetry = uiState.canRetryLoad,
                            onRetry = callbacks.onRetryLoad,
                            onDismiss = callbacks.onDismissFeedback
                        )
                    }
                }

                if (uiState.isEditorOpen) {
                    item(key = "subjects_editor") {
                        SubjectEditorFormCard(
                            editorMode = uiState.editorMode,
                            form = uiState.form,
                            fieldErrors = uiState.fieldErrors,
                            isSubmitting = uiState.isSubmitting,
                            callbacks = callbacks
                        )
                    }
                } else {
                    // Active vs Archived Filter Tabs
                    item(key = "subjects_filter_tabs") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            FilterChip(
                                selected = uiState.selectedFilter == SubjectFilterTab.ACTIVE,
                                onClick = { callbacks.onFilterSelected(SubjectFilterTab.ACTIVE) },
                                label = {
                                    Text(
                                        stringResource(
                                            R.string.subjects_tab_active,
                                            uiState.activeCount
                                        )
                                    )
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("subjects_tab_active")
                            )
                            FilterChip(
                                selected = uiState.selectedFilter == SubjectFilterTab.ARCHIVED,
                                onClick = { callbacks.onFilterSelected(SubjectFilterTab.ARCHIVED) },
                                label = {
                                    Text(
                                        stringResource(
                                            R.string.subjects_tab_archived,
                                            uiState.archivedCount
                                        )
                                    )
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("subjects_tab_archived")
                            )
                        }
                    }

                    // Search Bar
                    item(key = "subjects_search_bar") {
                        OutlinedTextField(
                            value = uiState.searchQuery,
                            onValueChange = callbacks.onSearchQueryChanged,
                            singleLine = true,
                            placeholder = { Text(stringResource(R.string.subjects_search_placeholder)) },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Filled.Search,
                                    contentDescription = null
                                )
                            },
                            trailingIcon = {
                                if (uiState.searchQuery.isNotEmpty()) {
                                    IconButton(
                                        onClick = callbacks.onClearSearch,
                                        modifier = Modifier
                                            .size(48.dp)
                                            .testTag("subjects_search_clear")
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.Close,
                                            contentDescription = stringResource(R.string.subjects_search_clear_cd)
                                        )
                                    }
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("subjects_search_input")
                        )
                    }

                    // Sort Controls
                    item(key = "subjects_sort_controls") {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = stringResource(R.string.subjects_sort_label),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .align(Alignment.CenterVertically)
                                    .padding(end = 4.dp)
                            )
                            FilterChip(
                                selected = uiState.sortOption == SubjectSortOption.ALPHABETICAL,
                                onClick = { callbacks.onSortOptionSelected(SubjectSortOption.ALPHABETICAL) },
                                label = { Text(stringResource(R.string.subjects_sort_alphabetical)) },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("subjects_sort_alphabetical")
                            )
                            FilterChip(
                                selected = uiState.sortOption == SubjectSortOption.IMPORTANCE_DESC,
                                onClick = { callbacks.onSortOptionSelected(SubjectSortOption.IMPORTANCE_DESC) },
                                label = { Text(stringResource(R.string.subjects_sort_importance)) },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("subjects_sort_importance")
                            )
                            FilterChip(
                                selected = uiState.sortOption == SubjectSortOption.DIFFICULTY_DESC,
                                onClick = { callbacks.onSortOptionSelected(SubjectSortOption.DIFFICULTY_DESC) },
                                label = { Text(stringResource(R.string.subjects_sort_difficulty)) },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("subjects_sort_difficulty")
                            )
                        }
                    }

                    when (uiState.status) {
                        is SubjectsLoadStatus.Loading -> {
                            item(key = "subjects_loading") {
                                SubjectsLoadingStateCard()
                            }
                        }

                        is SubjectsLoadStatus.Error -> {
                            // Error banner with Retry button is already rendered above.
                            if (uiState.visibleSubjects.isEmpty()) {
                                item(key = "subjects_error_retry_card") {
                                    SubjectsErrorRetryCard(onRetry = callbacks.onRetryLoad)
                                }
                            }
                        }

                        is SubjectsLoadStatus.Empty -> {
                            item(key = "subjects_empty") {
                                SubjectsEmptyStateCard(
                                    selectedFilter = uiState.selectedFilter,
                                    hasSearchQuery = uiState.searchQuery.isNotBlank(),
                                    onAddClick = callbacks.onStartCreateSubject,
                                    onClearSearch = callbacks.onClearSearch
                                )
                            }
                        }

                        is SubjectsLoadStatus.Ready -> {
                            items(
                                items = uiState.visibleSubjects,
                                key = { subject -> subject.id }
                            ) { subject ->
                                SubjectItemCard(
                                    subject = subject,
                                    isSubmitting = uiState.isSubmitting,
                                    onOpenDetail = { callbacks.onOpenSubjectDetail(subject.id) },
                                    onEdit = { callbacks.onStartEditSubject(subject.id) },
                                    onArchive = { callbacks.onArchiveSubject(subject.id) },
                                    onUnarchive = { callbacks.onUnarchiveSubject(subject.id) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    val detailSubject = uiState.selectedSubjectDetail
    if (detailSubject != null && !uiState.isEditorOpen) {
        SubjectDetailDialog(
            subject = detailSubject,
            isSubmitting = uiState.isSubmitting,
            onDismiss = callbacks.onCloseSubjectDetail,
            onEdit = { callbacks.onStartEditSubject(detailSubject.id) },
            onArchive = { callbacks.onArchiveSubject(detailSubject.id) },
            onUnarchive = { callbacks.onUnarchiveSubject(detailSubject.id) }
        )
    }
}

@Composable
private fun SubjectsLoadingStateCard() {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("subjects_loading_state")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.5.dp)
            Text(
                text = stringResource(R.string.subjects_loading_message),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun SubjectsErrorRetryCard(onRetry: () -> Unit) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("subjects_error_state")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            OutlinedButton(
                onClick = onRetry,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text(stringResource(R.string.subjects_btn_retry))
            }
        }
    }
}

@Composable
private fun SubjectsEmptyStateCard(
    selectedFilter: SubjectFilterTab,
    hasSearchQuery: Boolean,
    onAddClick: () -> Unit,
    onClearSearch: () -> Unit
) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("subjects_empty_state")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.MenuBook,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(40.dp)
            )
            Text(
                text = when {
                    hasSearchQuery -> stringResource(R.string.subjects_empty_search_title)
                    selectedFilter == SubjectFilterTab.ARCHIVED -> stringResource(R.string.subjects_empty_archived_title)
                    else -> stringResource(R.string.subjects_empty_active_title)
                },
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
            Text(
                text = when {
                    hasSearchQuery -> stringResource(R.string.subjects_empty_search_body)
                    selectedFilter == SubjectFilterTab.ARCHIVED -> stringResource(R.string.subjects_empty_archived_body)
                    else -> stringResource(R.string.subjects_empty_active_body)
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(4.dp))
            if (hasSearchQuery) {
                OutlinedButton(
                    onClick = onClearSearch,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("subjects_empty_clear_search_btn")
                ) {
                    Text(stringResource(R.string.subjects_btn_clear_search))
                }
            } else if (selectedFilter == SubjectFilterTab.ACTIVE) {
                Button(
                    onClick = onAddClick,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("subjects_empty_add_btn")
                ) {
                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.subjects_fab_add))
                }
            }
        }
    }
}
