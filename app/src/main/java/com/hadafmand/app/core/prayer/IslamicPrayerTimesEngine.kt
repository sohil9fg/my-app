package com.hadafmand.app.core.prayer

import com.hadafmand.app.core.calendar.GregorianDate
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin

data class IranianCity(
    val id: String,
    val nameFa: String,
    val latitude: Double,
    val longitude: Double
)

enum class PrayerTimeSource(val labelFa: String) {
    OFFLINE_TEHRAN_GEOPHYSICS("محاسبه آفلاین (مؤسسه ژئوفیزیک تهران)"),
    ALADHAN_API_CACHED("همگام‌سازی‌شده از AlAdhan API (روش تهران)")
}

/**
 * Islamic daily prayer schedule focused on the 3 main prayer times (Fajr / Dhuhr / Maghrib).
 */
data class DailyIslamicPrayerTimes(
    val jalaliDateInt: Int,
    val gregorianDateIso: String,
    val cityId: String,
    val cityNameFa: String,
    val fajrTime: String,
    val dhuhrTime: String,
    val maghribTime: String,
    val source: PrayerTimeSource
)

/**
 * Pure offline astronomical Islamic prayer-time calculator (API 24+ compatible, zero java.time)
 * using the official Institute of Geophysics, University of Tehran parameters:
 * - Fajr (نماز صبح): sun angle 17.7° below horizon
 * - Dhuhr (نماز ظهر): solar transit
 * - Maghrib (نماز مغرب / شب): sun angle 4.5° below horizon
 */
object IslamicPrayerTimesEngine {

    private const val TEHRAN_FAJR_ANGLE_DEG = 17.7
    private const val TEHRAN_MAGHRIB_ANGLE_DEG = 4.5

    val DEFAULT_CITY = IranianCity("tehran", "تهران", 35.6892, 51.3890)

    val IRANIAN_CITIES: List<IranianCity> = listOf(
        DEFAULT_CITY,
        IranianCity("mashhad", "مشهد", 36.2605, 59.6168),
        IranianCity("isfahan", "اصفهان", 32.6546, 51.6680),
        IranianCity("shiraz", "شیراز", 29.5918, 52.5837),
        IranianCity("tabriz", "تبریز", 38.0962, 46.2738),
        IranianCity("qom", "قم", 34.6416, 50.8746),
        IranianCity("karaj", "کرج", 35.8400, 50.9391),
        IranianCity("ahvaz", "اهواز", 31.3183, 48.6706),
        IranianCity("rasht", "رشت", 37.2808, 49.5832),
        IranianCity("kerman", "کرمان", 30.2839, 57.0834),
        IranianCity("yazd", "یزد", 31.8974, 54.3569),
        IranianCity("hamedan", "همدان", 34.7992, 48.5146),
        IranianCity("kermanshah", "کرمانشاه", 34.3142, 47.0650),
        IranianCity("urmia", "ارومیه", 37.5527, 45.0761),
        IranianCity("bandar_abbas", "بندرعباس", 27.1832, 56.2666)
    )

    fun findCityById(cityId: String?): IranianCity =
        IRANIAN_CITIES.firstOrNull { it.id == cityId } ?: DEFAULT_CITY

    fun formatIso(g: GregorianDate): String =
        String.format(Locale.US, "%04d-%02d-%02d", g.year, g.month, g.day)

    fun plusDays(g: GregorianDate, days: Int): GregorianDate {
        val cal = GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(g.year, g.month - 1, g.day, 12, 0, 0)
            add(Calendar.DAY_OF_MONTH, days)
        }
        return GregorianDate(
            year = cal.get(Calendar.YEAR),
            month = cal.get(Calendar.MONTH) + 1,
            day = cal.get(Calendar.DAY_OF_MONTH)
        )
    }

    fun calculateForJalaliDate(
        jalaliDateInt: Int,
        city: IranianCity,
        calendarEngine: JalaliCalendarEngine,
        timeZoneId: String = "Asia/Tehran"
    ): DailyIslamicPrayerTimes {
        val jDate = calendarEngine.parseJalaliDateInt(jalaliDateInt)
        val g = calendarEngine.jalaliToGregorian(jDate)
        return calculateForGregorianDate(
            gregorianDate = g,
            jalaliDateInt = jalaliDateInt,
            city = city,
            timeZoneId = timeZoneId
        )
    }

    fun calculateNextDays(
        startJalaliDateInt: Int,
        daysCount: Int,
        city: IranianCity,
        calendarEngine: JalaliCalendarEngine,
        timeZoneId: String = "Asia/Tehran"
    ): List<DailyIslamicPrayerTimes> {
        require(daysCount in 1..60) { "daysCount must be in 1..60" }
        val startG = calendarEngine.jalaliToGregorian(calendarEngine.parseJalaliDateInt(startJalaliDateInt))
        return (0 until daysCount).map { offset ->
            val gDate = plusDays(startG, offset)
            val jDate = calendarEngine.gregorianToJalali(gDate)
            calculateForGregorianDate(
                gregorianDate = gDate,
                jalaliDateInt = jDate.toInt(),
                city = city,
                timeZoneId = timeZoneId
            )
        }
    }

    fun calculateForGregorianDate(
        gregorianDate: GregorianDate,
        jalaliDateInt: Int,
        city: IranianCity,
        timeZoneId: String = "Asia/Tehran"
    ): DailyIslamicPrayerTimes {
        require(timeZoneId in TimeZone.getAvailableIDs().toSet() || timeZoneId == "UTC" || timeZoneId == "GMT") {
            "منطقه زمانی اوقات شرعی معتبر نیست."
        }
        require(city.latitude.isFinite() && city.latitude in -90.0..90.0 &&
            city.longitude.isFinite() && city.longitude in -180.0..180.0) { "مختصات شهر معتبر نیست." }
        val tz = TimeZone.getTimeZone(timeZoneId)
        val noonCal = GregorianCalendar(tz).apply {
            clear()
            isLenient = false
            set(gregorianDate.year, gregorianDate.month - 1, gregorianDate.day, 12, 0, 0)
        }
        val tzOffsetHours = tz.getOffset(noonCal.timeInMillis) / 3_600_000.0

        val jd = gregorianToJulianDate(gregorianDate.year, gregorianDate.month, gregorianDate.day) -
            city.longitude / (15.0 * 24.0)

        val dhuhrHours = computeMidDay(jd + 0.5) + tzOffsetHours - city.longitude / 15.0
        val fajrHours = computeSunAngleTime(jd + 5.0 / 24.0, city.latitude, TEHRAN_FAJR_ANGLE_DEG, isMorning = true) +
            tzOffsetHours - city.longitude / 15.0
        val maghribHours = computeSunAngleTime(jd + 18.0 / 24.0, city.latitude, TEHRAN_MAGHRIB_ANGLE_DEG, isMorning = false) +
            tzOffsetHours - city.longitude / 15.0

        return DailyIslamicPrayerTimes(
            jalaliDateInt = jalaliDateInt,
            gregorianDateIso = formatIso(gregorianDate),
            cityId = city.id,
            cityNameFa = city.nameFa,
            fajrTime = formatHours(fajrHours),
            dhuhrTime = formatHours(dhuhrHours),
            maghribTime = formatHours(maghribHours),
            source = PrayerTimeSource.OFFLINE_TEHRAN_GEOPHYSICS
        )
    }

    private fun gregorianToJulianDate(year: Int, month: Int, day: Int): Double {
        var y = year
        var m = month
        if (m <= 2) {
            y -= 1
            m += 12
        }
        val a = floor(y / 100.0)
        val b = 2.0 - a + floor(a / 4.0)
        return floor(365.25 * (y + 4716)) + floor(30.6001 * (m + 1)) + day + b - 1524.5
    }

    private fun sunPosition(jd: Double): Pair<Double, Double> {
        val d = jd - 2451545.0
        val g = fixAngle(357.529 + 0.98560028 * d)
        val q = fixAngle(280.459 + 0.98564736 * d)
        val l = fixAngle(q + 1.915 * sinDeg(g) + 0.020 * sinDeg(2.0 * g))
        val e = 23.439 - 0.00000036 * d
        val ra = atan2Deg(cosDeg(e) * sinDeg(l), cosDeg(l)) / 15.0
        val eqTime = q / 15.0 - fixHour(ra)
        val decl = asinDeg(sinDeg(e) * sinDeg(l))
        return decl to eqTime
    }

    private fun computeMidDay(jd: Double): Double {
        val (_, eqTime) = sunPosition(jd)
        return fixHour(12.0 - eqTime)
    }

    private fun computeSunAngleTime(
        jd: Double,
        latitude: Double,
        angleDeg: Double,
        isMorning: Boolean
    ): Double {
        val (decl, _) = sunPosition(jd)
        val noon = computeMidDay(jd)
        val numerator = -sinDeg(angleDeg) - sinDeg(decl) * sinDeg(latitude)
        val denominator = cosDeg(decl) * cosDeg(latitude)
        val cosH = (numerator / denominator).coerceIn(-1.0, 1.0)
        val hourAngle = acosDeg(cosH) / 15.0
        return if (isMorning) noon - hourAngle else noon + hourAngle
    }

    private fun formatHours(rawHours: Double): String {
        val fixed = fixHour(rawHours)
        val totalMinutes = (fixed * 60.0).roundToInt().coerceIn(0, 23 * 60 + 59)
        val h = totalMinutes / 60
        val m = totalMinutes % 60
        return String.format(Locale.US, "%02d:%02d", h, m)
    }

    private fun fixAngle(a: Double): Double {
        var r = a - 360.0 * floor(a / 360.0)
        if (r < 0.0) r += 360.0
        return r
    }

    private fun fixHour(h: Double): Double {
        var r = h - 24.0 * floor(h / 24.0)
        if (r < 0.0) r += 24.0
        return r
    }

    private fun sinDeg(d: Double): Double = sin(Math.toRadians(d))
    private fun cosDeg(d: Double): Double = cos(Math.toRadians(d))
    private fun asinDeg(x: Double): Double = Math.toDegrees(asin(x))
    private fun acosDeg(x: Double): Double = Math.toDegrees(acos(x))
    private fun atan2Deg(y: Double, x: Double): Double = Math.toDegrees(atan2(y, x))
}
