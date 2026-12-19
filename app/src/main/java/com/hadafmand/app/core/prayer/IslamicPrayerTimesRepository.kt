package com.hadafmand.app.core.prayer

import android.content.Context
import android.util.AtomicFile
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.hadafmand.app.core.calendar.GregorianDate
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.storage.BoundedStreamReader
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

private val Context.prayerTimesDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "hadafmand_prayer_times",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

/** Returns calendar times in Asia/Tehran, the canonical zone used by the API cache. */
fun interface AlAdhanCalendarFetcher {
    suspend fun fetchMonthJson(year: Int, month: Int, city: IranianCity): String
}

class IslamicPrayerTimesRepository(
    private val cacheDir: File,
    private val dataStore: DataStore<Preferences>,
    private val calendarEngine: JalaliCalendarEngine,
    private val apiFetcher: AlAdhanCalendarFetcher = defaultAlAdhanFetcher(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    constructor(
        context: Context,
        calendarEngine: JalaliCalendarEngine,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ) : this(
        cacheDir = File(context.applicationContext.filesDir, "prayer_times"),
        dataStore = context.applicationContext.prayerTimesDataStore,
        calendarEngine = calendarEngine,
        ioDispatcher = ioDispatcher
    )

    private object Keys {
        val SELECTED_CITY_ID = stringPreferencesKey("selected_prayer_city_id")
    }

    private val cacheFile: File get() = File(cacheDir, "prayer_cache_v1.json")
    private val cacheMutex = Mutex()
    private var cacheLoaded = false
    private val _cacheVersion = MutableStateFlow(0L)
    val cacheVersionFlow: StateFlow<Long> = _cacheVersion.asStateFlow()

    @Volatile
    private var inMemoryCache: Map<String, CachedPrayerEntry> = emptyMap()

    data class CachedPrayerEntry(val fajr: String, val dhuhr: String, val maghrib: String)

    val selectedCityFlow: Flow<IranianCity> = dataStore.data
        .catch { cause -> if (cause is IOException) emit(emptyPreferences()) else throw cause }
        .map { prefs -> IslamicPrayerTimesEngine.findCityById(prefs[Keys.SELECTED_CITY_ID]) }

    suspend fun setSelectedCity(cityId: String) = withContext(ioDispatcher) {
        val valid = IslamicPrayerTimesEngine.findCityById(cityId)
        dataStore.edit { prefs -> prefs[Keys.SELECTED_CITY_ID] = valid.id }
    }

    suspend fun getSelectedCity(): IranianCity = selectedCityFlow.first()

    /** Cold cache reads and JSON parsing always run off Main, including the first UI collection. */
    suspend fun getPrayerTimesForJalaliDate(
        jalaliDateInt: Int,
        city: IranianCity,
        timeZoneId: String = CACHE_TIME_ZONE_ID
    ): DailyIslamicPrayerTimes = withContext(ioDispatcher) {
        require(timeZoneId in VALID_TIME_ZONE_IDS) { "منطقه زمانی اوقات شرعی معتبر نیست." }
        cacheMutex.withLock { ensureCacheLoadedLocked() }
        val gDate = calendarEngine.jalaliToGregorian(calendarEngine.parseJalaliDateInt(jalaliDateInt))
        val cached = inMemoryCache[cacheKey(city.id, IslamicPrayerTimesEngine.formatIso(gDate))]
        if (cached != null) {
            DailyIslamicPrayerTimes(
                jalaliDateInt = jalaliDateInt,
                gregorianDateIso = IslamicPrayerTimesEngine.formatIso(gDate),
                cityId = city.id,
                cityNameFa = city.nameFa,
                fajrTime = convertCachedTime(cached.fajr, gDate, timeZoneId),
                dhuhrTime = convertCachedTime(cached.dhuhr, gDate, timeZoneId),
                maghribTime = convertCachedTime(cached.maghrib, gDate, timeZoneId),
                source = PrayerTimeSource.ALADHAN_API_CACHED
            )
        } else {
            IslamicPrayerTimesEngine.calculateForGregorianDate(gDate, jalaliDateInt, city, timeZoneId)
        }
    }

    suspend fun getNext30Days(
        startJalaliDateInt: Int,
        city: IranianCity,
        timeZoneId: String = CACHE_TIME_ZONE_ID
    ): List<DailyIslamicPrayerTimes> = withContext(ioDispatcher) {
        val startG = calendarEngine.jalaliToGregorian(calendarEngine.parseJalaliDateInt(startJalaliDateInt))
        (0 until 30).map { offset ->
            val gDate = IslamicPrayerTimesEngine.plusDays(startG, offset)
            getPrayerTimesForJalaliDate(calendarEngine.gregorianToJalali(gDate).toInt(), city, timeZoneId)
        }
    }

    suspend fun getPrayerTimesForJalaliMonth(
        year: Int,
        month: Int,
        city: IranianCity,
        timeZoneId: String = CACHE_TIME_ZONE_ID
    ): List<DailyIslamicPrayerTimes> = withContext(ioDispatcher) {
        val firstDay = calendarEngine.createValidatedDate(year, month, 1)
        val firstGregorian = calendarEngine.jalaliToGregorian(firstDay)
        (0 until calendarEngine.daysInMonth(year, month)).map { offset ->
            val gregorianDate = IslamicPrayerTimesEngine.plusDays(firstGregorian, offset)
            val jalaliDateInt = calendarEngine.gregorianToJalali(gregorianDate).toInt()
            getPrayerTimesForJalaliDate(jalaliDateInt, city, timeZoneId)
        }
    }

    suspend fun syncNext30DaysFromAlAdhanApi(
        startJalaliDateInt: Int,
        city: IranianCity
    ): Int = withContext(ioDispatcher) {
        val startG = calendarEngine.jalaliToGregorian(calendarEngine.parseJalaliDateInt(startJalaliDateInt))
        val dates = (0 until 30).map { IslamicPrayerTimesEngine.plusDays(startG, it) }
        syncDatesFromAlAdhanApi(dates, city)
    }

    suspend fun syncJalaliMonthFromAlAdhanApi(
        year: Int,
        month: Int,
        city: IranianCity
    ): Int = withContext(ioDispatcher) {
        val firstDay = calendarEngine.createValidatedDate(year, month, 1)
        val firstGregorian = calendarEngine.jalaliToGregorian(firstDay)
        val dates = (0 until calendarEngine.daysInMonth(year, month)).map {
            IslamicPrayerTimesEngine.plusDays(firstGregorian, it)
        }
        syncDatesFromAlAdhanApi(dates, city)
    }

    private suspend fun syncDatesFromAlAdhanApi(
        dates: List<GregorianDate>,
        city: IranianCity
    ): Int {
        val requestedDates = dates.map { IslamicPrayerTimesEngine.formatIso(it) }.toSet()
        val monthsToFetch = dates.map { it.year to it.month }.toCollection(linkedSetOf())
        val fetched = LinkedHashMap<String, CachedPrayerEntry>()
        // Fetch outside the merge lock so reads remain responsive; publish only after every fetch succeeds.
        for ((year, month) in monthsToFetch) {
            val parsed = parseAlAdhanMonthResponse(apiFetcher.fetchMonthJson(year, month, city))
            parsed.filterKeys { it in requestedDates }.forEach { (date, entry) ->
                fetched[cacheKey(city.id, date)] = entry
            }
        }
        if (fetched.isEmpty()) throw IOException("پاسخ معتبری از سرویس اوقات شرعی AlAdhan دریافت نشد.")
        cacheMutex.withLock {
            ensureCacheLoadedLocked()
            val merged = inMemoryCache + fetched
            persistCacheAtomically(merged)
            // Publish after durable save. Concurrent syncs merge against the latest committed cache.
            inMemoryCache = merged
            _cacheVersion.value = _cacheVersion.value + 1L
        }
        return fetched.size
    }

    private fun ensureCacheLoadedLocked() {
        if (cacheLoaded) return
        val loaded = runCatching {
            val atomic = AtomicFile(cacheFile)
            val text = atomic.openRead().use {
                String(BoundedStreamReader.readBytesBounded(it, MAX_API_RESPONSE_BYTES,
                    "حجم کش اوقات شرعی نامعتبر است."), StandardCharsets.UTF_8)
            }
            val root = JSONObject(text)
            buildMap {
                val keys = root.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val parts = key.split('|')
                    if (parts.size != 2 || parseIsoDate(parts[1]) == null) continue
                    val obj = root.optJSONObject(key) ?: continue
                    if (obj.optString("timeZoneId", CACHE_TIME_ZONE_ID) != CACHE_TIME_ZONE_ID) continue
                    val f = cleanTime(obj.optString("fajr")) ?: continue
                    val d = cleanTime(obj.optString("dhuhr")) ?: continue
                    val m = cleanTime(obj.optString("maghrib")) ?: continue
                    put(key, CachedPrayerEntry(f, d, m))
                }
            }
        }.getOrDefault(emptyMap())
        inMemoryCache = loaded
        cacheLoaded = true
    }

    private fun persistCacheAtomically(entries: Map<String, CachedPrayerEntry>) {
        if (!cacheDir.exists() && !cacheDir.mkdirs()) throw IOException("ذخیره اوقات شرعی ممکن نشد.")
        val root = JSONObject()
        entries.forEach { (key, value) ->
            root.put(key, JSONObject().apply {
                put("fajr", value.fajr)
                put("dhuhr", value.dhuhr)
                put("maghrib", value.maghrib)
                put("timeZoneId", CACHE_TIME_ZONE_ID)
            })
        }
        val payload = root.toString().toByteArray(StandardCharsets.UTF_8)
        if (payload.size > MAX_API_RESPONSE_BYTES) throw IOException("حجم کش اوقات شرعی بیش از سقف مجاز است.")
        val atomic = AtomicFile(cacheFile)
        val output = atomic.startWrite()
        try {
            output.write(payload)
            output.flush()
            output.fd.sync()
            atomic.finishWrite(output)
        } catch (error: Throwable) {
            atomic.failWrite(output)
            throw error
        }
    }

    private fun convertCachedTime(time: String, date: GregorianDate, targetZoneId: String): String {
        if (targetZoneId == CACHE_TIME_ZONE_ID) return time
        val parts = time.split(':')
        val source = GregorianCalendar(TimeZone.getTimeZone(CACHE_TIME_ZONE_ID)).apply {
            clear()
            isLenient = false
            set(date.year, date.month - 1, date.day, parts[0].toInt(), parts[1].toInt(), 0)
        }
        val target = GregorianCalendar(TimeZone.getTimeZone(targetZoneId)).apply { timeInMillis = source.timeInMillis }
        return String.format(Locale.US, "%02d:%02d", target.get(Calendar.HOUR_OF_DAY), target.get(Calendar.MINUTE))
    }

    private fun cacheKey(cityId: String, gregorianDateIso: String): String = "$cityId|$gregorianDateIso"

    companion object {
        const val ALADHAN_TEHRAN_METHOD_ID: Int = 7
        const val CACHE_TIME_ZONE_ID: String = "Asia/Tehran"
        private const val MAX_API_RESPONSE_BYTES: Long = 2L * 1024L * 1024L
        private val VALID_TIME_ZONE_IDS = TimeZone.getAvailableIDs().toSet() + setOf("UTC", "GMT")
        private val HHMM_REGEX = Regex("^[0-9]{2}:[0-9]{2}$")

        fun parseAlAdhanMonthResponse(rawJson: String): Map<String, CachedPrayerEntry> {
            val root = JSONObject(rawJson)
            if (root.has("code") && root.optInt("code") != 200) return emptyMap()
            val data = root.optJSONArray("data") ?: return emptyMap()
            return buildMap {
                for (index in 0 until data.length()) {
                    val day = data.optJSONObject(index) ?: continue
                    val zone = day.optJSONObject("meta")?.optString("timezone").orEmpty()
                    if (zone.isNotBlank() && zone != CACHE_TIME_ZONE_ID) continue
                    val timings = day.optJSONObject("timings") ?: continue
                    val rawDate = day.optJSONObject("date")?.optJSONObject("gregorian")?.optString("date").orEmpty()
                    val date = parseDdMmYyyyToIso(rawDate.trim()) ?: continue
                    val fajr = cleanTime(timings.optString("Fajr")) ?: continue
                    val dhuhr = cleanTime(timings.optString("Dhuhr")) ?: continue
                    val maghrib = cleanTime(timings.optString("Maghrib")) ?: continue
                    put(date, CachedPrayerEntry(fajr, dhuhr, maghrib))
                }
            }
        }

        private fun parseDdMmYyyyToIso(raw: String): String? {
            val parts = raw.split('-')
            if (parts.size != 3) return null
            val day = parts[0].toIntOrNull() ?: return null
            val month = parts[1].toIntOrNull() ?: return null
            val year = parts[2].toIntOrNull() ?: return null
            return validatedDate(year, month, day)?.let { IslamicPrayerTimesEngine.formatIso(it) }
        }

        private fun parseIsoDate(raw: String): GregorianDate? {
            val parts = raw.split('-')
            if (parts.size != 3) return null
            return validatedDate(parts[0].toIntOrNull() ?: return null,
                parts[1].toIntOrNull() ?: return null, parts[2].toIntOrNull() ?: return null)
        }

        private fun validatedDate(year: Int, month: Int, day: Int): GregorianDate? {
            if (year !in 1900..2200 || month !in 1..12 || day !in 1..31) return null
            return runCatching {
                GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
                    clear()
                    isLenient = false
                    set(year, month - 1, day, 12, 0, 0)
                }.timeInMillis
                GregorianDate(year, month, day)
            }.getOrNull()
        }

        private fun cleanTime(raw: String?): String? {
            val token = raw?.trim()?.substringBefore(' ') ?: return null
            if (!HHMM_REGEX.matches(token)) return null
            if (token.substring(0, 2).toInt() !in 0..23 || token.substring(3, 5).toInt() !in 0..59) return null
            return token
        }

        fun defaultAlAdhanFetcher(): AlAdhanCalendarFetcher = AlAdhanCalendarFetcher { year, month, city ->
            val url = String.format(Locale.US,
                "https://api.aladhan.com/v1/calendar/%d/%d?latitude=%.4f&longitude=%.4f&method=%d&timezonestring=Asia%%2FTehran",
                year, month, city.latitude, city.longitude, ALADHAN_TEHRAN_METHOD_ID)
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 15_000
                instanceFollowRedirects = false
                setRequestProperty("Accept", "application/json")
            }
            try {
                val code = connection.responseCode
                if (code !in 200..299) throw IOException("خطا در دریافت اوقات شرعی از AlAdhan (کد $code).")
                connection.inputStream.use {
                    String(BoundedStreamReader.readBytesBounded(it, MAX_API_RESPONSE_BYTES,
                        "حجم پاسخ سرویس اوقات شرعی بیش از حد مجاز است."), StandardCharsets.UTF_8)
                }
            } finally {
                connection.disconnect()
            }
        }
    }
}
