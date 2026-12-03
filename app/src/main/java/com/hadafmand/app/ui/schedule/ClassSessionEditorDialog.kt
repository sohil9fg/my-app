package com.hadafmand.app.ui.schedule

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.hadafmand.app.R
import com.hadafmand.app.core.calendar.IranWeekday
import com.hadafmand.app.core.calendar.JalaliDate
import com.hadafmand.app.data.local.entity.SubjectEntity
import com.hadafmand.app.ui.subjects.SubjectValidation

/**
 * Responsive, RTL, scrollable Material 3 dialog for creating or editing a school class session
 * (recurring weekly or specific Jalali date / makeup session).
 *
 * Strictly displays the selected subject's teacher name as read-only metadata sourced from
 * [SubjectEntity.teacherName] and enforces a 15-minute minimum UI duration.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ClassSessionEditorDialog(
    editorMode: ClassSessionEditorMode,
    form: ClassSessionEditorForm,
    errors: ClassSessionFieldErrors,
    activeSubjects: List<SubjectEntity>,
    computedWeekdayLabel: String?,
    isSubmitting: Boolean,
    onSubjectSelected: (Long) -> Unit,
    onModeChanged: (ClassSessionFormMode) -> Unit,
    onWeekdaySelected: (IranWeekday) -> Unit,
    onSpecificDateChanged: (String) -> Unit,
    onStartTimeChanged: (String) -> Unit,
    onEndTimeChanged: (String) -> Unit,
    onStepStartTime: (Int) -> Unit,
    onStepEndTime: (Int) -> Unit,
    onLocationChanged: (String) -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit
) {
    val selectedSubject = activeSubjects.firstOrNull { it.id == form.subjectId }
    val scrollState = rememberScrollState()

    Dialog(
        onDismissRequest = {
            if (!isSubmitting) onDismiss()
        },
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = !isSubmitting,
            dismissOnClickOutside = !isSubmitting
        )
    ) {
        BackHandler(enabled = !isSubmitting) {
            onDismiss()
        }

        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 20.dp)
                .widthIn(max = 560.dp)
                .imePadding()
                .testTag("session_editor_dialog")
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(scrollState)
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (editorMode == ClassSessionEditorMode.EDIT) {
                            stringResource(R.string.session_editor_edit_title)
                        } else {
                            stringResource(R.string.session_editor_create_title)
                        },
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("session_editor_title")
                    )
                    IconButton(
                        onClick = onDismiss,
                        enabled = !isSubmitting,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("session_editor_btn_close")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = stringResource(R.string.session_editor_btn_cancel)
                        )
                    }
                }

                // Inline conflict callout
                if (errors.conflictError != null) {
                    Card(
                        shape = MaterialTheme.shapes.medium,
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("session_editor_conflict_error")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.ErrorOutline,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.size(22.dp)
                            )
                            Text(
                                text = errors.conflictError,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }

                // Active Subject Picker
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.session_editor_label_subject),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        activeSubjects.forEach { subject ->
                            val isSelected = form.subjectId == subject.id
                            val subjectColor = SubjectValidation.parseColorOrDefault(subject.colorHex)
                            FilterChip(
                                selected = isSelected,
                                onClick = { onSubjectSelected(subject.id) },
                                enabled = !isSubmitting,
                                label = { Text(subject.title) },
                                leadingIcon = {
                                    Box(
                                        modifier = Modifier
                                            .size(12.dp)
                                            .clip(CircleShape)
                                            .background(subjectColor)
                                    )
                                },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("session_editor_subject_${subject.id}")
                            )
                        }
                    }
                    errors.subjectError?.let { err ->
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.testTag("session_editor_subject_error")
                        )
                    }
                }

                // Read-only teacher display sourced from SubjectEntity
                if (selectedSubject != null) {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("session_editor_teacher_info")
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Person,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = stringResource(
                                        R.string.weekly_schedule_teacher_label,
                                        selectedSubject.teacherName ?: stringResource(R.string.subjects_teacher_unset)
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Info,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = stringResource(R.string.session_editor_teacher_readonly_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                // Session Mode Selector (Recurring Weekly vs Specific Date)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.session_editor_label_mode),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = form.scheduleMode == ClassSessionFormMode.RECURRING_WEEKLY,
                            onClick = { onModeChanged(ClassSessionFormMode.RECURRING_WEEKLY) },
                            enabled = !isSubmitting,
                            label = { Text(stringResource(R.string.session_editor_mode_recurring)) },
                            leadingIcon = if (form.scheduleMode == ClassSessionFormMode.RECURRING_WEEKLY) {
                                { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                            } else null,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("session_editor_mode_recurring")
                        )
                        FilterChip(
                            selected = form.scheduleMode == ClassSessionFormMode.SPECIFIC_DATE,
                            onClick = { onModeChanged(ClassSessionFormMode.SPECIFIC_DATE) },
                            enabled = !isSubmitting,
                            label = { Text(stringResource(R.string.session_editor_mode_specific)) },
                            leadingIcon = if (form.scheduleMode == ClassSessionFormMode.SPECIFIC_DATE) {
                                { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                            } else null,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("session_editor_mode_specific")
                        )
                    }
                }

                // Weekday Selector OR Specific Jalali Date Input
                if (form.scheduleMode == ClassSessionFormMode.RECURRING_WEEKLY) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(R.string.session_editor_label_weekday),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            IranWeekday.entries.forEach { day ->
                                FilterChip(
                                    selected = form.weekday == day,
                                    onClick = { onWeekdaySelected(day) },
                                    enabled = !isSubmitting,
                                    label = { Text(day.persianName) },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("session_editor_weekday_${day.indexFromSaturday}")
                                )
                            }
                        }
                    }
                } else {
                    OutlinedTextField(
                        value = form.specificDateText,
                        onValueChange = onSpecificDateChanged,
                        enabled = !isSubmitting,
                        singleLine = true,
                        label = { Text(stringResource(R.string.session_editor_label_specific_date)) },
                        placeholder = { Text(stringResource(R.string.session_editor_placeholder_specific_date)) },
                        isError = errors.dateError != null,
                        supportingText = {
                            val support = errors.dateError
                                ?: computedWeekdayLabel?.let {
                                    stringResource(R.string.session_editor_computed_weekday, it)
                                }
                            support?.let { Text(it) }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("session_editor_input_specific_date")
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                // Start & End Time Fields with ±15m Steppers
                TimeInputStepperRow(
                    label = stringResource(R.string.session_editor_label_start_time),
                    value = form.startTimeText,
                    error = errors.startTimeError,
                    enabled = !isSubmitting,
                    onValueChange = onStartTimeChanged,
                    onDecrease = { onStepStartTime(-WeeklyScheduleValidation.TIME_STEP_MINUTES) },
                    onIncrease = { onStepStartTime(WeeklyScheduleValidation.TIME_STEP_MINUTES) },
                    inputTag = "session_editor_input_start_time",
                    decreaseTag = "session_editor_start_decrease",
                    increaseTag = "session_editor_start_increase"
                )

                TimeInputStepperRow(
                    label = stringResource(R.string.session_editor_label_end_time),
                    value = form.endTimeText,
                    error = errors.endTimeError ?: errors.timeRangeError,
                    enabled = !isSubmitting,
                    onValueChange = onEndTimeChanged,
                    onDecrease = { onStepEndTime(-WeeklyScheduleValidation.TIME_STEP_MINUTES) },
                    onIncrease = { onStepEndTime(WeeklyScheduleValidation.TIME_STEP_MINUTES) },
                    inputTag = "session_editor_input_end_time",
                    decreaseTag = "session_editor_end_decrease",
                    increaseTag = "session_editor_end_increase"
                )

                Text(
                    text = stringResource(R.string.session_editor_duration_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                // Optional Location / Room
                OutlinedTextField(
                    value = form.locationText,
                    onValueChange = onLocationChanged,
                    enabled = !isSubmitting,
                    singleLine = true,
                    label = { Text(stringResource(R.string.session_editor_label_location)) },
                    placeholder = { Text(stringResource(R.string.session_editor_placeholder_location)) },
                    isError = errors.locationError != null,
                    supportingText = {
                        val cleanedLen = WeeklyScheduleValidation.cleanLocationOrRoom(form.locationText)?.length ?: 0
                        Text(
                            text = errors.locationError
                                ?: "${JalaliDate.toPersianDigits(cleanedLen.toString())} / ${JalaliDate.toPersianDigits(WeeklyScheduleValidation.MAX_LOCATION_LENGTH.toString())}"
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("session_editor_input_location")
                )

                // Save / Cancel Actions
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        enabled = !isSubmitting,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("session_editor_btn_cancel")
                    ) {
                        Text(stringResource(R.string.session_editor_btn_cancel))
                    }
                    Button(
                        onClick = onSave,
                        enabled = !isSubmitting,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("session_editor_btn_save")
                    ) {
                        if (isSubmitting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.session_editor_btn_saving))
                        } else {
                            Text(stringResource(R.string.session_editor_btn_save))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TimeInputStepperRow(
    label: String,
    value: String,
    error: String?,
    enabled: Boolean,
    onValueChange: (String) -> Unit,
    onDecrease: () -> Unit,
    onIncrease: () -> Unit,
    inputTag: String,
    decreaseTag: String,
    increaseTag: String
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            IconButton(
                onClick = onDecrease,
                enabled = enabled,
                modifier = Modifier
                    .size(48.dp)
                    .testTag(decreaseTag)
            ) {
                Icon(
                    imageVector = Icons.Filled.Remove,
                    contentDescription = stringResource(R.string.session_editor_time_decrease_cd)
                )
            }
            OutlinedTextField(
                value = value,
                onValueChange = onValueChange,
                enabled = enabled,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                isError = error != null,
                supportingText = error?.let { err -> { Text(err) } },
                modifier = Modifier
                    .weight(1f)
                    .testTag(inputTag)
            )
            IconButton(
                onClick = onIncrease,
                enabled = enabled,
                modifier = Modifier
                    .size(48.dp)
                    .testTag(increaseTag)
            ) {
                Icon(
                    imageVector = Icons.Filled.Add,
                    contentDescription = stringResource(R.string.session_editor_time_increase_cd)
                )
            }
        }
    }
}
