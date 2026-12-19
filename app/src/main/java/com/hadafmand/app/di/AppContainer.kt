package com.hadafmand.app.di

import android.content.Context
import com.hadafmand.app.core.backup.BackupArchiveManager
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.holidays.CalendarOverlayStore
import com.hadafmand.app.core.holidays.HolidayPackLoadState
import com.hadafmand.app.core.holidays.MonthlyCalendarCheckManager
import com.hadafmand.app.core.holidays.OfficialHolidayPackManager
import com.hadafmand.app.core.prayer.IslamicPrayerTimesRepository
import com.hadafmand.app.core.localai.files.LocalFileProcessor
import com.hadafmand.app.core.localai.imagegeneration.EncryptedGeneratedImageStore
import com.hadafmand.app.core.localai.imagegeneration.NoInstalledImageGenerationModelProvider
import com.hadafmand.app.core.localai.imagegeneration.OfflineImageGenerationCoordinator
import com.hadafmand.app.core.localai.model.AndroidDownloadNetworkPolicy
import com.hadafmand.app.core.localai.model.ModelDownloader
import com.hadafmand.app.core.localai.model.ModelInstaller
import com.hadafmand.app.core.localai.model.ModelManager
import com.hadafmand.app.core.localai.model.ModelSelector
import com.hadafmand.app.core.localai.model.ModelStorageManager
import com.hadafmand.app.core.localai.model.ModelValidator
import com.hadafmand.app.core.localai.preferences.LocalAiPreferencesRepository
import com.hadafmand.app.core.localai.profiler.AndroidDeviceTelemetryProvider
import com.hadafmand.app.core.localai.profiler.DeviceCapabilityProfiler
import com.hadafmand.app.core.localai.runtime.LiteRtLmRuntimeAdapter
import com.hadafmand.app.core.localai.runtime.LocalModelRuntime
import com.hadafmand.app.core.localai.runtime.ModelLifecycleManager
import com.hadafmand.app.core.localai.security.AndroidKeystoreCryptoProvider
import com.hadafmand.app.core.localai.security.CryptoMigrationResult
import com.hadafmand.app.core.localai.security.LocalAiCryptoProvider
import com.hadafmand.app.core.localai.storage.ConversationMemoryStore
import com.hadafmand.app.core.localai.storage.ConversationRepository
import com.hadafmand.app.core.localai.storage.LocalAiAttachmentVault
import com.hadafmand.app.core.localai.vision.VisionProcessor
import com.hadafmand.app.core.preferences.StudyPreferencesRepository
import com.hadafmand.app.core.preferences.ThemePreferencesRepository
import com.hadafmand.app.core.storage.AttachmentStorageManager
import com.hadafmand.app.core.storage.OperationAuditStore
import com.hadafmand.app.core.storage.ResearchStore
import com.hadafmand.app.core.storage.TimetableImageStore
import com.hadafmand.app.core.work.ReminderScheduler
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.AttachmentRepository
import com.hadafmand.app.data.repository.MetadataRepository
import com.hadafmand.app.data.repository.ReminderRepository
import com.hadafmand.app.data.repository.StudyPlanRepository
import com.hadafmand.app.domain.analytics.StudyAnalyticsEngine
import com.hadafmand.app.domain.assignments.ManageAssignmentsAndExamsUseCase
import com.hadafmand.app.domain.assistant.LocalAssistantUseCase
import com.hadafmand.app.domain.localai.AuthorizedToolBridge
import com.hadafmand.app.domain.localai.LocalAIOrchestrator
import com.hadafmand.app.domain.localai.PromptContextBuilder
import com.hadafmand.app.domain.calendar.ManageCalendarUseCase
import com.hadafmand.app.domain.onboarding.CompleteOnboardingUseCase
import com.hadafmand.app.domain.planner.ManageStudyPlanUseCase
import com.hadafmand.app.domain.profile.UpdateStudentProfileUseCase
import com.hadafmand.app.domain.research.ManageResearchUseCase
import com.hadafmand.app.domain.schedule.ManageTimetableImageUseCase
import com.hadafmand.app.domain.schedule.ManageWeeklyScheduleUseCase
import com.hadafmand.app.domain.subject.ManageSubjectsUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.io.File

/**
 * Lightweight, offline-only application dependency container using constructor injection.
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

    val calendarOverlayStore: CalendarOverlayStore by lazy {
        CalendarOverlayStore(
            context = applicationContext,
            calendarEngine = jalaliCalendarEngine,
            nowUtcMillisProvider = { schoolClock.currentEpochUtcMillis() }
        )
    }

    val prayerTimesRepository: IslamicPrayerTimesRepository by lazy {
        IslamicPrayerTimesRepository(
            context = applicationContext,
            calendarEngine = jalaliCalendarEngine
        )
    }

    val monthlyCalendarCheckManager: MonthlyCalendarCheckManager by lazy {
        MonthlyCalendarCheckManager(
            context = applicationContext,
            holidayPackManager = officialHolidayPackManager,
            nowUtcMillisProvider = { schoolClock.currentEpochUtcMillis() }
        )
    }

    val operationAuditStore: OperationAuditStore by lazy {
        OperationAuditStore(
            storageDir = File(applicationContext.filesDir, OperationAuditStore.DEFAULT_SUBDIR),
            nowUtcMillisProvider = { schoolClock.currentEpochUtcMillis() }
        )
    }

    val researchStore: ResearchStore by lazy {
        ResearchStore(
            storageDir = File(applicationContext.filesDir, ResearchStore.DEFAULT_SUBDIR),
            nowUtcMillisProvider = { schoolClock.currentEpochUtcMillis() }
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

    val attachmentStorageManager: AttachmentStorageManager by lazy {
        AttachmentStorageManager(
            context = applicationContext,
            metadataRepository = metadataRepository,
            attachmentRepository = attachmentRepository,
            nowUtcMillisProvider = { schoolClock.currentEpochUtcMillis() }
        )
    }

    val reminderScheduler: ReminderScheduler by lazy {
        ReminderScheduler(
            context = applicationContext,
            reminderRepository = reminderRepository,
            academicRepository = academicRepository,
            studyPlanRepository = studyPlanRepository,
            schoolClock = schoolClock
        )
    }

    val backupArchiveManager: BackupArchiveManager by lazy {
        BackupArchiveManager(
            context = applicationContext,
            database = hadafmandDatabase,
            metadataRepository = metadataRepository,
            attachmentStorageManager = attachmentStorageManager,
            calendarOverlayStore = calendarOverlayStore,
            operationAuditStore = operationAuditStore,
            researchStore = researchStore,
            studyPreferencesRepository = studyPreferencesRepository,
            themePreferencesRepository = themePreferencesRepository,
            nowUtcMillisProvider = { schoolClock.currentEpochUtcMillis() },
            timetableImageStore = timetableImageStore,
            officialHolidayPackManager = officialHolidayPackManager,
            monthlyCalendarCheckManager = monthlyCalendarCheckManager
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

    val timetableImageStore: TimetableImageStore by lazy {
        TimetableImageStore(
            context = applicationContext,
            nowUtcMillisProvider = { schoolClock.currentEpochUtcMillis() }
        )
    }

    val manageTimetableImageUseCase: ManageTimetableImageUseCase by lazy {
        ManageTimetableImageUseCase(
            storage = timetableImageStore
        )
    }

    val manageWeeklyScheduleUseCase: ManageWeeklyScheduleUseCase by lazy {
        ManageWeeklyScheduleUseCase(
            academicRepository = academicRepository,
            metadataRepository = metadataRepository,
            schoolClock = schoolClock,
            calendarEngine = jalaliCalendarEngine
        )
    }

    val manageAssignmentsAndExamsUseCase: ManageAssignmentsAndExamsUseCase by lazy {
        ManageAssignmentsAndExamsUseCase(
            academicRepository = academicRepository,
            attachmentRepository = attachmentRepository,
            reminderRepository = reminderRepository,
            calendarEngine = jalaliCalendarEngine,
            schoolClock = schoolClock,
            auditStore = operationAuditStore,
            onOwnerRemindersCancelled = { assignmentId, examId ->
                runCatching {
                    reminderScheduler.cancelRemindersForOwner(
                        assignmentId = assignmentId,
                        examId = examId
                    )
                }
            }
        )
    }

    val manageCalendarUseCase: ManageCalendarUseCase by lazy {
        ManageCalendarUseCase(
            calendarEngine = jalaliCalendarEngine,
            schoolClock = schoolClock,
            holidayPackManager = officialHolidayPackManager,
            overlayStore = calendarOverlayStore,
            academicRepository = academicRepository,
            studyPlanRepository = studyPlanRepository
        )
    }

    val manageStudyPlanUseCase: ManageStudyPlanUseCase by lazy {
        ManageStudyPlanUseCase(
            studyPlanRepository = studyPlanRepository,
            academicRepository = academicRepository,
            metadataRepository = metadataRepository,
            studyPreferencesRepository = studyPreferencesRepository,
            holidayPackManager = officialHolidayPackManager,
            overlayStore = calendarOverlayStore,
            calendarEngine = jalaliCalendarEngine,
            schoolClock = schoolClock,
            auditStore = operationAuditStore,
            onPlanItemCompleted = { planItemId ->
                runCatching {
                    reminderScheduler.cancelRemindersForOwner(planItemId = planItemId)
                }
            }
        )
    }

    val studyAnalyticsEngine: StudyAnalyticsEngine by lazy {
        StudyAnalyticsEngine(
            academicRepository = academicRepository,
            studyPlanRepository = studyPlanRepository,
            metadataRepository = metadataRepository,
            calendarEngine = jalaliCalendarEngine,
            schoolClock = schoolClock
        )
    }

    val localAssistantUseCase: LocalAssistantUseCase by lazy {
        LocalAssistantUseCase(
            academicRepository = academicRepository,
            assignmentsUseCase = manageAssignmentsAndExamsUseCase,
            calendarUseCase = manageCalendarUseCase,
            studyPlanUseCase = manageStudyPlanUseCase,
            analyticsEngine = studyAnalyticsEngine,
            auditStore = operationAuditStore,
            calendarEngine = jalaliCalendarEngine,
            schoolClock = schoolClock
        )
    }

    val manageResearchUseCase: ManageResearchUseCase by lazy {
        ManageResearchUseCase(
            researchStore = researchStore,
            schoolClock = schoolClock
        )
    }

    // --- Hadafmand Local AI (100% lazy, zero startup model load, zero Room Schema v1 mutation) ---
    @Volatile
    private var localModelRuntimeInitialized = false

    val localAiCryptoProvider: LocalAiCryptoProvider by lazy {
        AndroidKeystoreCryptoProvider(applicationContext)
    }

    val localAiPreferencesRepository: LocalAiPreferencesRepository by lazy {
        LocalAiPreferencesRepository(applicationContext)
    }

    val deviceCapabilityProfiler: DeviceCapabilityProfiler by lazy {
        DeviceCapabilityProfiler(
            telemetryProvider = AndroidDeviceTelemetryProvider(applicationContext)
        )
    }

    val modelStorageManager: ModelStorageManager by lazy {
        ModelStorageManager(
            context = applicationContext,
            cryptoProvider = localAiCryptoProvider
        )
    }

    val modelValidator: ModelValidator by lazy {
        ModelValidator()
    }

    val modelDownloader: ModelDownloader by lazy {
        ModelDownloader(
            storageManager = modelStorageManager,
            networkPolicy = AndroidDownloadNetworkPolicy(applicationContext)
        )
    }

    val modelInstaller: ModelInstaller by lazy {
        ModelInstaller(
            storageManager = modelStorageManager,
            validator = modelValidator,
            clockUtcMillis = { schoolClock.currentEpochUtcMillis() }
        )
    }

    val modelSelector: ModelSelector by lazy {
        ModelSelector()
    }

    val localModelRuntime: LocalModelRuntime by lazy {
        localModelRuntimeInitialized = true
        LocalModelRuntime(
            backend = LiteRtLmRuntimeAdapter(),
            cacheDir = File(applicationContext.cacheDir, "litertlm_cache"),
            onMeasuredPerformance = { snapshot ->
                deviceCapabilityProfiler.recordMeasuredPerformance(snapshot)
            }
        )
    }

    val modelLifecycleManager: ModelLifecycleManager by lazy {
        ModelLifecycleManager(
            runtime = localModelRuntime,
            scope = applicationScope
        )
    }

    val offlineImageGenerationCoordinator: OfflineImageGenerationCoordinator by lazy {
        OfflineImageGenerationCoordinator(
            profiler = deviceCapabilityProfiler,
            runtime = localModelRuntime,
            modelFilesRoot = File(applicationContext.filesDir, "local_ai/image_generation_models"),
            modelProvider = NoInstalledImageGenerationModelProvider,
            engineFactory = null,
            outputStore = EncryptedGeneratedImageStore(
                context = applicationContext,
                cryptoProvider = localAiCryptoProvider
            )
        )
    }

    val modelManager: ModelManager by lazy {
        ModelManager(
            profiler = deviceCapabilityProfiler,
            selector = modelSelector,
            storageManager = modelStorageManager,
            downloader = modelDownloader,
            installer = modelInstaller,
            preferencesRepository = localAiPreferencesRepository,
            onBeforeUnloadModel = { modelId ->
                if (localModelRuntimeInitialized) {
                    modelLifecycleManager.unloadForModelSwitchOrDelete(modelId)
                }
            },
            downloadScope = applicationScope
        )
    }

    val localAiAttachmentVault: LocalAiAttachmentVault by lazy {
        LocalAiAttachmentVault(
            context = applicationContext,
            cryptoProvider = localAiCryptoProvider
        )
    }

    val conversationRepository: ConversationRepository by lazy {
        ConversationRepository(
            context = applicationContext,
            cryptoProvider = localAiCryptoProvider,
            attachmentVault = localAiAttachmentVault
        )
    }

    val conversationMemoryStore: ConversationMemoryStore by lazy {
        ConversationMemoryStore(
            context = applicationContext,
            cryptoProvider = localAiCryptoProvider
        )
    }

    val localFileProcessor: LocalFileProcessor by lazy {
        LocalFileProcessor(context = applicationContext)
    }

    val visionProcessor: VisionProcessor by lazy {
        VisionProcessor()
    }

    val authorizedToolBridge: AuthorizedToolBridge by lazy {
        AuthorizedToolBridge(localAssistantUseCase = localAssistantUseCase)
    }

    val localAIOrchestrator: LocalAIOrchestrator by lazy {
        LocalAIOrchestrator(
            modelManager = modelManager,
            runtime = localModelRuntime,
            conversationRepository = conversationRepository,
            memoryStore = conversationMemoryStore,
            attachmentVault = localAiAttachmentVault,
            preferencesRepository = localAiPreferencesRepository,
            promptBuilder = PromptContextBuilder(),
            toolBridge = authorizedToolBridge,
            clockUtcMillis = { schoolClock.currentEpochUtcMillis() }
        )
    }

    fun handleTrimMemory(level: Int) {
        if (localModelRuntimeInitialized) {
            modelLifecycleManager.onTrimMemory(level)
        }
    }

    fun handleLowMemory() {
        if (localModelRuntimeInitialized) {
            modelLifecycleManager.onLowMemory()
        }
    }

    fun handleAppBackgrounded() {
        if (localModelRuntimeInitialized) {
            modelLifecycleManager.onAppBackgrounded()
        }
    }

    fun handleAppForegrounded() {
        if (localModelRuntimeInitialized) {
            modelLifecycleManager.onAppForegrounded()
        }
    }

    /**
     * Explicit, non-destructive migration helper for pre-Phase-3 Local AI encrypted files that may
     * have been encrypted with a legacy fallback `.key` file. Leaves data untouched if Keystore is
     * unavailable or any file fails verification.
     */
    fun migrateLegacyLocalAiEncryptionIfPresent(): CryptoMigrationResult? {
        val provider = localAiCryptoProvider as? AndroidKeystoreCryptoProvider ?: return null
        if (!provider.hasLegacyFallbackKey()) return null
        val targets = modelStorageManager.migrationTargets() +
            conversationRepository.migrationTargets() +
            conversationMemoryStore.migrationTargets() +
            localAiAttachmentVault.migrationTargets()
        return provider.migrateLegacyEncryptedFiles(targets)
    }

    /**
     * Non-blocking startup migration (MEDIUM-03). Checks file existence on disk first so users
     * without a legacy `.key` file incur ZERO Local AI initialization overhead at Cold Start.
     */
    suspend fun migrateLegacyLocalAiEncryptionIfPresentAsync(): CryptoMigrationResult? =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            if (!AndroidKeystoreCryptoProvider.hasLegacyFallbackKeyFile(applicationContext)) {
                return@withContext null
            }
            val result = migrateLegacyLocalAiEncryptionIfPresent()
            if (result != null) {
                com.hadafmand.app.core.localai.LocalAiSafeLogger.info(
                    component = "AppContainer",
                    event = "legacy_local_ai_crypto_migration",
                    metadata = mapOf(
                        "migrated" to result.migratedCount,
                        "skipped" to result.skippedAlreadyKeystoreCount,
                        "failed" to result.failedCount,
                        "legacyKeyDeleted" to result.legacyKeyDeleted
                    )
                )
            }
            result
        }

    /**
     * Non-blocking orphan cleanup for Local AI encrypted attachments (LOW-04).
     * Skips initialization completely if no encrypted attachment files exist on disk.
     */
    suspend fun pruneOrphanLocalAiAttachmentsIfPresentAsync(): Int =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val attDir = java.io.File(applicationContext.filesDir, "local_ai/attachments")
            val hasFiles = attDir.isDirectory && (attDir.listFiles()?.any { it.isFile } == true)
            if (!hasFiles) return@withContext 0
            val referenced = conversationRepository.collectAllReferencedAttachmentPaths() ?: return@withContext 0
            localAiAttachmentVault.pruneOrphanAttachments(referenced)
        }

    private val holidayPackInitLock = Any()

    @Volatile
    var holidayPackInitJob: Job? = null
        private set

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
                    // Non-fatal in Application.onCreate; ProfileViewModel surfaces recovery actions.
                }
            }.also { created ->
                profileSyncRecoveryJob = created
            }
        }
    }

    private val backgroundMaintenanceLock = Any()

    @Volatile
    var backgroundMaintenanceJob: Job? = null
        private set

    /**
     * Non-blocking startup hydration & crash-recovery pass for auxiliary stores, interrupted
     * `.hdfbak` restores, attachment GC, and WorkManager reminder reconciliation.
     */
    fun initializeBackgroundMaintenanceAsync(): Job {
        return synchronized(backgroundMaintenanceLock) {
            val currentJob = backgroundMaintenanceJob
            if (currentJob != null && currentJob.isActive) {
                return@synchronized currentJob
            }
            applicationScope.launch {
                try {
                    runCatching { calendarOverlayStore.ensureLoaded() }
                    runCatching { operationAuditStore.ensureLoaded() }
                    runCatching { researchStore.ensureLoaded() }
                    runCatching { backupArchiveManager.reconcileInterruptedRestoreOnStartup() }
                    runCatching { attachmentStorageManager.runIdempotentGarbageCollection() }
                    runCatching { reminderScheduler.reconcileRemindersOnStartup() }
                    runCatching { migrateLegacyLocalAiEncryptionIfPresentAsync() }
                    runCatching { pruneOrphanLocalAiAttachmentsIfPresentAsync() }
                } catch (ce: CancellationException) {
                    throw ce
                }
            }.also { created ->
                backgroundMaintenanceJob = created
            }
        }
    }

    fun retryOfficialHolidayPackLoadAsync(): Job = initializeOfficialHolidayPackAsync()
}
