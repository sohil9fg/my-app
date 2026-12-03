package com.hadafmand.app.ui.screens

import android.content.Context
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.net.toUri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.hadafmand.app.R
import com.hadafmand.app.core.calendar.IranWeekday
import com.hadafmand.app.core.calendar.JalaliDate
import com.hadafmand.app.domain.schedule.ClassSessionScheduleMode
import com.hadafmand.app.domain.schedule.TimetableImageSource
import com.hadafmand.app.domain.schedule.TimetableImageState
import com.hadafmand.app.domain.schedule.WeeklyScheduleDay
import com.hadafmand.app.domain.schedule.WeeklyScheduleSessionItem
import com.hadafmand.app.ui.schedule.ClassSessionEditorDialog
import com.hadafmand.app.ui.schedule.ClassSessionFormMode
import com.hadafmand.app.ui.schedule.WeeklyScheduleLoadStatus
import com.hadafmand.app.ui.schedule.WeeklyScheduleUiState
import com.hadafmand.app.ui.schedule.WeeklyScheduleValidation
import com.hadafmand.app.ui.schedule.WeeklyScheduleViewMode
import com.hadafmand.app.ui.schedule.WeeklyScheduleViewModel
import com.hadafmand.app.ui.subjects.SubjectValidation
import java.io.File

/**
 * Callbacks bridging [WeeklyScheduleScreen] to [WeeklyScheduleViewModel] cleanly without leaking
 * DAOs, repositories, or Android `Context` into the ViewModel or Domain layer.
 */
data class WeeklyScheduleCallbacks(
    val onViewModeSelected: (WeeklyScheduleViewMode) -> Unit,
    val onSelectWeekday: (IranWeekday) -> Unit,
    val onPreviousWeek: () -> Unit,
    val onNextWeek: () -> Unit,
    val onJumpToCurrentWeek: () -> Unit,
    val onStartCreateSession: (IranWeekday?, JalaliDate?) -> Unit,
    val onStartEditSession: (WeeklyScheduleSessionItem) -> Unit,
    val onCancelEditor: () -> Unit,
    val onEditorSubjectSelected: (Long) -> Unit,
    val onEditorModeChanged: (ClassSessionFormMode) -> Unit,
    val onEditorWeekdaySelected: (IranWeekday) -> Unit,
    val onEditorSpecificDateChanged: (String) -> Unit,
    val onEditorStartTimeChanged: (String) -> Unit,
    val onEditorEndTimeChanged: (String) -> Unit,
    val onStepStartTime: (Int) -> Unit,
    val onStepEndTime: (Int) -> Unit,
    val onEditorLocationChanged: (String) -> Unit,
    val onSaveSession: () -> Unit,
    val onRequestDeleteSession: (WeeklyScheduleSessionItem) -> Unit,
    val onCancelDeleteSession: () -> Unit,
    val onConfirmDeleteSession: () -> Unit,
    val onTimetableImagePicked: (String?) -> Unit,
    val onCancelPendingImagePreview: () -> Unit,
    val onConfirmSaveTimetableImage: (TimetableImageSource) -> Unit,
    val onRequestRemoveTimetableImage: () -> Unit,
    val onCancelRemoveTimetableImage: () -> Unit,
    val onConfirmRemoveTimetableImage: () -> Unit,
    val onTimetableImageDecodeError: (String) -> Unit,
    val onTimetableImageDecodeSuccess: (String) -> Unit,
    val onDismissFeedback: () -> Unit,
    val onRetryLoad: () -> Unit
)

/**
 * Android UI-layer adapter converting a user-picked [Uri] into a pure [TimetableImageSource]
 * backed by [android.content.ContentResolver] without leaking Android types into Domain/ViewModel.
 */
fun createContentResolverTimetableImageSource(
    context: Context,
    uri: Uri
): TimetableImageSource {
    val resolver = context.applicationContext.contentResolver
    val declaredMime = runCatching { resolver.getType(uri) }.getOrNull()
    return TimetableImageSource.fromStream(declaredMimeType = declaredMime) {
        if (uri.scheme == "file") {
            uri.path?.let { File(it).takeIf(File::exists)?.inputStream() }
        } else {
            resolver.openInputStream(uri)
        }
    }
}

@Composable
fun WeeklyScheduleScreen(
    uiState: WeeklyScheduleUiState,
    callbacks: WeeklyScheduleCallbacks,
    onNavigateBack: () -> Unit,
    onOpenSubjects: (() -> Unit)? = null,
    onLaunchImagePickerOverride: (((Uri?) -> Unit) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { selectedUri: Uri? ->
        callbacks.onTimetableImagePicked(selectedUri?.toString())
    }

    val launchImagePicker: () -> Unit = {
        if (onLaunchImagePickerOverride != null) {
            onLaunchImagePickerOverride { uri ->
                callbacks.onTimetableImagePicked(uri?.toString())
            }
        } else {
            photoPickerLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }
    }

    BackHandler(
        enabled = uiState.isEditorOpen ||
            uiState.pendingDeleteSession != null ||
            uiState.pendingImagePreviewUriString != null ||
            uiState.pendingRemoveImageConfirmation
    ) {
        when {
            uiState.pendingImagePreviewUriString != null -> callbacks.onCancelPendingImagePreview()
            uiState.pendingRemoveImageConfirmation -> callbacks.onCancelRemoveTimetableImage()
            uiState.pendingDeleteSession != null -> callbacks.onCancelDeleteSession()
            uiState.isEditorOpen -> callbacks.onCancelEditor()
        }
    }

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .testTag("screen_weekly_schedule"),
        containerColor = MaterialTheme.colorScheme.background,
        floatingActionButton = {
            if (uiState.hasActiveSubjects && !uiState.isEditorOpen) {
                ExtendedFloatingActionButton(
                    onClick = {
                        callbacks.onStartCreateSession(
                            uiState.selectedWeekday,
                            uiState.selectedDay?.jalaliDate
                        )
                    },
                    icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                    text = { Text(stringResource(R.string.weekly_schedule_fab_add)) },
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.testTag("weekly_schedule_fab_add")
                )
            }
        }
    ) { innerPadding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            val isExpandedLayout = maxWidth >= 600.dp

            if (isExpandedLayout) {
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        WeeklyScheduleHeaderBar(
                            schoolTimeZoneId = uiState.schoolTimeZoneId,
                            viewMode = uiState.viewMode,
                            onNavigateBack = onNavigateBack,
                            onViewModeSelected = callbacks.onViewModeSelected
                        )
                        WeeklyScheduleMainContent(
                            uiState = uiState,
                            callbacks = callbacks,
                            onOpenSubjects = onOpenSubjects,
                            includeTimetableImageInline = false,
                            onLaunchImagePicker = launchImagePicker,
                            modifier = Modifier.weight(1f)
                        )
                    }

                    // Supporting Side Pane on tablets / wide screens
                    Column(
                        modifier = Modifier
                            .width(320.dp)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        TimetableReferenceImageCard(
                            imageState = uiState.timetableImageState,
                            isLoading = uiState.isTimetableImageLoading,
                            isMutating = uiState.isImageMutating,
                            decodeErrorFileKey = uiState.imageDecodeErrorFileKey,
                            onPickOrReplace = launchImagePicker,
                            onRequestRemove = callbacks.onRequestRemoveTimetableImage,
                            onDecodeError = callbacks.onTimetableImageDecodeError,
                            onDecodeSuccess = callbacks.onTimetableImageDecodeSuccess
                        )
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    WeeklyScheduleHeaderBar(
                        schoolTimeZoneId = uiState.schoolTimeZoneId,
                        viewMode = uiState.viewMode,
                        onNavigateBack = onNavigateBack,
                        onViewModeSelected = callbacks.onViewModeSelected
                    )
                    WeeklyScheduleMainContent(
                        uiState = uiState,
                        callbacks = callbacks,
                        onOpenSubjects = onOpenSubjects,
                        includeTimetableImageInline = true,
                        onLaunchImagePicker = launchImagePicker,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }

    // Class Session Editor Dialog
    if (uiState.isEditorOpen) {
        ClassSessionEditorDialog(
            editorMode = uiState.editorMode,
            form = uiState.editorForm,
            errors = uiState.editorErrors,
            activeSubjects = uiState.activeSubjects,
            computedWeekdayLabel = uiState.editorSpecificDateWeekdayLabel,
            isSubmitting = uiState.isSubmitting,
            onSubjectSelected = callbacks.onEditorSubjectSelected,
            onModeChanged = callbacks.onEditorModeChanged,
            onWeekdaySelected = callbacks.onEditorWeekdaySelected,
            onSpecificDateChanged = callbacks.onEditorSpecificDateChanged,
            onStartTimeChanged = callbacks.onEditorStartTimeChanged,
            onEndTimeChanged = callbacks.onEditorEndTimeChanged,
            onStepStartTime = callbacks.onStepStartTime,
            onStepEndTime = callbacks.onStepEndTime,
            onLocationChanged = callbacks.onEditorLocationChanged,
            onSave = callbacks.onSaveSession,
            onDismiss = callbacks.onCancelEditor
        )
    }

    // Delete Class Session Confirmation Dialog
    uiState.pendingDeleteSession?.let { target ->
        val timeRange = WeeklyScheduleValidation.formatTimeRangePersian(
            target.startMinuteOfDay,
            target.endMinuteOfDay
        )
        AlertDialog(
            onDismissRequest = {
                if (!uiState.isSubmitting) callbacks.onCancelDeleteSession()
            },
            title = { Text(stringResource(R.string.session_delete_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.session_delete_body,
                        target.subjectTitle,
                        "${target.weekday.persianName} • $timeRange"
                    )
                )
            },
            confirmButton = {
                Button(
                    onClick = callbacks.onConfirmDeleteSession,
                    enabled = !uiState.isSubmitting,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("session_delete_btn_confirm")
                ) {
                    Text(stringResource(R.string.session_delete_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = callbacks.onCancelDeleteSession,
                    enabled = !uiState.isSubmitting,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("session_delete_btn_cancel")
                ) {
                    Text(stringResource(R.string.session_delete_cancel))
                }
            },
            modifier = Modifier.testTag("session_delete_confirm_dialog")
        )
    }

    // Timetable Image Preview & Explicit Confirmation Dialog
    uiState.pendingImagePreviewUriString?.let { pendingUriString ->
        val pendingUri = pendingUriString.toUri()
        AlertDialog(
            onDismissRequest = {
                if (!uiState.isImageMutating) callbacks.onCancelPendingImagePreview()
            },
            title = { Text(stringResource(R.string.timetable_image_confirm_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = stringResource(R.string.timetable_image_confirm_body),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(200.dp)
                    ) {
                        AsyncImage(
                            model = ImageRequest.Builder(context)
                                .data(pendingUri)
                                .build(),
                            contentDescription = stringResource(R.string.timetable_image_pending_preview_cd),
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .testTag("timetable_image_pending_preview")
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val source = createContentResolverTimetableImageSource(context, pendingUri)
                        callbacks.onConfirmSaveTimetableImage(source)
                    },
                    enabled = !uiState.isImageMutating,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("timetable_image_confirm_save")
                ) {
                    if (uiState.isImageMutating) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                    }
                    Text(stringResource(R.string.timetable_image_confirm_save))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = callbacks.onCancelPendingImagePreview,
                    enabled = !uiState.isImageMutating,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("timetable_image_confirm_cancel")
                ) {
                    Text(stringResource(R.string.timetable_image_confirm_cancel))
                }
            },
            modifier = Modifier.testTag("timetable_image_confirm_dialog")
        )
    }

    // Timetable Image Removal Confirmation Dialog
    if (uiState.pendingRemoveImageConfirmation) {
        AlertDialog(
            onDismissRequest = {
                if (!uiState.isImageMutating) callbacks.onCancelRemoveTimetableImage()
            },
            title = { Text(stringResource(R.string.timetable_image_remove_title)) },
            text = { Text(stringResource(R.string.timetable_image_remove_body)) },
            confirmButton = {
                Button(
                    onClick = callbacks.onConfirmRemoveTimetableImage,
                    enabled = !uiState.isImageMutating,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("timetable_image_remove_confirm")
                ) {
                    Text(stringResource(R.string.timetable_image_remove_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = callbacks.onCancelRemoveTimetableImage,
                    enabled = !uiState.isImageMutating,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("timetable_image_remove_cancel")
                ) {
                    Text(stringResource(R.string.timetable_image_confirm_cancel))
                }
            },
            modifier = Modifier.testTag("timetable_image_remove_dialog")
        )
    }
}

@Composable
private fun WeeklyScheduleHeaderBar(
    schoolTimeZoneId: String,
    viewMode: WeeklyScheduleViewMode,
    onNavigateBack: () -> Unit,
    onViewModeSelected: (WeeklyScheduleViewMode) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            IconButton(
                onClick = onNavigateBack,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("weekly_schedule_back_button")
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.weekly_schedule_back_cd)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.weekly_schedule_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Public,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(14.dp)
                    )
                    Text(
                        text = schoolTimeZoneId,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("weekly_schedule_timezone_badge")
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(
                selected = viewMode == WeeklyScheduleViewMode.DAILY,
                onClick = { onViewModeSelected(WeeklyScheduleViewMode.DAILY) },
                label = { Text(stringResource(R.string.weekly_schedule_mode_daily)) },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .testTag("weekly_schedule_mode_daily")
            )
            FilterChip(
                selected = viewMode == WeeklyScheduleViewMode.WEEKLY,
                onClick = { onViewModeSelected(WeeklyScheduleViewMode.WEEKLY) },
                label = { Text(stringResource(R.string.weekly_schedule_mode_weekly)) },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .testTag("weekly_schedule_mode_weekly")
            )
        }
    }
}

@Composable
private fun WeeklyScheduleMainContent(
    uiState: WeeklyScheduleUiState,
    callbacks: WeeklyScheduleCallbacks,
    onOpenSubjects: (() -> Unit)?,
    includeTimetableImageInline: Boolean,
    onLaunchImagePicker: () -> Unit,
    modifier: Modifier = Modifier
) {
    val listState = rememberLazyListState()
    LaunchedEffect(uiState.hasActiveConflicts) {
        if (uiState.hasActiveConflicts) {
            listState.scrollToItem(0)
        }
    }

    Column(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Feedback banners rendered above LazyColumn so dynamic insertions are never hidden by LazyColumn key anchoring
        if (uiState.successMessage != null) {
            ScheduleFeedbackBanner(
                message = uiState.successMessage,
                isError = false,
                onDismiss = callbacks.onDismissFeedback,
                showRetry = false,
                onRetry = null,
                bannerTag = "weekly_schedule_success_banner"
            )
        }

        if (uiState.errorMessage != null && !uiState.isEditorOpen) {
            ScheduleFeedbackBanner(
                message = uiState.errorMessage,
                isError = true,
                onDismiss = callbacks.onDismissFeedback,
                showRetry = uiState.canRetryLoad,
                onRetry = callbacks.onRetryLoad,
                bannerTag = "weekly_schedule_error_banner"
            )
        }

        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .testTag("weekly_schedule_list"),
            contentPadding = PaddingValues(bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Legacy active conflicts warning banner
            if (uiState.hasActiveConflicts) {
                item(key = "legacy_conflict_banner") {
                    LegacyActiveConflictsBanner(conflictCount = uiState.activeConflicts.size)
                }
            }

            // Week navigation bar
            if (uiState.weekDays.isNotEmpty()) {
            item(key = "week_navigation_bar") {
                WeekNavigationBar(
                    weekRangeLabel = uiState.weekRangeLabel,
                    isViewingCurrentWeek = uiState.isViewingCurrentWeek,
                    onPreviousWeek = callbacks.onPreviousWeek,
                    onNextWeek = callbacks.onNextWeek,
                    onJumpToCurrentWeek = callbacks.onJumpToCurrentWeek
                )
            }
        }

        when (uiState.status) {
            WeeklyScheduleLoadStatus.Loading -> {
                item(key = "loading_card") {
                    Card(
                        shape = MaterialTheme.shapes.large,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("weekly_schedule_loading_card")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.5.dp)
                            Text(
                                text = stringResource(R.string.weekly_schedule_loading_message),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }

            WeeklyScheduleLoadStatus.EmptyNoSubjects -> {
                item(key = "empty_no_subjects") {
                    EmptyNoSubjectsCard(onOpenSubjects = onOpenSubjects)
                }
            }

            is WeeklyScheduleLoadStatus.Error -> {
                // Error banner with Retry button is rendered above.
            }

            WeeklyScheduleLoadStatus.EmptyNoSessions,
            WeeklyScheduleLoadStatus.Content -> {
                if (uiState.viewMode == WeeklyScheduleViewMode.DAILY) {
                    item(key = "weekday_strip") {
                        IranWeekdaySelectorStrip(
                            weekDays = uiState.weekDays,
                            selectedWeekday = uiState.selectedWeekday,
                            onSelectWeekday = callbacks.onSelectWeekday
                        )
                    }

                    val selectedDay = uiState.selectedDay
                    if (selectedDay != null) {
                        item(key = "selected_day_header") {
                            SelectedDayHeaderRow(day = selectedDay)
                        }
                        if (selectedDay.sessions.isEmpty()) {
                            item(key = "empty_day_card") {
                                EmptyDaySessionsCard(
                                    onAddClass = {
                                        callbacks.onStartCreateSession(
                                            selectedDay.weekday,
                                            selectedDay.jalaliDate
                                        )
                                    }
                                )
                            }
                        } else {
                            items(
                                items = selectedDay.sessions,
                                key = { "session_${it.sessionId}" }
                            ) { session ->
                                ClassSessionCard(
                                    session = session,
                                    onEdit = { callbacks.onStartEditSession(session) },
                                    onDelete = { callbacks.onRequestDeleteSession(session) }
                                )
                            }
                        }
                    }
                } else {
                    // Weekly 7-column Saturday..Friday scrollable overview grid (no nested LazyColumn)
                    item(key = "weekly_grid") {
                        WeeklyOverviewGrid(
                            weekDays = uiState.weekDays,
                            onSelectDay = { weekday ->
                                callbacks.onSelectWeekday(weekday)
                                callbacks.onViewModeSelected(WeeklyScheduleViewMode.DAILY)
                            },
                            onEditSession = callbacks.onStartEditSession,
                            onAddForDay = { day ->
                                callbacks.onStartCreateSession(day.weekday, day.jalaliDate)
                            }
                        )
                    }
                }
            }
        }

        if (includeTimetableImageInline) {
            item(key = "timetable_reference_image") {
                TimetableReferenceImageCard(
                    imageState = uiState.timetableImageState,
                    isLoading = uiState.isTimetableImageLoading,
                    isMutating = uiState.isImageMutating,
                    decodeErrorFileKey = uiState.imageDecodeErrorFileKey,
                    onPickOrReplace = onLaunchImagePicker,
                    onRequestRemove = callbacks.onRequestRemoveTimetableImage,
                    onDecodeError = callbacks.onTimetableImageDecodeError,
                    onDecodeSuccess = callbacks.onTimetableImageDecodeSuccess
                )
            }
        }
        }
    }
}

@Composable
private fun WeekNavigationBar(
    weekRangeLabel: String,
    isViewingCurrentWeek: Boolean,
    onPreviousWeek: () -> Unit,
    onNextWeek: () -> Unit,
    onJumpToCurrentWeek: () -> Unit
) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("weekly_schedule_week_bar")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(
                    onClick = onPreviousWeek,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("weekly_schedule_prev_week")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                        contentDescription = stringResource(R.string.weekly_schedule_prev_week_cd)
                    )
                }

                Text(
                    text = weekRangeLabel,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("weekly_schedule_week_range")
                )

                IconButton(
                    onClick = onNextWeek,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("weekly_schedule_next_week")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = stringResource(R.string.weekly_schedule_next_week_cd)
                    )
                }
            }

            if (!isViewingCurrentWeek) {
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    TextButton(
                        onClick = onJumpToCurrentWeek,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("weekly_schedule_btn_current_week")
                    ) {
                        Text(stringResource(R.string.weekly_schedule_btn_current_week))
                    }
                }
            }
        }
    }
}

@Composable
private fun IranWeekdaySelectorStrip(
    weekDays: List<WeeklyScheduleDay>,
    selectedWeekday: IranWeekday,
    onSelectWeekday: (IranWeekday) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("weekly_schedule_day_strip"),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        weekDays.forEach { day ->
            val isSelected = day.weekday == selectedWeekday
            val containerColor = when {
                isSelected -> MaterialTheme.colorScheme.primary
                day.isToday -> MaterialTheme.colorScheme.primaryContainer
                day.weekday.isStandardWeekend -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
                else -> MaterialTheme.colorScheme.surface
            }
            val contentColor = when {
                isSelected -> MaterialTheme.colorScheme.onPrimary
                day.isToday -> MaterialTheme.colorScheme.onPrimaryContainer
                day.weekday.isStandardWeekend -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.onSurface
            }

            Surface(
                shape = MaterialTheme.shapes.medium,
                color = containerColor,
                border = if (day.hasConflict && !isSelected) {
                    BorderStroke(1.5.dp, MaterialTheme.colorScheme.error)
                } else null,
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 64.dp)
                    .clip(MaterialTheme.shapes.medium)
                    .clickable(role = Role.Tab) { onSelectWeekday(day.weekday) }
                    .testTag("weekly_schedule_day_tab_${day.weekday.indexFromSaturday}")
            ) {
                Column(
                    modifier = Modifier.padding(vertical = 6.dp, horizontal = 2.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = day.weekday.shortPersianName,
                        style = MaterialTheme.typography.labelMedium,
                        color = contentColor,
                        fontWeight = if (isSelected || day.isToday) FontWeight.Bold else FontWeight.Medium
                    )
                    Text(
                        text = JalaliDate.toPersianDigits(day.jalaliDate.day.toString()),
                        style = MaterialTheme.typography.labelLarge,
                        color = contentColor
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (day.sessions.isNotEmpty()) {
                            Text(
                                text = JalaliDate.toPersianDigits(day.sessions.size.toString()),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isSelected) {
                                    MaterialTheme.colorScheme.onPrimary
                                } else {
                                    MaterialTheme.colorScheme.primary
                                }
                            )
                        }
                        if (day.hasConflict) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(
                                        if (isSelected) {
                                            MaterialTheme.colorScheme.errorContainer
                                        } else {
                                            MaterialTheme.colorScheme.error
                                        }
                                    )
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SelectedDayHeaderRow(day: WeeklyScheduleDay) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("weekly_schedule_selected_day_header"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = "${day.weekday.persianName} • ${day.jalaliDate.toPersianDisplayString()}",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground
        )
        if (day.isToday) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.testTag("weekly_schedule_today_badge")
            ) {
                Text(
                    text = stringResource(R.string.weekly_schedule_today_badge),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }
        }
    }
}

@Composable
private fun ClassSessionCard(
    session: WeeklyScheduleSessionItem,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val subjectColor = SubjectValidation.parseColorOrDefault(session.subjectColorHex)
    val timeRange = WeeklyScheduleValidation.formatTimeRangePersian(
        session.startMinuteOfDay,
        session.endMinuteOfDay
    )

    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = if (session.isConflicting) {
            BorderStroke(1.5.dp, MaterialTheme.colorScheme.error)
        } else null,
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("class_session_card_${session.sessionId}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top
        ) {
            Box(
                modifier = Modifier
                    .width(6.dp)
                    .height(68.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(subjectColor)
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = session.subjectTitle,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (session.isRecurringWeekly) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.tertiaryContainer
                        }
                    ) {
                        val badgeText = when (val mode = session.mode) {
                            is ClassSessionScheduleMode.RecurringWeekly ->
                                stringResource(R.string.weekly_schedule_badge_recurring)
                            is ClassSessionScheduleMode.SpecificDate ->
                                stringResource(
                                    R.string.weekly_schedule_badge_specific_date,
                                    JalaliDate.toPersianDigits(mode.jalaliDate.toSlashString())
                                )
                        }
                        Text(
                            text = badgeText,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (session.isRecurringWeekly) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.onTertiaryContainer
                            },
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Schedule,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = timeRange,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                if (!session.teacherName.isNullOrBlank()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Person,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = stringResource(R.string.weekly_schedule_teacher_label, session.teacherName),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (!session.locationOrRoom.isNullOrBlank()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.LocationOn,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = stringResource(R.string.weekly_schedule_location_label, session.locationOrRoom),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (session.isConflicting) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.testTag("class_session_conflict_badge_${session.sessionId}")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Warning,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = stringResource(R.string.weekly_schedule_badge_conflict),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Start
                ) {
                    TextButton(
                        onClick = onEdit,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("class_session_btn_edit_${session.sessionId}")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Edit,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(stringResource(R.string.weekly_schedule_btn_edit))
                    }
                    TextButton(
                        onClick = onDelete,
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = MaterialTheme.colorScheme.error
                        ),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("class_session_btn_delete_${session.sessionId}")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Delete,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(stringResource(R.string.weekly_schedule_btn_delete))
                    }
                }
            }
        }
    }
}

@Composable
private fun WeeklyOverviewGrid(
    weekDays: List<WeeklyScheduleDay>,
    onSelectDay: (IranWeekday) -> Unit,
    onEditSession: (WeeklyScheduleSessionItem) -> Unit,
    onAddForDay: (WeeklyScheduleDay) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .testTag("weekly_schedule_weekly_grid"),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        weekDays.forEach { day ->
            Card(
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(
                    containerColor = if (day.isToday) {
                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                    } else {
                        MaterialTheme.colorScheme.surface
                    }
                ),
                border = if (day.hasConflict) {
                    BorderStroke(1.dp, MaterialTheme.colorScheme.error)
                } else null,
                modifier = Modifier
                    .width(176.dp)
                    .testTag("weekly_grid_day_${day.weekday.indexFromSaturday}")
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(role = Role.Button) { onSelectDay(day.weekday) },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = day.weekday.persianName,
                                style = MaterialTheme.typography.titleSmall,
                                color = if (day.weekday.isStandardWeekend) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                }
                            )
                            Text(
                                text = JalaliDate.toPersianDigits(day.jalaliDate.toSlashString()),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        IconButton(
                            onClick = { onAddForDay(day) },
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Add,
                                contentDescription = stringResource(R.string.weekly_schedule_btn_add_for_day),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                    if (day.sessions.isEmpty()) {
                        Text(
                            text = "بدون کلاس",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 8.dp)
                        )
                    } else {
                        day.sessions.forEach { session ->
                            val color = SubjectValidation.parseColorOrDefault(session.subjectColorHex)
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                                border = if (session.isConflicting) {
                                    BorderStroke(1.dp, MaterialTheme.colorScheme.error)
                                } else null,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(MaterialTheme.shapes.small)
                                    .clickable(role = Role.Button) { onEditSession(session) }
                            ) {
                                Row(
                                    modifier = Modifier.padding(8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .width(4.dp)
                                            .height(34.dp)
                                            .clip(RoundedCornerShape(2.dp))
                                            .background(color)
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = session.subjectTitle,
                                            style = MaterialTheme.typography.labelLarge,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = WeeklyScheduleValidation.formatTimeRangePersian(
                                                session.startMinuteOfDay,
                                                session.endMinuteOfDay
                                            ),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LegacyActiveConflictsBanner(conflictCount: Int) {
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {}
            .testTag("weekly_schedule_conflict_banner")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.Warning,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(22.dp)
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "${stringResource(R.string.weekly_schedule_conflict_banner_title)} (${JalaliDate.toPersianDigits(conflictCount.toString())})",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
                Text(
                    text = stringResource(R.string.weekly_schedule_conflict_banner_body),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }
    }
}

@Composable
private fun EmptyNoSubjectsCard(onOpenSubjects: (() -> Unit)?) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("weekly_schedule_empty_no_subjects")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.MenuBook,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(28.dp)
                )
            }
            Text(
                text = stringResource(R.string.weekly_schedule_empty_no_subjects_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
            Text(
                text = stringResource(R.string.weekly_schedule_empty_no_subjects_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            if (onOpenSubjects != null) {
                Button(
                    onClick = onOpenSubjects,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("weekly_schedule_btn_go_to_subjects")
                ) {
                    Text(stringResource(R.string.weekly_schedule_btn_go_to_subjects))
                }
            }
        }
    }
}

@Composable
private fun EmptyDaySessionsCard(onAddClass: () -> Unit) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("weekly_schedule_empty_day_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.CalendarMonth,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(32.dp)
            )
            Text(
                text = stringResource(R.string.weekly_schedule_empty_day_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
            Text(
                text = stringResource(R.string.weekly_schedule_empty_day_body),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            OutlinedButton(
                onClick = onAddClass,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("weekly_schedule_empty_day_btn_add")
            ) {
                Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(stringResource(R.string.weekly_schedule_btn_add_for_day))
            }
        }
    }
}

@Composable
private fun TimetableReferenceImageCard(
    imageState: TimetableImageState,
    isLoading: Boolean,
    isMutating: Boolean,
    decodeErrorFileKey: String?,
    onPickOrReplace: () -> Unit,
    onRequestRemove: () -> Unit,
    onDecodeError: (String) -> Unit,
    onDecodeSuccess: (String) -> Unit
) {
    val context = LocalContext.current

    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("weekly_schedule_timetable_image_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Image,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.timetable_image_section_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.timetable_image_section_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (isLoading) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(100.dp),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.5.dp)
                }
            } else {
                when (imageState) {
                    TimetableImageState.NoImage -> {
                        Text(
                            text = stringResource(R.string.timetable_image_empty_body),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("timetable_image_empty_state")
                        )
                        Button(
                            onClick = onPickOrReplace,
                            enabled = !isMutating,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("timetable_image_btn_pick")
                        ) {
                            Icon(Icons.Filled.Image, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.timetable_image_btn_pick))
                        }
                    }

                    is TimetableImageState.Available -> {
                        val fileKey = WeeklyScheduleViewModel.buildTimetableImageFileKey(imageState)
                        val isDecodeFailed = decodeErrorFileKey == fileKey

                        if (isDecodeFailed) {
                            Surface(
                                shape = MaterialTheme.shapes.medium,
                                color = MaterialTheme.colorScheme.errorContainer,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("timetable_image_decode_error_fallback")
                            ) {
                                Column(
                                    modifier = Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Filled.BrokenImage,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onErrorContainer,
                                            modifier = Modifier.size(22.dp)
                                        )
                                        Text(
                                            text = stringResource(R.string.timetable_image_decode_error_title),
                                            style = MaterialTheme.typography.titleSmall,
                                            color = MaterialTheme.colorScheme.onErrorContainer
                                        )
                                    }
                                    Text(
                                        text = stringResource(R.string.timetable_image_decode_error_body),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                }
                            }
                        } else {
                            Surface(
                                shape = MaterialTheme.shapes.medium,
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(156.dp)
                            ) {
                                AsyncImage(
                                    model = ImageRequest.Builder(context)
                                        .data(imageState.file)
                                        .memoryCacheKey(fileKey)
                                        .diskCacheKey(fileKey)
                                        .build(),
                                    contentDescription = stringResource(R.string.timetable_image_preview_cd),
                                    contentScale = ContentScale.Fit,
                                    onError = { onDecodeError(fileKey) },
                                    onSuccess = { onDecodeSuccess(fileKey) },
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .testTag("timetable_image_preview")
                                )
                            }
                        }

                        Text(
                            text = "${imageState.metadata.format.name} • ${WeeklyScheduleValidation.formatFileSizePersian(imageState.metadata.fileSizeBytes)}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("timetable_image_metadata_summary")
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = onPickOrReplace,
                                enabled = !isMutating,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("timetable_image_btn_replace")
                            ) {
                                Text(stringResource(R.string.timetable_image_btn_replace))
                            }
                            OutlinedButton(
                                onClick = onRequestRemove,
                                enabled = !isMutating,
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("timetable_image_btn_remove")
                            ) {
                                Text(stringResource(R.string.timetable_image_btn_remove))
                            }
                        }
                    }

                    is TimetableImageState.MissingFile,
                    is TimetableImageState.CorruptFile,
                    is TimetableImageState.InvalidMetadata,
                    is TimetableImageState.StorageFailure -> {
                        val issueMessage = WeeklyScheduleValidation.formatTimetableImageStateIssue(imageState)
                            ?: stringResource(R.string.timetable_image_decode_error_body)
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.errorContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("timetable_image_status_error")
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.BrokenImage,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.size(20.dp)
                                )
                                Text(
                                    text = issueMessage,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = onPickOrReplace,
                                enabled = !isMutating,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("timetable_image_btn_replace")
                            ) {
                                Text(stringResource(R.string.timetable_image_btn_replace))
                            }
                            OutlinedButton(
                                onClick = onRequestRemove,
                                enabled = !isMutating,
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("timetable_image_btn_remove")
                            ) {
                                Text(stringResource(R.string.timetable_image_btn_remove))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ScheduleFeedbackBanner(
    message: String,
    isError: Boolean,
    onDismiss: () -> Unit,
    showRetry: Boolean,
    onRetry: (() -> Unit)?,
    bannerTag: String
) {
    val containerColor = if (isError) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.primaryContainer
    }
    val contentColor = if (isError) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onPrimaryContainer
    }

    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = containerColor),
        modifier = Modifier
            .fillMaxWidth()
            .testTag(bannerTag)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = if (isError) Icons.Filled.ErrorOutline else Icons.Filled.CheckCircle,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(22.dp)
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = contentColor,
                modifier = Modifier.weight(1f)
            )
            if (showRetry && onRetry != null) {
                TextButton(
                    onClick = onRetry,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("weekly_schedule_btn_retry")
                ) {
                    Text(
                        text = stringResource(R.string.weekly_schedule_btn_retry),
                        color = contentColor
                    )
                }
            } else {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(
                        text = stringResource(R.string.weekly_schedule_btn_dismiss),
                        color = contentColor
                    )
                }
            }
        }
    }
}
