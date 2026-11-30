package com.hadafmand.app.data

import android.content.Context
import android.database.sqlite.SQLiteConstraintException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.local.entity.AttachmentEntity
import com.hadafmand.app.data.local.entity.AttachmentLifecycleState
import com.hadafmand.app.data.local.entity.ReminderEntity
import com.hadafmand.app.data.local.entity.StudyPlanStatus
import com.hadafmand.app.data.local.entity.StudyPlanType
import com.hadafmand.app.data.local.entity.SubjectEntity
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.AttachmentRepository
import com.hadafmand.app.data.repository.MetadataRepository
import com.hadafmand.app.data.repository.PlanItemDraft
import com.hadafmand.app.data.repository.ReminderRepository
import com.hadafmand.app.data.repository.StudyPlanRepository
import com.hadafmand.app.data.repository.TimeZoneUpdatePolicy
import com.hadafmand.app.di.AppContainer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 2 Sub-phase F real SQLite concurrency & timezone integrity test suite covering:
 * - Unified timezone synchronization across `system_metadata`, `student_profile`, `SchoolClock`,
 *   restart restoration, and drifted profile self-healing.
 * - Atomic transaction rollback leaving SQLite AND in-memory `SchoolClock` untouched.
 * - MEDIUM-01 & MEDIUM-02: Start-gated real multi-coroutine concurrency tests on `Dispatchers.IO`:
 *   1. Concurrent timezone updates (`updateSchoolTimeZone`, `saveStudentProfile`, `restorePersistedSchoolTimeZone`).
 *   2. Concurrent duplicate active subject creation (Repository & direct DAO).
 *   3. Concurrent StudyPlan version creation & activation.
 *   4. Concurrent attachment registration racing with owner deletion (Repository & direct DAO).
 *   5. Concurrent reminder creation racing with owner deletion (Repository & direct DAO).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class IntegrityConcurrencyAndTimezoneTest {

    private lateinit var context: Context
    private val dbFilesToCleanup = mutableListOf<String>()
    private val validSha = "0123456789abcdef".repeat(4)

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        for (dbName in dbFilesToCleanup) {
            context.deleteDatabase(dbName)
        }
        dbFilesToCleanup.clear()
    }

    private fun createPersistentTestDb(
        dbName: String = "hadafmand_phase_f_${UUID.randomUUID()}.db",
        nowProvider: () -> Long = { 1_756_000_000_000L }
    ): HadafmandDatabase {
        dbFilesToCleanup += dbName
        return Room.databaseBuilder(context, HadafmandDatabase::class.java, dbName)
            .setJournalMode(androidx.room.RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .addCallback(
                HadafmandDatabase.createInitialSeedCallback(
                    nowUtcMillisProvider = nowProvider,
                    generationIdProvider = { "gen-concurrency-test" }
                )
            )
            .build()
    }

    /**
     * Releases [startGate] only after all [participantCount] coroutines have parked at the barrier,
     * ensuring genuine simultaneous contention on SQLite / Room executors.
     */
    private suspend fun releaseWhenAllReady(
        readyCounter: AtomicInteger,
        participantCount: Int,
        startGate: CompletableDeferred<Unit>
    ) {
        while (readyCounter.get() < participantCount) {
            yield()
        }
        startGate.complete(Unit)
    }

    @Test
    fun timezoneCoordination_synchronizesMetadataProfileAndClock_andRestoresAcrossRestart() = runBlocking {
        val dbName = "hadafmand_tz_restart_${UUID.randomUUID()}.db"
        var fakeNow = 1_756_000_000_000L

        val db1 = createPersistentTestDb(dbName = dbName, nowProvider = { fakeNow })
        try {
            val engine1 = JalaliCalendarEngine()
            val clock1 = SchoolClock(calendarEngine = engine1, nowUtcMillisProvider = { fakeNow })
            val repo1 = MetadataRepository(
                database = db1,
                systemMetadataDao = db1.systemMetadataDao(),
                studentProfileDao = db1.studentProfileDao(),
                schoolClock = clock1
            )

            fakeNow += 1_000L
            val metaAfterFirstUpdate = repo1.updateSchoolTimeZone("Europe/Berlin")
            assertEquals("Europe/Berlin", metaAfterFirstUpdate.schoolTimeZoneId)
            assertEquals("Europe/Berlin", clock1.currentTimeZoneId())

            fakeNow += 1_000L
            val profile = repo1.saveStudentProfile(
                displayName = "نیما رضایی",
                gradeLevel = 12,
                educationStage = "متوسطه دوم",
                studyField = "ریاضی فیزیک",
                academicYearJalali = 1404,
                dailyStudyTargetMinutes = 300
            )
            assertEquals("Europe/Berlin", profile.schoolTimeZoneId)

            try {
                repo1.saveStudentProfile(
                    displayName = "نیما رضایی",
                    gradeLevel = 12,
                    educationStage = "متوسطه دوم",
                    studyField = "ریاضی فیزیک",
                    academicYearJalali = 1404,
                    schoolTimeZoneId = "Asia/Dubai",
                    dailyStudyTargetMinutes = 300,
                    timeZonePolicy = TimeZoneUpdatePolicy.USE_SYSTEM_AUTHORITATIVE
                )
                fail("Expected IllegalArgumentException when silently overriding authoritative timezone")
            } catch (_: IllegalArgumentException) {
                // Expected
            }
            assertEquals("Europe/Berlin", repo1.getMetadata()?.schoolTimeZoneId)
            assertEquals("Europe/Berlin", repo1.getStudentProfile()?.schoolTimeZoneId)
            assertEquals("Europe/Berlin", clock1.currentTimeZoneId())

            fakeNow += 1_000L
            repo1.updateSchoolTimeZone("Asia/Dubai")
            assertEquals("Asia/Dubai", repo1.getMetadata()?.schoolTimeZoneId)
            assertEquals("Asia/Dubai", repo1.getStudentProfile()?.schoolTimeZoneId)
            assertEquals("Asia/Dubai", clock1.currentTimeZoneId())

            fakeNow += 1_000L
            val updatedViaExplicitPolicy = repo1.saveStudentProfile(
                displayName = "نیما رضایی",
                gradeLevel = 12,
                educationStage = "متوسطه دوم",
                studyField = "ریاضی فیزیک",
                academicYearJalali = 1404,
                schoolTimeZoneId = "UTC",
                dailyStudyTargetMinutes = 320,
                timeZonePolicy = TimeZoneUpdatePolicy.UPDATE_SYSTEM_AUTHORITATIVE
            )
            assertEquals("UTC", updatedViaExplicitPolicy.schoolTimeZoneId)
            assertEquals("UTC", repo1.getMetadata()?.schoolTimeZoneId)
            assertEquals("UTC", clock1.currentTimeZoneId())

            // Simulate raw external drift on student_profile before restart
            db1.openHelper.writableDatabase.execSQL(
                "UPDATE student_profile SET schoolTimeZoneId = 'Asia/Tokyo' WHERE id = 1"
            )
            assertEquals("Asia/Tokyo", repo1.getStudentProfile()?.schoolTimeZoneId)
        } finally {
            db1.close()
        }

        // Session 2 (Simulated full restart)
        val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val db2 = createPersistentTestDb(dbName = dbName, nowProvider = { fakeNow })
        try {
            val container2 = AppContainer(
                context = context,
                applicationScope = scope2,
                databaseFactory = { db2 }
            )
            assertEquals(SchoolClock.DEFAULT_SCHOOL_TIMEZONE_ID, container2.schoolClock.currentTimeZoneId())

            container2.initializeSchoolTimeZoneAsync().join()
            assertEquals("UTC", container2.schoolClock.currentTimeZoneId())
            assertEquals("UTC", container2.metadataRepository.getMetadata()?.schoolTimeZoneId)
            assertEquals("UTC", container2.metadataRepository.getStudentProfile()?.schoolTimeZoneId)
        } finally {
            scope2.cancel()
            db2.close()
        }
    }

    @Test
    fun failedTimezoneTransaction_rollsBackMetadataAndProfile_andNeverMutatesSchoolClock() = runBlocking {
        val db = createPersistentTestDb()
        try {
            val engine = JalaliCalendarEngine()
            val clock = SchoolClock(calendarEngine = engine, nowUtcMillisProvider = { 1_756_000_000_000L })
            val repo = MetadataRepository(
                database = db,
                systemMetadataDao = db.systemMetadataDao(),
                studentProfileDao = db.studentProfileDao(),
                schoolClock = clock
            )

            repo.ensureMetadataInitialized()
            repo.saveStudentProfile(
                displayName = "آوا نادری",
                gradeLevel = 10,
                educationStage = "متوسطه دوم",
                studyField = "انسانی",
                academicYearJalali = 1404,
                dailyStudyTargetMinutes = 180
            )

            db.openHelper.writableDatabase.execSQL(
                """
                CREATE TRIGGER trg_test_abort_profile_tz_update
                BEFORE UPDATE ON student_profile
                FOR EACH ROW
                WHEN NEW.schoolTimeZoneId = 'Europe/London'
                BEGIN
                    SELECT RAISE(ABORT, 'Simulated mid-transaction failure on student_profile');
                END
                """.trimIndent()
            )

            try {
                repo.updateSchoolTimeZone("Europe/London")
                fail("Expected SQLiteConstraintException from simulated mid-transaction abort")
            } catch (_: SQLiteConstraintException) {
                // Expected
            }
            assertEquals("Asia/Tehran", repo.getMetadata()?.schoolTimeZoneId)
            assertEquals("Asia/Tehran", repo.getStudentProfile()?.schoolTimeZoneId)
            assertEquals("Asia/Tehran", clock.currentTimeZoneId())

            try {
                repo.saveStudentProfile(
                    displayName = "آوا نادری جدید",
                    gradeLevel = 11,
                    educationStage = "متوسطه دوم",
                    studyField = "انسانی",
                    academicYearJalali = 1405,
                    schoolTimeZoneId = "Europe/London",
                    dailyStudyTargetMinutes = 250,
                    timeZonePolicy = TimeZoneUpdatePolicy.UPDATE_SYSTEM_AUTHORITATIVE
                )
                fail("Expected SQLiteConstraintException from simulated mid-transaction abort")
            } catch (_: SQLiteConstraintException) {
                // Expected
            }
            assertEquals("Asia/Tehran", repo.getMetadata()?.schoolTimeZoneId)
            assertEquals("Asia/Tehran", repo.getStudentProfile()?.schoolTimeZoneId)
            assertEquals("آوا نادری", repo.getStudentProfile()?.displayName)
            assertEquals("Asia/Tehran", clock.currentTimeZoneId())
        } finally {
            db.close()
        }
    }

    // MEDIUM-02 + MEDIUM-01(A): Start-gated concurrent timezone updates across update, profile save, and restore
    @Test
    fun concurrentTimezoneUpdates_keepClockMetadataAndProfileStrictlyEqual() = runBlocking {
        val db = createPersistentTestDb()
        try {
            val engine = JalaliCalendarEngine()
            val clock = SchoolClock(calendarEngine = engine, nowUtcMillisProvider = { 1_756_000_000_000L })
            val repo = MetadataRepository(
                database = db,
                systemMetadataDao = db.systemMetadataDao(),
                studentProfileDao = db.studentProfileDao(),
                schoolClock = clock
            )
            repo.ensureMetadataInitialized()
            repo.saveStudentProfile(
                displayName = "کیان مرادی",
                gradeLevel = 12,
                educationStage = "متوسطه دوم",
                studyField = "تجربی",
                academicYearJalali = 1404,
                dailyStudyTargetMinutes = 280
            )

            val candidateZones = listOf(
                "Asia/Tehran",
                "UTC",
                "Asia/Dubai",
                "Europe/Berlin",
                "Europe/London",
                "Asia/Tokyo",
                "America/New_York",
                "Asia/Istanbul",
                "Asia/Baku",
                "Asia/Kabul",
                "Europe/Paris",
                "Asia/Singapore"
            )

            // Run 3 consecutive start-gated rounds of 14 concurrent operations (12 updates + 1 profile update + 1 restore)
            repeat(3) { round ->
                val startGate = CompletableDeferred<Unit>()
                val readyCounter = AtomicInteger(0)
                val totalWorkers = candidateZones.size + 2

                val updateJobs = candidateZones.mapIndexed { idx, tz ->
                    async(Dispatchers.IO) {
                        readyCounter.incrementAndGet()
                        startGate.await()
                        repo.updateSchoolTimeZone(candidateZones[(idx + round) % candidateZones.size])
                    }
                }
                val profileJob = async(Dispatchers.IO) {
                    readyCounter.incrementAndGet()
                    startGate.await()
                    repo.saveStudentProfile(
                        displayName = "کیان مرادی $round",
                        gradeLevel = 12,
                        educationStage = "متوسطه دوم",
                        studyField = "تجربی",
                        academicYearJalali = 1404,
                        schoolTimeZoneId = "Asia/Dubai",
                        dailyStudyTargetMinutes = 280 + round,
                        timeZonePolicy = TimeZoneUpdatePolicy.UPDATE_SYSTEM_AUTHORITATIVE
                    )
                }
                val restoreJob = async(Dispatchers.IO) {
                    readyCounter.incrementAndGet()
                    startGate.await()
                    repo.restorePersistedSchoolTimeZone()
                }

                releaseWhenAllReady(readyCounter, totalWorkers, startGate)
                updateJobs.awaitAll()
                profileJob.await()
                restoreJob.await()

                val finalClockTz = clock.currentTimeZoneId()
                val finalMetaTz = repo.getMetadata()!!.schoolTimeZoneId
                val finalProfileTz = repo.getStudentProfile()!!.schoolTimeZoneId

                assertEquals("Round $round: SchoolClock must equal system_metadata", finalMetaTz, finalClockTz)
                assertEquals("Round $round: student_profile must equal system_metadata", finalMetaTz, finalProfileTz)
            }
        } finally {
            db.close()
        }
    }

    // MEDIUM-01: Start-gated concurrent duplicate active subject creation (Repository & direct DAO)
    @Test
    fun concurrentActiveSubjectCreation_allowsStrictlyOneSuccess_acrossRepositoryAndDirectDao() = runBlocking {
        val db = createPersistentTestDb()
        try {
            val engine = JalaliCalendarEngine()
            val clock = SchoolClock(calendarEngine = engine, nowUtcMillisProvider = { 1_756_000_000_000L })
            val academicRepo = AcademicRepository(
                database = db,
                subjectDao = db.subjectDao(),
                classSessionDao = db.classSessionDao(),
                assignmentDao = db.assignmentDao(),
                examDao = db.examDao(),
                studySessionDao = db.studySessionDao(),
                calendarEngine = engine,
                schoolClock = clock
            )

            // Part A: 10 start-gated concurrent coroutines via AcademicRepository
            val variantTitles = listOf(
                "ریاضی گسسته",
                "  رياضي   گسسته ",
                "ریاضی\tگسسته",
                "\u00A0رياضي گسسته\u00A0",
                "ریاضی${" ".repeat(20)}گسسته",
                "رياضي گسسته",
                " ریاضی گسسته ",
                "رياضي   گسسته",
                "ریاضی    گسسته",
                "رياضي\u00A0گسسته"
            )
            val repoGate = CompletableDeferred<Unit>()
            val repoReady = AtomicInteger(0)
            val repoJobs = variantTitles.mapIndexed { idx, title ->
                async(Dispatchers.IO) {
                    repoReady.incrementAndGet()
                    repoGate.await()
                    runCatching {
                        academicRepo.createSubject(
                            title = title,
                            colorHex = "#1E88E5",
                            importanceWeight = (idx % 5) + 1
                        )
                    }
                }
            }
            releaseWhenAllReady(repoReady, variantTitles.size, repoGate)
            val repoResults = repoJobs.awaitAll()

            assertEquals(1, repoResults.count { it.isSuccess })
            assertEquals(variantTitles.size - 1, repoResults.count { it.isFailure })
            assertEquals(1, db.subjectDao().getActiveSubjects().size)

            // Part B: 10 start-gated concurrent coroutines bypassing Repository directly via SubjectDao
            val daoVariantTitles = listOf(
                "فیزیک کوانتوم",
                "فيزيك  كوانتوم",
                "  فیزیک   کوانتوم ",
                "فيزيك\tكوانتوم",
                "\u00A0فیزیک کوانتوم\u00A0",
                "فیزیک${" ".repeat(24)}کوانتوم",
                "فيزيك كوانتوم",
                "فیزیک   کوانتوم",
                "  فيزيك  كوانتوم ",
                "فیزیک\u00A0کوانتوم"
            )
            val daoGate = CompletableDeferred<Unit>()
            val daoReady = AtomicInteger(0)
            val daoJobs = daoVariantTitles.map { title ->
                async(Dispatchers.IO) {
                    daoReady.incrementAndGet()
                    daoGate.await()
                    runCatching {
                        db.subjectDao().insertSubject(
                            SubjectEntity(
                                title = title,
                                colorHex = "#E53935",
                                isArchived = false,
                                createdAtUtcMillis = 1_756_000_000_000L,
                                updatedAtUtcMillis = 1_756_000_000_000L
                            )
                        )
                    }
                }
            }
            releaseWhenAllReady(daoReady, daoVariantTitles.size, daoGate)
            val daoResults = daoJobs.awaitAll()

            assertEquals(1, daoResults.count { it.isSuccess })
            assertEquals(
                daoVariantTitles.size - 1,
                daoResults.count { it.exceptionOrNull() is SQLiteConstraintException }
            )
            assertEquals(2, db.subjectDao().getActiveSubjects().size)
        } finally {
            db.close()
        }
    }

    // MEDIUM-01: Start-gated concurrent StudyPlan version creation & activation on same day
    @Test
    fun concurrentStudyPlanCreationAndActivation_guaranteesSingleActivePlanAndPreservedBaseline() = runBlocking {
        val db = createPersistentTestDb()
        try {
            val engine = JalaliCalendarEngine()
            val clock = SchoolClock(calendarEngine = engine, nowUtcMillisProvider = { 1_756_000_000_000L })
            val studyPlanRepo = StudyPlanRepository(
                database = db,
                studyPlanDao = db.studyPlanDao(),
                studySessionDao = db.studySessionDao(),
                calendarEngine = engine,
                schoolClock = clock
            )

            val targetDate = 14040728
            val baseline = studyPlanRepo.createPlanVersion(
                planDateJalali = targetDate,
                planType = StudyPlanType.INITIAL_BASELINE,
                items = listOf(PlanItemDraft("مطالعه پایه", 900, 60, 0)),
                generationReason = "برنامه اولیه",
                activateImmediately = true
            )

            val createGate = CompletableDeferred<Unit>()
            val createReady = AtomicInteger(0)
            val creationJobs = (1..8).map { idx ->
                async(Dispatchers.IO) {
                    createReady.incrementAndGet()
                    createGate.await()
                    runCatching {
                        studyPlanRepo.createPlanVersion(
                            planDateJalali = targetDate,
                            planType = StudyPlanType.RESCHEDULED_ADAPTIVE,
                            items = listOf(PlanItemDraft("بازبرنامه‌ریزی $idx", 960, 45 + idx, 0)),
                            generationReason = "بازبرنامه‌ریزی هم‌زمان $idx",
                            activateImmediately = true
                        )
                    }
                }
            }
            releaseWhenAllReady(createReady, 8, createGate)
            val creationResults = creationJobs.awaitAll()
            assertTrue(creationResults.all { it.isSuccess })

            val allAfterCreate = studyPlanRepo.getPlansForDate(targetDate)
            assertEquals(9, allAfterCreate.size)
            assertEquals((1..9).toList(), allAfterCreate.map { it.plan.versionNumber }.sorted())
            assertEquals(1, allAfterCreate.count { it.plan.planStatus == StudyPlanStatus.ACTIVE })
            assertEquals(
                StudyPlanStatus.ARCHIVED_BASELINE,
                allAfterCreate.first { it.plan.id == baseline.plan.id }.plan.planStatus
            )

            val targetIds = allAfterCreate.map { it.plan.id }
            val activateGate = CompletableDeferred<Unit>()
            val activateReady = AtomicInteger(0)
            val activationJobs = targetIds.map { planId ->
                async(Dispatchers.IO) {
                    activateReady.incrementAndGet()
                    activateGate.await()
                    runCatching { studyPlanRepo.activatePlanVersion(planId) }
                }
            }
            releaseWhenAllReady(activateReady, targetIds.size, activateGate)
            assertTrue(activationJobs.awaitAll().all { it.isSuccess })

            val finalPlans = studyPlanRepo.getPlansForDate(targetDate)
            assertEquals(1, finalPlans.count { it.plan.planStatus == StudyPlanStatus.ACTIVE })
            assertEquals(1, db.studyPlanDao().getActivePlansForDate(targetDate).size)
            val comparison = studyPlanRepo.compareBaselineWithActive(targetDate)
            assertNotNull(comparison.baselinePlan)
            assertNotNull(comparison.activePlan)
            assertEquals(9, comparison.totalVersionsForDate)
        } finally {
            db.close()
        }
    }

    // MEDIUM-01(B + D): Start-gated concurrent attachment creation racing with owner deletion (Repository & DAO)
    @Test
    fun concurrentAttachmentCreationAndOwnerDeletion_neverLeavesZeroOwnerActiveAttachment() = runBlocking {
        val db = createPersistentTestDb()
        try {
            val engine = JalaliCalendarEngine()
            val clock = SchoolClock(calendarEngine = engine, nowUtcMillisProvider = { 1_756_000_000_000L })
            val academicRepo = AcademicRepository(
                database = db,
                subjectDao = db.subjectDao(),
                classSessionDao = db.classSessionDao(),
                assignmentDao = db.assignmentDao(),
                examDao = db.examDao(),
                studySessionDao = db.studySessionDao(),
                calendarEngine = engine,
                schoolClock = clock
            )
            val attachmentRepo = AttachmentRepository(
                database = db,
                attachmentDao = db.attachmentDao(),
                systemMetadataDao = db.systemMetadataDao(),
                schoolClock = clock
            )

            repeat(5) { round ->
                val assignment = academicRepo.createAssignment(
                    subjectId = null,
                    subjectNameSnapshot = "فیزیک",
                    title = "تکلیف رقابتی پیوست $round",
                    dueDateJalali = 14040720
                )

                val startGate = CompletableDeferred<Unit>()
                val readyCounter = AtomicInteger(0)

                val repoInsertJob = async(Dispatchers.IO) {
                    readyCounter.incrementAndGet()
                    startGate.await()
                    runCatching {
                        attachmentRepo.registerAttachment(
                            relativeFilePath = "attachments/race_repo_$round.pdf",
                            mimeType = "application/pdf",
                            fileSizeBytes = 256L,
                            sha256Hex = validSha,
                            assignmentId = assignment.id
                        )
                    }
                }
                val daoInsertJob = async(Dispatchers.IO) {
                    readyCounter.incrementAndGet()
                    startGate.await()
                    runCatching {
                        db.attachmentDao().insertAttachment(
                            AttachmentEntity(
                                assignmentId = assignment.id,
                                relativeFilePath = "attachments/race_dao_$round.pdf",
                                mimeType = "application/pdf",
                                fileSizeBytes = 256L,
                                sha256Hex = validSha,
                                lifecycleState = AttachmentLifecycleState.ACTIVE,
                                createdAtUtcMillis = 1_756_000_000_000L,
                                updatedAtUtcMillis = 1_756_000_000_000L
                            )
                        )
                    }
                }
                val deleteJob1 = async(Dispatchers.IO) {
                    readyCounter.incrementAndGet()
                    startGate.await()
                    academicRepo.deleteAssignment(assignment.id)
                }
                val deleteJob2 = async(Dispatchers.IO) {
                    readyCounter.incrementAndGet()
                    startGate.await()
                    db.assignmentDao().deleteAssignmentById(assignment.id)
                }

                releaseWhenAllReady(readyCounter, 4, startGate)
                val repoResult = repoInsertJob.await()
                val daoResult = daoInsertJob.await()
                deleteJob1.await()
                deleteJob2.await()

                // Owner MUST be gone after both deletes complete
                assertNull(academicRepo.getAssignmentById(assignment.id))

                // If an insert failed, it must be due to FK constraint (owner already deleted)
                if (repoResult.isFailure) {
                    assertTrue(repoResult.exceptionOrNull() is SQLiteConstraintException)
                }
                if (daoResult.isFailure) {
                    assertTrue(daoResult.exceptionOrNull() is SQLiteConstraintException)
                }

                // Every surviving attachment for this round MUST satisfy: 0 owners + PENDING_DELETE + 0 active refs
                val allAttachments = attachmentRepo.observeAllAttachments().first()
                for (att in allAttachments) {
                    val owners = AttachmentEntity.countOwners(
                        att.assignmentId, att.examId, att.classSessionId, att.studyPlanId
                    )
                    assertEquals("All attachments after owner delete must have 0 owners", 0, owners)
                    assertEquals(
                        "No orphaned attachment may remain ACTIVE or MISSING_FILE",
                        AttachmentLifecycleState.PENDING_DELETE,
                        att.lifecycleState
                    )
                }
                assertEquals(0, attachmentRepo.countActiveReferencesForPath("attachments/race_repo_$round.pdf"))
                assertEquals(0, attachmentRepo.countActiveReferencesForPath("attachments/race_dao_$round.pdf"))
            }
        } finally {
            db.close()
        }
    }

    // MEDIUM-01(C + D): Start-gated concurrent reminder creation racing with owner deletion (Repository & DAO)
    @Test
    fun concurrentReminderCreationAndOwnerDeletion_neverLeavesEnabledOrphanedReminder() = runBlocking {
        val db = createPersistentTestDb()
        try {
            val engine = JalaliCalendarEngine()
            val clock = SchoolClock(calendarEngine = engine, nowUtcMillisProvider = { 1_756_000_000_000L })
            val academicRepo = AcademicRepository(
                database = db,
                subjectDao = db.subjectDao(),
                classSessionDao = db.classSessionDao(),
                assignmentDao = db.assignmentDao(),
                examDao = db.examDao(),
                studySessionDao = db.studySessionDao(),
                calendarEngine = engine,
                schoolClock = clock
            )
            val reminderRepo = ReminderRepository(
                database = db,
                reminderDao = db.reminderDao(),
                calendarEngine = engine,
                schoolClock = clock
            )

            repeat(5) { round ->
                val assignment = academicRepo.createAssignment(
                    subjectId = null,
                    subjectNameSnapshot = "شیمی",
                    title = "تکلیف رقابتی یادآور $round",
                    dueDateJalali = 14040810
                )

                val startGate = CompletableDeferred<Unit>()
                val readyCounter = AtomicInteger(0)

                val repoInsertJob = async(Dispatchers.IO) {
                    readyCounter.incrementAndGet()
                    startGate.await()
                    runCatching {
                        reminderRepo.createReminder(
                            title = "یادآور ریپو $round",
                            triggerDateJalali = 14040810,
                            triggerAtUtcMillis = 1_756_000_060_000L,
                            workRequestName = "work_race_repo_$round",
                            assignmentId = assignment.id
                        )
                    }
                }
                val daoInsertJob = async(Dispatchers.IO) {
                    readyCounter.incrementAndGet()
                    startGate.await()
                    runCatching {
                        db.reminderDao().insertReminder(
                            ReminderEntity(
                                assignmentId = assignment.id,
                                title = "یادآور دائو $round",
                                triggerDateJalali = 14040810,
                                triggerAtUtcMillis = 1_756_000_060_000L,
                                workRequestName = "work_race_dao_$round",
                                isEnabled = true,
                                pendingWorkCancel = false,
                                createdAtUtcMillis = 1_756_000_000_000L,
                                updatedAtUtcMillis = 1_756_000_000_000L
                            )
                        )
                    }
                }
                val deleteJob = async(Dispatchers.IO) {
                    readyCounter.incrementAndGet()
                    startGate.await()
                    academicRepo.deleteAssignment(assignment.id)
                }

                releaseWhenAllReady(readyCounter, 3, startGate)
                val repoResult = repoInsertJob.await()
                val daoResult = daoInsertJob.await()
                deleteJob.await()

                assertNull(academicRepo.getAssignmentById(assignment.id))
                if (repoResult.isFailure) {
                    assertTrue(repoResult.exceptionOrNull() is SQLiteConstraintException)
                }
                if (daoResult.isFailure) {
                    assertTrue(daoResult.exceptionOrNull() is SQLiteConstraintException)
                }

                // Zero enabled reminders may exist after owner deletion
                assertTrue(
                    "No orphaned reminder may remain enabled",
                    reminderRepo.observeEnabledReminders().first().isEmpty()
                )
                // Every surviving reminder must be orphaned, disabled, pendingWorkCancel=true, with intact workRequestName
                val allReminders = reminderRepo.observeAllReminders().first()
                for (rem in allReminders) {
                    assertEquals(
                        0,
                        ReminderEntity.countOwners(rem.assignmentId, rem.examId, rem.planItemId)
                    )
                    assertFalse("Surviving orphaned reminder must be disabled", rem.isEnabled)
                    assertTrue("Surviving orphaned reminder must have pendingWorkCancel=true", rem.pendingWorkCancel)
                    assertTrue(rem.workRequestName.startsWith("work_race_"))
                }
            }
        } finally {
            db.close()
        }
    }
}
