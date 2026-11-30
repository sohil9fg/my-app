package com.hadafmand.app.core.holidays

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.core.calendar.CalendarTrustLevel
import com.hadafmand.app.core.calendar.LeapYearOverride
import com.hadafmand.app.di.AppContainer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verification tests for [AppContainer] startup loading and controlled retry lifecycle:
 * - Initial startup failure publishes explicit [HolidayPackLoadState.Error] (never silent false).
 * - Retry after [HolidayPackLoadState.Error] or [HolidayPackLoadState.RecoveryPending] recovers cleanly.
 * - Concurrent retries coalesce onto a single in-flight Job without duplicate recovery executions.
 * - Repeated startup/retry calls after [HolidayPackLoadState.Ready] are strict no-ops.
 * - Bundled official holiday pack stays healthy and active when imported packs fail validation/policy.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HolidayPackStartupRetryTest {

    private lateinit var context: Context
    private lateinit var tempStorageDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tempStorageDir = File(context.cacheDir, "holiday_startup_retry_${UUID.randomUUID()}").apply {
            mkdirs()
        }
    }

    @After
    fun tearDown() {
        tempStorageDir.deleteRecursively()
    }

    @Test
    fun firstStartupFailure_exposesExplicitErrorAndAllowsControlledRetryToReady() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val shouldFailBundledRead = AtomicBoolean(true)
        val bundledOpenCount = AtomicInteger(0)

        val container = AppContainer(
            context = context,
            applicationScope = CoroutineScope(SupervisorJob() + dispatcher),
            holidayPackManagerFactory = { appContext, calendarEngine ->
                OfficialHolidayPackManager(
                    calendarEngine = calendarEngine,
                    storageDir = tempStorageDir,
                    bundledPackOpener = {
                        bundledOpenCount.incrementAndGet()
                        if (shouldFailBundledRead.get()) {
                            throw IOException("Simulated transient asset read failure on startup")
                        }
                        appContext.assets.open(OfficialHolidayPackManager.BUNDLED_ASSET_PATH)
                    },
                    ioDispatcher = dispatcher
                )
            }
        )

        val manager = container.officialHolidayPackManager
        // Before startup runs: explicit Loading, never false
        assertEquals(HolidayPackLoadState.Loading, manager.loadStateFlow.value)
        assertTrue(manager.queryHoliday(14040101) is HolidayLookupResult.Unavailable)

        // First startup attempt fails
        val firstJob = container.initializeOfficialHolidayPackAsync()
        testScheduler.advanceUntilIdle()
        assertTrue(firstJob.isCompleted)
        assertEquals(1, bundledOpenCount.get())

        val errorState = manager.loadStateFlow.value
        assertTrue("Expected Error after first startup failure", errorState is HolidayPackLoadState.Error)
        assertEquals(HolidayPackErrorReason.IO_FAILURE, (errorState as HolidayPackLoadState.Error).reason)
        assertTrue(manager.queryHoliday(14040101) is HolidayLookupResult.Unavailable)
        try {
            manager.isOfficialHoliday(14040101)
            fail("isOfficialHoliday must never return false in Error state")
        } catch (_: IllegalStateException) {
            // Expected
        }

        // Now resolve transient failure and trigger controlled retry
        shouldFailBundledRead.set(false)
        val retryJob = container.retryOfficialHolidayPackLoadAsync()
        assertNotSame("Retry after Error must create a new Job", firstJob, retryJob)
        testScheduler.advanceUntilIdle()
        assertTrue(retryJob.isCompleted)
        assertEquals(2, bundledOpenCount.get())

        val readyState = manager.loadStateFlow.value
        assertTrue("Retry must transition manager to Ready", readyState is HolidayPackLoadState.Ready)
        assertTrue(manager.isOfficialHoliday(14040101))
        assertEquals(HolidayPackSource.BUNDLED_ASSET, (readyState as HolidayPackLoadState.Ready).pack.packSource)
    }

    @Test
    fun concurrentRetries_coalesceOntoSingleJobAndPreventDuplicateRecoveryExecution() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val shouldFailFirst = AtomicBoolean(true)
            val loadAttempts = AtomicInteger(0)
            val retryStartedLatch = CountDownLatch(1)
            val releaseRetryLatch = CountDownLatch(1)

            val container = AppContainer(
                context = context,
                applicationScope = scope,
                holidayPackManagerFactory = { appContext, calendarEngine ->
                    OfficialHolidayPackManager(
                        calendarEngine = calendarEngine,
                        storageDir = tempStorageDir,
                        bundledPackOpener = {
                            val attempt = loadAttempts.incrementAndGet()
                            if (attempt == 1 && shouldFailFirst.get()) {
                                throw IOException("Initial failure")
                            }
                            retryStartedLatch.countDown()
                            assertTrue(
                                "Timed out waiting for concurrent callers to queue behind single retry",
                                releaseRetryLatch.await(5, TimeUnit.SECONDS)
                            )
                            appContext.assets.open(OfficialHolidayPackManager.BUNDLED_ASSET_PATH)
                        },
                        ioDispatcher = Dispatchers.IO
                    )
                }
            )

            // 1. Fail first startup
            val firstJob = container.initializeOfficialHolidayPackAsync()
            firstJob.join()
            assertTrue(container.officialHolidayPackManager.loadStateFlow.value is HolidayPackLoadState.Error)
            assertEquals(1, loadAttempts.get())

            // 2. Launch 12 concurrent retry callers while the single retry is paused inside bundledPackOpener
            shouldFailFirst.set(false)
            val firstRetryJob = container.retryOfficialHolidayPackLoadAsync()
            assertTrue(retryStartedLatch.await(5, TimeUnit.SECONDS))

            val concurrentJobs = (1..12).map {
                async(Dispatchers.Default) {
                    container.retryOfficialHolidayPackLoadAsync()
                }
            }.awaitAll()

            for (job in concurrentJobs) {
                assertSame("All concurrent retries must coalesce onto the exact same in-flight Job", firstRetryJob, job)
            }

            releaseRetryLatch.countDown()
            firstRetryJob.join()

            assertEquals("Exactly 1 retry execution must have occurred (total 2 attempts)", 2, loadAttempts.get())
            assertTrue(container.officialHolidayPackManager.loadStateFlow.value is HolidayPackLoadState.Ready)
            assertTrue(container.officialHolidayPackManager.isOfficialHoliday(14040101))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun repeatedStartupAndRetryCalls_afterReady_doNotReExecuteLoad() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val loadCount = AtomicInteger(0)

        val container = AppContainer(
            context = context,
            applicationScope = CoroutineScope(SupervisorJob() + dispatcher),
            holidayPackManagerFactory = { appContext, calendarEngine ->
                OfficialHolidayPackManager(
                    calendarEngine = calendarEngine,
                    storageDir = tempStorageDir,
                    bundledPackOpener = {
                        loadCount.incrementAndGet()
                        appContext.assets.open(OfficialHolidayPackManager.BUNDLED_ASSET_PATH)
                    },
                    ioDispatcher = dispatcher
                )
            }
        )

        val initialJob = container.initializeOfficialHolidayPackAsync()
        testScheduler.advanceUntilIdle()
        assertTrue(initialJob.isCompleted)
        assertEquals(1, loadCount.get())
        assertTrue(container.officialHolidayPackManager.loadStateFlow.value is HolidayPackLoadState.Ready)

        // Repeated initialize and retry calls after Ready must be strict no-ops
        val secondJob = container.initializeOfficialHolidayPackAsync()
        val thirdJob = container.retryOfficialHolidayPackLoadAsync()
        testScheduler.advanceUntilIdle()

        assertSame(initialJob, secondJob)
        assertSame(initialJob, thirdJob)
        assertEquals("Load must NOT execute again once Ready", 1, loadCount.get())
    }

    @Test
    fun retryAfterRecoveryPending_completesDurableBackupRecoveryWhenTransientFailureResolves() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val backupPack = buildImportedPack(packVersion = "1406-retry-pending-v1", leapOverrides = emptyList())
        val backupBytes = HolidayPackParser.serializeToJson(backupPack, recomputePayloadHash = true)
            .toByteArray(StandardCharsets.UTF_8)

        val activeFile = File(tempStorageDir, OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME)
        val backupFile = File(
            tempStorageDir,
            "${OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME}${OfficialHolidayPackManager.BACKUP_SUFFIX}"
        )
        backupFile.writeBytes(backupBytes)

        val failRecoveryOnce = AtomicBoolean(true)
        val realStore = DefaultHolidayPackFileStore()
        val flakyStore = object : HolidayPackFileStore by realStore {
            override fun rename(from: File, to: File): Boolean {
                if (failRecoveryOnce.get() && from.name == backupFile.name && to.name == activeFile.name) {
                    return false
                }
                return realStore.rename(from, to)
            }

            override fun copyAndSync(source: File, destination: File, maxBytes: Int): ByteArray {
                if (failRecoveryOnce.get()) {
                    throw IOException("Transient disk failure during recovery")
                }
                return realStore.copyAndSync(source, destination, maxBytes)
            }
        }

        val container = AppContainer(
            context = context,
            applicationScope = CoroutineScope(SupervisorJob() + dispatcher),
            holidayPackManagerFactory = { appContext, calendarEngine ->
                OfficialHolidayPackManager(
                    calendarEngine = calendarEngine,
                    storageDir = tempStorageDir,
                    bundledPackOpener = {
                        appContext.assets.open(OfficialHolidayPackManager.BUNDLED_ASSET_PATH)
                    },
                    ioDispatcher = dispatcher,
                    fileStore = flakyStore
                )
            }
        )

        val firstJob = container.initializeOfficialHolidayPackAsync()
        testScheduler.advanceUntilIdle()
        assertTrue(firstJob.isCompleted)
        assertTrue(container.officialHolidayPackManager.loadStateFlow.value is HolidayPackLoadState.RecoveryPending)
        assertTrue("Healthy backup must remain intact while RecoveryPending", backupFile.exists())

        // Resolve transient disk failure and retry
        failRecoveryOnce.set(false)
        val retryJob = container.retryOfficialHolidayPackLoadAsync()
        assertNotSame(firstJob, retryJob)
        testScheduler.advanceUntilIdle()

        val finalState = container.officialHolidayPackManager.loadStateFlow.value
        assertTrue("Retry from RecoveryPending must recover to Ready", finalState is HolidayPackLoadState.Ready)
        assertEquals("1406-retry-pending-v1", (finalState as HolidayPackLoadState.Ready).pack.packVersion)
        assertTrue(activeFile.readBytes().contentEquals(backupBytes))
        assertFalse(backupFile.exists())
    }

    @Test
    fun bundledOfficialPack_remainsHealthyAndActiveWhenImportedPackIsInvalidOrUnauthorized() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val container = AppContainer(
            context = context,
            applicationScope = CoroutineScope(SupervisorJob() + dispatcher),
            holidayPackManagerFactory = { appContext, calendarEngine ->
                OfficialHolidayPackManager(
                    calendarEngine = calendarEngine,
                    storageDir = tempStorageDir,
                    bundledPackOpener = {
                        appContext.assets.open(OfficialHolidayPackManager.BUNDLED_ASSET_PATH)
                    },
                    ioDispatcher = dispatcher
                )
            }
        )

        container.initializeOfficialHolidayPackAsync()
        testScheduler.advanceUntilIdle()

        val manager = container.officialHolidayPackManager
        val bundledState = manager.loadStateFlow.value as HolidayPackLoadState.Ready
        assertEquals(HolidayPackSource.BUNDLED_ASSET, bundledState.pack.packSource)
        assertEquals("1404-1406-v1.0.0", bundledState.pack.packVersion)

        // 1. Attempt importing pack with unauthorized leapYearOverrides
        val unauthorizedPack = buildImportedPack(
            packVersion = "1407-unauth-override",
            coveredYears = listOf(1407),
            solarDateInt = 14070101,
            lunarDateInt = 14070115,
            leapOverrides = listOf(
                LeapYearOverride(
                    year = 1407,
                    isLeap = true,
                    trustLevel = CalendarTrustLevel.OVERRIDE_APPLIED,
                    sourceNote = "Unauthorized external override"
                )
            )
        )
        val unauthorizedBytes = HolidayPackParser.serializeToJson(unauthorizedPack, recomputePayloadHash = true)
            .toByteArray(StandardCharsets.UTF_8)
        try {
            manager.importFromStream(ByteArrayInputStream(unauthorizedBytes))
            fail("Expected UNAUTHORIZED_LEAP_YEAR_OVERRIDE")
        } catch (expected: HolidayPackValidationException) {
            assertEquals(HolidayPackErrorReason.UNAUTHORIZED_LEAP_YEAR_OVERRIDE, expected.reason)
        }

        // 2. Attempt importing corrupted JSON
        try {
            manager.importFromStream(ByteArrayInputStream("{broken-json".toByteArray(StandardCharsets.UTF_8)))
            fail("Expected MALFORMED_JSON")
        } catch (expected: HolidayPackValidationException) {
            assertEquals(HolidayPackErrorReason.MALFORMED_JSON, expected.reason)
        }

        // Verify bundled official pack remained 100% healthy, Ready, and authoritative
        val currentState = manager.loadStateFlow.value as HolidayPackLoadState.Ready
        assertEquals(HolidayPackSource.BUNDLED_ASSET, currentState.pack.packSource)
        assertEquals(HolidayPackAuthenticity.BUNDLED_APK_VERIFIED, currentState.pack.packAuthenticity)
        assertEquals("1404-1406-v1.0.0", currentState.pack.packVersion)
        assertTrue(manager.isOfficialHoliday(14040101))
        assertFalse(container.jalaliCalendarEngine.isLeapYear(1407))
    }

    private fun buildImportedPack(
        packVersion: String,
        coveredYears: List<Int> = listOf(1406),
        solarDateInt: Int = 14060101,
        lunarDateInt: Int = 14060114,
        leapOverrides: List<LeapYearOverride>
    ): OfficialHolidayPack = OfficialHolidayPack(
        schemaVersion = HolidayPackParser.SUPPORTED_SCHEMA_VERSION,
        packVersion = packVersion,
        provenance = HolidayPackProvenance(
            summaryFa = "بسته آزمایشی Startup و Retry",
            verificationStatus = "USER_IMPORTED_STARTUP_TEST",
            payloadHashCanonicalRule = HolidayPackParser.CANONICAL_HASH_RULE_V1,
            sources = listOf(
                HolidaySourceReference(
                    titleFa = "منبع آزمایشی",
                    url = "https://calendar.ut.ac.ir",
                    year = coveredYears.first(),
                    publishedDate = null,
                    verificationStatus = "USER_IMPORTED_STARTUP_TEST"
                )
            )
        ),
        sourceAuthority = "بسته وارداتی آزمایشی",
        officialSourceDocumentVersion = "STARTUP-DOC-1",
        officialSourceDocumentSha256 = null,
        packPayloadSha256 = "0".repeat(64),
        coveredYears = coveredYears,
        solarFixedHolidays = listOf(
            OfficialHolidayEntry(
                jalaliDateInt = solarDateInt,
                titleFa = "عید نوروز آزمایشی",
                calendarOrigin = HolidayCalendarOrigin.SOLAR_HIJRI_FIXED,
                trustLevel = HolidayTrustLevel.IMPORTED_UNVERIFIED,
                isLunarTentative = false,
                uncertaintyDays = 0,
                noteFa = "تعطیل ثابت شمسی",
                sourceAuthority = "بسته وارداتی آزمایشی"
            )
        ),
        lunarHijriHolidays = listOf(
            OfficialHolidayEntry(
                jalaliDateInt = lunarDateInt,
                titleFa = "مناسبت قمری آزمایشی",
                calendarOrigin = HolidayCalendarOrigin.LUNAR_HIJRI,
                trustLevel = HolidayTrustLevel.PROJECTED_LUNAR_TENTATIVE,
                isLunarTentative = true,
                uncertaintyDays = 1,
                noteFa = "تابع رؤیت هلال",
                sourceAuthority = "بسته وارداتی آزمایشی"
            )
        ),
        leapYearOverrides = leapOverrides,
        packSource = HolidayPackSource.IMPORTED_STORAGE,
        packAuthenticity = HolidayPackAuthenticity.IMPORTED_UNVERIFIED
    )
}
