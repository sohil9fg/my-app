package com.hadafmand.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BrightnessAuto
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.School
import androidx.compose.material.icons.filled.VerifiedUser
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
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.hadafmand.app.R
import com.hadafmand.app.core.preferences.AppThemeMode
import com.hadafmand.app.core.preferences.StudyPreferences
import com.hadafmand.app.domain.profile.StudentProfileSnapshot
import com.hadafmand.app.ui.onboarding.DailyTargetInputUnit
import com.hadafmand.app.ui.onboarding.EducationStage
import com.hadafmand.app.ui.onboarding.OnboardingValidation
import com.hadafmand.app.ui.profile.BackupCallbacks
import com.hadafmand.app.ui.profile.BackupSectionCard
import com.hadafmand.app.ui.profile.BackupUiState
import com.hadafmand.app.ui.profile.ProfileEditForm
import com.hadafmand.app.ui.profile.ProfileFieldErrors
import com.hadafmand.app.ui.profile.ProfileLoadStatus
import com.hadafmand.app.ui.profile.ProfileRecoveryStatus
import com.hadafmand.app.ui.profile.ProfileUiState

/**
 * Callbacks connecting [ProfileScreen] cleanly to [com.hadafmand.app.ui.profile.ProfileViewModel]
 * without exposing DAO or repository details to Compose UI.
 */
data class ProfileCallbacks(
    val onStartEditing: () -> Unit,
    val onCancelEditing: () -> Unit,
    val onDisplayNameChanged: (String) -> Unit,
    val onEducationStageSelected: (EducationStage) -> Unit,
    val onGradeLevelSelected: (Int) -> Unit,
    val onStudyFieldChanged: (String) -> Unit,
    val onSchoolNameChanged: (String) -> Unit,
    val onAcademicYearChanged: (String) -> Unit,
    val onDailyTargetTextChanged: (String) -> Unit,
    val onDailyTargetUnitChanged: (DailyTargetInputUnit) -> Unit,
    val onDailyTargetPresetSelected: (Int) -> Unit,
    val onPreferredStudyStartChanged: (Int) -> Unit,
    val onPreferredStudyEndChanged: (Int) -> Unit,
    val onSchoolTimeZoneChanged: (String) -> Unit,
    val onSaveChanges: () -> Unit,
    val onDismissFeedback: () -> Unit,
    val onRetryRecovery: () -> Unit = {}
)

@Composable
fun ProfileScreen(
    themeMode: AppThemeMode,
    onThemeModeChange: (AppThemeMode) -> Unit,
    profileUiState: ProfileUiState? = null,
    profileCallbacks: ProfileCallbacks? = null,
    activeSubjectsCount: Int? = null,
    onOpenSubjects: (() -> Unit)? = null,
    onOpenWeeklySchedule: (() -> Unit)? = null,
    onOpenLocalAiModels: (() -> Unit)? = null,
    backupUiState: BackupUiState? = null,
    backupCallbacks: BackupCallbacks? = null,
    modifier: Modifier = Modifier
) {
    // Prevent accidental back navigation while saving; cancel edit mode cleanly when idle.
    BackHandler(enabled = profileUiState?.isEditing == true) {
        if (profileUiState?.isSaving == false) {
            profileCallbacks?.onCancelEditing()
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .imePadding()
            .testTag("screen_profile"),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 600.dp)
                .testTag("profile_list"),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item(key = "header") {
                ProfileHeaderRow(
                    studentName = profileUiState?.persistedProfile?.displayName,
                    isEditing = profileUiState?.isEditing == true
                )
            }

            if (profileUiState != null && profileCallbacks != null) {
                if (profileUiState.successMessage != null) {
                    item(key = "success_banner") {
                        ProfileFeedbackBanner(
                            message = profileUiState.successMessage,
                            isError = false,
                            onDismiss = profileCallbacks.onDismissFeedback,
                            bannerTag = "profile_success_banner"
                        )
                    }
                }

                if (profileUiState.errorMessage != null) {
                    item(key = "error_banner") {
                        ProfileFeedbackBanner(
                            message = profileUiState.errorMessage,
                            isError = true,
                            onDismiss = profileCallbacks.onDismissFeedback,
                            showRetry = profileUiState.canRetryLoadOrRecovery,
                            onRetry = profileCallbacks.onRetryRecovery,
                            bannerTag = "profile_error_banner"
                        )
                    }
                }

                when {
                    profileUiState.status is ProfileLoadStatus.Loading && profileUiState.persistedProfile == null -> {
                        item(key = "profile_loading") {
                            ProfileLoadingCard()
                        }
                    }

                    profileUiState.persistedProfile == null && profileUiState.status is ProfileLoadStatus.Error -> {
                        // Error banner with Retry action is already rendered above; avoid falsely
                        // claiming that the student's profile is missing while recovery/read failed.
                    }

                    profileUiState.persistedProfile == null -> {
                        item(key = "profile_missing") {
                            ProfileMissingCard()
                        }
                    }

                    profileUiState.isEditing -> {
                        item(key = "profile_edit_personal") {
                            ProfileEditPersonalCard(
                                form = profileUiState.form,
                                errors = profileUiState.fieldErrors,
                                showLegacyNameHint = profileUiState.isLegacyExtendedNameActive,
                                enabled = !profileUiState.isSaving,
                                callbacks = profileCallbacks
                            )
                        }
                        item(key = "profile_edit_study") {
                            ProfileEditStudyCard(
                                form = profileUiState.form,
                                errors = profileUiState.fieldErrors,
                                referenceAcademicYear = profileUiState.referenceAcademicYear,
                                enabled = !profileUiState.isSaving,
                                callbacks = profileCallbacks
                            )
                        }
                        item(key = "profile_edit_actions") {
                            ProfileEditActionsRow(
                                isSaving = profileUiState.isSaving,
                                onCancel = profileCallbacks.onCancelEditing,
                                onSave = profileCallbacks.onSaveChanges
                            )
                        }
                    }

                    else -> {
                        val editEnabled = profileUiState.recoveryStatus !is ProfileRecoveryStatus.Failed &&
                            !profileUiState.canRetryLoadOrRecovery
                        item(key = "profile_view_personal") {
                            ProfilePersonalInfoCard(
                                snapshot = profileUiState.persistedProfile,
                                editEnabled = editEnabled,
                                onEditClick = profileCallbacks.onStartEditing
                            )
                        }
                        item(key = "profile_view_study") {
                            ProfileStudySettingsCard(snapshot = profileUiState.persistedProfile)
                        }
                    }
                }
            }

            if (onOpenSubjects != null && profileUiState?.isEditing != true) {
                item(key = "profile_subjects_entry") {
                    ProfileSubjectsNavigationCard(
                        activeSubjectsCount = activeSubjectsCount,
                        onOpenSubjects = onOpenSubjects
                    )
                }
            }

            if (onOpenWeeklySchedule != null && profileUiState?.isEditing != true) {
                item(key = "profile_weekly_schedule_entry") {
                    ProfileWeeklyScheduleNavigationCard(
                        onOpenWeeklySchedule = onOpenWeeklySchedule
                    )
                }
            }

            if (onOpenLocalAiModels != null && profileUiState?.isEditing != true) {
                item(key = "profile_local_ai_models_entry") {
                    ProfileLocalAiModelsNavigationCard(
                        onOpenLocalAiModels = onOpenLocalAiModels
                    )
                }
            }

            if (backupUiState != null && backupCallbacks != null && profileUiState?.isEditing != true) {
                item(key = "profile_backup_section") {
                    BackupSectionCard(
                        uiState = backupUiState,
                        callbacks = backupCallbacks
                    )
                }
            }

            // DataStore-backed Theme Selector (preserved from Phase 1)
            item(key = "theme_selector") {
                Card(
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.profile_theme_section),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(bottom = 6.dp)
                        )
                        ThemeOptionRow(
                            title = stringResource(R.string.theme_system),
                            icon = Icons.Filled.BrightnessAuto,
                            selected = themeMode == AppThemeMode.SYSTEM,
                            onClick = { onThemeModeChange(AppThemeMode.SYSTEM) },
                            testTag = "theme_option_system"
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        ThemeOptionRow(
                            title = stringResource(R.string.theme_light),
                            icon = Icons.Filled.LightMode,
                            selected = themeMode == AppThemeMode.LIGHT,
                            onClick = { onThemeModeChange(AppThemeMode.LIGHT) },
                            testTag = "theme_option_light"
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        ThemeOptionRow(
                            title = stringResource(R.string.theme_dark),
                            icon = Icons.Filled.DarkMode,
                            selected = themeMode == AppThemeMode.DARK,
                            onClick = { onThemeModeChange(AppThemeMode.DARK) },
                            testTag = "theme_option_dark"
                        )
                    }
                }
            }

            // Privacy & Technical Specification Card (preserved from Phase 1)
            item(key = "privacy_card") {
                Card(
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Filled.VerifiedUser,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.profile_security_title),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Text(
                            text = stringResource(R.string.profile_security_body),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant,
                            modifier = Modifier.padding(vertical = 4.dp)
                        )
                        Text(
                            text = stringResource(R.string.profile_tech_package),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = stringResource(R.string.profile_tech_spec),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ProfileHeaderRow(
    studentName: String?,
    isEditing: Boolean
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AsyncImage(
            model = R.drawable.ic_hadafmand_logo_1795968573116,
            contentDescription = stringResource(R.string.profile_logo_cd),
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(56.dp)
                .clip(CircleShape)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(verticalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.weight(1f)) {
            Text(
                text = if (isEditing) {
                    stringResource(R.string.profile_edit_mode_badge)
                } else {
                    studentName?.takeIf { it.isNotBlank() } ?: stringResource(R.string.profile_title)
                },
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.testTag("profile_header_title")
            )
            Text(
                text = if (isEditing) {
                    stringResource(R.string.profile_edit_mode_subtitle)
                } else {
                    stringResource(R.string.profile_subtitle)
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ProfileLoadingCard() {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("profile_loading_card")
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
                text = stringResource(R.string.profile_loading_message),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun ProfileMissingCard() {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("profile_missing_card")
    ) {
        Text(
            text = stringResource(R.string.profile_missing_message),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(16.dp)
        )
    }
}

@Composable
private fun ProfileFeedbackBanner(
    message: String,
    isError: Boolean,
    onDismiss: () -> Unit,
    bannerTag: String,
    showRetry: Boolean = false,
    onRetry: (() -> Unit)? = null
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
                        .testTag("profile_btn_retry")
                ) {
                    Text(
                        text = stringResource(R.string.profile_btn_retry),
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

@Composable
private fun ProfilePersonalInfoCard(
    snapshot: StudentProfileSnapshot,
    editEnabled: Boolean,
    onEditClick: () -> Unit
) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("profile_personal_card")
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
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Person,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp)
                    )
                    Text(
                        text = stringResource(R.string.profile_section_personal),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                OutlinedButton(
                    onClick = onEditClick,
                    enabled = editEnabled,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("profile_btn_edit")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Edit,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.profile_btn_edit))
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            ProfileInfoRow(
                label = stringResource(R.string.profile_label_name),
                value = snapshot.displayName,
                valueTag = "profile_value_display_name"
            )
            ProfileInfoRow(
                label = stringResource(R.string.profile_label_stage),
                value = snapshot.educationStageValue,
                valueTag = "profile_value_stage"
            )
            ProfileInfoRow(
                label = stringResource(R.string.profile_label_grade),
                value = OnboardingValidation.gradeLabel(snapshot.gradeLevel),
                valueTag = "profile_value_grade"
            )
            ProfileInfoRow(
                label = stringResource(R.string.profile_label_field),
                value = snapshot.studyField,
                valueTag = "profile_value_study_field"
            )
            ProfileInfoRow(
                label = stringResource(R.string.profile_label_school),
                value = snapshot.schoolName ?: stringResource(R.string.onboarding_review_school_unset),
                valueTag = "profile_value_school_name"
            )
        }
    }
}

@Composable
private fun ProfileStudySettingsCard(snapshot: StudentProfileSnapshot) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("profile_study_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Schedule,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
                Text(
                    text = stringResource(R.string.profile_section_study),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            ProfileInfoRow(
                label = stringResource(R.string.profile_label_academic_year),
                value = "${snapshot.academicYearJalali}-${snapshot.academicYearJalali + 1}",
                valueTag = "profile_value_academic_year"
            )
            ProfileInfoRow(
                label = stringResource(R.string.profile_label_daily_target),
                value = OnboardingValidation.formatDurationSummary(snapshot.dailyStudyTargetMinutes),
                valueTag = "profile_value_daily_target"
            )
            ProfileInfoRow(
                label = stringResource(R.string.profile_label_study_start),
                value = OnboardingValidation.formatMinutesAsTime(snapshot.preferredStudyStartMinuteOfDay),
                valueTag = "profile_value_study_start"
            )
            ProfileInfoRow(
                label = stringResource(R.string.profile_label_study_end),
                value = OnboardingValidation.formatMinutesAsTime(snapshot.preferredStudyEndMinuteOfDay),
                valueTag = "profile_value_study_end"
            )
            ProfileInfoRow(
                label = stringResource(R.string.profile_label_timezone),
                value = snapshot.schoolTimeZoneId,
                valueTag = "profile_value_timezone"
            )
        }
    }
}

@Composable
private fun ProfileInfoRow(
    label: String,
    value: String,
    valueTag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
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
private fun ProfileEditPersonalCard(
    form: ProfileEditForm,
    errors: ProfileFieldErrors,
    showLegacyNameHint: Boolean,
    enabled: Boolean,
    callbacks: ProfileCallbacks
) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("profile_edit_personal_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = stringResource(R.string.profile_section_personal),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )

            OutlinedTextField(
                value = form.displayName,
                onValueChange = callbacks.onDisplayNameChanged,
                enabled = enabled,
                singleLine = true,
                label = { Text(stringResource(R.string.onboarding_label_display_name)) },
                isError = errors.displayNameError != null,
                supportingText = {
                    val support = errors.displayNameError
                        ?: if (showLegacyNameHint) stringResource(R.string.profile_legacy_name_hint) else null
                    support?.let { Text(it) }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("profile_input_display_name")
            )

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.onboarding_label_education_stage),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    FilterChip(
                        selected = form.educationStage == EducationStage.LOWER_SECONDARY,
                        onClick = { callbacks.onEducationStageSelected(EducationStage.LOWER_SECONDARY) },
                        enabled = enabled,
                        label = { Text(stringResource(R.string.onboarding_stage_lower)) },
                        leadingIcon = if (form.educationStage == EducationStage.LOWER_SECONDARY) {
                            { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                        } else null,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("profile_stage_lower")
                    )
                    FilterChip(
                        selected = form.educationStage == EducationStage.UPPER_SECONDARY,
                        onClick = { callbacks.onEducationStageSelected(EducationStage.UPPER_SECONDARY) },
                        enabled = enabled,
                        label = { Text(stringResource(R.string.onboarding_stage_upper)) },
                        leadingIcon = if (form.educationStage == EducationStage.UPPER_SECONDARY) {
                            { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                        } else null,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("profile_stage_upper")
                    )
                }
                errors.educationStageError?.let { ProfileErrorText(it) }
            }

            AnimatedVisibility(visible = form.educationStage != null) {
                form.educationStage?.let { stage ->
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = stringResource(R.string.onboarding_label_grade_level),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            stage.allowedGrades.forEach { grade ->
                                FilterChip(
                                    selected = form.gradeLevel == grade,
                                    onClick = { callbacks.onGradeLevelSelected(grade) },
                                    enabled = enabled,
                                    label = { Text(OnboardingValidation.gradeLabel(grade)) },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("profile_grade_$grade")
                                )
                            }
                        }
                        errors.gradeLevelError?.let { ProfileErrorText(it) }
                    }
                }
            }

            if (form.educationStage == EducationStage.LOWER_SECONDARY) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.School,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = stringResource(R.string.onboarding_study_field_not_required),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            AnimatedVisibility(visible = form.educationStage == EducationStage.UPPER_SECONDARY) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.onboarding_label_study_field),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OnboardingValidation.UPPER_SECONDARY_STUDY_FIELDS.forEachIndexed { idx, field ->
                            FilterChip(
                                selected = form.studyField == field,
                                onClick = { callbacks.onStudyFieldChanged(field) },
                                enabled = enabled,
                                label = { Text(field) },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("profile_field_$idx")
                            )
                        }
                    }
                    errors.studyFieldError?.let { ProfileErrorText(it) }
                }
            }

            OutlinedTextField(
                value = form.schoolName,
                onValueChange = callbacks.onSchoolNameChanged,
                enabled = enabled,
                singleLine = true,
                label = { Text(stringResource(R.string.onboarding_label_school_name)) },
                placeholder = { Text(stringResource(R.string.onboarding_placeholder_school_name)) },
                isError = errors.schoolNameError != null,
                supportingText = errors.schoolNameError?.let { err -> { Text(err) } },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("profile_input_school_name")
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProfileEditStudyCard(
    form: ProfileEditForm,
    errors: ProfileFieldErrors,
    referenceAcademicYear: Int,
    enabled: Boolean,
    callbacks: ProfileCallbacks
) {
    val allowedYears = OnboardingValidation.allowedAcademicYearRange(referenceAcademicYear)
    val parsedYear = OnboardingValidation.normalizeNumericText(form.academicYearText).toIntOrNull()
    val parsedMinutes = OnboardingValidation.parseDailyTargetToMinutes(form.dailyTargetText, form.dailyTargetUnit)

    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("profile_edit_study_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = stringResource(R.string.profile_section_study),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )

            // Academic Year
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.onboarding_label_academic_year),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    IconButton(
                        onClick = {
                            val current = parsedYear ?: referenceAcademicYear
                            callbacks.onAcademicYearChanged((current - 1).coerceAtLeast(allowedYears.first).toString())
                        },
                        enabled = enabled && (parsedYear == null || parsedYear > allowedYears.first),
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("profile_year_decrease")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Remove,
                            contentDescription = stringResource(R.string.onboarding_academic_year_decrease_cd)
                        )
                    }
                    OutlinedTextField(
                        value = form.academicYearText,
                        onValueChange = callbacks.onAcademicYearChanged,
                        enabled = enabled,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        isError = errors.academicYearError != null,
                        supportingText = {
                            Text(
                                text = errors.academicYearError
                                    ?: if (parsedYear != null && parsedYear in allowedYears) {
                                        "سال تحصیلی $parsedYear-${parsedYear + 1}"
                                    } else {
                                        stringResource(R.string.onboarding_academic_year_hint)
                                    }
                            )
                        },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("profile_input_academic_year")
                    )
                    IconButton(
                        onClick = {
                            val current = parsedYear ?: referenceAcademicYear
                            callbacks.onAcademicYearChanged((current + 1).coerceAtMost(allowedYears.last).toString())
                        },
                        enabled = enabled && (parsedYear == null || parsedYear < allowedYears.last),
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("profile_year_increase")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Add,
                            contentDescription = stringResource(R.string.onboarding_academic_year_increase_cd)
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // Daily Study Target
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.onboarding_label_daily_target),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = form.dailyTargetUnit == DailyTargetInputUnit.MINUTES,
                        onClick = { callbacks.onDailyTargetUnitChanged(DailyTargetInputUnit.MINUTES) },
                        enabled = enabled,
                        label = { Text(stringResource(R.string.onboarding_unit_minutes)) },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("profile_unit_minutes")
                    )
                    FilterChip(
                        selected = form.dailyTargetUnit == DailyTargetInputUnit.HOURS,
                        onClick = { callbacks.onDailyTargetUnitChanged(DailyTargetInputUnit.HOURS) },
                        enabled = enabled,
                        label = { Text(stringResource(R.string.onboarding_unit_hours)) },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("profile_unit_hours")
                    )
                }
                OutlinedTextField(
                    value = form.dailyTargetText,
                    onValueChange = callbacks.onDailyTargetTextChanged,
                    enabled = enabled,
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = if (form.dailyTargetUnit == DailyTargetInputUnit.HOURS) {
                            KeyboardType.Decimal
                        } else {
                            KeyboardType.Number
                        }
                    ),
                    suffix = {
                        Text(
                            text = if (form.dailyTargetUnit == DailyTargetInputUnit.HOURS) {
                                stringResource(R.string.onboarding_unit_hours)
                            } else {
                                stringResource(R.string.onboarding_unit_minutes)
                            }
                        )
                    },
                    isError = errors.dailyTargetError != null,
                    supportingText = {
                        Text(
                            text = errors.dailyTargetError
                                ?: if (parsedMinutes != null && parsedMinutes > 0) {
                                    "معادل: ${OnboardingValidation.formatDurationSummary(parsedMinutes)}"
                                } else {
                                    stringResource(R.string.onboarding_daily_target_hint)
                                }
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("profile_input_daily_target")
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(60 to "۱ ساعت", 120 to "۲ ساعت", 180 to "۳ ساعت", 240 to "۴ ساعت").forEach { (mins, label) ->
                        FilterChip(
                            selected = parsedMinutes == mins,
                            onClick = { callbacks.onDailyTargetPresetSelected(mins) },
                            enabled = enabled,
                            label = { Text(label) },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("profile_target_preset_$mins")
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // Study Time Window
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.onboarding_label_study_window),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                ProfileTimeStepperRow(
                    label = stringResource(R.string.onboarding_label_study_start),
                    minuteOfDay = form.preferredStudyStartMinuteOfDay,
                    enabled = enabled,
                    onDecrease = {
                        callbacks.onPreferredStudyStartChanged(
                            (form.preferredStudyStartMinuteOfDay - 30).coerceAtLeast(StudyPreferences.MIN_MINUTE_OF_DAY)
                        )
                    },
                    onIncrease = {
                        callbacks.onPreferredStudyStartChanged(
                            (form.preferredStudyStartMinuteOfDay + 30).coerceAtMost(StudyPreferences.MAX_MINUTE_OF_DAY)
                        )
                    },
                    decreaseTag = "profile_study_start_minus",
                    increaseTag = "profile_study_start_plus",
                    valueTag = "profile_study_start_value"
                )
                ProfileTimeStepperRow(
                    label = stringResource(R.string.onboarding_label_study_end),
                    minuteOfDay = form.preferredStudyEndMinuteOfDay,
                    enabled = enabled,
                    onDecrease = {
                        callbacks.onPreferredStudyEndChanged(
                            (form.preferredStudyEndMinuteOfDay - 30).coerceAtLeast(StudyPreferences.MIN_MINUTE_OF_DAY)
                        )
                    },
                    onIncrease = {
                        callbacks.onPreferredStudyEndChanged(
                            (form.preferredStudyEndMinuteOfDay + 30).coerceAtMost(StudyPreferences.MAX_MINUTE_OF_DAY)
                        )
                    },
                    decreaseTag = "profile_study_end_minus",
                    increaseTag = "profile_study_end_plus",
                    valueTag = "profile_study_end_value"
                )
                errors.studyTimeRangeError?.let { ProfileErrorText(it) }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // School TimeZone
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Public,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = stringResource(R.string.onboarding_label_timezone),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OnboardingValidation.COMMON_TIMEZONE_IDS.forEach { tzId ->
                        FilterChip(
                            selected = form.schoolTimeZoneId.trim() == tzId,
                            onClick = { callbacks.onSchoolTimeZoneChanged(tzId) },
                            enabled = enabled,
                            label = { Text(tzId) },
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("profile_tz_${tzId.replace('/', '_')}")
                        )
                    }
                }
                OutlinedTextField(
                    value = form.schoolTimeZoneId,
                    onValueChange = callbacks.onSchoolTimeZoneChanged,
                    enabled = enabled,
                    singleLine = true,
                    label = { Text(stringResource(R.string.onboarding_label_timezone)) },
                    isError = errors.schoolTimeZoneError != null,
                    supportingText = {
                        Text(
                            text = errors.schoolTimeZoneError
                                ?: stringResource(R.string.onboarding_timezone_hint)
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("profile_input_timezone")
                )
            }
        }
    }
}

@Composable
private fun ProfileTimeStepperRow(
    label: String,
    minuteOfDay: Int,
    enabled: Boolean,
    onDecrease: () -> Unit,
    onIncrease: () -> Unit,
    decreaseTag: String,
    increaseTag: String,
    valueTag: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(
                onClick = onDecrease,
                enabled = enabled && minuteOfDay > StudyPreferences.MIN_MINUTE_OF_DAY,
                modifier = Modifier
                    .size(48.dp)
                    .testTag(decreaseTag)
            ) {
                Icon(
                    imageVector = Icons.Filled.Remove,
                    contentDescription = stringResource(R.string.onboarding_time_decrease_cd)
                )
            }
            Text(
                text = OnboardingValidation.formatMinutesAsTime(minuteOfDay),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .padding(horizontal = 8.dp)
                    .testTag(valueTag)
            )
            IconButton(
                onClick = onIncrease,
                enabled = enabled && minuteOfDay < StudyPreferences.MAX_MINUTE_OF_DAY,
                modifier = Modifier
                    .size(48.dp)
                    .testTag(increaseTag)
            ) {
                Icon(
                    imageVector = Icons.Filled.Add,
                    contentDescription = stringResource(R.string.onboarding_time_increase_cd)
                )
            }
        }
    }
}

@Composable
private fun ProfileEditActionsRow(
    isSaving: Boolean,
    onCancel: () -> Unit,
    onSave: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("profile_edit_actions_row"),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        OutlinedButton(
            onClick = onCancel,
            enabled = !isSaving,
            modifier = Modifier
                .heightIn(min = 48.dp)
                .testTag("profile_btn_cancel")
        ) {
            Icon(
                imageVector = Icons.Filled.Close,
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(stringResource(R.string.profile_btn_cancel))
        }

        Button(
            onClick = onSave,
            enabled = !isSaving,
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp)
                .testTag("profile_btn_save")
        ) {
            if (isSaving) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.profile_btn_saving))
            } else {
                Icon(
                    imageVector = Icons.Filled.Check,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(stringResource(R.string.profile_btn_save))
            }
        }
    }
}

@Composable
private fun ProfileErrorText(message: String) {
    Text(
        text = message,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error
    )
}

@Composable
private fun ThemeOptionRow(
    title: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .selectable(
                selected = selected,
                onClick = onClick,
                role = Role.RadioButton
            )
            .padding(vertical = 6.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
        RadioButton(
            selected = selected,
            onClick = null
        )
    }
}

@Composable
private fun ProfileSubjectsNavigationCard(
    activeSubjectsCount: Int?,
    onOpenSubjects: () -> Unit
) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("profile_subjects_card")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .clickable(
                    role = Role.Button,
                    onClick = onOpenSubjects
                )
                .padding(16.dp)
                .testTag("profile_btn_manage_subjects"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(44.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.MenuBook,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.profile_subjects_card_title),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (activeSubjectsCount != null) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.secondaryContainer
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.profile_subjects_active_badge,
                                    activeSubjectsCount
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier
                                    .padding(horizontal = 8.dp, vertical = 2.dp)
                                    .testTag("profile_subjects_count_badge")
                            )
                        }
                    }
                }
                Text(
                    text = stringResource(R.string.profile_subjects_card_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = stringResource(R.string.profile_subjects_open_cd),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp)
            )
        }
    }
}

@Composable
private fun ProfileWeeklyScheduleNavigationCard(
    onOpenWeeklySchedule: () -> Unit
) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("profile_weekly_schedule_card")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .clickable(
                    role = Role.Button,
                    onClick = onOpenWeeklySchedule
                )
                .padding(16.dp)
                .testTag("profile_btn_weekly_schedule"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.size(44.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Filled.Schedule,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = stringResource(R.string.profile_weekly_schedule_card_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(R.string.profile_weekly_schedule_card_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = stringResource(R.string.profile_weekly_schedule_open_cd),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp)
            )
        }
    }
}

@Composable
private fun ProfileLocalAiModelsNavigationCard(
    onOpenLocalAiModels: () -> Unit
) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("profile_local_ai_models_card")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .clickable(
                    role = Role.Button,
                    onClick = onOpenLocalAiModels
                )
                .padding(16.dp)
                .testTag("profile_btn_local_ai_models"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Surface(
                shape = CircleShape,
                color = MaterialTheme.colorScheme.tertiaryContainer,
                modifier = Modifier.size(44.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Filled.Memory,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = "مدیریت مدل‌های هوش مصنوعی محلی",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "بررسی توان دستگاه، دانلود امن یا ورود SAF مدل‌ها و کنترل حریم خصوصی",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = "باز کردن مدیریت مدل‌های هوش مصنوعی محلی",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp)
            )
        }
    }
}
