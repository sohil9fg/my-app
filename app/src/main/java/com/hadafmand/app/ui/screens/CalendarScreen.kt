package com.hadafmand.app.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.hadafmand.app.R
import com.hadafmand.app.core.calendar.JalaliDate
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.holidays.CalendarHolidayLayer
import com.hadafmand.app.core.prayer.IslamicPrayerTimesEngine
import com.hadafmand.app.domain.calendar.ResolvedDayCalendarStatus
import com.hadafmand.app.ui.calendar.CalendarUiState
import com.hadafmand.app.ui.calendar.CalendarViewMode

data class CalendarCallbacks(
    val onSelectViewMode: (CalendarViewMode) -> Unit,
    val onSelectDate: (Int) -> Unit,
    val onNavigateMonth: (Int) -> Unit,
    val onJumpToToday: () -> Unit,
    val onAddOverlay: (CalendarHolidayLayer, String, String?) -> Unit,
    val onRemoveOverlay: (String) -> Unit,
    val onSetMonthlyCheckEnabled: (Boolean) -> Unit,
    val onPreviewHolidayPackUri: (Uri) -> Unit,
    val onApprovePendingHolidayPack: () -> Unit,
    val onDismissPendingHolidayPack: () -> Unit,
    val onDismissMessages: () -> Unit,
    val onSelectPrayerCity: (String) -> Unit = {},
    val onSyncPrayerTimesApi: () -> Unit = {}
)

private val PERSIAN_MONTH_NAMES = listOf(
    "فروردین", "اردیبهشت", "خرداد", "تیر", "مرداد", "شهریور",
    "مهر", "آبان", "آذر", "دی", "بهمن", "اسفند"
)

@Composable
fun CalendarScreen(
    activeSchoolTimeZoneId: String = SchoolClock.DEFAULT_SCHOOL_TIMEZONE_ID,
    onOpenWeeklySchedule: (() -> Unit)? = null,
    calendarUiState: CalendarUiState? = null,
    calendarCallbacks: CalendarCallbacks? = null,
    modifier: Modifier = Modifier
) {
    val weekdays = listOf(
        R.string.weekday_sat,
        R.string.weekday_sun,
        R.string.weekday_mon,
        R.string.weekday_tue,
        R.string.weekday_wed,
        R.string.weekday_thu,
        R.string.weekday_fri
    )
    var showAddOverlayDialog by remember { mutableStateOf(false) }

    val holidayPackPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            calendarCallbacks?.onPreviewHolidayPackUri(uri)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .testTag("screen_calendar"),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 600.dp),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = stringResource(R.string.calendar_title),
                            style = MaterialTheme.typography.headlineMedium,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Text(
                            text = stringResource(R.string.calendar_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Public,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = activeSchoolTimeZoneId,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                }
            }

            // Feedback Banner
            if (calendarUiState?.statusMessageFa != null || calendarUiState?.errorMessageFa != null) {
                item {
                    val isError = calendarUiState.errorMessageFa != null
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = calendarUiState.errorMessageFa ?: calendarUiState.statusMessageFa.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { calendarCallbacks?.onDismissMessages() }) {
                                Text("بستن")
                            }
                        }
                    }
                }
            }

            // Interactive Jalali Calendar Card (or compact weekday strip in fallback tests)
            item {
                Card(
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        if (calendarUiState != null && calendarCallbacks != null) {
                            val monthName = PERSIAN_MONTH_NAMES.getOrElse(calendarUiState.displayedMonth - 1) { "" }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                IconButton(
                                    onClick = { calendarCallbacks.onNavigateMonth(-1) },
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("calendar_prev_month")
                                ) {
                                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "ماه قبل")
                                }
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text(
                                        text = "$monthName ${JalaliDate.toPersianDigits(calendarUiState.displayedYear.toString())}",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                    calendarUiState.monthGrid?.activePackVersion?.let { ver ->
                                        Text(
                                            text = "بسته تقویم رسمی: $ver",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = { calendarCallbacks.onNavigateMonth(1) },
                                    modifier = Modifier
                                        .size(48.dp)
                                        .testTag("calendar_next_month")
                                ) {
                                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = "ماه بعد")
                                }
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                FilterChip(
                                    selected = calendarUiState.viewMode == CalendarViewMode.MONTHLY,
                                    onClick = { calendarCallbacks.onSelectViewMode(CalendarViewMode.MONTHLY) },
                                    label = { Text("ماهانه") }
                                )
                                FilterChip(
                                    selected = calendarUiState.viewMode == CalendarViewMode.WEEKLY,
                                    onClick = { calendarCallbacks.onSelectViewMode(CalendarViewMode.WEEKLY) },
                                    label = { Text("هفتگی") }
                                )
                                Spacer(modifier = Modifier.weight(1f))
                                TextButton(onClick = calendarCallbacks.onJumpToToday) {
                                    Text("امروز")
                                }
                            }
                        }

                        // Weekday Header Strip
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            weekdays.forEachIndexed { index, labelRes ->
                                val isFriday = index == 6
                                Box(
                                    modifier = Modifier.weight(1f),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = stringResource(labelRes),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (isFriday) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }
                        }

                        // Interactive Jalali Day Cells
                        val grid = calendarUiState?.monthGrid
                        if (grid != null && calendarCallbacks != null) {
                            val cells: List<ResolvedDayCalendarStatus?> = buildList {
                                repeat(grid.leadingEmptyCells) { add(null) }
                                addAll(grid.days)
                                while (size % 7 != 0) add(null)
                            }
                            val weeks = cells.chunked(7)
                            val displayedWeeks = if (calendarUiState.viewMode == CalendarViewMode.WEEKLY) {
                                weeks.filter { week ->
                                    week.any { it?.jalaliDateInt == calendarUiState.selectedDateJalaliInt }
                                }.ifEmpty { weeks.take(1) }
                            } else {
                                weeks
                            }

                            displayedWeeks.forEach { weekRow ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    weekRow.forEach { dayStatus ->
                                        if (dayStatus == null) {
                                            Spacer(modifier = Modifier.weight(1f))
                                        } else {
                                            val isSelected = dayStatus.jalaliDateInt == calendarUiState.selectedDateJalaliInt
                                            val bg = when {
                                                isSelected -> MaterialTheme.colorScheme.primary
                                                dayStatus.isOfficialHoliday || dayStatus.isFriday ->
                                                    MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f)
                                                dayStatus.hasSchoolClosure ->
                                                    MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.7f)
                                                dayStatus.hasPersonalFreeDay ->
                                                    MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f)
                                                else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                                            }
                                            val fg = when {
                                                isSelected -> MaterialTheme.colorScheme.onPrimary
                                                dayStatus.isOfficialHoliday || dayStatus.isFriday -> MaterialTheme.colorScheme.error
                                                else -> MaterialTheme.colorScheme.onSurface
                                            }
                                            Column(
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .heightIn(min = 48.dp)
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .background(bg)
                                                    .then(
                                                        if (dayStatus.isToday && !isSelected) {
                                                            Modifier.border(
                                                                1.5.dp,
                                                                MaterialTheme.colorScheme.primary,
                                                                RoundedCornerShape(10.dp)
                                                            )
                                                        } else Modifier
                                                    )
                                                    .clickable { calendarCallbacks.onSelectDate(dayStatus.jalaliDateInt) }
                                                    .padding(vertical = 4.dp),
                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                verticalArrangement = Arrangement.Center
                                            ) {
                                                Text(
                                                    text = JalaliDate.toPersianDigits(dayStatus.date.day.toString()),
                                                    style = MaterialTheme.typography.labelLarge,
                                                    color = fg,
                                                    fontWeight = if (dayStatus.isToday || isSelected) FontWeight.Bold else FontWeight.Normal
                                                )
                                                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                                    if (dayStatus.examCount > 0) {
                                                        Box(Modifier.size(5.dp).clip(CircleShape).background(MaterialTheme.colorScheme.error))
                                                    }
                                                    if (dayStatus.assignmentCount > 0) {
                                                        Box(Modifier.size(5.dp).clip(CircleShape).background(MaterialTheme.colorScheme.tertiary))
                                                    }
                                                    if (dayStatus.classCount > 0) {
                                                        Box(Modifier.size(5.dp).clip(CircleShape).background(if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.primary))
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            // Legend
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("لایه ۱: تعطیل رسمی (قرمز)", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                                Text("لایه ۲: تعطیلی مدرسه", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
                                Text("لایه ۳: روز آزاد", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                            }
                        }
                    }
                }
            }

            // Selected Day 3-Tier Detail & Agenda Card
            if (calendarUiState?.selectedDayDetail != null && calendarCallbacks != null) {
                val detail = calendarUiState.selectedDayDetail
                val st = detail.status
                item(key = "selected_day_detail") {
                    Card(
                        shape = MaterialTheme.shapes.large,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("calendar_selected_day_card")
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "${st.weekday.persianName} ${st.date.toPersianDisplayString()}",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                OutlinedButton(
                                    onClick = { showAddOverlayDialog = true },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("calendar_btn_add_overlay")
                                ) {
                                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("ثبت تعطیلی / روز آزاد")
                                }
                            }

                            // Layer 1 (Read-Only Official)
                            st.officialHolidays.forEach { hol ->
                                Surface(
                                    color = MaterialTheme.colorScheme.errorContainer,
                                    shape = RoundedCornerShape(8.dp),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = "لایه ۱ (تعطیل رسمی — فقط‌خواندنی): ${hol.titleFa}" +
                                            if (hol.uncertaintyDays >= 1) " (قمری ±۱ روز)" else "",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        modifier = Modifier.padding(10.dp)
                                    )
                                }
                            }

                            // Layer 2 (School Closure)
                            st.schoolClosures.forEach { ovl ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(MaterialTheme.colorScheme.tertiaryContainer)
                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "لایه ۲ (تعطیلی مدرسه): ${ovl.title}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                                        modifier = Modifier.weight(1f)
                                    )
                                    IconButton(onClick = { calendarCallbacks.onRemoveOverlay(ovl.id) }) {
                                        Icon(Icons.Filled.Delete, contentDescription = "حذف تعطیلی مدرسه")
                                    }
                                }
                            }

                            // Layer 3 (Personal Free Day)
                            st.personalFreeDays.forEach { ovl ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(MaterialTheme.colorScheme.secondaryContainer)
                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "لایه ۳ (روز آزاد شخصی): ${ovl.title}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.weight(1f)
                                    )
                                    IconButton(onClick = { calendarCallbacks.onRemoveOverlay(ovl.id) }) {
                                        Icon(Icons.Filled.Delete, contentDescription = "حذف روز آزاد شخصی")
                                    }
                                }
                            }

                            HorizontalDivider()
                            Text(
                                text = "کلاس‌ها: ${JalaliDate.toPersianDigits(detail.classes.size.toString())} | " +
                                    "تکالیف: ${JalaliDate.toPersianDigits(detail.assignments.size.toString())} | " +
                                    "امتحانات: ${JalaliDate.toPersianDigits(detail.exams.size.toString())} | " +
                                    "مطالعه ثبت‌شده: ${JalaliDate.toPersianDigits(detail.studySessions.sumOf { it.focusedMinutes }.toString())} دقیقه",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            detail.classes.forEach { (session, subject) ->
                                val sh = session.startMinuteOfDay / 60
                                val sm = session.startMinuteOfDay % 60
                                Text(
                                    text = "• کلاس ${subject?.title ?: "درسی"} (${JalaliDate.toPersianDigits("%02d:%02d".format(sh, sm))})",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            detail.exams.forEach { exam ->
                                Text(
                                    text = "• امتحان: ${exam.title} (${exam.subjectNameSnapshot})",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                            detail.assignments.forEach { asg ->
                                Text(
                                    text = "• تکلیف: ${asg.title} (${asg.subjectNameSnapshot})",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }
                }
            }

            // Weekly Schedule Entry Card (Preserved Phase 3E testTags)
            if (onOpenWeeklySchedule != null) {
                item(key = "calendar_weekly_schedule_entry") {
                    Card(
                        shape = MaterialTheme.shapes.large,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("calendar_weekly_schedule_card")
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Surface(
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    modifier = Modifier.size(44.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(
                                            imageVector = Icons.Filled.Schedule,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.size(22.dp)
                                        )
                                    }
                                }
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        text = stringResource(R.string.calendar_weekly_schedule_card_title),
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = stringResource(R.string.calendar_weekly_schedule_card_subtitle),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            Button(
                                onClick = onOpenWeeklySchedule,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("calendar_btn_weekly_schedule")
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.CalendarMonth,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(stringResource(R.string.calendar_btn_weekly_schedule))
                            }
                        }
                    }
                }
            }

            // Optional Monthly Calendar Check & Official Pack SAF Import with Diff/Approval
            if (calendarUiState != null && calendarCallbacks != null) {
                item(key = "calendar_official_pack_controls") {
                    var showMonthlyPrayerTimes by remember { mutableStateOf(false) }
                    val prayer = calendarUiState.selectedDayPrayerTimes
                    Card(
                        shape = MaterialTheme.shapes.large,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("calendar_prayer_times_card")
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "اوقات شرعی (اسلامی) — ${calendarUiState.selectedPrayerCity.nameFa}",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            if (prayer != null) {
                                Text(
                                    text = prayer.source.labelFa,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    listOf(
                                        "نماز صبح" to prayer.fajrTime,
                                        "نماز ظهر" to prayer.dhuhrTime,
                                        "نماز مغرب / شب" to prayer.maghribTime
                                    ).forEach { (label, timeStr) ->
                                        Surface(
                                            shape = RoundedCornerShape(12.dp),
                                            color = MaterialTheme.colorScheme.secondaryContainer,
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Column(
                                                modifier = Modifier.padding(vertical = 10.dp, horizontal = 6.dp),
                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                verticalArrangement = Arrangement.spacedBy(4.dp)
                                            ) {
                                                Text(label, style = MaterialTheme.typography.labelSmall)
                                                Text(
                                                    text = timeStr,
                                                    style = MaterialTheme.typography.titleMedium,
                                                    fontWeight = FontWeight.Bold,
                                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                IslamicPrayerTimesEngine.IRANIAN_CITIES.forEach { city ->
                                    FilterChip(
                                        selected = city.id == calendarUiState.selectedPrayerCity.id,
                                        onClick = { calendarCallbacks.onSelectPrayerCity(city.id) },
                                        label = { Text(city.nameFa) }
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                OutlinedButton(
                                    onClick = { showMonthlyPrayerTimes = !showMonthlyPrayerTimes },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(if (showMonthlyPrayerTimes) "بستن اوقات این ماه" else "اوقات شرعی این ماه")
                                }
                                OutlinedButton(
                                    onClick = calendarCallbacks.onSyncPrayerTimesApi,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text("به‌روزرسانی AlAdhan")
                                }
                            }
                            if (showMonthlyPrayerTimes && calendarUiState.monthlyPrayerTimes.isNotEmpty()) {
                                HorizontalDivider()
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    calendarUiState.monthlyPrayerTimes.forEach { day ->
                                        val y = day.jalaliDateInt / 10000
                                        val m = (day.jalaliDateInt / 100) % 100
                                        val d = day.jalaliDateInt % 100
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Text(
                                                text = "$y/$m/$d",
                                                style = MaterialTheme.typography.bodySmall,
                                                fontWeight = FontWeight.Medium
                                            )
                                            Text(
                                                text = "صبح ${day.fajrTime}  |  ظهر ${day.dhuhrTime}  |  مغرب ${day.maghribTime}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Card(
                        shape = MaterialTheme.shapes.large,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text(
                                text = "به‌روزرسانی اختیاری بسته تقویم رسمی",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "بررسی ماهانه سبک (اختیاری، بدون جایگزینی خودکار)",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                    Text(
                                        text = "در این نسخه منبع آنلاین متصل نیست؛ برای به‌روزرسانی از ورود دستی فایل JSON استفاده کنید.",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Switch(
                                    checked = calendarUiState.monthlyCheckSettings.isEnabled,
                                    onCheckedChange = calendarCallbacks.onSetMonthlyCheckEnabled,
                                    modifier = Modifier.testTag("calendar_monthly_check_switch")
                                )
                            }
                            calendarUiState.monthlyCheckSettings.lastCheckSummary?.let { summary ->
                                Text(
                                    text = summary,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            OutlinedButton(
                                onClick = { holidayPackPickerLauncher.launch(arrayOf("application/json", "*/*")) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("calendar_btn_import_holiday_pack")
                            ) {
                                Icon(Icons.Filled.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("بررسی و وارد کردن فایل بسته تعطیلات (.json)")
                            }

                            calendarUiState.pendingDiffReport?.let { diff ->
                                HorizontalDivider()
                                Text(
                                    text = "پیش‌نمایش تغییرات: ${diff.currentPackVersion} ← ${diff.candidatePackVersion}",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    text = "افزوده‌شده: ${diff.addedHolidays.size} | حذف‌شده: ${diff.removedHolidays.size} | ویرایش‌شده: ${diff.modifiedHolidays.size} | قمری متغیر: ${diff.lunarUncertainHolidaysCount}",
                                    style = MaterialTheme.typography.bodySmall
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Button(
                                        onClick = calendarCallbacks.onApprovePendingHolidayPack,
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("تأیید و نصب")
                                    }
                                    OutlinedButton(
                                        onClick = calendarCallbacks.onDismissPendingHolidayPack,
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text("انصراف")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAddOverlayDialog && calendarCallbacks != null) {
        var selectedLayer by remember { mutableStateOf(CalendarHolidayLayer.SCHOOL_CLOSURE) }
        var titleText by remember { mutableStateOf("") }
        var noteText by remember { mutableStateOf("") }

        AlertDialog(
            onDismissRequest = { showAddOverlayDialog = false },
            title = { Text("ثبت رویداد لایه ۲ یا ۳") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = selectedLayer == CalendarHolidayLayer.SCHOOL_CLOSURE,
                            onClick = { selectedLayer = CalendarHolidayLayer.SCHOOL_CLOSURE },
                            label = { Text("لایه ۲: تعطیلی مدرسه") }
                        )
                        FilterChip(
                            selected = selectedLayer == CalendarHolidayLayer.PERSONAL_FREE_DAY,
                            onClick = { selectedLayer = CalendarHolidayLayer.PERSONAL_FREE_DAY },
                            label = { Text("لایه ۳: روز آزاد") }
                        )
                    }
                    OutlinedTextField(
                        value = titleText,
                        onValueChange = { titleText = it },
                        label = { Text("عنوان (مثلاً آلودگی هوا یا روز مرور)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = noteText,
                        onValueChange = { noteText = it },
                        label = { Text("توضیحات (اختیاری)") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (titleText.isNotBlank()) {
                            calendarCallbacks.onAddOverlay(selectedLayer, titleText, noteText.takeIf { it.isNotBlank() })
                            showAddOverlayDialog = false
                        }
                    }
                ) {
                    Text("ذخیره")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddOverlayDialog = false }) {
                    Text("لغو")
                }
            }
        )
    }
}
