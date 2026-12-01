package com.hadafmand.app.ui.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ErrorOutline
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
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.hadafmand.app.R
import com.hadafmand.app.core.preferences.StudyPreferences

/**
 * Branded startup loading view shown exclusively while Room resolves persisted Onboarding status,
 * preventing any unintended flash of Home or Onboarding on launch.
 */
@Composable
fun OnboardingLoadingScreen(modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier
            .fillMaxSize()
            .testTag("screen_onboarding_loading"),
        color = MaterialTheme.colorScheme.background
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                AsyncImage(
                    model = R.drawable.ic_hadafmand_logo_1795968573116,
                    contentDescription = stringResource(R.string.profile_logo_cd),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                )
                CircularProgressIndicator(
                    color = MaterialTheme.colorScheme.primary,
                    strokeWidth = 3.dp
                )
                Text(
                    text = stringResource(R.string.onboarding_loading_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                    textAlign = TextAlign.Center
                )
                Text(
                    text = stringResource(R.string.onboarding_loading_subtitle),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

/**
 * Callbacks wiring [OnboardingScreen] cleanly to [OnboardingViewModel] without exposing DAO or
 * repository dependencies to Compose UI.
 */
data class OnboardingCallbacks(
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
    val onNextStep: () -> Unit,
    val onPreviousStep: () -> Unit,
    val onSubmit: () -> Unit,
    val onDismissError: () -> Unit
)

/**
 * Multi-step, Persian RTL, offline-only Material 3 Onboarding flow for initial student registration.
 */
@Composable
fun OnboardingScreen(
    uiState: OnboardingUiState,
    callbacks: OnboardingCallbacks,
    modifier: Modifier = Modifier
) {
    BackHandler(enabled = uiState.currentStep != OnboardingStep.IDENTITY_AND_EDUCATION && !uiState.isSaving) {
        callbacks.onPreviousStep()
    }

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .testTag("screen_onboarding"),
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            OnboardingBottomActionBar(
                currentStep = uiState.currentStep,
                isSaving = uiState.isSaving,
                onBack = callbacks.onPreviousStep,
                onNext = callbacks.onNextStep,
                onSubmit = callbacks.onSubmit
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 600.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                OnboardingStepHeader(currentStep = uiState.currentStep)

                AnimatedVisibility(visible = uiState.errorMessage != null) {
                    uiState.errorMessage?.let { message ->
                        OnboardingErrorBanner(
                            message = message,
                            onDismiss = callbacks.onDismissError
                        )
                    }
                }

                AnimatedContent(
                    targetState = uiState.currentStep,
                    transitionSpec = {
                        fadeIn(animationSpec = tween(200)) togetherWith fadeOut(animationSpec = tween(150))
                    },
                    label = "onboarding_step_content"
                ) { step ->
                    when (step) {
                        OnboardingStep.IDENTITY_AND_EDUCATION -> StepOneIdentityAndEducation(
                            form = uiState.form,
                            errors = uiState.fieldErrors,
                            enabled = !uiState.isSaving,
                            callbacks = callbacks
                        )

                        OnboardingStep.STUDY_SCHEDULE_AND_GOAL -> StepTwoScheduleAndGoal(
                            form = uiState.form,
                            errors = uiState.fieldErrors,
                            referenceAcademicYear = uiState.referenceAcademicYear,
                            enabled = !uiState.isSaving,
                            callbacks = callbacks
                        )

                        OnboardingStep.TIMEZONE_AND_REVIEW -> StepThreeTimeZoneAndReview(
                            form = uiState.form,
                            errors = uiState.fieldErrors,
                            enabled = !uiState.isSaving,
                            callbacks = callbacks
                        )
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun OnboardingStepHeader(currentStep: OnboardingStep) {
    val headerBrush = Brush.horizontalGradient(
        colors = listOf(
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
        )
    )
    val titleRes = when (currentStep) {
        OnboardingStep.IDENTITY_AND_EDUCATION -> R.string.onboarding_step1_title
        OnboardingStep.STUDY_SCHEDULE_AND_GOAL -> R.string.onboarding_step2_title
        OnboardingStep.TIMEZONE_AND_REVIEW -> R.string.onboarding_step3_title
    }
    val subtitleRes = when (currentStep) {
        OnboardingStep.IDENTITY_AND_EDUCATION -> R.string.onboarding_step1_subtitle
        OnboardingStep.STUDY_SCHEDULE_AND_GOAL -> R.string.onboarding_step2_subtitle
        OnboardingStep.TIMEZONE_AND_REVIEW -> R.string.onboarding_step3_subtitle
    }

    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(headerBrush)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                AsyncImage(
                    model = R.drawable.ic_hadafmand_logo_1795968573116,
                    contentDescription = stringResource(R.string.profile_logo_cd),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.onboarding_welcome_badge),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = stringResource(titleRes),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)
                ) {
                    Text(
                        text = stringResource(
                            R.string.onboarding_step_progress,
                            currentStep.stepNumber,
                            OnboardingStep.TOTAL_STEPS
                        ),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                            .testTag("onboarding_step_indicator")
                    )
                }
            }

            Text(
                text = stringResource(subtitleRes),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            LinearProgressIndicator(
                progress = { currentStep.stepNumber.toFloat() / OnboardingStep.TOTAL_STEPS.toFloat() },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(MaterialTheme.shapes.small),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.65f)
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StepOneIdentityAndEducation(
    form: OnboardingFormInput,
    errors: OnboardingFieldErrors,
    enabled: Boolean,
    callbacks: OnboardingCallbacks
) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("onboarding_step_1")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            OutlinedTextField(
                value = form.displayName,
                onValueChange = callbacks.onDisplayNameChanged,
                enabled = enabled,
                singleLine = true,
                label = { Text(stringResource(R.string.onboarding_label_display_name)) },
                placeholder = { Text(stringResource(R.string.onboarding_placeholder_display_name)) },
                isError = errors.displayNameError != null,
                supportingText = errors.displayNameError?.let { err -> { Text(err) } },
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("onboarding_input_display_name")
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
                            .testTag("onboarding_stage_lower")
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
                            .testTag("onboarding_stage_upper")
                    )
                }
                errors.educationStageError?.let { ErrorHelperText(it) }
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
                                        .testTag("onboarding_grade_$grade")
                                )
                            }
                        }
                        errors.gradeLevelError?.let { ErrorHelperText(it) }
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
                                    .testTag("onboarding_field_$idx")
                            )
                        }
                    }
                    errors.studyFieldError?.let { ErrorHelperText(it) }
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
                    .testTag("onboarding_input_school_name")
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StepTwoScheduleAndGoal(
    form: OnboardingFormInput,
    errors: OnboardingFieldErrors,
    referenceAcademicYear: Int,
    enabled: Boolean,
    callbacks: OnboardingCallbacks
) {
    val allowedYears = OnboardingValidation.allowedAcademicYearRange(referenceAcademicYear)
    val parsedYear = OnboardingValidation.normalizeNumericText(form.academicYearText).toIntOrNull()
    val parsedMinutes = OnboardingValidation.parseDailyTargetToMinutes(form.dailyTargetText, form.dailyTargetUnit)

    Column(verticalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.testTag("onboarding_step_2")) {
        // Academic Year Card
        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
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
                            .testTag("onboarding_year_decrease")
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
                            .testTag("onboarding_input_academic_year")
                    )
                    IconButton(
                        onClick = {
                            val current = parsedYear ?: referenceAcademicYear
                            callbacks.onAcademicYearChanged((current + 1).coerceAtMost(allowedYears.last).toString())
                        },
                        enabled = enabled && (parsedYear == null || parsedYear < allowedYears.last),
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("onboarding_year_increase")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Add,
                            contentDescription = stringResource(R.string.onboarding_academic_year_increase_cd)
                        )
                    }
                }
            }
        }

        // Daily Study Target Card
        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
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
                            .testTag("onboarding_unit_minutes")
                    )
                    FilterChip(
                        selected = form.dailyTargetUnit == DailyTargetInputUnit.HOURS,
                        onClick = { callbacks.onDailyTargetUnitChanged(DailyTargetInputUnit.HOURS) },
                        enabled = enabled,
                        label = { Text(stringResource(R.string.onboarding_unit_hours)) },
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("onboarding_unit_hours")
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
                        .testTag("onboarding_input_daily_target")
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
                                .testTag("onboarding_target_preset_$mins")
                        )
                    }
                }
            }
        }

        // Preferred Study Window Card
        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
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
                        imageVector = Icons.Filled.Schedule,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = stringResource(R.string.onboarding_label_study_window),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                TimeStepperRow(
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
                    decreaseTag = "onboarding_study_start_minus",
                    increaseTag = "onboarding_study_start_plus",
                    valueTag = "onboarding_study_start_value"
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                TimeStepperRow(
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
                    decreaseTag = "onboarding_study_end_minus",
                    increaseTag = "onboarding_study_end_plus",
                    valueTag = "onboarding_study_end_value"
                )

                errors.studyTimeRangeError?.let { ErrorHelperText(it) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StepThreeTimeZoneAndReview(
    form: OnboardingFormInput,
    errors: OnboardingFieldErrors,
    enabled: Boolean,
    callbacks: OnboardingCallbacks
) {
    val parsedMinutes = OnboardingValidation.parseDailyTargetToMinutes(form.dailyTargetText, form.dailyTargetUnit)
    val resolvedField = when (form.educationStage) {
        EducationStage.LOWER_SECONDARY -> OnboardingValidation.LOWER_SECONDARY_DEFAULT_STUDY_FIELD
        EducationStage.UPPER_SECONDARY -> form.studyField.ifBlank { "—" }
        null -> "—"
    }

    Column(verticalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.testTag("onboarding_step_3")) {
        // TimeZone Selection Card
        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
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
                                .testTag("onboarding_tz_${tzId.replace('/', '_')}")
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
                        .testTag("onboarding_input_timezone")
                )
            }
        }

        // Final Summary Card
        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("onboarding_review_card")
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(R.string.onboarding_review_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SummaryRow(
                    label = stringResource(R.string.onboarding_review_name),
                    value = form.displayName.trim().ifEmpty { "—" }
                )
                SummaryRow(
                    label = stringResource(R.string.onboarding_review_stage_grade),
                    value = buildString {
                        append(form.educationStage?.persistedValue ?: "—")
                        form.gradeLevel?.let { append(" — ${OnboardingValidation.gradeLabel(it)}") }
                    }
                )
                SummaryRow(
                    label = stringResource(R.string.onboarding_review_field),
                    value = resolvedField
                )
                SummaryRow(
                    label = stringResource(R.string.onboarding_review_school),
                    value = form.schoolName.trim().ifEmpty { stringResource(R.string.onboarding_review_school_unset) }
                )
                SummaryRow(
                    label = stringResource(R.string.onboarding_review_year),
                    value = form.academicYearText.trim().ifEmpty { "—" }
                )
                SummaryRow(
                    label = stringResource(R.string.onboarding_review_target),
                    value = parsedMinutes?.let { OnboardingValidation.formatDurationSummary(it) } ?: "—"
                )
                SummaryRow(
                    label = stringResource(R.string.onboarding_review_window),
                    value = "${OnboardingValidation.formatMinutesAsTime(form.preferredStudyStartMinuteOfDay)} تا ${OnboardingValidation.formatMinutesAsTime(form.preferredStudyEndMinuteOfDay)}"
                )
                SummaryRow(
                    label = stringResource(R.string.onboarding_review_timezone),
                    value = form.schoolTimeZoneId.trim().ifEmpty { "—" }
                )
            }
        }

        // Offline Privacy Notice
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.VerifiedUser,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = stringResource(R.string.onboarding_privacy_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun TimeStepperRow(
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
            style = MaterialTheme.typography.bodyLarge,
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
private fun SummaryRow(label: String, value: String) {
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
            textAlign = TextAlign.End
        )
    }
}

@Composable
private fun OnboardingErrorBanner(
    message: String,
    onDismiss: () -> Unit
) {
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("onboarding_error_banner")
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
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f)
            )
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text(
                    text = stringResource(R.string.onboarding_btn_dismiss_error),
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }
    }
}

@Composable
private fun ErrorHelperText(message: String) {
    Text(
        text = message,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.error
    )
}

@Composable
private fun OnboardingBottomActionBar(
    currentStep: OnboardingStep,
    isSaving: Boolean,
    onBack: () -> Unit,
    onNext: () -> Unit,
    onSubmit: () -> Unit
) {
    Surface(
        tonalElevation = 3.dp,
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth()
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            contentAlignment = Alignment.Center
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 600.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (currentStep != OnboardingStep.IDENTITY_AND_EDUCATION) {
                    OutlinedButton(
                        onClick = onBack,
                        enabled = !isSaving,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("onboarding_button_back")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.onboarding_btn_back))
                    }
                }

                if (currentStep == OnboardingStep.TIMEZONE_AND_REVIEW) {
                    Button(
                        onClick = onSubmit,
                        enabled = !isSaving,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 50.dp)
                            .testTag("onboarding_button_submit")
                    ) {
                        if (isSaving) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.onboarding_btn_saving))
                        } else {
                            Text(stringResource(R.string.onboarding_btn_submit))
                        }
                    }
                } else {
                    Button(
                        onClick = onNext,
                        enabled = !isSaving,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 50.dp)
                            .testTag("onboarding_button_next")
                    ) {
                        Text(stringResource(R.string.onboarding_btn_next))
                        Spacer(modifier = Modifier.width(6.dp))
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}
