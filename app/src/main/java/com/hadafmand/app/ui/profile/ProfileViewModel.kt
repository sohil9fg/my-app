package com.hadafmand.app.ui.profile

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.hadafmand.app.core.preferences.StudyPreferences
import com.hadafmand.app.domain.profile.ProfileSnapshotObservation
import com.hadafmand.app.domain.profile.ProfileSyncRecoveryConflictException
import com.hadafmand.app.domain.profile.ProfileSyncRecoveryResult
import com.hadafmand.app.domain.profile.UpdateStudentProfileUseCase
import com.hadafmand.app.ui.onboarding.DailyTargetInputUnit
import com.hadafmand.app.ui.onboarding.EducationStage
import com.hadafmand.app.ui.onboarding.OnboardingValidation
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
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale

/**
 * Lifecycle-aware, Context-free and Activity-free ViewModel driving the student profile view
 * and edit flows on [com.hadafmand.app.ui.screens.ProfileScreen].
 *
 * Hardening guarantees (P3C-LOW-01 & P3C-LOW-02):
 * - Explicitly surfaces startup/retry Reconcile failures and [ProfileSyncRecoveryResult.RecoveryConflict]
 *   in [ProfileUiState.recoveryStatus], [ProfileUiState.status], and [ProfileUiState.errorMessage]
 *   without ever deleting journals, overwriting valid data, or faking a Ready/Success state.
 * - Exposes [onRetryRecovery] to re-run reconciliation and re-subscribe the DataStore preferences
 *   stream after transient I/O errors resolve.
 * - Never swallows [CancellationException] across reconciliation, observation, or save flows.
 */
class ProfileViewModel(
    private val updateStudentProfileUseCase: UpdateStudentProfileUseCase,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : ViewModel() {

    private val _uiState = MutableStateFlow(ProfileUiState())
    val uiState: StateFlow<ProfileUiState> = _uiState.asStateFlow()

    private var reconcileAndObserveJob: Job? = null

    init {
        startRecoveryAndObservation()
    }

    /**
     * Retries pending-journal reconciliation and re-subscribes the DataStore preferences stream
     * after a transient read or synchronization failure.
     */
    fun onRetryRecovery() {
        if (_uiState.value.isSaving) return
        updateStudentProfileUseCase.requestPreferencesRetry()
        startRecoveryAndObservation()
    }

    private fun startRecoveryAndObservation() {
        reconcileAndObserveJob?.cancel()
        _uiState.update { state ->
            state.copy(
                status = if (state.persistedProfile == null) ProfileLoadStatus.Loading else state.status,
                recoveryStatus = ProfileRecoveryStatus.InProgress,
                canRetryLoadOrRecovery = false,
                errorMessage = null
            )
        }

        reconcileAndObserveJob = viewModelScope.launch {
            val recoveryOutcome = try {
                withContext(ioDispatcher) {
                    updateStudentProfileUseCase.reconcilePendingMutation()
                }
            } catch (t: Throwable) {
                if (t is CancellationException) {
                    currentCoroutineContext().ensureActive()
                }
                val message = mapReconcileErrorToPersianMessage(t)
                _uiState.update { state ->
                    state.copy(
                        status = ProfileLoadStatus.Error(message),
                        recoveryStatus = ProfileRecoveryStatus.Failed(
                            message = message,
                            isConflict = t is ProfileSyncRecoveryConflictException
                        ),
                        canRetryLoadOrRecovery = true,
                        isEditing = false,
                        successMessage = null,
                        errorMessage = message
                    )
                }
                return@launch
            }

            if (recoveryOutcome is ProfileSyncRecoveryResult.RecoveryConflict) {
                val message = recoveryOutcome.reason
                _uiState.update { state ->
                    state.copy(
                        status = ProfileLoadStatus.Error(message),
                        recoveryStatus = ProfileRecoveryStatus.Failed(
                            message = message,
                            isConflict = true
                        ),
                        canRetryLoadOrRecovery = true,
                        isEditing = false,
                        successMessage = null,
                        errorMessage = message
                    )
                }
                return@launch
            }

            _uiState.update { state ->
                state.copy(
                    recoveryStatus = ProfileRecoveryStatus.Healthy,
                    canRetryLoadOrRecovery = false
                )
            }

            updateStudentProfileUseCase.observeStudentProfileState()
                .flowOn(ioDispatcher)
                .catch { throwable ->
                    if (throwable is CancellationException) {
                        currentCoroutineContext().ensureActive()
                    }
                    val message = mapReadErrorToPersianMessage(throwable)
                    _uiState.update { state ->
                        state.copy(
                            status = ProfileLoadStatus.Error(message),
                            canRetryLoadOrRecovery = true,
                            isEditing = false,
                            successMessage = null,
                            errorMessage = message
                        )
                    }
                }
                .collect { observation ->
                    when (observation) {
                        is ProfileSnapshotObservation.PreferencesReadError -> {
                            val message = mapReadErrorToPersianMessage(observation.cause)
                            _uiState.update { state ->
                                state.copy(
                                    status = ProfileLoadStatus.Error(message),
                                    canRetryLoadOrRecovery = true,
                                    isEditing = false,
                                    successMessage = null,
                                    errorMessage = message
                                )
                            }
                        }

                        ProfileSnapshotObservation.MissingProfile -> {
                            _uiState.update { state ->
                                state.copy(
                                    status = if (state.isSaving) state.status else ProfileLoadStatus.MissingProfile,
                                    canRetryLoadOrRecovery = false,
                                    persistedProfile = null,
                                    isEditing = false
                                )
                            }
                        }

                        is ProfileSnapshotObservation.Loaded -> {
                            val snapshot = observation.snapshot
                            _uiState.update { state ->
                                val recoveryFailed = state.recoveryStatus is ProfileRecoveryStatus.Failed
                                val recoveredFromReadError = state.canRetryLoadOrRecovery && !recoveryFailed
                                val nextStatus = when {
                                    state.isSaving -> ProfileLoadStatus.Saving
                                    recoveryFailed -> state.status
                                    state.status is ProfileLoadStatus.Error && !recoveredFromReadError -> state.status
                                    else -> ProfileLoadStatus.Ready
                                }
                                state.copy(
                                    status = nextStatus,
                                    canRetryLoadOrRecovery = if (recoveredFromReadError) false else state.canRetryLoadOrRecovery,
                                    errorMessage = if (recoveredFromReadError) null else state.errorMessage,
                                    persistedProfile = snapshot,
                                    referenceAcademicYear = snapshot.referenceAcademicYear,
                                    // Preserve active user edits in progress; hydrate form only when not editing.
                                    form = if (state.isEditing) state.form else snapshot.toEditForm()
                                )
                            }
                        }
                    }
                }
        }
    }

    fun onStartEditing() {
        _uiState.update { state ->
            val snapshot = state.persistedProfile ?: return@update state
            if (state.isSaving || state.recoveryStatus is ProfileRecoveryStatus.Failed || state.canRetryLoadOrRecovery) {
                return@update state
            }
            state.copy(
                status = ProfileLoadStatus.Ready,
                isEditing = true,
                form = snapshot.toEditForm(),
                fieldErrors = ProfileFieldErrors(),
                successMessage = null,
                errorMessage = null
            )
        }
    }

    fun onCancelEditing() {
        _uiState.update { state ->
            if (state.isSaving) return@update state
            val snapshot = state.persistedProfile
            val nextStatus = when {
                state.recoveryStatus is ProfileRecoveryStatus.Failed ->
                    ProfileLoadStatus.Error(state.recoveryStatus.message)
                snapshot != null -> ProfileLoadStatus.Ready
                else -> ProfileLoadStatus.MissingProfile
            }
            state.copy(
                status = nextStatus,
                isEditing = false,
                form = snapshot?.toEditForm() ?: ProfileEditForm(),
                fieldErrors = ProfileFieldErrors(),
                errorMessage = if (state.recoveryStatus is ProfileRecoveryStatus.Failed) {
                    state.recoveryStatus.message
                } else {
                    null
                }
            )
        }
    }

    fun onDisplayNameChanged(value: String) {
        updateEditForm(
            transformForm = { it.copy(displayName = value) },
            transformErrors = { it.copy(displayNameError = null) }
        )
    }

    fun onEducationStageSelected(stage: EducationStage) {
        updateEditForm(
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
        updateEditForm(
            transformForm = { it.copy(gradeLevel = grade) },
            transformErrors = { it.copy(gradeLevelError = null) }
        )
    }

    fun onStudyFieldChanged(field: String) {
        updateEditForm(
            transformForm = { it.copy(studyField = field) },
            transformErrors = { it.copy(studyFieldError = null) }
        )
    }

    fun onSchoolNameChanged(schoolName: String) {
        updateEditForm(
            transformForm = { it.copy(schoolName = schoolName) },
            transformErrors = { it.copy(schoolNameError = null) }
        )
    }

    fun onAcademicYearChanged(academicYearText: String) {
        updateEditForm(
            transformForm = { it.copy(academicYearText = academicYearText) },
            transformErrors = { it.copy(academicYearError = null) }
        )
    }

    fun onDailyTargetTextChanged(targetText: String) {
        updateEditForm(
            transformForm = { it.copy(dailyTargetText = targetText) },
            transformErrors = { it.copy(dailyTargetError = null) }
        )
    }

    fun onDailyTargetUnitChanged(newUnit: DailyTargetInputUnit) {
        updateEditForm(
            transformForm = { form ->
                if (form.dailyTargetUnit == newUnit) return@updateEditForm form
                val currentMinutes = OnboardingValidation.parseDailyTargetToMinutes(
                    form.dailyTargetText,
                    form.dailyTargetUnit
                )
                val convertedText = when {
                    currentMinutes == null -> form.dailyTargetText
                    newUnit == DailyTargetInputUnit.MINUTES -> currentMinutes.toString()
                    else -> {
                        if (currentMinutes % 60 == 0) {
                            (currentMinutes / 60).toString()
                        } else {
                            "%.1f".format(Locale.US, currentMinutes / 60.0)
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
        updateEditForm(
            transformForm = { form ->
                val text = when (form.dailyTargetUnit) {
                    DailyTargetInputUnit.MINUTES -> minutes.toString()
                    DailyTargetInputUnit.HOURS -> {
                        if (minutes % 60 == 0) {
                            (minutes / 60).toString()
                        } else {
                            "%.1f".format(Locale.US, minutes / 60.0)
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
        updateEditForm(
            transformForm = { it.copy(preferredStudyStartMinuteOfDay = clamped) },
            transformErrors = { it.copy(studyTimeRangeError = null) }
        )
    }

    fun onPreferredStudyEndChanged(minuteOfDay: Int) {
        val clamped = minuteOfDay.coerceIn(
            StudyPreferences.MIN_MINUTE_OF_DAY,
            StudyPreferences.MAX_MINUTE_OF_DAY
        )
        updateEditForm(
            transformForm = { it.copy(preferredStudyEndMinuteOfDay = clamped) },
            transformErrors = { it.copy(studyTimeRangeError = null) }
        )
    }

    fun onSchoolTimeZoneChanged(timeZoneId: String) {
        updateEditForm(
            transformForm = { it.copy(schoolTimeZoneId = timeZoneId) },
            transformErrors = { it.copy(schoolTimeZoneError = null) }
        )
    }

    fun onDismissFeedback() {
        _uiState.update { state ->
            // Never dismiss a blocking recovery/read failure into a false Ready state.
            if (state.recoveryStatus is ProfileRecoveryStatus.Failed || state.canRetryLoadOrRecovery) {
                return@update state.copy(successMessage = null)
            }
            val nextStatus = if (state.status is ProfileLoadStatus.Error) {
                if (state.persistedProfile != null) ProfileLoadStatus.Ready else ProfileLoadStatus.MissingProfile
            } else {
                state.status
            }
            state.copy(
                status = nextStatus,
                successMessage = null,
                errorMessage = null
            )
        }
    }

    fun onSaveChanges() {
        val currentState = _uiState.value
        if (currentState.isSaving ||
            !currentState.isEditing ||
            currentState.recoveryStatus is ProfileRecoveryStatus.Failed ||
            currentState.canRetryLoadOrRecovery
        ) {
            return
        }

        val formToSave = currentState.form
        _uiState.update { state ->
            state.copy(
                status = ProfileLoadStatus.Saving,
                fieldErrors = ProfileFieldErrors(),
                successMessage = null,
                errorMessage = null
            )
        }

        viewModelScope.launch {
            try {
                val updatedSnapshot = withContext(ioDispatcher) {
                    updateStudentProfileUseCase.execute(formToSave)
                }
                _uiState.update { state ->
                    state.copy(
                        status = ProfileLoadStatus.Ready,
                        recoveryStatus = ProfileRecoveryStatus.Healthy,
                        canRetryLoadOrRecovery = false,
                        persistedProfile = updatedSnapshot,
                        isEditing = false,
                        form = updatedSnapshot.toEditForm(),
                        fieldErrors = ProfileFieldErrors(),
                        referenceAcademicYear = updatedSnapshot.referenceAcademicYear,
                        successMessage = "تغییرات پروفایل با موفقیت ذخیره شد.",
                        errorMessage = null
                    )
                }
            } catch (validationEx: ProfileValidationException) {
                _uiState.update { state ->
                    state.copy(
                        status = ProfileLoadStatus.Ready,
                        isEditing = true,
                        fieldErrors = validationEx.errors,
                        successMessage = null,
                        errorMessage = null
                    )
                }
            } catch (conflictEx: ProfileSyncRecoveryConflictException) {
                val message = conflictEx.conflict.reason
                _uiState.update { state ->
                    state.copy(
                        status = ProfileLoadStatus.Error(message),
                        recoveryStatus = ProfileRecoveryStatus.Failed(
                            message = message,
                            isConflict = true
                        ),
                        canRetryLoadOrRecovery = true,
                        isEditing = false,
                        successMessage = null,
                        errorMessage = message
                    )
                }
            } catch (t: Throwable) {
                if (t is CancellationException) {
                    currentCoroutineContext().ensureActive()
                }
                val message = mapSaveErrorToPersianMessage(t)
                _uiState.update { state ->
                    state.copy(
                        status = ProfileLoadStatus.Error(message),
                        isEditing = true,
                        successMessage = null,
                        errorMessage = message
                    )
                }
            }
        }
    }

    private inline fun updateEditForm(
        transformForm: (ProfileEditForm) -> ProfileEditForm,
        transformErrors: (ProfileFieldErrors) -> ProfileFieldErrors
    ) {
        _uiState.update { state ->
            if (state.isSaving || !state.isEditing) return@update state
            val nextStatus = if (state.status is ProfileLoadStatus.Error &&
                state.recoveryStatus !is ProfileRecoveryStatus.Failed &&
                !state.canRetryLoadOrRecovery
            ) {
                ProfileLoadStatus.Ready
            } else {
                state.status
            }
            state.copy(
                status = nextStatus,
                form = transformForm(state.form),
                fieldErrors = transformErrors(state.fieldErrors),
                successMessage = null,
                errorMessage = null
            )
        }
    }

    private fun mapReconcileErrorToPersianMessage(throwable: Throwable): String = when (throwable) {
        is ProfileSyncRecoveryConflictException -> throwable.conflict.reason
        is IOException ->
            "خواندن یا همگام‌سازی تنظیمات ذخیره‌شده با خطای حافظه مواجه شد. داده‌های شما حفظ شده‌اند؛ برای همگام‌سازی مجدد تلاش کنید."
        else ->
            "همگام‌سازی اولیه پروفایل با خطا مواجه شد. اطلاعات قبلی حفظ شده است؛ لطفاً دوباره تلاش کنید."
    }

    private fun mapReadErrorToPersianMessage(throwable: Throwable): String = when (throwable) {
        is IOException ->
            "خواندن تنظیمات مطالعه از حافظه دستگاه ناموفق بود. برای نمایش اطلاعات دقیق، دوباره تلاش کنید."
        else ->
            "بارگذاری اطلاعات پروفایل با خطا مواجه شد. لطفاً دوباره تلاش کنید."
    }

    private fun mapSaveErrorToPersianMessage(throwable: Throwable): String {
        val raw = throwable.message.orEmpty()
        return when {
            throwable is ProfileSyncRecoveryConflictException -> throwable.conflict.reason
            raw.contains("پروفایل معتبری", ignoreCase = true) -> raw
            raw.contains("Invalid schoolTimeZoneId", ignoreCase = true) ->
                "شناسه منطقه زمانی واردشده معتبر نیست."
            else -> "ذخیره تغییرات با خطا مواجه شد. اطلاعات قبلی حفظ شده است؛ لطفاً دوباره تلاش کنید."
        }
    }

    class Factory(
        private val updateStudentProfileUseCase: UpdateStudentProfileUseCase,
        private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(ProfileViewModel::class.java)) {
                return ProfileViewModel(
                    updateStudentProfileUseCase = updateStudentProfileUseCase,
                    ioDispatcher = ioDispatcher
                ) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
        }
    }
}
