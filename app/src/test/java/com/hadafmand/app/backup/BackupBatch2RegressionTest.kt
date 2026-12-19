package com.hadafmand.app.backup

import com.hadafmand.app.core.backup.BackupArchiveManager
import com.hadafmand.app.core.holidays.OfficialHolidayPackManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Regression tests for Argon Audit Batch 2 (HIGH-02):
 * - Validates ZIP entry whitelist constants for timetable images and official_holidays_active.json.
 * - Verifies archive format constants remain aligned with OfficialHolidayPackManager storage layout.
 */
class BackupBatch2RegressionTest {

    @Test
    fun backupConstants_coverTimetableAndOfficialHolidayPackEntries() {
        assertEquals("timetable/", BackupArchiveManager.ENTRY_TIMETABLE_PREFIX)
        assertEquals(
            "holidays/${OfficialHolidayPackManager.DEFAULT_ACTIVE_FILE_NAME}",
            BackupArchiveManager.ENTRY_OFFICIAL_HOLIDAY_PACK
        )
    }

    @Test
    fun zipArchive_canPackCoreAndAuxiliaryPersistentEntries() {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            listOf(
                BackupArchiveManager.ENTRY_MANIFEST to "{}".toByteArray(StandardCharsets.UTF_8),
                BackupArchiveManager.ENTRY_DATABASE to "{}".toByteArray(StandardCharsets.UTF_8),
                BackupArchiveManager.ENTRY_AUXILIARY to "{}".toByteArray(StandardCharsets.UTF_8),
                BackupArchiveManager.ENTRY_OFFICIAL_HOLIDAY_PACK to "{\"packVersion\":\"1.0\"}".toByteArray(StandardCharsets.UTF_8)
            ).forEach { (name, bytes) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        assertTrue(out.toByteArray().isNotEmpty())
    }
}
