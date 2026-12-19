package com.hadafmand.app

import org.junit.Rule
import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.holidays.CalendarHolidayLayer
import com.hadafmand.app.core.holidays.CalendarOverlayStore
import com.hadafmand.app.core.holidays.HolidayPackAuthenticity
import com.hadafmand.app.core.holidays.HolidayPackParser
import com.hadafmand.app.core.holidays.HolidayPackSource
import com.hadafmand.app.core.holidays.HolidayTrustLevel
import com.hadafmand.app.core.holidays.MonthlyCalendarCheckManager
import com.hadafmand.app.core.holidays.OfficialHolidayPackManager
import com.hadafmand.app.data.local.db.HadafmandDatabase
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.StudyPlanRepository
import com.hadafmand.app.domain.calendar.ManageCalendarUseCase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CalendarAndHolidaysIntegrationTest {
    @get:Rule
    val roomTestIoRule = RoomTestIoRule()

    private lateinit var context: Context
    private lateinit var sandboxDir: File
    private lateinit var db: HadafmandDatabase
    private lateinit var calendarEngine: JalaliCalendarEngine
    private lateinit var schoolClock: SchoolClock
    private lateinit var holidayPackManager: OfficialHolidayPackManager
    private lateinit var overlayStore: CalendarOverlayStore
    private lateinit var calendarUseCase: ManageCalendarUseCase
    private lateinit var dsScope: CoroutineScope

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        sandboxDir = File(context.cacheDir, "cal_test_${UUID.randomUUID()}").apply { mkdirs() }
        calendarEngine = JalaliCalendarEngine()
        val fixedInstant = Instant.parse("2025-03-21T08:00:00Z") // 1404/01/01 (Nowruz)
        schoolClock = SchoolClock(
            calendarEngine = calendarEngine,
            nowUtcMillisProvider = { fixedInstant.toEpochMilli() }
        )
        db = Room.inMemoryDatabaseBuilder(context, HadafmandDatabase::class.java)
            .addCallback(HadafmandDatabase.createInitialSeedCallback(nowUtcMillisProvider = { schoolClock.currentEpochUtcMillis() }))
            .build()
        holidayPackManager = OfficialHolidayPackManager(
            calendarEngine = calendarEngine,
            storageDir = File(sandboxDir, "holiday_packs").apply { mkdirs() },
            bundledPackOpener = { context.assets.open(OfficialHolidayPackManager.BUNDLED_ASSET_PATH) }
        )
        overlayStore = CalendarOverlayStore(
            storageDir = File(sandboxDir, "overlays").apply { mkdirs() },
            calendarEngine = calendarEngine,
            nowUtcMillisProvider = { schoolClock.currentEpochUtcMillis() }
        )
        val academicRepo = AcademicRepository(
            db, db.subjectDao(), db.classSessionDao(), db.assignmentDao(), db.examDao(), db.studySessionDao(),
            calendarEngine, schoolClock
        )
        val studyPlanRepo = StudyPlanRepository(db, db.studyPlanDao(), db.studySessionDao(), calendarEngine, schoolClock)
        calendarUseCase = ManageCalendarUseCase(
            calendarEngine = calendarEngine,
            schoolClock = schoolClock,
            holidayPackManager = holidayPackManager,
            overlayStore = overlayStore,
            academicRepository = academicRepo,
            studyPlanRepository = studyPlanRepo
        )
        dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        dsScope.cancel()
        db.close()
        sandboxDir.deleteRecursively()
    }

    @Test
    fun threeTierCalendarIsolation_layer1ReadOnlyAndLayer2And3SurvivePackReload() = runBlocking {
        val pack = holidayPackManager.loadActivePack()
        assertTrue(pack.isOfficialHoliday(14040101))

        // Trying to insert NATIONAL_OFFICIAL directly into CalendarOverlayStore must fail
        var layer1Rejected = false
        try {
            overlayStore.addOverlay(14040115, CalendarHolidayLayer.NATIONAL_OFFICIAL, "تغییر غیرمجاز")
        } catch (_: IllegalArgumentException) {
            layer1Rejected = true
        }
        assertTrue("Layer 1 official holidays must be strictly immutable", layer1Rejected)

        // Add Layer 2 (School Closure) and Layer 3 (Personal Free Day)
        val closure = calendarUseCase.addSchoolClosure(14040115, "تعطیلی آلودگی هوا")
        val freeDay = calendarUseCase.addPersonalFreeDay(14040116, "روز مرور شخصی")

        val detail15 = calendarUseCase.observeDayDetail(14040115).first()
        assertFalse(detail15.status.isOfficialHoliday)
        assertTrue(detail15.status.hasSchoolClosure)
        assertTrue(detail15.status.isSchoolOffDay)

        val detail16 = calendarUseCase.observeDayDetail(14040116).first()
        assertFalse(detail16.status.isSchoolOffDay)
        assertTrue(detail16.status.hasPersonalFreeDay)
        assertTrue(detail16.status.isFullRestOrFreeDay)

        // Reloading Layer 1 official holiday pack must NOT touch Layer 2 or Layer 3 overlays
        holidayPackManager.loadActivePack()
        val grid = calendarUseCase.observeMonthGrid(1404, 1).first()
        assertEquals(31, grid.days.size)
        assertTrue(grid.days[0].isOfficialHoliday)
        assertTrue(grid.days[14].hasSchoolClosure)
        assertTrue(grid.days[15].hasPersonalFreeDay)

        // Removing Layer 2 does not affect Layer 1 or Layer 3
        assertTrue(calendarUseCase.removeOverlay(closure.id))
        assertFalse(calendarUseCase.observeDayDetail(14040115).first().status.hasSchoolClosure)
        assertTrue(calendarUseCase.observeDayDetail(14040116).first().status.hasPersonalFreeDay)
        assertTrue(calendarUseCase.observeDayDetail(14040101).first().status.isOfficialHoliday)
        assertNotNull(freeDay.id)
    }

    @Test
    fun monthlyCalendarCheck_defaultDisabledAndRequiresExplicitApprovalBeforeInstall() = runBlocking {
        val initialPack = holidayPackManager.loadActivePack()
        val dataStore = PreferenceDataStoreFactory.create(scope = dsScope) {
            File(sandboxDir, "monthly_check.preferences_pb")
        }
        val manager = MonthlyCalendarCheckManager(
            context = context,
            holidayPackManager = holidayPackManager,
            dataStore = dataStore,
            workManagerProvider = { WorkManager.getInstance(context) },
            nowUtcMillisProvider = { schoolClock.currentEpochUtcMillis() }
        )

        // Default is disabled (opt-in)
        assertFalse(manager.settingsFlow.first().isEnabled)

        // Build valid IMPORTED_UNVERIFIED candidate pack (respecting anti-spoofing rules) with bumped version
        val candidatePack = initialPack.copy(
            packVersion = "${initialPack.packVersion}-cand",
            solarFixedHolidays = initialPack.solarFixedHolidays.map { it.copy(trustLevel = HolidayTrustLevel.IMPORTED_UNVERIFIED) },
            lunarHijriHolidays = initialPack.lunarHijriHolidays.map { it.copy(trustLevel = HolidayTrustLevel.IMPORTED_UNVERIFIED) },
            packSource = HolidayPackSource.IMPORTED_STORAGE,
            packAuthenticity = HolidayPackAuthenticity.IMPORTED_UNVERIFIED
        )
        val candidateJson = HolidayPackParser.serializeToJson(candidatePack, recomputePayloadHash = true)

        // Evaluating candidate stages diff WITHOUT overwriting active pack
        val diff = manager.evaluateCandidatePackJson(candidateJson)
        assertTrue(diff.hasChanges)
        assertEquals("${initialPack.packVersion}-cand", diff.candidatePackVersion)
        assertEquals(initialPack.packVersion, holidayPackManager.getActivePackSnapshot()?.packVersion)

        // Explicit user approval installs the candidate pack
        val installed = manager.approveAndInstallPendingCandidate()
        assertNotNull(installed)
        assertEquals("${initialPack.packVersion}-cand", installed!!.packVersion)
        assertEquals("${initialPack.packVersion}-cand", holidayPackManager.getActivePackSnapshot()?.packVersion)
    }
}
