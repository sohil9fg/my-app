package com.hadafmand.app.stage1

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.hadafmand.app.core.calendar.GregorianDate
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.prayer.AlAdhanCalendarFetcher
import com.hadafmand.app.core.prayer.IslamicPrayerTimesEngine
import com.hadafmand.app.core.prayer.IslamicPrayerTimesRepository
import com.hadafmand.app.core.prayer.PrayerTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PrayerM3RegressionTest {
    @get:Rule val folder = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val engine = JalaliCalendarEngine()
    private val city = IslamicPrayerTimesEngine.DEFAULT_CITY

    @After fun tearDown() { scope.cancel() }

    private fun repository(name: String, fetcher: AlAdhanCalendarFetcher): IslamicPrayerTimesRepository {
        val root = folder.newFolder(name)
        return IslamicPrayerTimesRepository(File(root, "cache"),
            PreferenceDataStoreFactory.create(scope = scope) { File(root, "prefs.preferences_pb") }, engine, fetcher)
    }

    private fun monthJson(year: Int, month: Int): String {
        val calendar = GregorianCalendar(TimeZone.getTimeZone("UTC")).apply { set(year, month - 1, 1) }
        return JSONObject().put("code", 200).put("data", JSONArray().apply {
            for (day in 1..calendar.getActualMaximum(java.util.Calendar.DAY_OF_MONTH)) {
                put(dayJson(String.format(Locale.US, "%02d-%02d-%04d", day, month, year)))
            }
        }).toString()
    }

    private fun dayJson(date: String, fajr: String = "05:31 (+0330)", dhuhr: String = "12:02 (+0330)",
                        maghrib: String = "17:12 (+0330)"): JSONObject = JSONObject()
        .put("timings", JSONObject().put("Fajr", fajr).put("Dhuhr", dhuhr).put("Maghrib", maghrib))
        .put("date", JSONObject().put("gregorian", JSONObject().put("date", date)))
        .put("meta", JSONObject().put("timezone", "Asia/Tehran"))

    @Test fun thirtyDaySyncSpanningThreeMonthsFetchesFebruaryAndReportsExactlyThirtyDays() = runBlocking {
        val calls = Collections.synchronizedList(mutableListOf<Pair<Int, Int>>())
        val repo = repository("three_months") { year, month, _ -> calls += year to month; monthJson(year, month) }
        val start = engine.gregorianToJalali(GregorianDate(2027, 1, 31)).toInt()
        assertEquals(30, repo.syncNext30DaysFromAlAdhanApi(start, city))
        assertEquals(listOf(2027 to 1, 2027 to 2, 2027 to 3), calls.toList())
        val days = repo.getNext30Days(start, city)
        assertEquals("2027-03-01", days.last().gregorianDateIso)
        assertTrue(days.all { it.source == PrayerTimeSource.ALADHAN_API_CACHED })
    }

    @Test fun displayedJalaliMonthUsesItsExactLengthAndSyncsOnlyItsDates() = runBlocking {
        val calls = Collections.synchronizedList(mutableListOf<Pair<Int, Int>>())
        val repo = repository("jalali_month") { year, month, _ ->
            calls += year to month
            monthJson(year, month)
        }
        val year = 1404
        val month = 7
        val expectedDays = engine.daysInMonth(year, month)

        assertEquals(expectedDays, repo.syncJalaliMonthFromAlAdhanApi(year, month, city))
        val times = repo.getPrayerTimesForJalaliMonth(year, month, city)

        assertEquals(expectedDays, times.size)
        assertEquals(year * 10_000 + month * 100 + 1, times.first().jalaliDateInt)
        assertEquals(year * 10_000 + month * 100 + expectedDays, times.last().jalaliDateInt)
        assertTrue(times.all { it.jalaliDateInt / 10_000 == year && it.jalaliDateInt / 100 % 100 == month })
        assertTrue(times.all { it.source == PrayerTimeSource.ALADHAN_API_CACHED })
        val expectedGregorianMonths = (0 until expectedDays).map { offset ->
            val firstGregorian = engine.jalaliToGregorian(engine.createValidatedDate(year, month, 1))
            val gregorian = IslamicPrayerTimesEngine.plusDays(firstGregorian, offset)
            gregorian.year to gregorian.month
        }.toSet()
        assertEquals(expectedGregorianMonths, calls.toSet())
    }

    @Test fun cachedTimesConvertToRequestedTimezoneAndInvalidZoneIsRejected() = runBlocking {
        val repo = repository("zone") { year, month, _ -> monthJson(year, month) }
        val date = engine.gregorianToJalali(GregorianDate(2026, 12, 6)).toInt()
        repo.syncNext30DaysFromAlAdhanApi(date, city)
        val tehran = repo.getPrayerTimesForJalaliDate(date, city)
        val utc = repo.getPrayerTimesForJalaliDate(date, city, "UTC")
        assertEquals("05:31", tehran.fajrTime)
        assertEquals("02:01", utc.fajrTime)
        assertEquals("08:32", utc.dhuhrTime)
        assertEquals("13:42", utc.maghribTime)
        assertEquals(PrayerTimeSource.ALADHAN_API_CACHED, utc.source)
        try {
            repo.getPrayerTimesForJalaliDate(date, city, "invalid/timezone")
            org.junit.Assert.fail("Invalid zone must not silently become GMT")
        } catch (_: IllegalArgumentException) { }
    }

    @Test fun concurrentCitySyncsMergeLatestCommittedCacheAndSurviveColdReload() = runBlocking {
        val enteredA = CompletableDeferred<Unit>()
        val enteredB = CompletableDeferred<Unit>()
        val root = folder.newFolder("concurrent")
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) { File(root, "prefs.preferences_pb") }
        val fetcher = AlAdhanCalendarFetcher { year, month, selected ->
            if (selected.id == "tehran") { enteredA.complete(Unit); enteredB.await() }
            else { enteredB.complete(Unit); enteredA.await() }
            monthJson(year, month)
        }
        val repo = IslamicPrayerTimesRepository(File(root, "cache"), dataStore, engine, fetcher)
        val start = engine.gregorianToJalali(GregorianDate(2027, 1, 1)).toInt()
        val other = IslamicPrayerTimesEngine.findCityById("mashhad")
        val first = async(Dispatchers.Default) { repo.syncNext30DaysFromAlAdhanApi(start, city) }
        val second = async(Dispatchers.Default) { repo.syncNext30DaysFromAlAdhanApi(start, other) }
        assertEquals(30, first.await()); assertEquals(30, second.await())
        val cold = IslamicPrayerTimesRepository(File(root, "cache"), dataStore, engine,
            AlAdhanCalendarFetcher { _, _, _ -> error("No network needed for cold cached reads") })
        assertEquals(PrayerTimeSource.ALADHAN_API_CACHED, cold.getPrayerTimesForJalaliDate(start, city).source)
        assertEquals(PrayerTimeSource.ALADHAN_API_CACHED, cold.getPrayerTimesForJalaliDate(start, other).source)
        assertEquals(2L, repo.cacheVersionFlow.value)
    }

    @Test fun parserRejectsImpossibleDatesTimesAndWrongZoneButAcceptsLeapDayAndSuffixes() {
        val json = JSONObject().put("data", JSONArray()
            .put(dayJson("29-02-2027"))
            .put(dayJson("31-04-2027"))
            .put(dayJson("01-03-2027", fajr = "24:00"))
            .put(dayJson("02-03-2027", dhuhr = "12:99"))
            .put(dayJson("03-03-2027").put("meta", JSONObject().put("timezone", "UTC")))
            .put(dayJson("29-02-2028")))
        val parsed = IslamicPrayerTimesRepository.parseAlAdhanMonthResponse(json.toString())
        assertEquals(setOf("2028-02-29"), parsed.keys)
        assertEquals("05:31", parsed.getValue("2028-02-29").fajr)
    }

    @Test fun failedSyncDoesNotPublishOrOverwriteAnEarlierCache() = runBlocking {
        var shouldFail = false
        val repo = repository("failed") { year, month, _ ->
            if (shouldFail) throw java.io.IOException("Network interrupted")
            monthJson(year, month)
        }
        val start = engine.gregorianToJalali(GregorianDate(2027, 1, 1)).toInt()
        repo.syncNext30DaysFromAlAdhanApi(start, city)
        shouldFail = true
        try { repo.syncNext30DaysFromAlAdhanApi(start, city); org.junit.Assert.fail("Expected network failure") }
        catch (_: java.io.IOException) { }
        assertEquals(1L, repo.cacheVersionFlow.value)
        assertEquals(PrayerTimeSource.ALADHAN_API_CACHED, repo.getPrayerTimesForJalaliDate(start, city).source)
    }
}
