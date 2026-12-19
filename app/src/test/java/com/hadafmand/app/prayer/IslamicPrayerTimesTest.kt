package com.hadafmand.app.prayer

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.hadafmand.app.core.calendar.GregorianDate
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.prayer.IslamicPrayerTimesEngine
import com.hadafmand.app.core.prayer.IslamicPrayerTimesRepository
import com.hadafmand.app.core.prayer.PrayerTimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IslamicPrayerTimesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun offlineEngine_calculatesValidOrderedTehranPrayerTimes_summerAndWinter() {
        val winter = IslamicPrayerTimesEngine.calculateForGregorianDate(
            gregorianDate = GregorianDate(2026, 12, 21),
            jalaliDateInt = 14050930,
            city = IslamicPrayerTimesEngine.DEFAULT_CITY
        )
        assertTrue("Fajr must be before Dhuhr: $winter", winter.fajrTime < winter.dhuhrTime)
        assertTrue("Dhuhr must be before Maghrib: $winter", winter.dhuhrTime < winter.maghribTime)
        assertTrue("Tehran winter Fajr expected 05:00..06:10, got ${winter.fajrTime}", winter.fajrTime in "05:00".."06:10")
        assertTrue("Tehran winter Dhuhr expected 11:45..12:30, got ${winter.dhuhrTime}", winter.dhuhrTime in "11:45".."12:30")
        assertTrue("Tehran winter Maghrib expected 16:50..17:50, got ${winter.maghribTime}", winter.maghribTime in "16:50".."17:50")

        val summer = IslamicPrayerTimesEngine.calculateForGregorianDate(
            gregorianDate = GregorianDate(2026, 6, 21),
            jalaliDateInt = 14050331,
            city = IslamicPrayerTimesEngine.DEFAULT_CITY
        )
        assertTrue("Fajr must be before Dhuhr: $summer", summer.fajrTime < summer.dhuhrTime)
        assertTrue("Dhuhr must be before Maghrib: $summer", summer.dhuhrTime < summer.maghribTime)
        assertTrue("Tehran summer Fajr expected 02:45..04:15, got ${summer.fajrTime}", summer.fajrTime in "02:45".."04:15")
    }

    @Test
    fun offlineEngine_calculatesExactly30ConsecutiveDays() {
        val engine = JalaliCalendarEngine()
        val days = IslamicPrayerTimesEngine.calculateNextDays(
            startJalaliDateInt = 14050915,
            daysCount = 30,
            city = IslamicPrayerTimesEngine.findCityById("mashhad"),
            calendarEngine = engine
        )
        assertEquals(30, days.size)
        assertEquals("mashhad", days.first().cityId)
        assertEquals(PrayerTimeSource.OFFLINE_TEHRAN_GEOPHYSICS, days.first().source)
        days.forEach { d ->
            assertTrue(d.fajrTime < d.dhuhrTime && d.dhuhrTime < d.maghribTime)
        }
    }

    @Test
    fun alAdhanParser_stripsTimezoneSuffixesAndCachesOffline() = runBlocking {
        val sampleJson = """
            {
              "code": 200,
              "status": "OK",
              "data": [
                {
                  "timings": {
                    "Fajr": "05:31 (+0330)",
                    "Dhuhr": "12:02 (+0330)",
                    "Maghrib": "17:12 (+0330)"
                  },
                  "date": {
                    "gregorian": { "date": "06-12-2026" }
                  }
                }
              ]
            }
        """.trimIndent()

        val root = tempFolder.newFolder("prayer_repo")
        val ds = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            produceFile = { File(root, "prayer.preferences_pb") }
        )
        val engine = JalaliCalendarEngine()
        val repo = IslamicPrayerTimesRepository(
            cacheDir = File(root, "cache"),
            dataStore = ds,
            calendarEngine = engine,
            apiFetcher = { _, _, _ -> sampleJson }
        )

        val jDate = engine.gregorianToJalali(GregorianDate(2026, 12, 6)).toInt()
        val syncedCount = repo.syncNext30DaysFromAlAdhanApi(jDate, IslamicPrayerTimesEngine.DEFAULT_CITY)
        assertTrue(syncedCount >= 1)

        val loaded = repo.getPrayerTimesForJalaliDate(jDate, IslamicPrayerTimesEngine.DEFAULT_CITY)
        assertEquals(PrayerTimeSource.ALADHAN_API_CACHED, loaded.source)
        assertEquals("05:31", loaded.fajrTime)
        assertEquals("12:02", loaded.dhuhrTime)
        assertEquals("17:12", loaded.maghribTime)
    }
}
