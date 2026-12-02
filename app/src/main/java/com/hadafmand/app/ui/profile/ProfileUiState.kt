package com.hadafmand.app.ui.profile

import com.hadafmand.app.domain.profile.StudentProfileSnapshot

/**
 * Lifecycle state of the student profile section on [com.hadafmand.app.ui.screens.ProfileScreen].
 */
sealed interface ProfileLoadStatus {
    data object Loading : ProfileLoadStatus
    data object Ready : ProfileLoadStatus
    data object MissingProfile : ProfileLoadStatus
    data object Saving : ProfileLoadStatus
    data class Error(val message: String) : ProfileLoadStatus
}

/**
 * Explicit status of Room+DataStore crash-recovery reconciliation surfaced to the UI (P3C-LOW-02).
 */
sealed interface ProfileRecoveryStatus {
    data object Idle : ProfileRecoveryStatus
    data object InProgress : ProfileRecoveryStatus
    data object Healthy : ProfileRecoveryStatus
    data class Failed(
        val message: String,
        val isConflict: Boolean = false
    ) : ProfileRecoveryStatus
}

/**
 * Immutable UI state exposed by [ProfileViewModel] as a [kotlinx.coroutines.flow.StateFlow].
 */
data class ProfileUiState(
    val status: ProfileLoadStatus = ProfileLoadStatus.Loading,
    val recoveryStatus: ProfileRecoveryStatus = ProfileRecoveryStatus.Idle,
    val canRetryLoadOrRecovery: Boolean = false,
    val persistedProfile: StudentProfileSnapshot? = null,
    val isEditing: Boolean = false,
    val form: ProfileEditForm = ProfileEditForm(),
    val fieldErrors: ProfileFieldErrors = ProfileFieldErrors(),
    val referenceAcademicYear: Int = 1404,
    val successMessage: String? = null,
    val errorMessage: String? = null
) {
    val isSaving: Boolean
        get() = status is ProfileLoadStatus.Saving

    val isLegacyExtendedNameActive: Boolean
        get() {
            val currentName = persistedProfile?.displayName?.trim().orEmpty()
            return currentName.length in (com.hadafmand.app.ui.onboarding.OnboardingValidation.MAX_DISPLAY_NAME_LENGTH + 1)..com.hadafmand.app.ui.onboarding.OnboardingValidation.LEGACY_MAX_DISPLAY_NAME_LENGTH
        }
}
