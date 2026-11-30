package com.hadafmand.app.core.holidays

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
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
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Real filesystem & fault-injection crash recovery tests for [HolidayPackFileStore] and
 * [OfficialHolidayPackManager], covering rename failure -> Copy+Flush+Sync+SHA-256 Verify fallback,
 * copy failure preservation of healthy backups, multi-backup orphan discovery, quarantine of corrupted
 * active files, multi-point commit crash recovery, idempotent cleanup, and strict non-Ready guarantee
 * prior to verified disk durability.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HolidayPackRecoveryTest {

    private lateinit var context: Context
    private lateinit var engine: JalaliCalendarEngine
    private lateinit var tempStorageDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        engine = JalaliCalendarEngine()
        tempStorageDir = File(context.cacheDir, "holiday_recovery_test_${UUID.randomUUID()}").apply {
            mkdirs()
        }
    }

    @After
    fun tearDown() {
        tempStorageDir.deleteRecursively()
    }

    private fun activeFile(): File =
        File(tempStorageDir, OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME)

    private fun backupFile(): File =
        File(tempStorageDir, "${OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME}${OfficialHolidayPackManager.BACKUP_SUFFIX}")

    private fun tempFile(): File =
        File(tempStorageDir, "${OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME}${OfficialHolidayPackManager.TEMP_SUFFIX}")

    private fun journalFile(): File =
        File(tempStorageDir, "${OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME}${OfficialHolidayPackManager.JOURNAL_SUFFIX}")

    private fun quarantineFile(): File =
        File(tempStorageDir, "${OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME}${OfficialHolidayPackManager.QUARANTINE_SUFFIX}")

    private fun quarantineMetaFile(): File =
        File(tempStorageDir, "${OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME}${OfficialHolidayPackManager.QUARANTINE_META_SUFFIX}")

    private fun createManager(
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        fileStore: HolidayPackFileStore = DefaultHolidayPackFileStore()
    ): OfficialHolidayPackManager = OfficialHolidayPackManager(
        calendarEngine = engine,
        storageDir = tempStorageDir,
        bundledPackOpener = {
            context.assets.open(OfficialHolidayPackManager.BUNDLED_ASSET_PATH)
        },
        ioDispatcher = dispatcher,
        fileStore = fileStore
    )

    @Test
    fun backupRecovery_whenRenameFails_fallsBackToCopyFlushSyncAndSha256Verify_thenDeletesBackup() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val healthyPack = buildValidImportedPack(packVersion = "1406-copy-fallback-v1", solarDateInt = 14060101)
        val healthyBytes = serializePack(healthyPack)
        backupFile().writeBytes(healthyBytes)
        assertFalse(activeFile().exists())

        val realStore = DefaultHolidayPackFileStore()
        val copyInvocations = AtomicInteger(0)
        val backupDeletedBeforeActiveVerified = AtomicBoolean(false)

        val renameFailingStore = object : HolidayPackFileStore by realStore {
            override fun rename(from: File, to: File): Boolean {
                if (from.name == backupFile().name && to.name == activeFile().name) {
                    return false
                }
                return realStore.rename(from, to)
            }

            override fun copyAndSync(source: File, destination: File, maxBytes: Int): ByteArray {
                copyInvocations.incrementAndGet()
                return realStore.copyAndSync(source, destination, maxBytes)
            }

            override fun delete(file: File): Boolean {
                if (file.name == backupFile().name) {
                    // Backup must NEVER be deleted before activeFile exists with exact matching bytes!
                    if (!activeFile().exists() || !activeFile().readBytes().contentEquals(healthyBytes)) {
                        backupDeletedBeforeActiveVerified.set(true)
                    }
                }
                return realStore.delete(file)
            }
        }

        val manager = createManager(dispatcher, fileStore = renameFailingStore)
        val recovered = manager.loadActivePack()

        assertEquals("1406-copy-fallback-v1", recovered.packVersion)
        assertEquals(1, copyInvocations.get())
        assertFalse("Backup must not be deleted before active file is verified", backupDeletedBeforeActiveVerified.get())
        assertTrue("Active file must exist durably on disk after copy fallback", activeFile().exists())
        assertTrue("Active file bytes must match healthy backup exactly", activeFile().readBytes().contentEquals(healthyBytes))
        assertFalse("Backup must be deleted ONLY after verified active promotion", backupFile().exists())
        val state = manager.loadStateFlow.value
        assertTrue(state is HolidayPackLoadState.Ready)
        assertTrue((state as HolidayPackLoadState.Ready).notice?.recoveredFromBackup == true)
    }

    @Test
    fun backupRecovery_whenBothRenameAndCopyFail_preservesHealthyBackupAndPublishesRecoveryPendingNotReady() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val healthyPack = buildValidImportedPack(packVersion = "1406-preserve-backup-v1", solarDateInt = 14060101)
        val healthyBytes = serializePack(healthyPack)
        backupFile().writeBytes(healthyBytes)

        val realStore = DefaultHolidayPackFileStore()
        val bothFailingStore = object : HolidayPackFileStore by realStore {
            override fun rename(from: File, to: File): Boolean {
                if (from.name == backupFile().name && to.name == activeFile().name) {
                    return false
                }
                return realStore.rename(from, to)
            }

            override fun copyAndSync(source: File, destination: File, maxBytes: Int): ByteArray {
                // Simulate partial write followed by I/O failure
                destination.writeBytes(healthyBytes.copyOf(16))
                throw IOException("Simulated ENOSPC during fallback copy")
            }
        }

        val manager = createManager(dispatcher, fileStore = bothFailingStore)
        try {
            manager.loadActivePack()
            fail("Expected HolidayPackValidationException(IO_FAILURE) when durable recovery fails")
        } catch (expected: HolidayPackValidationException) {
            assertEquals(HolidayPackErrorReason.IO_FAILURE, expected.reason)
        }

        // Healthy backup MUST remain completely untouched on disk, partial active removed, NEVER Ready!
        assertTrue("Healthy backup must be preserved intact when copy fails", backupFile().exists())
        assertTrue("Healthy backup bytes must be untouched", backupFile().readBytes().contentEquals(healthyBytes))
        assertFalse("Partial unverified active file must be removed", activeFile().exists())
        assertNull("Active pack snapshot must remain null when durability failed", manager.getActivePackSnapshot())

        val state = manager.loadStateFlow.value
        assertTrue("State must be RecoveryPending (never Ready)", state is HolidayPackLoadState.RecoveryPending)
        val pending = state as HolidayPackLoadState.RecoveryPending
        assertEquals(backupFile().name, pending.backupFileName)
        assertEquals(HolidayPackParser.computeCanonicalPayloadSha256(healthyPack), pending.expectedPayloadSha256)

        val lookup = manager.queryHoliday(14060101)
        assertTrue("Lookup must be Unavailable while RecoveryPending", lookup is HolidayLookupResult.Unavailable)
        try {
            manager.isOfficialHoliday(14060101)
            fail("isOfficialHoliday must throw IllegalStateException during RecoveryPending")
        } catch (_: IllegalStateException) {
            // Expected
        }
    }

    @Test
    fun backupRecovery_whenPostWriteDiskCorruptionBreaksSha256_neverPublishesReadyAndPreservesBackup() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val healthyPack = buildValidImportedPack(packVersion = "1406-sha-verify-v1", solarDateInt = 14060101)
        val healthyBytes = serializePack(healthyPack)
        backupFile().writeBytes(healthyBytes)

        val realStore = DefaultHolidayPackFileStore()
        val silentCorruptionStore = object : HolidayPackFileStore by realStore {
            override fun rename(from: File, to: File): Boolean = false

            override fun copyAndSync(source: File, destination: File, maxBytes: Int): ByteArray {
                // Corrupt one byte silently on disk to prove post-copy SHA-256 re-verification catches it
                val corrupted = healthyBytes.copyOf()
                corrupted[corrupted.lastIndex - 2] =
                    if (corrupted[corrupted.lastIndex - 2] == 'a'.code.toByte()) 'b'.code.toByte() else 'a'.code.toByte()
                realStore.writeAndSync(destination, corrupted)
                return corrupted
            }
        }

        val manager = createManager(dispatcher, fileStore = silentCorruptionStore)
        try {
            manager.loadActivePack()
            fail("Expected IO_FAILURE when post-copy SHA-256 verification fails")
        } catch (expected: HolidayPackValidationException) {
            assertEquals(HolidayPackErrorReason.IO_FAILURE, expected.reason)
        }

        assertTrue(manager.loadStateFlow.value is HolidayPackLoadState.RecoveryPending)
        assertNull(manager.getActivePackSnapshot())
        assertTrue("Healthy backup must remain intact on SHA-256 verification failure", backupFile().exists())
        assertFalse("Corrupted active file must be deleted when SHA-256 fails", activeFile().exists())
    }

    @Test
    fun multipleOrphanBackups_inspectsAllCandidatesByRecencyBeforeCleanupAndCleansLegacyBakUuids() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val olderValidPack = buildValidImportedPack(packVersion = "1405-older-valid", solarDateInt = 14050101)
        val newestValidPack = buildValidImportedPack(packVersion = "1406-newest-valid", solarDateInt = 14060101)
        val olderValidBytes = serializePack(olderValidPack)
        val newestValidBytes = serializePack(newestValidPack)

        val olderOrphanBak = File(
            tempStorageDir,
            "${OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME}${OfficialHolidayPackManager.BACKUP_SUFFIX}.uuid-older"
        )
        val newestOrphanBak = File(
            tempStorageDir,
            "${OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME}${OfficialHolidayPackManager.BACKUP_SUFFIX}.uuid-newest"
        )
        val newestCorruptedBak = backupFile()

        olderOrphanBak.writeBytes(olderValidBytes)
        newestOrphanBak.writeBytes(newestValidBytes)
        newestCorruptedBak.writeText("{corrupted-latest-bak")

        // Timestamps: newestCorruptedBak (3000) > newestOrphanBak (2000) > olderOrphanBak (1000)
        // Manager must skip corrupted .bak, select newestOrphanBak BEFORE deleting anything, promote & verify it,
        // and only THEN remove all remaining .bak / .bak.<uuid> files.
        val timestamps = mapOf(
            olderOrphanBak.name to 1_000_000L,
            newestOrphanBak.name to 2_000_000L,
            newestCorruptedBak.name to 3_000_000L
        )
        val realStore = DefaultHolidayPackFileStore()
        val timestampedStore = object : HolidayPackFileStore by realStore {
            override fun lastModified(file: File): Long = timestamps[file.name] ?: realStore.lastModified(file)
        }

        val manager = createManager(dispatcher, fileStore = timestampedStore)
        val recovered = manager.loadActivePack()

        assertEquals("1406-newest-valid", recovered.packVersion)
        assertTrue(activeFile().exists())
        assertTrue(activeFile().readBytes().contentEquals(newestValidBytes))
        assertFalse("Corrupted deterministic .bak must be cleaned after verified recovery", newestCorruptedBak.exists())
        assertFalse("Promoted orphan .bak.<uuid> must be gone", newestOrphanBak.exists())
        assertFalse("Older orphan .bak.<uuid> must be cleaned after verified recovery", olderOrphanBak.exists())
    }

    @Test
    fun safeTempAndBackupCleanup_isIdempotentAcrossRepeatedStartupLoads() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val activePack = buildValidImportedPack(packVersion = "1406-idempotent-active", solarDateInt = 14060101)
        val activeBytes = serializePack(activePack)
        activeFile().writeBytes(activeBytes)

        val orphanTmp1 = File(tempStorageDir, "${OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME}.tmp.111")
        val orphanTmp2 = tempFile()
        val orphanBakUuid = File(tempStorageDir, "${OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME}.bak.222")
        orphanTmp1.writeText("{tmp1")
        orphanTmp2.writeText("{tmp2")
        journalFile().writeText("STAGING\n")
        orphanBakUuid.writeBytes(activeBytes)

        val manager = createManager(dispatcher)
        val firstLoad = manager.loadActivePack()
        assertEquals("1406-idempotent-active", firstLoad.packVersion)
        assertFalse(orphanTmp1.exists())
        assertFalse(orphanTmp2.exists())
        assertFalse(journalFile().exists())
        assertFalse(orphanBakUuid.exists())
        assertTrue(activeFile().exists())

        // Second & third invocations with already-clean directory must remain strictly idempotent
        val secondLoad = manager.loadActivePack()
        val thirdLoad = manager.loadActivePack()
        assertEquals(firstLoad, secondLoad)
        assertEquals(firstLoad, thirdLoad)
        assertTrue(activeFile().readBytes().contentEquals(activeBytes))
    }

    @Test
    fun corruptedActiveFile_isQuarantinedWithMetadataAndRecoversValidBackupOrBundledPack() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val corruptedActiveBytes = "{corrupted-json-payload".toByteArray(StandardCharsets.UTF_8)
        val validBackupPack = buildValidImportedPack(packVersion = "1405-backup-saved", solarDateInt = 14050101)
        val validBackupBytes = serializePack(validBackupPack)

        activeFile().writeBytes(corruptedActiveBytes)
        backupFile().writeBytes(validBackupBytes)

        val managerA = createManager(dispatcher)
        val recovered = managerA.loadActivePack()

        assertEquals("1405-backup-saved", recovered.packVersion)
        assertTrue("Active file must be restored from valid backup", activeFile().readBytes().contentEquals(validBackupBytes))
        assertTrue("Corrupted active file must be quarantined instead of blindly deleted", quarantineFile().exists())
        assertTrue(quarantineFile().readBytes().contentEquals(corruptedActiveBytes))
        assertTrue("Quarantine metadata file must record rejection reason", quarantineMetaFile().exists())
        assertTrue(quarantineMetaFile().readText().contains(HolidayPackErrorReason.MALFORMED_JSON.name))
        val readyA = managerA.loadStateFlow.value as HolidayPackLoadState.Ready
        assertEquals(HolidayPackErrorReason.MALFORMED_JSON, readyA.notice?.reason)
        assertEquals(quarantineFile().name, readyA.notice?.quarantinedFileName)
        assertTrue(readyA.notice?.recoveredFromBackup == true)
    }

    @Test
    fun crashRecovery_handlesEveryCommitStageCleanly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val v1Pack = buildValidImportedPack(packVersion = "1405-commit-v1", solarDateInt = 14050101)
        val v2Pack = buildValidImportedPack(packVersion = "1406-commit-v2", solarDateInt = 14060101)
        val v1Bytes = serializePack(v1Pack)
        val v2Bytes = serializePack(v2Pack)

        // Crash Point 1: During STAGING (active=v1 intact, .tmp=partial, .journal=STAGING) -> keep v1, clean staging
        activeFile().writeBytes(v1Bytes)
        tempFile().writeText("{partial-v2")
        journalFile().writeText("STAGING\n")
        val afterStage1Crash = createManager(dispatcher).loadActivePack()
        assertEquals("1405-commit-v1", afterStage1Crash.packVersion)
        assertTrue(activeFile().readBytes().contentEquals(v1Bytes))
        assertFalse(tempFile().exists())
        assertFalse(journalFile().exists())

        // Crash Point 2: Mid-COMMITTING (active moved to .bak=v1, active missing, .tmp=v2, .journal=COMMITTING) -> recover v1
        assertTrue(activeFile().delete())
        backupFile().writeBytes(v1Bytes)
        tempFile().writeBytes(v2Bytes)
        journalFile().writeText("COMMITTING\n")
        val afterStage2Crash = createManager(dispatcher).loadActivePack()
        assertEquals("1405-commit-v1", afterStage2Crash.packVersion)
        assertTrue(activeFile().readBytes().contentEquals(v1Bytes))
        assertFalse(backupFile().exists())
        assertFalse(tempFile().exists())
        assertFalse(journalFile().exists())

        // Crash Point 3: Post-rename before cleanup (active=v2 valid, .bak=v1 still on disk, .journal=COMMITTING) -> keep v2, clean .bak/.journal
        activeFile().writeBytes(v2Bytes)
        backupFile().writeBytes(v1Bytes)
        journalFile().writeText("COMMITTING\n")
        val afterStage3Crash = createManager(dispatcher).loadActivePack()
        assertEquals("1406-commit-v2", afterStage3Crash.packVersion)
        assertTrue(activeFile().readBytes().contentEquals(v2Bytes))
        assertFalse(backupFile().exists())
        assertFalse(journalFile().exists())
    }

    private fun serializePack(pack: OfficialHolidayPack): ByteArray =
        HolidayPackParser.serializeToJson(pack, recomputePayloadHash = true)
            .toByteArray(StandardCharsets.UTF_8)

    private fun buildValidImportedPack(
        packVersion: String,
        solarDateInt: Int
    ): OfficialHolidayPack {
        val year = solarDateInt / 10_000
        return OfficialHolidayPack(
            schemaVersion = HolidayPackParser.SUPPORTED_SCHEMA_VERSION,
            packVersion = packVersion,
            provenance = HolidayPackProvenance(
                summaryFa = "بسته بازیابی آزمایشی",
                verificationStatus = "USER_IMPORTED_RECOVERY_TEST",
                payloadHashCanonicalRule = HolidayPackParser.CANONICAL_HASH_RULE_V1,
                sources = listOf(
                    HolidaySourceReference(
                        titleFa = "منبع آزمایشی بازیابی",
                        url = "https://calendar.ut.ac.ir",
                        year = year,
                        publishedDate = null,
                        verificationStatus = "USER_IMPORTED_RECOVERY_TEST"
                    )
                )
            ),
            sourceAuthority = "بسته وارداتی آزمایشی",
            officialSourceDocumentVersion = "REC-DOC-1",
            officialSourceDocumentSha256 = null,
            packPayloadSha256 = "0".repeat(64),
            coveredYears = listOf(year),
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
                    jalaliDateInt = year * 10_000 + 115,
                    titleFa = "مناسبت قمری آزمایشی",
                    calendarOrigin = HolidayCalendarOrigin.LUNAR_HIJRI,
                    trustLevel = HolidayTrustLevel.PROJECTED_LUNAR_TENTATIVE,
                    isLunarTentative = true,
                    uncertaintyDays = 1,
                    noteFa = "تابع رؤیت هلال",
                    sourceAuthority = "بسته وارداتی آزمایشی"
                )
            ),
            leapYearOverrides = emptyList(),
            packSource = HolidayPackSource.IMPORTED_STORAGE,
            packAuthenticity = HolidayPackAuthenticity.IMPORTED_UNVERIFIED
        )
    }
}
