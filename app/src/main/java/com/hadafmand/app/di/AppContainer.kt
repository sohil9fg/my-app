package com.hadafmand.app.di

import android.content.Context
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.holidays.HolidayPackLoadState
import com.hadafmand.app.core.holidays.OfficialHolidayPackManager
import com.hadafmand.app.core.preferences.StudyPreferencesRepository
import com.hadafmand.app.core.preferences.ThemePreferencesRepository
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.AttachmentRepository
import com.hadafmand.app.data.repository.MetadataRepository
import com.hadafmand.app.data.repository.ReminderRepository
import com.hadafmand.app.data.repository.StudyPlanRepository
import com.hadafmand.app.domain.onboarding.CompleteOnboardingUseCase
import com.hadafmand.app.domain.profile.UpdateStudentProfileUseCase
import com.hadafmand.app.domain.subject.ManageSubjectsUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

/**
 * Lightweight, offline-only application dependency container using constructor injection.
 *
 * Phase 2 Sub-phase A initialized the container foundation and preferences storage.
 * Phase 2 Sub-phase B adds the standalone Jalali calendar engine and school clock.
 * Phase 2 Sub-phase D wires the offline versioned official holiday pack manager and
 * non-blocking background initialization with controlled single-flight retry on [Dispatchers.IO].
 * Phase 2 Sub-phase E wires the singleton Room database (`hadafmand.db`) and the 5 local
 * repositories lazily so no heavy database I/O occurs on the main thread during Cold Start.
 */
class AppContainer(
    context: Context,
    private val applicationScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    holidayPackManagerFactory: ((Context, JalaliCalendarEngine) -> OfficialHolidayPackManager)? = null,
    databaseFactory: ((Context) -> HadafmandDatabase)? = null
) {

    val applicationContext: Context = context.applicationContext

    val themePreferencesRepository: ThemePreferencesRepository by lazy {
        ThemePreferencesRepository(applicationContext)
    }

    val studyPreferencesRepository: StudyPreferencesRepository by lazy {
        StudyPreferencesRepository(applicationContext)
    }

    val jalaliCalendarEngine: JalaliCalendarEngine by lazy {
        JalaliCalendarEngine()
    }

    val schoolClock: SchoolClock by lazy {
        SchoolClock(calendarEngine = jalaliCalendarEngine)
    }

    val officialHolidayPackManager: OfficialHolidayPackManager by lazy {
        holidayPackManagerFactory?.invoke(applicationContext, jalaliCalendarEngine)
            ?: OfficialHolidayPackManager(
                context = applicationContext,
                calendarEngine = jalaliCalendarEngine
            )
    }

    val hadafmandDatabase: HadafmandDatabase by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        databaseFactory?.invoke(applicationContext)
            ?: HadafmandDatabase.create(
                context = applicationContext,
                nowUtcMillisProvider = { schoolClock.currentEpochUtcMillis() }
            )
    }

    val metadataRepository: MetadataRepository by lazy {
        MetadataRepository(
            database = hadafmandDatabase,
            systemMetadataDao = hadafmandDatabase.systemMetadataDao(),
            studentProfileDao = hadafmandDatabase.studentProfileDao(),
            schoolClock = schoolClock
        )
    }

    val academicRepository: AcademicRepository by lazy {
        AcademicRepository(
            database = hadafmandDatabase,
            subjectDao = hadafmandDatabase.subjectDao(),
            classSessionDao = hadafmandDatabase.classSessionDao(),
            assignmentDao = hadafmandDatabase.assignmentDao(),
            examDao = hadafmandDatabase.examDao(),
            studySessionDao = hadafmandDatabase.studySessionDao(),
            calendarEngine = jalaliCalendarEngine,
            schoolClock = schoolClock
        )
    }

    val studyPlanRepository: StudyPlanRepository by lazy {
        StudyPlanRepository(
            database = hadafmandDatabase,
            studyPlanDao = hadafmandDatabase.studyPlanDao(),
            studySessionDao = hadafmandDatabase.studySessionDao(),
            calendarEngine = jalaliCalendarEngine,
            schoolClock = schoolClock
        )
    }

    val reminderRepository: ReminderRepository by lazy {
        ReminderRepository(
            database = hadafmandDatabase,
            reminderDao = hadafmandDatabase.reminderDao(),
            calendarEngine = jalaliCalendarEngine,
            schoolClock = schoolClock
        )
    }

    val attachmentRepository: AttachmentRepository by lazy {
        AttachmentRepository(
            database = hadafmandDatabase,
            attachmentDao = hadafmandDatabase.attachmentDao(),
            systemMetadataDao = hadafmandDatabase.systemMetadataDao(),
            schoolClock = schoolClock
        )
    }

    private val profilePersistenceMutex = Mutex()

    val completeOnboardingUseCase: CompleteOnboardingUseCase by lazy {
        CompleteOnboardingUseCase(
            metadataRepository = metadataRepository,
            studyPreferencesRepository = studyPreferencesRepository,
            schoolClock = schoolClock,
            onboardingMutex = profilePersistenceMutex
        )
    }

    val updateStudentProfileUseCase: UpdateStudentProfileUseCase by lazy {
        UpdateStudentProfileUseCase(
            metadataRepository = metadataRepository,
            studyPreferencesRepository = studyPreferencesRepository,
            schoolClock = schoolClock,
            profileSyncMutex = profilePersistenceMutex
        )
    }

    val manageSubjectsUseCase: ManageSubjectsUseCase by lazy {
        ManageSubjectsUseCase(
            academicRepository = academicRepository
        )
    }

    private val holidayPackInitLock = Any()

    @Volatile
    var holidayPackInitJob: Job? = null
        private set

    /**
     * Triggers controlled, non-blocking startup loading (or retry after [HolidayPackLoadState.Error]
     * or [HolidayPackLoadState.RecoveryPending]) of the active official holiday pack on
     * [applicationScope] without blocking the main thread during Cold Start.
     *
     * Concurrency & retry guarantees:
     * - If an initialization/retry job is currently active, returns the exact in-flight [Job]
     *   so concurrent callers never trigger duplicate parallel recovery runs.
     * - If [OfficialHolidayPackManager.loadStateFlow] is already [HolidayPackLoadState.Ready],
     *   short-circuits without launching a redundant load.
     * - If the previous attempt ended in [HolidayPackLoadState.Error] or
     *   [HolidayPackLoadState.RecoveryPending], launches a single controlled retry job.
     */
    fun initializeOfficialHolidayPackAsync(): Job {
        return synchronized(holidayPackInitLock) {
            val currentJob = holidayPackInitJob
            if (currentJob != null && currentJob.isActive) {
                return@synchronized currentJob
            }
            val currentState = officialHolidayPackManager.loadStateFlow.value
            if (currentState is HolidayPackLoadState.Ready) {
                return@synchronized currentJob ?: CompletableDeferred(Unit).also {
                    holidayPackInitJob = it
                }
            }
            applicationScope.launch {
                runCatching {
                    officialHolidayPackManager.loadActivePack()
                }
            }.also { created ->
                holidayPackInitJob = created
            }
        }
    }

    private val schoolTimeZoneInitLock = Any()

    @Volatile
    var schoolTimeZoneInitJob: Job? = null
        private set

    /**
     * Triggers controlled, non-blocking startup hydration of [SchoolClock] from the persisted
     * authoritative `system_metadata.schoolTimeZoneId` on [applicationScope] (IO) without
     * blocking the main thread during Cold Start.
     */
    fun initializeSchoolTimeZoneAsync(): Job {
        return synchronized(schoolTimeZoneInitLock) {
            val currentJob = schoolTimeZoneInitJob
            if (currentJob != null && currentJob.isActive) {
                return@synchronized currentJob
            }
            applicationScope.launch {
                runCatching {
                    metadataRepository.restorePersistedSchoolTimeZone()
                }
            }.also { created ->
                schoolTimeZoneInitJob = created
            }
        }
    }

    private val profileSyncRecoveryLock = Any()

    @Volatile
    var profileSyncRecoveryJob: Job? = null
        private set

    /**
     * Triggers controlled, non-blocking startup reconciliation of any unfinished Room+DataStore
     * pending profile mutation journal on [applicationScope] (IO) without blocking Cold Start.
     */
    fun initializeProfileSyncRecoveryAsync(): Job {
        return synchronized(profileSyncRecoveryLock) {
            val currentJob = profileSyncRecoveryJob
            if (currentJob != null && currentJob.isActive) {
                return@synchronized currentJob
            }
            applicationScope.launch {
                try {
                    updateStudentProfileUseCase.reconcilePendingMutation()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    // Non-fatal in Application.onCreate; ProfileViewModel explicitly surfaces
                    // startup reconciliation errors and provides a Retry action (P3C-LOW-02).
                }
            }.also { created ->
                profileSyncRecoveryJob = created
            }
        }
    }

    /**
     * Explicitly requests a controlled retry when holiday pack loading is in
     * [HolidayPackLoadState.Error] or [HolidayPackLoadState.RecoveryPending].
     * Coalesces concurrent retries under the same lock as [initializeOfficialHolidayPackAsync].
     */
    fun retryOfficialHolidayPackLoadAsync(): Job = initializeOfficialHolidayPackAsync()
}
