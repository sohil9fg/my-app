package com.hadafmand.app.ui.onboarding

/**
 * Explicit lifecycle state machine for the startup Onboarding gate and submission flow.
 */
sealed interface OnboardingGateStatus {
    /** Checking Room database for an existing completed profile; prevents wrong-screen flashes. */
    data object Loading : OnboardingGateStatus

    /** No valid completed profile exists yet; user must complete Onboarding before entering Home. */
    data object OnboardingRequired : OnboardingGateStatus

    /** User has started interacting with the multi-step Onboarding flow. */
    data object OnboardingInProgress : OnboardingGateStatus

    /** Persisting validated profile to Room, synchronizing timezone/SchoolClock, and saving preferences. */
    data object Saving : OnboardingGateStatus

    /** Valid profile is persisted; user enters the 5-tab Home shell directly. */
    data object Completed : OnboardingGateStatus

    /** Persistence or loading failed; preserves user inputs and prior stored data cleanly. */
    data class Error(val message: String) : OnboardingGateStatus
}

/**
 * Immutable UI state exposed by [OnboardingViewModel] as a [kotlinx.coroutines.flow.StateFlow].
 */
data class OnboardingUiState(
    val status: OnboardingGateStatus = OnboardingGateStatus.Loading,
    val currentStep: OnboardingStep = OnboardingStep.IDENTITY_AND_EDUCATION,
    val form: OnboardingFormInput = OnboardingFormInput(),
    val fieldErrors: OnboardingFieldErrors = OnboardingFieldErrors(),
    val referenceAcademicYear: Int = 1404,
    val errorMessage: String? = null
) {
    val isSaving: Boolean
        get() = status is OnboardingGateStatus.Saving
}
