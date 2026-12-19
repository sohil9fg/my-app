package com.hadafmand.app.ui.calendar

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.holidays.CalendarHolidayLayer
import com.hadafmand.app.core.holidays.HolidayPackDiffReport
import com.hadafmand.app.core.holidays.MonthlyCalendarCheckManager
import com.hadafmand.app.core.holidays.MonthlyCalendarCheckSettings
import com.hadafmand.app.core.prayer.DailyIslamicPrayerTimes
import com.hadafmand.app.core.prayer.IranianCity
import com.hadafmand.app.core.prayer.IslamicPrayerTimesEngine
import com.hadafmand.app.core.prayer.IslamicPrayerTimesRepository
import com.hadafmand.app.domain.calendar.CalendarDayDetail
import com.hadafmand.app.domain.calendar.JalaliMonthGrid
import com.hadafmand.app.domain.calendar.ManageCalendarUseCase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import com.hadafmand.app.core.storage.BoundedStreamReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.charset.StandardCharsets

enum class CalendarViewMode {
    MONTHLY,
    WEEKLY
}

data class CalendarUiState(
    val displayedYear: Int = 1404,
    val displayedMonth: Int = 7,
    val selectedDateJalaliInt: Int = 14040701,
    val viewMode: CalendarViewMode = CalendarViewMode.MONTHLY,
    val monthGrid: JalaliMonthGrid? = null,
    val selectedDayDetail: CalendarDayDetail? = null,
    val monthlyCheckSettings: MonthlyCalendarCheckSettings = MonthlyCalendarCheckSettings(),
    val pendingDiffReport: HolidayPackDiffReport? = null,
    val selectedPrayerCity: IranianCity = IslamicPrayerTimesEngine.DEFAULT_CITY,
    val selectedDayPrayerTimes: DailyIslamicPrayerTimes? = null,
    val monthlyPrayerTimes: List<DailyIslamicPrayerTimes> = emptyList(),
    val isBusy: Boolean = false,
    val statusMessageFa: String? = null,
    val errorMessageFa: String? = null
)

@OptIn(ExperimentalCoroutinesApi::class)
class CalendarViewModel(
    private val manageCalendarUseCase: ManageCalendarUseCase,
    private val monthlyCalendarCheckManager: MonthlyCalendarCheckManager,
    private val calendarEngine: JalaliCalendarEngine,
    private val schoolClock: SchoolClock,
    private val prayerTimesRepository: IslamicPrayerTimesRepository? = null
) : ViewModel() {

    private val initialToday = schoolClock.todayJalaliDate()
    private val yearMonthFlow = MutableStateFlow(initialToday.year to initialToday.month)
    private val selectedDateFlow = MutableStateFlow(initialToday.toInt())
    private val viewModeFlow = MutableStateFlow(CalendarViewMode.MONTHLY)
    private val isBusyFlow = MutableStateFlow(false)
    private val statusMessageFlow = MutableStateFlow<String?>(null)
    private val errorMessageFlow = MutableStateFlow<String?>(null)

    private val monthGridFlow = yearMonthFlow.flatMapLatest { (y, m) ->
        manageCalendarUseCase.observeMonthGrid(y, m)
    }

    private val selectedDayDetailFlow = selectedDateFlow.flatMapLatest { dateInt ->
        manageCalendarUseCase.observeDayDetail(dateInt)
    }

    private val metaFlow = combine(
        yearMonthFlow,
        selectedDateFlow,
        viewModeFlow
    ) { ym, selected, mode -> Triple(ym, selected, mode) }

    private val checkFlow = combine(
        monthlyCalendarCheckManager.settingsFlow,
        monthlyCalendarCheckManager.pendingDiffReport
    ) { settings, diff -> settings to diff }

    private val feedbackFlow = combine(
        isBusyFlow,
        statusMessageFlow,
        errorMessageFlow
    ) { busy, status, err -> Triple(busy, status, err) }

    private val prayerCityFlow = prayerTimesRepository?.selectedCityFlow
        ?: kotlinx.coroutines.flow.flowOf(IslamicPrayerTimesEngine.DEFAULT_CITY)
    private val prayerCacheVersionFlow = prayerTimesRepository?.cacheVersionFlow
        ?: kotlinx.coroutines.flow.flowOf(0L)

    private val prayerBundleFlow = combine(
        yearMonthFlow,
        selectedDateFlow,
        prayerCityFlow,
        prayerCacheVersionFlow
    ) { yearMonth, selectedDateInt, city, _ ->
        withContext(Dispatchers.IO) {
            val tzId = schoolClock.currentTimeZoneId()
            val selectedPrayer = prayerTimesRepository?.getPrayerTimesForJalaliDate(selectedDateInt, city, tzId)
                ?: IslamicPrayerTimesEngine.calculateForJalaliDate(selectedDateInt, city, calendarEngine, tzId)
            val monthStart = calendarEngine.createValidatedDate(yearMonth.first, yearMonth.second, 1).toInt()
            val monthDays = calendarEngine.daysInMonth(yearMonth.first, yearMonth.second)
            val monthPrayerTimes = prayerTimesRepository?.getPrayerTimesForJalaliMonth(
                year = yearMonth.first,
                month = yearMonth.second,
                city = city,
                timeZoneId = tzId
            ) ?: IslamicPrayerTimesEngine.calculateNextDays(monthStart, monthDays, city, calendarEngine, tzId)
            Triple(city, selectedPrayer, monthPrayerTimes)
        }
    }

    private val baseUiStateFlow = combine(
        metaFlow,
        monthGridFlow,
        selectedDayDetailFlow,
        checkFlow,
        feedbackFlow
    ) { (ym, selected, mode), grid, detail, (settings, diff), (busy, status, err) ->
        CalendarUiState(
            displayedYear = ym.first,
            displayedMonth = ym.second,
            selectedDateJalaliInt = selected,
            viewMode = mode,
            monthGrid = grid,
            selectedDayDetail = detail,
            monthlyCheckSettings = settings,
            pendingDiffReport = diff,
            isBusy = busy,
            statusMessageFa = status,
            errorMessageFa = err
        )
    }

    val uiState: StateFlow<CalendarUiState> = combine(
        baseUiStateFlow,
        prayerBundleFlow
    ) { base, (city, selectedPrayer, monthPrayerTimes) ->
        base.copy(
            selectedPrayerCity = city,
            selectedDayPrayerTimes = selectedPrayer,
            monthlyPrayerTimes = monthPrayerTimes
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = CalendarUiState(
            displayedYear = initialToday.year,
            displayedMonth = initialToday.month,
            selectedDateJalaliInt = initialToday.toInt()
        )
    )

    fun setViewMode(mode: CalendarViewMode) {
        viewModeFlow.value = mode
    }

    fun selectDate(jalaliDateInt: Int) {
        val parsed = calendarEngine.parseJalaliDateInt(jalaliDateInt)
        selectedDateFlow.value = jalaliDateInt
        yearMonthFlow.value = parsed.year to parsed.month
    }

    fun jumpToToday() {
        val today = schoolClock.todayJalaliDate()
        yearMonthFlow.value = today.year to today.month
        selectedDateFlow.value = today.toInt()
    }

    fun navigateMonth(delta: Int) {
        val (curY, curM) = yearMonthFlow.value
        var targetM = curM + delta
        var targetY = curY
        while (targetM > 12) {
            targetM -= 12
            targetY++
        }
        while (targetM < 1) {
            targetM += 12
            targetY--
        }
        val clampedY = targetY.coerceIn(1350, 1450)
        yearMonthFlow.value = clampedY to targetM
        val maxDay = calendarEngine.daysInMonth(clampedY, targetM)
        val prevDay = calendarEngine.parseJalaliDateInt(selectedDateFlow.value).day.coerceAtMost(maxDay)
        selectedDateFlow.value = calendarEngine.createValidatedDate(clampedY, targetM, prevDay).toInt()
    }

    fun addOverlayForSelectedDay(
        layer: CalendarHolidayLayer,
        title: String,
        notes: String? = null
    ) {
        val targetDate = selectedDateFlow.value
        runAction(
            successMessage = when (layer) {
                CalendarHolidayLayer.SCHOOL_CLOSURE -> "تعطیلی مدرسه در لایه ۲ ثبت شد (لایه تعطیلات رسمی دست‌نخورده ماند)."
                CalendarHolidayLayer.PERSONAL_FREE_DAY -> "روز آزاد شخصی در لایه ۳ ثبت شد."
                CalendarHolidayLayer.NATIONAL_OFFICIAL -> ""
            }
        ) {
            when (layer) {
                CalendarHolidayLayer.SCHOOL_CLOSURE ->
                    manageCalendarUseCase.addSchoolClosure(targetDate, title, notes)
                CalendarHolidayLayer.PERSONAL_FREE_DAY ->
                    manageCalendarUseCase.addPersonalFreeDay(targetDate, title, notes)
                CalendarHolidayLayer.NATIONAL_OFFICIAL ->
                    throw IllegalArgumentException("لایه تعطیلات رسمی کشور فقط‌خواندنی است.")
            }
        }
    }

    fun removeOverlay(overlayId: String) {
        runAction(successMessage = "رویداد لایه تقویم حذف شد.") {
            manageCalendarUseCase.removeOverlay(overlayId)
        }
    }

    fun setMonthlyCheckEnabled(enabled: Boolean) {
        runAction(
            successMessage = if (enabled) {
                "بررسی ماهانه اختیاری تقویم رسمی فعال شد (فقط در صورت اتصال و بدون جایگزینی خودکار)."
            } else {
                "بررسی ماهانه تقویم رسمی غیرفعال شد."
            }
        ) {
            monthlyCalendarCheckManager.setMonthlyCheckEnabled(enabled)
        }
    }

    fun previewOfficialHolidayPackFromUri(context: Context, uri: Uri) {
        runAction(successMessage = "بسته تقویم رسمی بررسی شد؛ لطفاً تغییرات را تأیید یا رد کنید.") {
            val rawJson = withContext(Dispatchers.IO) {
                context.applicationContext.contentResolver.openInputStream(uri)?.use { stream ->
                    val bytes = BoundedStreamReader.readBytesBounded(
                        input = stream,
                        maxBytes = 5L * 1024L * 1024L,
                        limitExceededMessageFa = "حجم فایل بسته تقویم بیش از حد مجاز است."
                    )
                    String(bytes, StandardCharsets.UTF_8)
                } ?: throw IllegalArgumentException("امکان خواندن فایل انتخاب‌شده وجود ندارد.")
            }
            monthlyCalendarCheckManager.evaluateCandidatePackJson(rawJson)
        }
    }

    fun approvePendingHolidayPack() {
        runAction(successMessage = "بسته تقویم رسمی جدید با تأیید شما نصب شد و لایه‌های ۲ و ۳ حفظ شدند.") {
            monthlyCalendarCheckManager.approveAndInstallPendingCandidate()
        }
    }

    fun dismissPendingHolidayPack() {
        monthlyCalendarCheckManager.dismissPendingCandidate()
    }

    fun selectPrayerCity(cityId: String) {
        val repo = prayerTimesRepository ?: return
        runAction(successMessage = "شهر اوقات شرعی به «${IslamicPrayerTimesEngine.findCityById(cityId).nameFa}» تغییر یافت.") {
            repo.setSelectedCity(cityId)
        }
    }

    fun syncDisplayedMonthPrayerTimesFromApi() {
        val repo = prayerTimesRepository ?: return
        runAction(successMessage = "") {
            val city = repo.getSelectedCity()
            val (year, month) = yearMonthFlow.value
            val count = repo.syncJalaliMonthFromAlAdhanApi(year, month, city)
            val daysInMonth = calendarEngine.daysInMonth(year, month)
            statusMessageFlow.value = if (count == daysInMonth) {
                "اوقات شرعی همهٔ $count روز این ماه از AlAdhan دریافت و برای استفاده آفلاین ذخیره شد."
            } else {
                "$count روز از $daysInMonth روز این ماه همگام شد؛ روزهای دیگر با محاسبه آفلاین نمایش داده می‌شوند."
            }
        }
    }

    fun dismissMessages() {
        statusMessageFlow.value = null
        errorMessageFlow.value = null
    }

    private fun runAction(successMessage: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            isBusyFlow.value = true
            statusMessageFlow.value = null
            errorMessageFlow.value = null
            try {
                block()
                if (successMessage.isNotEmpty()) {
                    statusMessageFlow.value = successMessage
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                errorMessageFlow.value = t.message ?: "خطا در انجام عملیات تقویم."
            } finally {
                isBusyFlow.value = false
            }
        }
    }

    companion object {
        fun factory(
            manageCalendarUseCase: ManageCalendarUseCase,
            monthlyCalendarCheckManager: MonthlyCalendarCheckManager,
            calendarEngine: JalaliCalendarEngine,
            schoolClock: SchoolClock,
            prayerTimesRepository: IslamicPrayerTimesRepository? = null
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return CalendarViewModel(
                    manageCalendarUseCase = manageCalendarUseCase,
                    monthlyCalendarCheckManager = monthlyCalendarCheckManager,
                    calendarEngine = calendarEngine,
                    schoolClock = schoolClock,
                    prayerTimesRepository = prayerTimesRepository
                ) as T
            }
        }
    }
}
