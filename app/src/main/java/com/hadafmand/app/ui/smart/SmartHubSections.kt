package com.hadafmand.app.ui.smart

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.hadafmand.app.core.calendar.JalaliDate
import com.hadafmand.app.core.storage.FindingConfidenceLevel
import com.hadafmand.app.core.storage.ResearchApprovalStatus
import com.hadafmand.app.core.storage.ResearchProject
import com.hadafmand.app.data.local.entity.PlanItemStatus
import com.hadafmand.app.data.local.entity.StudyPlanType
import com.hadafmand.app.ui.assignments.formatJalaliIntAscii
import com.hadafmand.app.ui.screens.SmartHubCallbacks

@Composable
fun SmartPlannerSection(
    uiState: SmartHubUiState,
    callbacks: SmartHubCallbacks
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Date Navigation & Generate Actions
        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    IconButton(onClick = { callbacks.onShiftPlanDate(-1) }) {
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "روز قبل")
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "برنامه تاریخ ${JalaliDate.toPersianDigits(formatJalaliIntAscii(uiState.selectedPlanDateJalali))}",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        TextButton(onClick = callbacks.onJumpPlanToToday) { Text("برو به امروز") }
                    }
                    IconButton(onClick = { callbacks.onShiftPlanDate(1) }) {
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = "روز بعد")
                    }
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { callbacks.onGenerateDailyPlan(1.0) },
                        enabled = !uiState.isBusy,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("smart_btn_generate_daily")
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (uiState.activePlan == null) "تولید برنامه روز" else "بازچینی هوشمند")
                    }
                    OutlinedButton(
                        onClick = { callbacks.onGenerateDailyPlan(0.70) },
                        enabled = !uiState.isBusy,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("smart_btn_lighten_plan")
                    ) {
                        Text("سبک‌تر (۳۰٪)")
                    }
                }

                OutlinedButton(
                    onClick = callbacks.onGenerateWeeklyPlan,
                    enabled = !uiState.isBusy,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("smart_btn_generate_weekly")
                ) {
                    Text("تولید خودکار برنامه ۷ روز آینده")
                }
            }
        }

        // Baseline vs Active Comparison Card
        uiState.baselineComparison?.let { cmp ->
            if (cmp.baselinePlan != null) {
                Card(
                    shape = MaterialTheme.shapes.medium,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "مقایسه نسخه پایه (Baseline) با برنامه فعال و مطالعه واقعی",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "پایه اولیه: ${JalaliDate.toPersianDigits(cmp.baselinePlannedMinutes.toString())} دقیقه | " +
                                "نسخه فعال: ${JalaliDate.toPersianDigits(cmp.activePlannedMinutes.toString())} دقیقه | " +
                                "مطالعه واقعی: ${JalaliDate.toPersianDigits(cmp.actualFocusedMinutes.toString())} دقیقه",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        }

        // Version Switcher
        if (uiState.planVersions.size > 1) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                uiState.planVersions.forEach { ver ->
                    val label = when (ver.plan.planType) {
                        StudyPlanType.INITIAL_BASELINE -> "نسخه ${ver.plan.versionNumber} (پایه)"
                        StudyPlanType.RESCHEDULED_ADAPTIVE -> "نسخه ${ver.plan.versionNumber} (تطبیقی)"
                        StudyPlanType.MANUAL_CUSTOM -> "نسخه ${ver.plan.versionNumber} (دستی)"
                        StudyPlanType.EXAM_INTENSIVE -> "نسخه ${ver.plan.versionNumber} (امتحانی)"
                    }
                    FilterChip(
                        selected = ver.plan.id == uiState.activePlan?.plan?.id,
                        onClick = { callbacks.onActivatePlanVersion(ver.plan.id) },
                        label = { Text(label) }
                    )
                }
            }
        }

        // Active Plan Items
        val activePlan = uiState.activePlan
        if (activePlan == null) {
            Card(
                shape = MaterialTheme.shapes.medium,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "برای این تاریخ هنوز برنامه‌ای تولید نشده است. دکمه «تولید برنامه روز» را بزنید تا موتور برنامه‌ریز با رعایت کلاس‌ها، امتحانات و تعطیلات برنامه بسازد.",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(16.dp)
                )
            }
        } else {
            activePlan.items.forEach { item ->
                val endMin = (item.startMinuteOfDay + item.durationMinutes).coerceAtMost(24 * 60)
                val sh = item.startMinuteOfDay / 60
                val sm = item.startMinuteOfDay % 60
                val eh = endMin / 60
                val em = endMin % 60
                val timeRange = JalaliDate.toPersianDigits("%02d:%02d تا %02d:%02d".format(sh, sm, eh, em))
                Card(
                    shape = MaterialTheme.shapes.medium,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(item.titleSnapshot, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                                Text(
                                    text = "$timeRange • ${JalaliDate.toPersianDigits(item.durationMinutes.toString())} دقیقه",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Surface(
                                color = when (item.itemStatus) {
                                    PlanItemStatus.DONE -> MaterialTheme.colorScheme.primaryContainer
                                    PlanItemStatus.SKIPPED -> MaterialTheme.colorScheme.errorContainer
                                    PlanItemStatus.POSTPONED -> MaterialTheme.colorScheme.tertiaryContainer
                                    PlanItemStatus.PLANNED -> MaterialTheme.colorScheme.surfaceVariant
                                },
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text(
                                    text = when (item.itemStatus) {
                                        PlanItemStatus.DONE -> "انجام شد"
                                        PlanItemStatus.SKIPPED -> "رد شد"
                                        PlanItemStatus.POSTPONED -> "تعویق"
                                        PlanItemStatus.PLANNED -> "برنامه‌ریزی‌شده"
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            TextButton(onClick = { callbacks.onUpdatePlanItemStatus(item.id, PlanItemStatus.DONE, null) }) {
                                Text("انجام شد")
                            }
                            TextButton(onClick = { callbacks.onUpdatePlanItemStatus(item.id, PlanItemStatus.POSTPONED, "تعویق توسط دانش‌آموز") }) {
                                Text("تعویق")
                            }
                            TextButton(onClick = { callbacks.onUpdatePlanItemStatus(item.id, PlanItemStatus.SKIPPED, "ردشده") }) {
                                Text("رد کردن")
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SmartAnalyticsSection(
    uiState: SmartHubUiState,
    callbacks: SmartHubCallbacks
) {
    val analytics = uiState.analytics
    var selectedSubjectId by remember(uiState.subjects) { mutableStateOf(uiState.subjects.firstOrNull()?.id) }
    var minutesText by remember { mutableStateOf("45") }
    var focusRating by remember { mutableStateOf(4) }
    var notesText by remember { mutableStateOf("") }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Log Real Study Session Card
        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("ثبت جلسه مطالعه واقعی", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                if (uiState.subjects.isNotEmpty()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        uiState.subjects.take(8).forEach { sub ->
                            FilterChip(
                                selected = selectedSubjectId == sub.id,
                                onClick = { selectedSubjectId = sub.id },
                                label = { Text(sub.title) }
                            )
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = minutesText,
                        onValueChange = { minutesText = it },
                        label = { Text("مدت (دقیقه)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text("تمرکز (۱ تا ۵): ${JalaliDate.toPersianDigits(focusRating.toString())}", style = MaterialTheme.typography.labelMedium)
                        Row {
                            (1..5).forEach { r ->
                                FilterChip(
                                    selected = focusRating == r,
                                    onClick = { focusRating = r },
                                    label = { Text(JalaliDate.toPersianDigits(r.toString())) },
                                    modifier = Modifier.padding(end = 2.dp)
                                )
                            }
                        }
                    }
                }
                OutlinedTextField(
                    value = notesText,
                    onValueChange = { notesText = it },
                    label = { Text("یادداشت مطالعه (اختیاری)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Button(
                    onClick = {
                        val mins = minutesText.trim().toIntOrNull() ?: return@Button
                        val sub = uiState.subjects.firstOrNull { it.id == selectedSubjectId }
                        callbacks.onLogStudySession(sub?.id, sub?.title ?: "مطالعه عمومی", mins, focusRating, notesText)
                        notesText = ""
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("smart_btn_log_session")
                ) {
                    Text("ثبت جلسه مطالعه")
                }
            }
        }

        if (analytics != null) {
            // 7-Day Real Study Trend Card
            Card(
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("گزارش ۷ روز اخیر", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        text = "مجموع هفته: ${JalaliDate.toPersianDigits(analytics.weeklyFocusedMinutes.toString())} دقیقه • " +
                            "میانگین روزانه: ${JalaliDate.toPersianDigits(analytics.weeklyAverageMinutesPerDay.toString())} دقیقه • " +
                            "زنجیره: ${JalaliDate.toPersianDigits(analytics.streakDays.toString())} روز",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    analytics.last7DaysTrend.forEach { day ->
                        val ratio = if (day.targetMinutes > 0) (day.focusedMinutes.toFloat() / day.targetMinutes).coerceIn(0f, 1f) else 0f
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(day.shortLabelFa, style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(64.dp))
                            LinearProgressIndicator(
                                progress = { ratio },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(8.dp)
                                    .clip(RoundedCornerShape(4.dp))
                            )
                            Text(
                                "${JalaliDate.toPersianDigits(day.focusedMinutes.toString())} د",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                }
            }

            // Honest Learning Memory Card
            Card(
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(
                    containerColor = if (analytics.learningMemory.hasSufficientData) {
                        MaterialTheme.colorScheme.tertiaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    }
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("smart_learning_memory_card")
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "حافظه الگوی یادگیری (محلی و صادقانه)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    analytics.learningMemory.insightsFa.forEach { line ->
                        Text("• $line", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
fun SmartAssistantSection(
    uiState: SmartHubUiState,
    callbacks: SmartHubCallbacks
) {
    var promptText by remember { mutableStateOf("") }
    var showAuditLog by remember { mutableStateOf(false) }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Quick Suggestions
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("امروز چه خبره؟", "امتحان‌های پیش‌رو", "تکالیف معوق").forEach { suggestion ->
                FilterChip(
                    selected = false,
                    onClick = { callbacks.onSubmitAssistantPrompt(suggestion) },
                    label = { Text(suggestion, style = MaterialTheme.typography.labelSmall) }
                )
            }
        }

        // Pending Preview & Explicit Confirmation Card
        uiState.pendingAssistantAction?.let { pending ->
            Card(
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("smart_assistant_preview_card")
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "پیش‌نمایش عملیات — نیازمند تأیید شما: ${pending.titleFa}",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(pending.previewDetailsFa, style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = callbacks.onConfirmPendingAction,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("smart_assistant_confirm_btn")
                        ) {
                            Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("تأیید و اجرا")
                        }
                        OutlinedButton(
                            onClick = callbacks.onCancelPendingAction,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("smart_assistant_cancel_btn")
                        ) {
                            Icon(Icons.Filled.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("انصراف")
                        }
                    }
                }
            }
        }

        // Chat Feed
        uiState.chatMessages.forEach { msg ->
            Card(
                shape = MaterialTheme.shapes.medium,
                colors = CardDefaults.cardColors(
                    containerColor = when {
                        msg.isFromUser -> MaterialTheme.colorScheme.secondaryContainer
                        msg.isGuardrailRejection -> MaterialTheme.colorScheme.errorContainer
                        else -> MaterialTheme.colorScheme.surface
                    }
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = if (msg.isFromUser) "شما" else "دستیار آفلاین هدفمند",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(msg.textFa, style = MaterialTheme.typography.bodyMedium)
                    if (msg.canUndo && msg.auditEntryId != null) {
                        OutlinedButton(
                            onClick = { callbacks.onUndoAssistantAction(msg.auditEntryId) },
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) {
                            Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("بازگردانی اعتبارسنجی‌شده (Undo)")
                        }
                    }
                }
            }
        }

        // Input Row
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = promptText,
                onValueChange = { promptText = it },
                placeholder = { Text("دستور فارسی بنویسید…") },
                singleLine = true,
                modifier = Modifier
                    .weight(1f)
                    .testTag("smart_assistant_input")
            )
            IconButton(
                onClick = {
                    if (promptText.isNotBlank()) {
                        callbacks.onSubmitAssistantPrompt(promptText)
                        promptText = ""
                    }
                },
                modifier = Modifier
                    .size(48.dp)
                    .testTag("smart_assistant_send_btn")
            ) {
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "ارسال")
            }
        }

        TextButton(onClick = { showAuditLog = !showAuditLog }) {
            Icon(Icons.Filled.History, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(if (showAuditLog) "بستن گزارش ممیزی عملیات" else "نمایش گزارش ممیزی عملیات (${uiState.recentAuditEntries.size})")
        }

        if (showAuditLog) {
            Card(
                shape = MaterialTheme.shapes.medium,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (uiState.recentAuditEntries.isEmpty()) {
                        Text("هنوز عملیاتی ثبت نشده است.", style = MaterialTheme.typography.bodySmall)
                    } else {
                        uiState.recentAuditEntries.forEach { entry ->
                            Text(
                                text = "• [${entry.executionStatus.name}] ${entry.summaryFa}",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun SmartResearchSection(
    uiState: SmartHubUiState,
    callbacks: SmartHubCallbacks
) {
    var showCreateProposal by remember { mutableStateOf(false) }
    var addSourceProjectId by remember { mutableStateOf<String?>(null) }
    var addFindingProjectId by remember { mutableStateOf<String?>(null) }
    var addUncertaintyProjectId by remember { mutableStateOf<String?>(null) }
    var exportProjectId by remember { mutableStateOf<String?>(null) }

    val exportPackLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        val pid = exportProjectId
        exportProjectId = null
        if (uri != null && pid != null) {
            callbacks.onExportResearchPack(pid, uri)
        }
    }

    val importPackLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            callbacks.onImportResearchPack(uri)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { showCreateProposal = true },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .testTag("smart_research_btn_new")
            ) {
                Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text("پیشنهاد پژوهش جدید")
            }
            OutlinedButton(
                onClick = { importPackLauncher.launch(arrayOf("application/json", "*/*")) },
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
            ) {
                Icon(Icons.Filled.Upload, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text("ورود بسته JSON")
            }
        }

        if (uiState.researchProjects.isEmpty()) {
            Card(
                shape = MaterialTheme.shapes.large,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Filled.Science, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Text("فضای پژوهش علمی کاملاً ایزوله", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    }
                    Text(
                        text = "پژوهش‌های علمی شما در فضای جداگانه نگهداری می‌شوند، پیش از اجرا نیازمند تأیید پیشینی شما هستند و قابلیت خروجی بسته قابل حمل (JSON) و گزارش ساختاری Markdown دارند.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        } else {
            uiState.researchProjects.forEach { project ->
                ResearchProjectCard(
                    project = project,
                    onApprove = { callbacks.onDecideResearchApproval(project.id, true) },
                    onReject = { callbacks.onDecideResearchApproval(project.id, false) },
                    onAddSource = { addSourceProjectId = project.id },
                    onAddFinding = { addFindingProjectId = project.id },
                    onAddUncertainty = { addUncertaintyProjectId = project.id },
                    onFinalize = { callbacks.onFinalizeResearchReport(project.id) },
                    onExport = {
                        exportProjectId = project.id
                        exportPackLauncher.launch("hadafmand_research_${project.id.take(8)}.json")
                    },
                    onDelete = { callbacks.onDeleteResearchProject(project.id) }
                )
            }
        }
    }

    if (showCreateProposal) {
        var topic by remember { mutableStateOf("") }
        var question by remember { mutableStateOf("") }
        var scope by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showCreateProposal = false },
            title = { Text("پیشنهاد پژوهش جدید (دروازه رضایت)") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = topic, onValueChange = { topic = it }, label = { Text("موضوع پژوهش") }, singleLine = true)
                    OutlinedTextField(value = question, onValueChange = { question = it }, label = { Text("پرسش اصلی پژوهش") })
                    OutlinedTextField(value = scope, onValueChange = { scope = it }, label = { Text("دامنه و محدوده (اختیاری)") })
                }
            },
            confirmButton = {
                Button(onClick = {
                    if (topic.isNotBlank() && question.isNotBlank()) {
                        callbacks.onCreateResearchProposal(topic, question, scope)
                        showCreateProposal = false
                    }
                }) { Text("ایجاد پیشنهاد") }
            },
            dismissButton = { TextButton(onClick = { showCreateProposal = false }) { Text("لغو") } }
        )
    }

    addSourceProjectId?.let { pid ->
        var title by remember { mutableStateOf("") }
        var author by remember { mutableStateOf("") }
        var year by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { addSourceProjectId = null },
            title = { Text("افزودن منبع علمی") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("عنوان منبع / کتاب / مقاله") })
                    OutlinedTextField(value = author, onValueChange = { author = it }, label = { Text("نویسنده یا ناشر") })
                    OutlinedTextField(value = year, onValueChange = { year = it }, label = { Text("سال انتشار (اختیاری)") })
                }
            },
            confirmButton = {
                Button(onClick = {
                    if (title.isNotBlank()) {
                        callbacks.onAddResearchSource(pid, title, author, year.takeIf { it.isNotBlank() })
                        addSourceProjectId = null
                    }
                }) { Text("ثبت منبع") }
            },
            dismissButton = { TextButton(onClick = { addSourceProjectId = null }) { Text("لغو") } }
        )
    }

    addFindingProjectId?.let { pid ->
        var claim by remember { mutableStateOf("") }
        var evidence by remember { mutableStateOf("") }
        var confidence by remember { mutableStateOf(FindingConfidenceLevel.MEDIUM) }
        AlertDialog(
            onDismissRequest = { addFindingProjectId = null },
            title = { Text("ثبت یافته پژوهشی") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = claim, onValueChange = { claim = it }, label = { Text("یافته / نتیجه") })
                    OutlinedTextField(value = evidence, onValueChange = { evidence = it }, label = { Text("شواهد مستند") })
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(
                            FindingConfidenceLevel.HIGH to "اطمینان بالا",
                            FindingConfidenceLevel.MEDIUM to "متوسط",
                            FindingConfidenceLevel.LOW_NEEDS_VERIFICATION to "نیاز به بررسی"
                        ).forEach { (lvl, lbl) ->
                            FilterChip(selected = confidence == lvl, onClick = { confidence = lvl }, label = { Text(lbl) })
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    if (claim.isNotBlank()) {
                        callbacks.onAddResearchFinding(pid, claim, evidence, confidence)
                        addFindingProjectId = null
                    }
                }) { Text("ثبت یافته") }
            },
            dismissButton = { TextButton(onClick = { addFindingProjectId = null }) { Text("لغو") } }
        )
    }


    addUncertaintyProjectId?.let { projId ->
        var uncertaintyText by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { addUncertaintyProjectId = null },
            title = { Text("ثبت عدم‌قطعیت پژوهش") },
            text = {
                OutlinedTextField(
                    value = uncertaintyText,
                    onValueChange = { uncertaintyText = it },
                    label = { Text("شرح عدم‌قطعیت یا شکاف داده") },
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (uncertaintyText.isNotBlank()) {
                            callbacks.onAddResearchUncertainty(projId, uncertaintyText.trim())
                            addUncertaintyProjectId = null
                        }
                    },
                    enabled = uncertaintyText.isNotBlank()
                ) { Text("ثبت") }
            },
            dismissButton = {
                TextButton(onClick = { addUncertaintyProjectId = null }) { Text("انصراف") }
            }
        )
    }
}

@Composable
private fun ResearchProjectCard(
    project: ResearchProject,
    onApprove: () -> Unit,
    onReject: () -> Unit,
    onAddSource: () -> Unit,
    onAddFinding: () -> Unit,
    onAddUncertainty: () -> Unit,
    onFinalize: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(project.topic, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(8.dp)) {
                    Text(
                        text = when (project.approvalStatus) {
                            ResearchApprovalStatus.PENDING_APPROVAL -> "منتظر تأیید"
                            ResearchApprovalStatus.APPROVED -> "تأییدشده"
                            ResearchApprovalStatus.REJECTED -> "ردشده"
                            ResearchApprovalStatus.COMPLETED -> "نهایی‌شده"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }
            Text("پرسش: ${project.researchQuestion}", style = MaterialTheme.typography.bodySmall)
            Text(
                text = "منابع: ${project.sources.size} | یافته‌ها: ${project.findings.size} | عدم‌قطعیت‌ها: ${project.uncertainties.size}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (project.approvalStatus == ResearchApprovalStatus.PENDING_APPROVAL) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onApprove, modifier = Modifier.weight(1f)) { Text("تأیید پیشینی") }
                    OutlinedButton(onClick = onReject, modifier = Modifier.weight(1f)) { Text("رد طرح") }
                }
            } else if (project.approvalStatus == ResearchApprovalStatus.APPROVED || project.approvalStatus == ResearchApprovalStatus.COMPLETED) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = onAddSource) { Text("+ منبع") }
                    TextButton(onClick = onAddFinding) { Text("+ یافته") }
                    TextButton(onClick = onAddUncertainty) { Text("+ عدم‌قطعیت") }
                    TextButton(onClick = onFinalize) {
                        Icon(Icons.Filled.CheckCircle, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("نهایی‌سازی")
                    }
                }
            }

            if (project.structuredReportMarkdown.isNotBlank()) {
                HorizontalDivider()
                Text(
                    text = project.structuredReportMarkdown.take(400),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                IconButton(onClick = onExport) { Icon(Icons.Filled.Download, contentDescription = "خروجی بسته JSON") }
                IconButton(onClick = onDelete) { Icon(Icons.Filled.Delete, contentDescription = "حذف پژوهش") }
            }
        }
    }
}
