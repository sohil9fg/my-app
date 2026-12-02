package com.hadafmand.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hadafmand.app.R
import com.hadafmand.app.data.local.entity.SubjectEntity
import com.hadafmand.app.ui.subjects.SubjectEditorMode
import com.hadafmand.app.ui.subjects.SubjectFieldErrors
import com.hadafmand.app.ui.subjects.SubjectFormInput
import com.hadafmand.app.ui.subjects.SubjectValidation

@Composable
internal fun SubjectFeedbackBanner(
    message: String,
    isError: Boolean,
    bannerTag: String,
    showRetry: Boolean = false,
    onRetry: (() -> Unit)? = null,
    onDismiss: () -> Unit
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
                        .testTag("subjects_btn_retry")
                ) {
                    Text(
                        text = stringResource(R.string.subjects_btn_retry),
                        color = contentColor
                    )
                }
            } else {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(
                        text = stringResource(R.string.profile_btn_dismiss),
                        color = contentColor
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SubjectItemCard(
    subject: SubjectEntity,
    isSubmitting: Boolean,
    onOpenDetail: () -> Unit,
    onEdit: () -> Unit,
    onArchive: () -> Unit,
    onUnarchive: () -> Unit
) {
    val accentColor = SubjectValidation.parseColorOrDefault(subject.colorHex)

    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = if (subject.isArchived) {
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
            } else {
                MaterialTheme.colorScheme.surface
            }
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = if (subject.isArchived) 0.dp else 1.dp),
        border = BorderStroke(
            width = 1.dp,
            color = accentColor.copy(alpha = if (subject.isArchived) 0.25f else 0.45f)
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpenDetail)
            .testTag("subjects_item_${subject.id}")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(accentColor.copy(alpha = if (subject.isArchived) 0.55f else 1f))
                        .testTag("subjects_item_color_${subject.id}"),
                    contentAlignment = Alignment.Center
                ) {
                    val onAccent = if (accentColor.luminance() > 0.55f) Color.Black else Color.White
                    Text(
                        text = subject.title.trim().take(1),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = onAccent
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = subject.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("subjects_item_title_${subject.id}")
                    )
                    if (!subject.teacherName.isNullOrBlank()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Person,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = stringResource(R.string.subjects_teacher_prefix, subject.teacherName),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("subjects_item_teacher_${subject.id}")
                            )
                        }
                    }
                }

                SubjectStatusBadge(
                    isArchived = subject.isArchived,
                    tag = "subjects_item_status_${subject.id}"
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                SubjectMetricPill(
                    text = stringResource(R.string.subjects_weight_badge, subject.importanceWeight),
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    tag = "subjects_item_weight_${subject.id}"
                )
                SubjectMetricPill(
                    text = stringResource(
                        R.string.subjects_difficulty_badge,
                        SubjectValidation.difficultyLabel(subject.difficultyLevel)
                    ),
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    tag = "subjects_item_difficulty_${subject.id}"
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(
                    onClick = onEdit,
                    enabled = !isSubmitting,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("subjects_btn_edit_${subject.id}")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Edit,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.subjects_btn_edit))
                }

                if (subject.isArchived) {
                    Button(
                        onClick = onUnarchive,
                        enabled = !isSubmitting,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("subjects_btn_unarchive_${subject.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Restore,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.subjects_btn_unarchive))
                    }
                } else {
                    OutlinedButton(
                        onClick = onArchive,
                        enabled = !isSubmitting,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("subjects_btn_archive_${subject.id}")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Archive,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.subjects_btn_archive))
                    }
                }
            }
        }
    }
}

@Composable
private fun SubjectStatusBadge(isArchived: Boolean, tag: String) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (isArchived) {
            MaterialTheme.colorScheme.surfaceVariant
        } else {
            MaterialTheme.colorScheme.tertiaryContainer
        },
        modifier = Modifier.testTag(tag)
    ) {
        Text(
            text = stringResource(
                if (isArchived) R.string.subjects_status_archived else R.string.subjects_status_active
            ),
            style = MaterialTheme.typography.labelMedium,
            color = if (isArchived) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else {
                MaterialTheme.colorScheme.onTertiaryContainer
            },
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun SubjectMetricPill(
    text: String,
    containerColor: Color,
    contentColor: Color,
    tag: String
) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = containerColor,
        modifier = Modifier.testTag(tag)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = contentColor,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
        )
    }
}

@Composable
internal fun SubjectDetailDialog(
    subject: SubjectEntity,
    isSubmitting: Boolean,
    onDismiss: () -> Unit,
    onEdit: () -> Unit,
    onArchive: () -> Unit,
    onUnarchive: () -> Unit
) {
    val accentColor = SubjectValidation.parseColorOrDefault(subject.colorHex)

    AlertDialog(
        onDismissRequest = { if (!isSubmitting) onDismiss() },
        modifier = Modifier.testTag("subjects_detail_dialog"),
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(accentColor)
                )
                Text(
                    text = stringResource(R.string.subjects_detail_title),
                    style = MaterialTheme.typography.titleLarge
                )
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SubjectDetailRow(
                    label = stringResource(R.string.subjects_detail_label_title),
                    value = subject.title,
                    valueTag = "subjects_detail_title_value"
                )
                SubjectDetailRow(
                    label = stringResource(R.string.subjects_detail_label_color),
                    value = "${SubjectValidation.colorNameOrHex(subject.colorHex)} (${subject.colorHex})",
                    valueTag = "subjects_detail_color_value"
                )
                SubjectDetailRow(
                    label = stringResource(R.string.subjects_detail_label_teacher),
                    value = subject.teacherName ?: stringResource(R.string.subjects_teacher_unset),
                    valueTag = "subjects_detail_teacher_value"
                )
                SubjectDetailRow(
                    label = stringResource(R.string.subjects_detail_label_importance),
                    value = SubjectValidation.importanceLabel(subject.importanceWeight),
                    valueTag = "subjects_detail_weight_value"
                )
                SubjectDetailRow(
                    label = stringResource(R.string.subjects_detail_label_difficulty),
                    value = SubjectValidation.difficultyLabel(subject.difficultyLevel),
                    valueTag = "subjects_detail_difficulty_value"
                )
                SubjectDetailRow(
                    label = stringResource(R.string.subjects_detail_label_status),
                    value = stringResource(
                        if (subject.isArchived) R.string.subjects_status_archived else R.string.subjects_status_active
                    ),
                    valueTag = "subjects_detail_status_value"
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Text(
                    text = stringResource(R.string.subjects_archive_preserve_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = onEdit,
                    enabled = !isSubmitting,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("subjects_detail_btn_edit")
                ) {
                    Text(stringResource(R.string.subjects_btn_edit))
                }
                if (subject.isArchived) {
                    Button(
                        onClick = onUnarchive,
                        enabled = !isSubmitting,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("subjects_detail_btn_unarchive")
                    ) {
                        Text(stringResource(R.string.subjects_btn_unarchive))
                    }
                } else {
                    Button(
                        onClick = onArchive,
                        enabled = !isSubmitting,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("subjects_detail_btn_archive")
                    ) {
                        Text(stringResource(R.string.subjects_btn_archive))
                    }
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !isSubmitting,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("subjects_detail_btn_close")
            ) {
                Text(stringResource(R.string.subjects_btn_close))
            }
        }
    )
}

@Composable
private fun SubjectDetailRow(
    label: String,
    value: String,
    valueTag: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.End,
            modifier = Modifier
                .weight(1f, fill = false)
                .testTag(valueTag)
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SubjectEditorFormCard(
    editorMode: SubjectEditorMode,
    form: SubjectFormInput,
    fieldErrors: SubjectFieldErrors,
    isSubmitting: Boolean,
    callbacks: SubjectsCallbacks
) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("subjects_editor_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = stringResource(
                        if (editorMode == SubjectEditorMode.CREATE) {
                            R.string.subjects_editor_create_title
                        } else {
                            R.string.subjects_editor_edit_title
                        }
                    ),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.testTag("subjects_editor_title")
                )
                Text(
                    text = stringResource(R.string.subjects_editor_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            OutlinedTextField(
                value = form.title,
                onValueChange = callbacks.onTitleChanged,
                enabled = !isSubmitting,
                singleLine = true,
                label = { Text(stringResource(R.string.subjects_label_title)) },
                placeholder = { Text(stringResource(R.string.subjects_placeholder_title)) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                isError = fieldErrors.titleError != null,
                supportingText = {
                    val trimmedLen = SubjectValidation.cleanTitleForPersistence(form.title).length
                    Text(
                        text = fieldErrors.titleError
                            ?: "$trimmedLen / ${SubjectEntity.MAX_TITLE_LENGTH}"
                    )
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("subjects_input_title")
            )

            // Color Picker
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.subjects_label_color),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(
                        R.string.subjects_selected_color_format,
                        SubjectValidation.colorNameOrHex(form.colorHex)
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SubjectValidation.COLOR_PALETTE.forEach { option ->
                        val isSelected = form.colorHex.equals(option.hex, ignoreCase = true)
                        val swatchColor = SubjectValidation.parseColorOrDefault(option.hex)
                        val checkColor = if (swatchColor.luminance() > 0.55f) Color.Black else Color.White

                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .semantics {
                                    contentDescription = option.label
                                    selected = isSelected
                                }
                                .clickable(
                                    enabled = !isSubmitting,
                                    role = Role.RadioButton,
                                    onClick = { callbacks.onColorSelected(option.hex) }
                                )
                                .testTag("subjects_color_${option.hex.removePrefix("#")}"),
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(swatchColor)
                                    .border(
                                        width = if (isSelected) 3.dp else 1.dp,
                                        color = if (isSelected) {
                                            MaterialTheme.colorScheme.onSurface
                                        } else {
                                            MaterialTheme.colorScheme.outlineVariant
                                        },
                                        shape = CircleShape
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                if (isSelected) {
                                    Icon(
                                        imageVector = Icons.Filled.Check,
                                        contentDescription = null,
                                        tint = checkColor,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
                fieldErrors.colorError?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }

            OutlinedTextField(
                value = form.teacherName,
                onValueChange = callbacks.onTeacherNameChanged,
                enabled = !isSubmitting,
                singleLine = true,
                label = { Text(stringResource(R.string.subjects_label_teacher)) },
                placeholder = { Text(stringResource(R.string.subjects_placeholder_teacher)) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                isError = fieldErrors.teacherNameError != null,
                supportingText = fieldErrors.teacherNameError?.let { err -> { Text(err) } },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("subjects_input_teacher")
            )

            // Importance Weight (1..5)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.subjects_label_importance),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    (SubjectValidation.MIN_RATING..SubjectValidation.MAX_RATING).forEach { weight ->
                        FilterChip(
                            selected = form.importanceWeight == weight,
                            onClick = { callbacks.onImportanceWeightSelected(weight) },
                            enabled = !isSubmitting,
                            label = { Text(SubjectValidation.importanceLabel(weight)) },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("subjects_weight_$weight")
                        )
                    }
                }
                fieldErrors.importanceWeightError?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }

            // Difficulty Level (1..5)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.subjects_label_difficulty),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    (SubjectValidation.MIN_RATING..SubjectValidation.MAX_RATING).forEach { level ->
                        FilterChip(
                            selected = form.difficultyLevel == level,
                            onClick = { callbacks.onDifficultyLevelSelected(level) },
                            enabled = !isSubmitting,
                            label = { Text(SubjectValidation.difficultyLabel(level)) },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("subjects_difficulty_$level")
                        )
                    }
                }
                fieldErrors.difficultyLevelError?.let { err ->
                    Text(
                        text = err,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = callbacks.onCancelEditor,
                    enabled = !isSubmitting,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("subjects_editor_btn_cancel")
                ) {
                    Text(stringResource(R.string.subjects_btn_cancel))
                }
                Button(
                    onClick = callbacks.onSaveSubject,
                    enabled = !isSubmitting,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("subjects_editor_btn_save")
                ) {
                    if (isSubmitting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.subjects_btn_saving))
                    } else {
                        Text(stringResource(R.string.subjects_btn_save))
                    }
                }
            }

            Spacer(modifier = Modifier.height(4.dp))
        }
    }
}
