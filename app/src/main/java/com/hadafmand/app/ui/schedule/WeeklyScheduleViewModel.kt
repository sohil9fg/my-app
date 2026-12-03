package com.hadafmand.app.ui.schedule

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.hadafmand.app.core.calendar.IranWeekday
import com.hadafmand.app.core.calendar.JalaliDate
import com.hadafmand.app.domain.schedule.ClassSessionScheduleMode
import com.hadafmand.app.domain.schedule.ManageTimetableImageUseCase
import com.hadafmand.app.domain.schedule.ManageWeeklyScheduleUseCase
import com.hadafmand.app.domain.schedule.TimetableImageRemoveResult
import com.hadafmand.app.domain.schedule.TimetableImageSaveResult
import com.hadafmand.app.domain.schedule.TimetableImageSource
import com.hadafmand.app.domain.schedule.TimetableImageState
import com.hadafmand.app.domain.schedule.WeeklyScheduleDeleteResult
import com.hadafmand.app.domain.schedule.WeeklyScheduleMutationResult
import com.hadafmand.app.domain.schedule.WeeklyScheduleSessionItem
import com.hadafmand.app.domain.schedule.WeeklyScheduleSnapshot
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

/**
 * ViewModel orchestrating Weekly Class Schedule CRUD, week/day navigation, timezone reactivity,
 * legacy active conflict surfacing, and secure Timetable Reference Image workflows
 * (Phase 3 Sub-phase E Step 3).
 *
 * Strictly independent of Android `Context`, `Activity`, `ContentResolver`, `Uri`, and Room DAOs.
 * Scoped to the `ROUTE_WEEKLY_SCHEDULE` `NavBackStackEntry` so configuration changes preserve UI
 * state while popping and re-entering the screen starts cleanly without stale banners or drafts.
 */
class WeeklyScheduleViewModel(
    private val manageWeeklyScheduleUseCase: ManageWeeklyScheduleUseCase,
    private val manageTimetableImageUseCase: ManageTimetableImageUseCase,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) : ViewModel() {

    private data class NavigationSelection(
        val weekOffsetFromCurrent: Int = 0,
        val manualSelectedWeekday: IranWeekday? = null
    )

    private data class ProjectedScheduleState(
        val snapshot: WeeklyScheduleSnapshot,
        val weekOffsetFromCurrent: Int,
        val displayedWeekStartSaturday: JalaliDate,
        val weekRangeLabel: String,
        val weekDays: List<com.hadafmand.app.domain.schedule.WeeklyScheduleDay>,
        val manualSelectedWeekday: IranWeekday?
    )

    private val navigationSelection = MutableStateFlow(NavigationSelection())
    private val _uiState = MutableStateFlow(WeeklyScheduleUiState())
    val uiState: StateFlow<WeeklyScheduleUiState> = _uiState.asStateFlow()

    private val sessionMutationInFlight = AtomicBoolean(false)
    private val imageMutationInFlight = AtomicBoolean(false)

    private var scheduleObservationJob: Job? = null
    private var imageObservationJob: Job? = null
    private var lastObservedTodayDateInt: Int? = null
    private var lastObservedTimeZoneId: String? = null

    init {
        startObservingSchedule()
        startObservingTimetableImage()
    }

    private fun startObservingSchedule() {
        scheduleObservationJob?.cancel()
        _uiState.update { current ->
            current.copy(
                status = if (current.weekDays.isEmpty()) WeeklyScheduleLoadStatus.Loading else current.status,
                canRetryLoad = false
            )
        }
        scheduleObservationJob = viewModelScope.launch {
            combine(
                manageWeeklyScheduleUseCase.observeScheduleSnapshot(),
                navigationSelection
            ) { snapshot, nav ->
                val displayedWeekStart = manageWeeklyScheduleUseCase.shiftWeek(
                    weekStartSaturday = snapshot.currentWeekStartSaturday,
                    weekDelta = nav.weekOffsetFromCurrent
                )
                val weekDays = manageWeeklyScheduleUseCase.buildWeekDays(
                    weekStartSaturday = displayedWeekStart,
                    snapshot = snapshot
                )
                val weekRangeLabel = WeeklyScheduleValidation.formatWeekRangeLabel(
                    weekStartSaturday = displayedWeekStart,
                    calendarEngine = manageWeeklyScheduleUseCase.getCalendarEngine()
                )
                ProjectedScheduleState(
                    snapshot = snapshot,
                    weekOffsetFromCurrent = nav.weekOffsetFromCurrent,
                    displayedWeekStartSaturday = displayedWeekStart,
                    weekRangeLabel = weekRangeLabel,
                    weekDays = weekDays,
                    manualSelectedWeekday = nav.manualSelectedWeekday
                )
            }
                .flowOn(ioDispatcher)
                .catch { cause ->
                    if (cause is CancellationException) currentCoroutineContext().ensureActive()
                    _uiState.update { current ->
                        current.copy(
                            status = WeeklyScheduleLoadStatus.Error(ManageWeeklyScheduleUseCase.MSG_LOAD_FAILURE),
                            errorMessage = ManageWeeklyScheduleUseCase.MSG_LOAD_FAILURE,
                            successMessage = null,
                            canRetryLoad = true
                        )
                    }
                }
                .collect { projected ->
                    val snapshot = projected.snapshot
                    val todayInt = snapshot.todayJalaliDate.toInt()
                    val todayOrTimeZoneChanged = lastObservedTodayDateInt != null &&
                        (lastObservedTodayDateInt != todayInt || lastObservedTimeZoneId != snapshot.schoolTimeZoneId)
                    lastObservedTodayDateInt = todayInt
                    lastObservedTimeZoneId = snapshot.schoolTimeZoneId

                    if (todayOrTimeZoneChanged && projected.weekOffsetFromCurrent == 0) {
                        navigationSelection.update { it.copy(manualSelectedWeekday = null) }
                    }

                    val effectiveSelectedWeekday = if (todayOrTimeZoneChanged && projected.weekOffsetFromCurrent == 0) {
                        snapshot.todayWeekday
                    } else {
                        projected.manualSelectedWeekday ?: snapshot.todayWeekday
                    }

                    val nextStatus = when {
                        snapshot.activeSubjects.isEmpty() -> WeeklyScheduleLoadStatus.EmptyNoSubjects
                        snapshot.activeSessions.isEmpty() -> WeeklyScheduleLoadStatus.EmptyNoSessions
                        else -> WeeklyScheduleLoadStatus.Content
                    }

                    _uiState.update { current ->
                        val refreshedPendingDelete = current.pendingDeleteSession?.let { pending ->
                            snapshot.activeSessions.firstOrNull { it.sessionId == pending.sessionId }
                        }
                        current.copy(
                            status = nextStatus,
                            schoolTimeZoneId = snapshot.schoolTimeZoneId,
                            todayJalaliDate = snapshot.todayJalaliDate,
                            todayWeekday = snapshot.todayWeekday,
                            displayedWeekStartSaturday = projected.displayedWeekStartSaturday,
                            weekRangeLabel = projected.weekRangeLabel,
                            isViewingCurrentWeek = projected.weekOffsetFromCurrent == 0,
                            selectedWeekday = effectiveSelectedWeekday,
                            weekDays = projected.weekDays,
                            activeSubjects = snapshot.activeSubjects,
                            activeConflicts = snapshot.activeConflicts,
                            conflictingSessionIds = snapshot.conflictingSessionIds,
                            pendingDeleteSession = refreshedPendingDelete,
                            canRetryLoad = false
                        )
                    }
                }
        }
    }

    private fun startObservingTimetableImage() {
        imageObservationJob?.cancel()
        imageObservationJob = viewModelScope.launch {
            try {
                val initialState = withContext(ioDispatcher) {
                    manageTimetableImageUseCase.loadTimetableImageState()
                }
                _uiState.update { current ->
                    current.copy(
                        timetableImageState = initialState,
                        isTimetableImageLoading = false,
                        imageDecodeErrorFileKey = reconcileDecodeErrorKey(current.imageDecodeErrorFileKey, initialState)
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                _uiState.update { current ->
                    current.copy(
                        timetableImageState = TimetableImageState.StorageFailure(MSG_IMAGE_LOAD_FAILURE),
                        isTimetableImageLoading = false
                    )
                }
            }

            manageTimetableImageUseCase.observeTimetableImageState()
                .flowOn(ioDispatcher)
                .catch { cause ->
                    if (cause is CancellationException) currentCoroutineContext().ensureActive()
                    _uiState.update { current ->
                        current.copy(
                            timetableImageState = TimetableImageState.StorageFailure(MSG_IMAGE_LOAD_FAILURE),
                            isTimetableImageLoading = false
                        )
                    }
                }
                .collect { imageState ->
                    _uiState.update { current ->
                        current.copy(
                            timetableImageState = imageState,
                            isTimetableImageLoading = false,
                            imageDecodeErrorFileKey = reconcileDecodeErrorKey(current.imageDecodeErrorFileKey, imageState)
                        )
                    }
                }
        }
    }

    private fun reconcileDecodeErrorKey(
        currentKey: String?,
        newState: TimetableImageState
    ): String? {
        if (currentKey == null) return null
        val available = newState as? TimetableImageState.Available ?: return null
        val newKey = buildTimetableImageFileKey(available)
        return if (newKey == currentKey) currentKey else null
    }

    fun onRetryLoad() {
        _uiState.update { it.copy(errorMessage = null, successMessage = null) }
        startObservingSchedule()
        startObservingTimetableImage()
    }

    fun onViewModeSelected(mode: WeeklyScheduleViewMode) {
        if (_uiState.value.viewMode == mode) return
        _uiState.update { it.copy(viewMode = mode) }
    }

    fun onSelectWeekday(weekday: IranWeekday) {
        navigationSelection.update { it.copy(manualSelectedWeekday = weekday) }
        _uiState.update { it.copy(selectedWeekday = weekday) }
    }

    fun onPreviousWeek() {
        navigationSelection.update { current ->
            current.copy(weekOffsetFromCurrent = current.weekOffsetFromCurrent - 1)
        }
    }

    fun onNextWeek() {
        navigationSelection.update { current ->
            current.copy(weekOffsetFromCurrent = current.weekOffsetFromCurrent + 1)
        }
    }

    fun onJumpToCurrentWeek() {
        navigationSelection.update {
            NavigationSelection(weekOffsetFromCurrent = 0, manualSelectedWeekday = null)
        }
    }

    fun onStartCreateSession(
        prefillWeekday: IranWeekday? = null,
        prefillDate: JalaliDate? = null
    ) {
        val current = _uiState.value
        if (current.isSubmitting || current.activeSubjects.isEmpty()) return
        val targetWeekday = prefillWeekday ?: current.selectedWeekday
        val targetDate = prefillDate
            ?: current.weekDays.firstOrNull { it.weekday == targetWeekday }?.jalaliDate
            ?: current.todayJalaliDate
        val dateText = targetDate?.toSlashString().orEmpty()
        val weekdayLabel = targetDate?.let { manageWeeklyScheduleUseCase.weekdayOf(it).persianName }

        _uiState.update { state ->
            state.copy(
                editorMode = ClassSessionEditorMode.CREATE,
                editingSessionId = null,
                editorForm = ClassSessionEditorForm(
                    subjectId = state.activeSubjects.firstOrNull()?.id,
                    scheduleMode = ClassSessionFormMode.RECURRING_WEEKLY,
                    weekday = targetWeekday,
                    specificDateText = dateText,
                    startTimeText = WeeklyScheduleValidation.formatMinuteOfDayAscii(
                        WeeklyScheduleValidation.DEFAULT_START_MINUTE_OF_DAY
                    ),
                    endTimeText = WeeklyScheduleValidation.formatMinuteOfDayAscii(
                        WeeklyScheduleValidation.DEFAULT_END_MINUTE_OF_DAY
                    ),
                    locationText = ""
                ),
                editorErrors = ClassSessionFieldErrors(),
                editorSpecificDateWeekdayLabel = weekdayLabel,
                errorMessage = null,
                successMessage = null
            )
        }
    }

    fun onStartEditSession(session: WeeklyScheduleSessionItem) {
        val current = _uiState.value
        if (current.isSubmitting) return

        val (formMode, specificDateText, computedWeekdayLabel) = when (val mode = session.mode) {
            is ClassSessionScheduleMode.RecurringWeekly -> {
                val fallbackDate = current.weekDays.firstOrNull { it.weekday == mode.weekday }?.jalaliDate
                    ?: current.todayJalaliDate
                Triple(
                    ClassSessionFormMode.RECURRING_WEEKLY,
                    fallbackDate?.toSlashString().orEmpty(),
                    fallbackDate?.let { manageWeeklyScheduleUseCase.weekdayOf(it).persianName }
                )
            }

            is ClassSessionScheduleMode.SpecificDate -> Triple(
                ClassSessionFormMode.SPECIFIC_DATE,
                mode.jalaliDate.toSlashString(),
                mode.weekday.persianName
            )
        }

        _uiState.update { state ->
            state.copy(
                editorMode = ClassSessionEditorMode.EDIT,
                editingSessionId = session.sessionId,
                editorForm = ClassSessionEditorForm(
                    subjectId = session.subjectId,
                    scheduleMode = formMode,
                    weekday = session.weekday,
                    specificDateText = specificDateText,
                    startTimeText = WeeklyScheduleValidation.formatMinuteOfDayAscii(session.startMinuteOfDay),
                    endTimeText = WeeklyScheduleValidation.formatMinuteOfDayAscii(session.endMinuteOfDay),
                    locationText = session.locationOrRoom.orEmpty()
                ),
                editorErrors = ClassSessionFieldErrors(),
                editorSpecificDateWeekdayLabel = computedWeekdayLabel,
                errorMessage = null,
                successMessage = null
            )
        }
    }

    fun onCancelEditor() {
        if (_uiState.value.isSubmitting) return
        _uiState.update { state ->
            state.copy(
                editorMode = ClassSessionEditorMode.CLOSED,
                editingSessionId = null,
                editorForm = ClassSessionEditorForm(),
                editorErrors = ClassSessionFieldErrors(),
                editorSpecificDateWeekdayLabel = null
            )
        }
    }

    fun onEditorSubjectSelected(subjectId: Long) {
        _uiState.update { state ->
            state.copy(
                editorForm = state.editorForm.copy(subjectId = subjectId),
                editorErrors = state.editorErrors.copy(subjectError = null, conflictError = null)
            )
        }
    }

    fun onEditorModeChanged(mode: ClassSessionFormMode) {
        _uiState.update { state ->
            val currentDateText = state.editorForm.specificDateText.ifBlank {
                (state.selectedDay?.jalaliDate ?: state.todayJalaliDate)?.toSlashString().orEmpty()
            }
            val parsedDate = WeeklyScheduleValidation.parseJalaliDateText(
                rawText = currentDateText,
                calendarEngine = manageWeeklyScheduleUseCase.getCalendarEngine()
            )
            state.copy(
                editorForm = state.editorForm.copy(
                    scheduleMode = mode,
                    specificDateText = currentDateText
                ),
                editorSpecificDateWeekdayLabel = parsedDate?.let {
                    manageWeeklyScheduleUseCase.weekdayOf(it).persianName
                },
                editorErrors = state.editorErrors.copy(dateError = null, conflictError = null)
            )
        }
    }

    fun onEditorWeekdaySelected(weekday: IranWeekday) {
        _uiState.update { state ->
            state.copy(
                editorForm = state.editorForm.copy(weekday = weekday),
                editorErrors = state.editorErrors.copy(conflictError = null)
            )
        }
    }

    fun onEditorSpecificDateChanged(value: String) {
        val parsed = WeeklyScheduleValidation.parseJalaliDateText(
            rawText = value,
            calendarEngine = manageWeeklyScheduleUseCase.getCalendarEngine()
        )
        _uiState.update { state ->
            state.copy(
                editorForm = state.editorForm.copy(specificDateText = value),
                editorSpecificDateWeekdayLabel = parsed?.let {
                    manageWeeklyScheduleUseCase.weekdayOf(it).persianName
                },
                editorErrors = state.editorErrors.copy(dateError = null, conflictError = null)
            )
        }
    }

    fun onEditorStartTimeChanged(value: String) {
        _uiState.update { state ->
            state.copy(
                editorForm = state.editorForm.copy(startTimeText = value),
                editorErrors = state.editorErrors.copy(
                    startTimeError = null,
                    timeRangeError = null,
                    conflictError = null
                )
            )
        }
    }

    fun onEditorEndTimeChanged(value: String) {
        _uiState.update { state ->
            state.copy(
                editorForm = state.editorForm.copy(endTimeText = value),
                editorErrors = state.editorErrors.copy(
                    endTimeError = null,
                    timeRangeError = null,
                    conflictError = null
                )
            )
        }
    }

    fun onStepStartTime(deltaMinutes: Int) {
        _uiState.update { state ->
            val currentMinute = WeeklyScheduleValidation.parseTimeToMinuteOfDay(
                state.editorForm.startTimeText,
                allowEndOfDay2400 = false
            ) ?: WeeklyScheduleValidation.DEFAULT_START_MINUTE_OF_DAY
            val stepped = WeeklyScheduleValidation.stepMinuteOfDay(
                currentMinute = currentMinute,
                deltaMinutes = deltaMinutes,
                allowEndOfDay2400 = false
            )
            state.copy(
                editorForm = state.editorForm.copy(
                    startTimeText = WeeklyScheduleValidation.formatMinuteOfDayAscii(stepped)
                ),
                editorErrors = state.editorErrors.copy(
                    startTimeError = null,
                    timeRangeError = null,
                    conflictError = null
                )
            )
        }
    }

    fun onStepEndTime(deltaMinutes: Int) {
        _uiState.update { state ->
            val currentMinute = WeeklyScheduleValidation.parseTimeToMinuteOfDay(
                state.editorForm.endTimeText,
                allowEndOfDay2400 = true
            ) ?: WeeklyScheduleValidation.DEFAULT_END_MINUTE_OF_DAY
            val stepped = WeeklyScheduleValidation.stepMinuteOfDay(
                currentMinute = currentMinute,
                deltaMinutes = deltaMinutes,
                allowEndOfDay2400 = true
            )
            state.copy(
                editorForm = state.editorForm.copy(
                    endTimeText = WeeklyScheduleValidation.formatMinuteOfDayAscii(stepped)
                ),
                editorErrors = state.editorErrors.copy(
                    endTimeError = null,
                    timeRangeError = null,
                    conflictError = null
                )
            )
        }
    }

    fun onEditorLocationChanged(value: String) {
        _uiState.update { state ->
            state.copy(
                editorForm = state.editorForm.copy(locationText = value),
                editorErrors = state.editorErrors.copy(locationError = null)
            )
        }
    }

    fun onSaveSession() {
        val currentState = _uiState.value
        if (!currentState.isEditorOpen || currentState.isSubmitting) return
        if (!sessionMutationInFlight.compareAndSet(false, true)) return

        val validationResult = WeeklyScheduleValidation.validateForm(
            form = currentState.editorForm,
            activeSubjects = currentState.activeSubjects,
            calendarEngine = manageWeeklyScheduleUseCase.getCalendarEngine()
        )
        if (validationResult is ClassSessionFormValidationResult.Invalid) {
            sessionMutationInFlight.set(false)
            _uiState.update { state ->
                state.copy(
                    editorErrors = validationResult.errors,
                    successMessage = null
                )
            }
            return
        }

        val validated = (validationResult as ClassSessionFormValidationResult.Valid).validated
        val editorMode = currentState.editorMode
        val editingId = currentState.editingSessionId

        _uiState.update { state ->
            state.copy(
                isSubmitting = true,
                editorErrors = ClassSessionFieldErrors(),
                errorMessage = null,
                successMessage = null
            )
        }

        viewModelScope.launch {
            try {
                val result = withContext(ioDispatcher) {
                    when (editorMode) {
                        ClassSessionEditorMode.CREATE -> manageWeeklyScheduleUseCase.createClassSession(
                            subjectId = validated.subjectId,
                            mode = validated.mode,
                            startMinuteOfDay = validated.startMinuteOfDay,
                            endMinuteOfDay = validated.endMinuteOfDay,
                            locationOrRoom = validated.locationOrRoom
                        )

                        ClassSessionEditorMode.EDIT -> manageWeeklyScheduleUseCase.updateClassSession(
                            sessionId = editingId ?: 0L,
                            subjectId = validated.subjectId,
                            mode = validated.mode,
                            startMinuteOfDay = validated.startMinuteOfDay,
                            endMinuteOfDay = validated.endMinuteOfDay,
                            locationOrRoom = validated.locationOrRoom
                        )

                        ClassSessionEditorMode.CLOSED -> WeeklyScheduleMutationResult.NotFound(
                            ManageWeeklyScheduleUseCase.MSG_SESSION_NOT_FOUND
                        )
                    }
                }

                when (result) {
                    is WeeklyScheduleMutationResult.Success -> {
                        val savedWeekday = validated.mode.weekday
                        navigationSelection.update { it.copy(manualSelectedWeekday = savedWeekday) }
                        val message = if (editorMode == ClassSessionEditorMode.CREATE) {
                            MSG_SESSION_CREATED
                        } else {
                            MSG_SESSION_UPDATED
                        }
                        _uiState.update { state ->
                            state.copy(
                                editorMode = ClassSessionEditorMode.CLOSED,
                                editingSessionId = null,
                                editorForm = ClassSessionEditorForm(),
                                editorErrors = ClassSessionFieldErrors(),
                                editorSpecificDateWeekdayLabel = null,
                                selectedWeekday = savedWeekday,
                                isSubmitting = false,
                                errorMessage = null,
                                successMessage = message
                            )
                        }
                    }

                    is WeeklyScheduleMutationResult.Conflict -> {
                        val conflictText = WeeklyScheduleValidation.formatConflictMessage(result.detail)
                        _uiState.update { state ->
                            state.copy(
                                isSubmitting = false,
                                editorErrors = state.editorErrors.copy(conflictError = conflictText),
                                errorMessage = conflictText,
                                successMessage = null
                            )
                        }
                    }

                    is WeeklyScheduleMutationResult.ValidationError -> {
                        _uiState.update { state ->
                            state.copy(
                                isSubmitting = false,
                                errorMessage = result.message,
                                successMessage = null
                            )
                        }
                    }

                    is WeeklyScheduleMutationResult.NotFound -> {
                        _uiState.update { state ->
                            state.copy(
                                isSubmitting = false,
                                errorMessage = result.message,
                                successMessage = null
                            )
                        }
                    }

                    is WeeklyScheduleMutationResult.Failure -> {
                        _uiState.update { state ->
                            state.copy(
                                isSubmitting = false,
                                errorMessage = result.message,
                                successMessage = null
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) currentCoroutineContext().ensureActive()
                _uiState.update { state ->
                    state.copy(
                        isSubmitting = false,
                        errorMessage = ManageWeeklyScheduleUseCase.MSG_STORAGE_FAILURE,
                        successMessage = null
                    )
                }
            } finally {
                sessionMutationInFlight.set(false)
            }
        }
    }

    fun onRequestDeleteSession(session: WeeklyScheduleSessionItem) {
        if (_uiState.value.isSubmitting) return
        _uiState.update { state ->
            state.copy(
                pendingDeleteSession = session,
                errorMessage = null,
                successMessage = null
            )
        }
    }

    fun onCancelDeleteSession() {
        if (_uiState.value.isSubmitting) return
        _uiState.update { it.copy(pendingDeleteSession = null) }
    }

    fun onConfirmDeleteSession() {
        val target = _uiState.value.pendingDeleteSession ?: return
        if (_uiState.value.isSubmitting) return
        if (!sessionMutationInFlight.compareAndSet(false, true)) return

        _uiState.update { it.copy(isSubmitting = true, errorMessage = null, successMessage = null) }

        viewModelScope.launch {
            try {
                val result = withContext(ioDispatcher) {
                    manageWeeklyScheduleUseCase.deleteClassSession(target.sessionId)
                }
                when (result) {
                    WeeklyScheduleDeleteResult.Deleted -> {
                        _uiState.update { state ->
                            state.copy(
                                pendingDeleteSession = null,
                                isSubmitting = false,
                                errorMessage = null,
                                successMessage = MSG_SESSION_DELETED
                            )
                        }
                    }

                    is WeeklyScheduleDeleteResult.NotFound -> {
                        _uiState.update { state ->
                            state.copy(
                                pendingDeleteSession = null,
                                isSubmitting = false,
                                errorMessage = result.message,
                                successMessage = null
                            )
                        }
                    }

                    is WeeklyScheduleDeleteResult.Failure -> {
                        _uiState.update { state ->
                            state.copy(
                                pendingDeleteSession = null,
                                isSubmitting = false,
                                errorMessage = result.message,
                                successMessage = null
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) currentCoroutineContext().ensureActive()
                _uiState.update { state ->
                    state.copy(
                        pendingDeleteSession = null,
                        isSubmitting = false,
                        errorMessage = ManageWeeklyScheduleUseCase.MSG_STORAGE_FAILURE,
                        successMessage = null
                    )
                }
            } finally {
                sessionMutationInFlight.set(false)
            }
        }
    }

    fun onTimetableImagePicked(uriString: String?) {
        if (uriString.isNullOrBlank() || _uiState.value.isImageMutating) return
        _uiState.update { state ->
            state.copy(
                pendingImagePreviewUriString = uriString,
                errorMessage = null,
                successMessage = null
            )
        }
    }

    fun onCancelPendingImagePreview() {
        if (_uiState.value.isImageMutating) return
        _uiState.update { it.copy(pendingImagePreviewUriString = null) }
    }

    fun onConfirmSaveTimetableImage(source: TimetableImageSource) {
        if (_uiState.value.isImageMutating) return
        if (!imageMutationInFlight.compareAndSet(false, true)) return

        _uiState.update { state ->
            state.copy(
                isImageMutating = true,
                errorMessage = null,
                successMessage = null
            )
        }

        viewModelScope.launch {
            try {
                val result = withContext(ioDispatcher) {
                    manageTimetableImageUseCase.saveTimetableImage(source)
                }
                when (result) {
                    is TimetableImageSaveResult.Success -> {
                        val available = TimetableImageState.Available(
                            file = result.file,
                            metadata = result.metadata
                        )
                        _uiState.update { state ->
                            state.copy(
                                timetableImageState = available,
                                isTimetableImageLoading = false,
                                pendingImagePreviewUriString = null,
                                imageDecodeErrorFileKey = null,
                                isImageMutating = false,
                                errorMessage = null,
                                successMessage = MSG_IMAGE_SAVED
                            )
                        }
                    }

                    is TimetableImageSaveResult.Failure -> {
                        val message = WeeklyScheduleValidation.formatTimetableImageSaveError(result)
                        _uiState.update { state ->
                            state.copy(
                                pendingImagePreviewUriString = null,
                                isImageMutating = false,
                                errorMessage = message,
                                successMessage = null
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) currentCoroutineContext().ensureActive()
                _uiState.update { state ->
                    state.copy(
                        pendingImagePreviewUriString = null,
                        isImageMutating = false,
                        errorMessage = MSG_IMAGE_SAVE_FAILURE,
                        successMessage = null
                    )
                }
            } finally {
                imageMutationInFlight.set(false)
            }
        }
    }

    fun onRequestRemoveTimetableImage() {
        if (_uiState.value.isImageMutating) return
        _uiState.update { it.copy(pendingRemoveImageConfirmation = true) }
    }

    fun onCancelRemoveTimetableImage() {
        if (_uiState.value.isImageMutating) return
        _uiState.update { it.copy(pendingRemoveImageConfirmation = false) }
    }

    fun onConfirmRemoveTimetableImage() {
        if (_uiState.value.isImageMutating) return
        if (!imageMutationInFlight.compareAndSet(false, true)) return

        _uiState.update { state ->
            state.copy(
                isImageMutating = true,
                errorMessage = null,
                successMessage = null
            )
        }

        viewModelScope.launch {
            try {
                val result = withContext(ioDispatcher) {
                    manageTimetableImageUseCase.removeTimetableImage()
                }
                when (result) {
                    is TimetableImageRemoveResult.Removed,
                    TimetableImageRemoveResult.AlreadyEmpty -> {
                        _uiState.update { state ->
                            state.copy(
                                timetableImageState = TimetableImageState.NoImage,
                                pendingRemoveImageConfirmation = false,
                                imageDecodeErrorFileKey = null,
                                isImageMutating = false,
                                errorMessage = null,
                                successMessage = MSG_IMAGE_REMOVED
                            )
                        }
                    }

                    is TimetableImageRemoveResult.Failure -> {
                        _uiState.update { state ->
                            state.copy(
                                pendingRemoveImageConfirmation = false,
                                isImageMutating = false,
                                errorMessage = MSG_IMAGE_REMOVE_FAILURE,
                                successMessage = null
                            )
                        }
                    }
                }
            } catch (t: Throwable) {
                if (t is CancellationException) currentCoroutineContext().ensureActive()
                _uiState.update { state ->
                    state.copy(
                        pendingRemoveImageConfirmation = false,
                        isImageMutating = false,
                        errorMessage = MSG_IMAGE_REMOVE_FAILURE,
                        successMessage = null
                    )
                }
            } finally {
                imageMutationInFlight.set(false)
            }
        }
    }

    /**
     * Records a UI-side image decode/render error (e.g. Coil `onError`) for [fileKey] without
     * automatically deleting the persisted file, fulfilling Argon's `P3E2-INFO-01` requirement.
     */
    fun onTimetableImageDecodeError(fileKey: String) {
        _uiState.update { state ->
            if (state.imageDecodeErrorFileKey == fileKey) {
                state
            } else {
                state.copy(imageDecodeErrorFileKey = fileKey)
            }
        }
    }

    fun onTimetableImageDecodeSuccess(fileKey: String) {
        _uiState.update { state ->
            if (state.imageDecodeErrorFileKey == fileKey) {
                state.copy(imageDecodeErrorFileKey = null)
            } else {
                state
            }
        }
    }

    fun onDismissFeedback() {
        _uiState.update { state ->
            if (state.canRetryLoad) {
                state
            } else {
                state.copy(errorMessage = null, successMessage = null)
            }
        }
    }

    class Factory(
        private val manageWeeklyScheduleUseCase: ManageWeeklyScheduleUseCase,
        private val manageTimetableImageUseCase: ManageTimetableImageUseCase,
        private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(WeeklyScheduleViewModel::class.java)) {
                "Unknown ViewModel class: ${modelClass.name}"
            }
            return WeeklyScheduleViewModel(
                manageWeeklyScheduleUseCase = manageWeeklyScheduleUseCase,
                manageTimetableImageUseCase = manageTimetableImageUseCase,
                ioDispatcher = ioDispatcher
            ) as T
        }
    }

    companion object {
        const val MSG_SESSION_CREATED: String = "کلاس جدید با موفقیت ثبت شد."
        const val MSG_SESSION_UPDATED: String = "تغییرات کلاس با موفقیت ذخیره شد."
        const val MSG_SESSION_DELETED: String = "جلسه کلاس با موفقیت حذف شد."
        const val MSG_IMAGE_SAVED: String = "عکس برنامه هفتگی با موفقیت ذخیره شد."
        const val MSG_IMAGE_REMOVED: String = "عکس برنامه هفتگی حذف شد."
        const val MSG_IMAGE_LOAD_FAILURE: String =
            "خواندن وضعیت عکس برنامه هفتگی با خطا مواجه شد."
        const val MSG_IMAGE_SAVE_FAILURE: String =
            "ذخیره‌سازی عکس برنامه هفتگی با خطا مواجه شد. لطفاً دوباره تلاش کنید."
        const val MSG_IMAGE_REMOVE_FAILURE: String =
            "حذف عکس برنامه هفتگی با خطا مواجه شد. لطفاً دوباره تلاش کنید."

        fun buildTimetableImageFileKey(state: TimetableImageState.Available): String =
            "${state.metadata.fileName}:${state.metadata.sha256Hex}:${state.metadata.updatedAtUtcMillis}"
    }
}
