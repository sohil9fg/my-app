package com.hadafmand.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.LocalFireDepartment
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.School
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.TaskAlt
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.hadafmand.app.R
import com.hadafmand.app.core.calendar.JalaliDate
import com.hadafmand.app.ui.home.HomeDashboardUiState
import com.hadafmand.app.ui.navigation.HadafmandDestination

@Composable
fun HomeScreen(
    onNavigateToTab: (HadafmandDestination) -> Unit,
    dashboardState: HomeDashboardUiState? = null,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .testTag("screen_home"),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 600.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Top Brand & Date Header
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        val greeting = dashboardState?.studentName?.takeIf { it.isNotBlank() }
                            ?.let { "سلام، $it" }
                            ?: stringResource(R.string.app_name)
                        Text(
                            text = greeting,
                            style = MaterialTheme.typography.headlineMedium,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        val subtitle = if (dashboardState != null && dashboardState.todayDisplayFa.isNotBlank()) {
                            "${dashboardState.todayWeekdayFa} ${dashboardState.todayDisplayFa}"
                        } else {
                            stringResource(R.string.app_subtitle)
                        }
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.LocalFireDepartment,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = if (dashboardState != null) {
                                    "${JalaliDate.toPersianDigits(dashboardState.streakDays.toString())} روز"
                                } else {
                                    "آفلاین"
                                },
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                }
            }

            // Optional Holiday / School Closure Status Banner
            if (dashboardState?.dayStatusBannerFa != null) {
                item {
                    Card(
                        shape = MaterialTheme.shapes.medium,
                        colors = CardDefaults.cardColors(
                            containerColor = if (dashboardState.isSchoolOffDay) {
                                MaterialTheme.colorScheme.tertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.secondaryContainer
                            }
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("home_day_status_banner")
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.CalendarMonth,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                            Text(
                                text = dashboardState.dayStatusBannerFa,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                        }
                    }
                }
            }

            // Hero Welcome & Live Study Progress Card
            item {
                Card(
                    shape = MaterialTheme.shapes.large,
                    elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(188.dp)
                    ) {
                        AsyncImage(
                            model = R.drawable.img_study_hero_1795968573852,
                            contentDescription = stringResource(R.string.home_banner_cd),
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(
                                    Brush.verticalGradient(
                                        colors = listOf(
                                            Color.Black.copy(alpha = 0.25f),
                                            Color.Black.copy(alpha = 0.80f)
                                        )
                                    )
                                )
                        )
                        Column(
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Surface(
                                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.92f),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.phase_one_badge),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                )
                            }
                            if (dashboardState != null && dashboardState.isReady) {
                                val progress = if (dashboardState.dailyTargetMinutes > 0) {
                                    (dashboardState.todayFocusedMinutes.toFloat() / dashboardState.dailyTargetMinutes.toFloat())
                                        .coerceIn(0f, 1f)
                                } else 0f
                                Text(
                                    text = "مطالعه امروز: ${JalaliDate.toPersianDigits(dashboardState.todayFocusedMinutes.toString())} از ${JalaliDate.toPersianDigits(dashboardState.dailyTargetMinutes.toString())} دقیقه",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = Color.White
                                )
                                LinearProgressIndicator(
                                    progress = { progress },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(8.dp)
                                        .clip(RoundedCornerShape(4.dp)),
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    trackColor = Color.White.copy(alpha = 0.25f)
                                )
                                val nextClassText = dashboardState.nextClassLabelFa
                                    ?: if (dashboardState.isSchoolOffDay) "امروز کلاس عادی مدرسه برگزار نمی‌شود" else "کلاسی برای امروز ثبت نشده است"
                                Text(
                                    text = nextClassText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color.White.copy(alpha = 0.92f)
                                )
                            } else {
                                Text(
                                    text = stringResource(R.string.home_greeting_title),
                                    style = MaterialTheme.typography.titleLarge,
                                    color = Color.White
                                )
                                Text(
                                    text = stringResource(R.string.home_greeting_body),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color.White.copy(alpha = 0.92f)
                                )
                            }
                        }
                    }
                }
            }

            // Live Today KPI Strip (when dashboard state is active)
            if (dashboardState != null && dashboardState.isReady) {
                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("home_live_kpi_row"),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        DashboardKpiTile(
                            label = "کلاس امروز",
                            value = JalaliDate.toPersianDigits(dashboardState.todayClassesCount.toString()),
                            modifier = Modifier.weight(1f)
                        )
                        DashboardKpiTile(
                            label = "تکلیف معوق",
                            value = JalaliDate.toPersianDigits(dashboardState.overdueAssignmentsCount.toString()),
                            highlightError = dashboardState.overdueAssignmentsCount > 0,
                            modifier = Modifier.weight(1f)
                        )
                        DashboardKpiTile(
                            label = "امتحان پیش‌رو",
                            value = JalaliDate.toPersianDigits(dashboardState.upcomingExamsCount.toString()),
                            modifier = Modifier.weight(1f)
                        )
                        DashboardKpiTile(
                            label = "برنامه امروز",
                            value = "${JalaliDate.toPersianDigits(dashboardState.activePlanDoneItems.toString())}/${JalaliDate.toPersianDigits(dashboardState.activePlanTotalItems.toString())}",
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                // Urgent Assignments & Upcoming Exams Snapshot
                if (dashboardState.urgentAssignments.isNotEmpty() || dashboardState.upcomingExams.isNotEmpty()) {
                    item {
                        Card(
                            shape = MaterialTheme.shapes.large,
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                            modifier = Modifier.fillMaxWidth()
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
                                        text = "اولویت‌های نزدیک تحصیلی",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                    Text(
                                        text = "مشاهده همه",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier
                                            .clickable { onNavigateToTab(HadafmandDestination.ASSIGNMENTS) }
                                            .padding(4.dp)
                                    )
                                }
                                dashboardState.urgentAssignments.forEach { item ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Filled.TaskAlt,
                                                contentDescription = null,
                                                tint = if (item.isOverdue) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Text(
                                                text = "${item.entity.title} (${item.displaySubjectTitle})",
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                        }
                                        Text(
                                            text = when {
                                                item.isOverdue -> "${JalaliDate.toPersianDigits((-item.daysRemaining).toString())} روز تأخیر"
                                                item.daysRemaining == 0 -> "امروز"
                                                else -> "${JalaliDate.toPersianDigits(item.daysRemaining.toString())} روز مانده"
                                            },
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (item.isOverdue) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                                dashboardState.upcomingExams.forEach { exam ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Icon(
                                                imageVector = Icons.Filled.School,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.tertiary,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Text(
                                                text = "امتحان: ${exam.entity.title} (${exam.displaySubjectTitle})",
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurface
                                            )
                                        }
                                        Text(
                                            text = if (exam.daysRemaining == 0) "امروز" else "${JalaliDate.toPersianDigits(exam.daysRemaining.toString())} روز مانده",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.tertiary
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Quick Access 2x2 Grid (preserves all Phase 1 testTags)
            item {
                Text(
                    text = stringResource(R.string.home_quick_access_title),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onBackground
                )
            }

            item {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        QuickAccessCard(
                            title = stringResource(R.string.nav_calendar),
                            subtitle = "تقویم سه‌لایه و برنامه هفتگی",
                            icon = Icons.Filled.CalendarMonth,
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            onClick = { onNavigateToTab(HadafmandDestination.CALENDAR) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("home_quick_calendar")
                        )
                        QuickAccessCard(
                            title = stringResource(R.string.nav_assignments),
                            subtitle = "تکالیف، امتحانات و یادآور",
                            icon = Icons.Filled.TaskAlt,
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            onClick = { onNavigateToTab(HadafmandDestination.ASSIGNMENTS) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("home_quick_assignments")
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        QuickAccessCard(
                            title = stringResource(R.string.nav_smart),
                            subtitle = "برنامه‌ریز، دستیار و پژوهش",
                            icon = Icons.Filled.AutoAwesome,
                            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            onClick = { onNavigateToTab(HadafmandDestination.SMART) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("home_quick_smart")
                        )
                        QuickAccessCard(
                            title = stringResource(R.string.nav_profile),
                            subtitle = "پروفایل، دروس و پشتیبان",
                            icon = Icons.Filled.Person,
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            onClick = { onNavigateToTab(HadafmandDestination.PROFILE) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("home_quick_profile")
                        )
                    }
                }
            }

            // Offline & Privacy Guarantees Card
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
                        Text(
                            text = stringResource(R.string.home_foundation_title),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        FoundationCheckRow(
                            icon = Icons.Filled.WifiOff,
                            text = stringResource(R.string.home_foundation_offline)
                        )
                        FoundationCheckRow(
                            icon = Icons.Filled.Shield,
                            text = stringResource(R.string.home_foundation_privacy)
                        )
                        FoundationCheckRow(
                            icon = Icons.Filled.Translate,
                            text = stringResource(R.string.home_foundation_rtl)
                        )
                        FoundationCheckRow(
                            icon = Icons.Filled.Schedule,
                            text = stringResource(R.string.home_foundation_workmanager)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DashboardKpiTile(
    label: String,
    value: String,
    highlightError: Boolean = false,
    modifier: Modifier = Modifier
) {
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(
            containerColor = if (highlightError) {
                MaterialTheme.colorScheme.errorContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            }
        ),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 10.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = value,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = if (highlightError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.primary
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = if (highlightError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun QuickAccessCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    containerColor: Color,
    contentColor: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = containerColor),
        modifier = modifier
            .heightIn(min = 96.dp)
            .clip(MaterialTheme.shapes.medium)
            .clickable(onClick = onClick)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .background(contentColor.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = title,
                    tint = contentColor,
                    modifier = Modifier.size(20.dp)
                )
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = contentColor
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = contentColor.copy(alpha = 0.85f)
            )
        }
    }
}

@Composable
private fun FoundationCheckRow(
    icon: ImageVector,
    text: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
        Icon(
            imageVector = Icons.Filled.CheckCircle,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.tertiary,
            modifier = Modifier.size(18.dp)
        )
    }
}
