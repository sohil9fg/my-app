package com.hadafmand.app.ui.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.hadafmand.app.core.preferences.StudyPreferences
import com.hadafmand.app.domain.onboarding.CompleteOnboardingUseCase
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Lifecycle-aware, Context-free and Activity-free ViewModel driving the startup Onboarding gate
 * and multi-step student profile registration flow.
 */
class OnboardingViewModel(
    private val completeOnboardingUseCase: CompleteOnboardingUseCase,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : ViewModel() {

    private val _uiState = MutableStateFlow(OnboardingUiState())
    val uiState: StateFlow<OnboardingUiState> = _uiState.asStateFlow()

    private var defaultsLoaded: Boolean = false

    init {
        observePersistedCompletion()
    }

    private fun observePersistedCompletion() {
        viewModelScope.launch {
            completeOnboardingUseCase.observeOnboardingCompleted()
                .map { isCompleted ->
                    val defaults = if (!isCompleted && !defaultsLoaded) {
                        completeOnboardingUseCase.loadInitialDefaults()
                    } else {
                        null
                    }
                    isCompleted to defaults
                }
                .flowOn(ioDispatcher)
                .catch { throwable ->
                    val persianError = mapErrorToPersianMessage(throwable)
                    _uiState.update { state ->
                        state.copy(
                            status = OnboardingGateStatus.Error(message = persianError),
                            errorMessage = persianError
                        )
                    }
                }
                .collect { (isCompleted, loadedDefaults) ->
                    if (isCompleted) {
                        _uiState.update { state ->
                            state.copy(
                                status = OnboardingGateStatus.Completed,
                                errorMessage = null
                            )
                        }
                    } else {
                        if (loadedDefaults != null && !defaultsLoaded) {
                            defaultsLoaded = true
                            _uiState.update { state ->
                                if (state.status is OnboardingGateStatus.Completed) {
                                    state
                                } else {
                                    val hydratedForm = state.form.copy(
                                        academicYearText = state.form.academicYearText.ifBlank {
                                            loadedDefaults.suggestedAcademicYearJalali.toString()
                                        },
                                        schoolName = state.form.schoolName.ifBlank {
                                            loadedDefaults.studyPreferences.schoolName.orEmpty()
                                        },
                                        preferredStudyStartMinuteOfDay = loadedDefaults.studyPreferences.preferredStudyStartMinuteOfDay,
                                        preferredStudyEndMinuteOfDay = loadedDefaults.studyPreferences.preferredStudyEndMinuteOfDay,
                                        schoolTimeZoneId = loadedDefaults.authoritativeSchoolTimeZoneId
                                    )
                                    state.copy(
                                        status = if (state.status is OnboardingGateStatus.Loading) {
                                            OnboardingGateStatus.OnboardingRequired
                                        } else {
                                            state.status
                                        },
                                        form = hydratedForm,
                                        referenceAcademicYear = loadedDefaults.suggestedAcademicYearJalali
                                    )
                                }
                            }
                        } else if (_uiState.value.status is OnboardingGateStatus.Loading ||
                            _uiState.value.status is OnboardingGateStatus.Completed
                        ) {
                            _uiState.update { state ->
                                state.copy(status = OnboardingGateStatus.OnboardingRequired)
                            }
                        }
                    }
                }
        }
    }

    fun onDisplayNameChanged(value: String) {
        updateFormInProgress(
            transformForm = { it.copy(displayName = value) },
            transformErrors = { it.copy(displayNameError = null) }
        )
    }

    fun onEducationStageSelected(stage: EducationStage) {
        updateFormInProgress(
            transformForm = { form ->
                val adjustedGrade = form.gradeLevel?.takeIf { it in stage.allowedGrades }
                val adjustedField = if (stage.requiresStudyField) form.studyField else ""
                form.copy(
                    educationStage = stage,
                    gradeLevel = adjustedGrade,
                    studyField = adjustedField
                )
            },
            transformErrors = {
                it.copy(
                    educationStageError = null,
                    gradeLevelError = null,
                    studyFieldError = null
                )
            }
        )
    }

    fun onGradeLevelSelected(grade: Int) {
        updateFormInProgress(
            transformForm = { it.copy(gradeLevel = grade) },
            transformErrors = { it.copy(gradeLevelError = null) }
        )
    }

    fun onStudyFieldChanged(field: String) {
        updateFormInProgress(
            transformForm = { it.copy(studyField = field) },
            transformErrors = { it.copy(studyFieldError = null) }
        )
    }

    fun onSchoolNameChanged(schoolName: String) {
        updateFormInProgress(
            transformForm = { it.copy(schoolName = schoolName) },
            transformErrors = { it.copy(schoolNameError = null) }
        )
    }

    fun onAcademicYearChanged(academicYearText: String) {
        updateFormInProgress(
            transformForm = { it.copy(academicYearText = academicYearText) },
            transformErrors = { it.copy(academicYearError = null) }
        )
    }

    fun onDailyTargetTextChanged(targetText: String) {
        updateFormInProgress(
            transformForm = { it.copy(dailyTargetText = targetText) },
            transformErrors = { it.copy(dailyTargetError = null) }
        )
    }

    fun onDailyTargetUnitChanged(newUnit: DailyTargetInputUnit) {
        updateFormInProgress(
            transformForm = { form ->
                if (form.dailyTargetUnit == newUnit) return@updateFormInProgress form
                val currentMinutes = OnboardingValidation.parseDailyTargetToMinutes(
                    form.dailyTargetText,
                    form.dailyTargetUnit
                )
                val convertedText = when {
                    currentMinutes == null -> form.dailyTargetText
                    newUnit == DailyTargetInputUnit.MINUTES -> currentMinutes.toString()
                    else -> {
                        val hours = currentMinutes / 60.0
                        if (currentMinutes % 60 == 0) {
                            (currentMinutes / 60).toString()
                        } else {
                            "%.1f".format(java.util.Locale.US, hours)
                        }
                    }
                }
                form.copy(
                    dailyTargetUnit = newUnit,
                    dailyTargetText = convertedText
                )
            },
            transformErrors = { it.copy(dailyTargetError = null) }
        )
    }

    fun onDailyTargetPresetSelected(minutes: Int) {
        updateFormInProgress(
            transformForm = { form ->
                val text = when (form.dailyTargetUnit) {
                    DailyTargetInputUnit.MINUTES -> minutes.toString()
                    DailyTargetInputUnit.HOURS -> {
                        if (minutes % 60 == 0) {
                            (minutes / 60).toString()
                        } else {
                            "%.1f".format(java.util.Locale.US, minutes / 60.0)
                        }
                    }
                }
                form.copy(dailyTargetText = text)
            },
            transformErrors = { it.copy(dailyTargetError = null) }
        )
    }

    fun onPreferredStudyStartChanged(minuteOfDay: Int) {
        val clamped = minuteOfDay.coerceIn(
            StudyPreferences.MIN_MINUTE_OF_DAY,
            StudyPreferences.MAX_MINUTE_OF_DAY
        )
        updateFormInProgress(
            transformForm = { it.copy(preferredStudyStartMinuteOfDay = clamped) },
            transformErrors = { it.copy(studyTimeRangeError = null) }
        )
    }

    fun onPreferredStudyEndChanged(minuteOfDay: Int) {
        val clamped = minuteOfDay.coerceIn(
            StudyPreferences.MIN_MINUTE_OF_DAY,
            StudyPreferences.MAX_MINUTE_OF_DAY
        )
        updateFormInProgress(
            transformForm = { it.copy(preferredStudyEndMinuteOfDay = clamped) },
            transformErrors = { it.copy(studyTimeRangeError = null) }
        )
    }

    fun onSchoolTimeZoneChanged(timeZoneId: String) {
        updateFormInProgress(
            transformForm = { it.copy(schoolTimeZoneId = timeZoneId) },
            transformErrors = { it.copy(schoolTimeZoneError = null) }
        )
    }

    fun onNextStep() {
        val state = _uiState.value
        if (state.isSaving) return

        val stepErrors = when (state.currentStep) {
            OnboardingStep.IDENTITY_AND_EDUCATION -> OnboardingValidation.validateStep1(state.form)
            OnboardingStep.STUDY_SCHEDULE_AND_GOAL -> OnboardingValidation.validateStep2(
                state.form,
                state.referenceAcademicYear
            )
            OnboardingStep.TIMEZONE_AND_REVIEW -> OnboardingValidation.validateStep3(state.form)
        }

        if (stepErrors.hasAnyError) {
            _uiState.update {
                it.copy(
                    status = OnboardingGateStatus.OnboardingInProgress,
                    fieldErrors = stepErrors,
                    errorMessage = null
                )
            }
            return
        }

        val nextStep = state.currentStep.next() ?: return
        _uiState.update {
            it.copy(
                status = OnboardingGateStatus.OnboardingInProgress,
                currentStep = nextStep,
                fieldErrors = OnboardingFieldErrors(),
                errorMessage = null
            )
        }
    }

    fun onPreviousStep() {
        val state = _uiState.value
        if (state.isSaving) return
        val previousStep = state.currentStep.previous() ?: return
        _uiState.update {
            it.copy(
                status = OnboardingGateStatus.OnboardingInProgress,
                currentStep = previousStep,
                errorMessage = null
            )
        }
    }

    fun onDismissError() {
        _uiState.update { state ->
            if (state.status is OnboardingGateStatus.Error) {
                state.copy(
                    status = OnboardingGateStatus.OnboardingInProgress,
                    errorMessage = null
                )
            } else {
                state.copy(errorMessage = null)
            }
        }
    }

    fun onSubmitOnboarding() {
        val currentState = _uiState.value
        if (currentState.isSaving || currentState.status is OnboardingGateStatus.Completed) {
            return
        }

        val validationResult = OnboardingValidation.validateAll(
            input = currentState.form,
            referenceAcademicYear = currentState.referenceAcademicYear
        )
        if (validationResult is OnboardingValidationResult.Invalid) {
            val targetStep = validationResult.errors.firstErrorStep() ?: currentState.currentStep
            _uiState.update {
                it.copy(
                    status = OnboardingGateStatus.OnboardingInProgress,
                    currentStep = targetStep,
                    fieldErrors = validationResult.errors,
                    errorMessage = null
                )
            }
            return
        }

        _uiState.update {
            it.copy(
                status = OnboardingGateStatus.Saving,
                fieldErrors = OnboardingFieldErrors(),
                errorMessage = null
            )
        }

        viewModelScope.launch {
            try {
                withContext(ioDispatcher) {
                    completeOnboardingUseCase.execute(currentState.form)
                }
                _uiState.update {
                    it.copy(
                        status = OnboardingGateStatus.Completed,
                        errorMessage = null
                    )
                }
            } catch (validationEx: OnboardingValidationException) {
                val targetStep = validationEx.errors.firstErrorStep() ?: _uiState.value.currentStep
                _uiState.update {
                    it.copy(
                        status = OnboardingGateStatus.OnboardingInProgress,
                        currentStep = targetStep,
                        fieldErrors = validationEx.errors,
                        errorMessage = null
                    )
                }
            } catch (t: Throwable) {
                val persianError = mapErrorToPersianMessage(t)
                _uiState.update {
                    it.copy(
                        status = OnboardingGateStatus.Error(persianError),
                        errorMessage = persianError
                    )
                }
            }
        }
    }

    private inline fun updateFormInProgress(
        transformForm: (OnboardingFormInput) -> OnboardingFormInput,
        transformErrors: (OnboardingFieldErrors) -> OnboardingFieldErrors
    ) {
        _uiState.update { state ->
            if (state.isSaving || state.status is OnboardingGateStatus.Completed) {
                return@update state
            }
            val nextStatus = when (state.status) {
                OnboardingGateStatus.OnboardingRequired,
                is OnboardingGateStatus.Error -> OnboardingGateStatus.OnboardingInProgress
                else -> state.status
            }
            state.copy(
                status = nextStatus,
                form = transformForm(state.form),
                fieldErrors = transformErrors(state.fieldErrors),
                errorMessage = null
            )
        }
    }

    private fun mapErrorToPersianMessage(throwable: Throwable): String {
        val raw = throwable.message.orEmpty()
        return when {
            raw.contains("قبلاً ثبت", ignoreCase = true) -> raw
            raw.contains("Invalid schoolTimeZoneId", ignoreCase = true) ->
                "شناسه منطقه زمانی واردشده معتبر نیست."
            else -> "ذخیره اطلاعات با خطا مواجه شد. لطفاً دوباره تلاش کنید."
        }
    }

    class Factory(
        private val completeOnboardingUseCase: CompleteOnboardingUseCase,
        private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(OnboardingViewModel::class.java)) {
                return OnboardingViewModel(
                    completeOnboardingUseCase = completeOnboardingUseCase,
                    ioDispatcher = ioDispatcher
                ) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
        }
    }
}
