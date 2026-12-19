package com.hadafmand.app.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Grade
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.School
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.TaskAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.hadafmand.app.R
import com.hadafmand.app.core.calendar.JalaliDate
import com.hadafmand.app.data.local.entity.AssignmentPriority
import com.hadafmand.app.data.local.entity.AssignmentStatus
import com.hadafmand.app.data.local.entity.AttachmentLifecycleState
import com.hadafmand.app.data.local.entity.ExamType
import com.hadafmand.app.domain.assignments.AssignmentExamFilter
import com.hadafmand.app.domain.assignments.AssignmentViewItem
import com.hadafmand.app.domain.assignments.ExamViewItem
import com.hadafmand.app.ui.assignments.AssignmentEditorDialog
import com.hadafmand.app.ui.assignments.AssignmentsUiState
import com.hadafmand.app.ui.assignments.ExamEditorDialog
import com.hadafmand.app.ui.assignments.ExamScoreDialog
import com.hadafmand.app.ui.assignments.ReminderScheduleDialog
import com.hadafmand.app.ui.assignments.formatJalaliIntAscii

data class AssignmentsCallbacks(
    val onSelectFilter: (AssignmentExamFilter) -> Unit,
    val onSearchQueryChanged: (String) -> Unit,
    val onSaveAssignment: (Long?, Long?, String?, String, String?, String, AssignmentPriority, Int?) -> Unit,
    val onToggleAssignmentCompleted: (AssignmentViewItem) -> Unit,
    val onUpdateAssignmentActualMinutes: (Long, AssignmentStatus, Int?) -> Unit = { _, _, _ -> },
    val onDeleteAssignment: (Long) -> Unit,
    val onSaveExam: (Long?, Long?, String?, String, String?, String, ExamType, Int?) -> Unit,
    val onRecordExamScore: (Long, Double, Double) -> Unit,
    val onClearExamScore: (Long) -> Unit,
    val onDeleteExam: (Long) -> Unit,
    val onAttachFileUri: (Uri, Long?, Long?) -> Unit,
    val onDeleteAttachment: (Long) -> Unit,
    val onScheduleReminder: (String, Int, Long, Long?, Long?) -> Unit,
    val onCancelReminder: (Long) -> Unit,
    val onDismissMessages: () -> Unit
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AssignmentsScreen(
    uiState: AssignmentsUiState? = null,
    callbacks: AssignmentsCallbacks? = null,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var fallbackFilter by rememberSaveable { mutableStateOf(AssignmentExamFilter.ALL) }
    val activeFilter = uiState?.selectedFilter ?: fallbackFilter

    var showCreateAssignment by remember { mutableStateOf(false) }
    var editingAssignment by remember { mutableStateOf<AssignmentViewItem?>(null) }
    var showCreateExam by remember { mutableStateOf(false) }
    var editingExam by remember { mutableStateOf<ExamViewItem?>(null) }
    var scoringExam by remember { mutableStateOf<ExamViewItem?>(null) }
    var actualMinutesAssignment by remember { mutableStateOf<AssignmentViewItem?>(null) }
    var reminderTarget by remember { mutableStateOf<ReminderTargetState?>(null) }
    var attachTarget by remember { mutableStateOf<Pair<Long?, Long?>?>(null) }

    // Zero-permission Photo Picker (Google Play Policy compliant)
    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        val target = attachTarget
        attachTarget = null
        if (uri != null && target != null) {
            callbacks?.onAttachFileUri(uri, target.first, target.second)
        }
    }

    // Android 13+ POST_NOTIFICATIONS runtime permission
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { _ ->
        // Permission result handled gracefully; reminder dialog still allows scheduling
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .testTag("screen_assignments"),
        contentAlignment = Alignment.TopCenter
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 600.dp),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = stringResource(R.string.assignments_title),
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = stringResource(R.string.assignments_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Quick Create Action Row
            if (uiState != null && callbacks != null) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = { showCreateAssignment = true },
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("assignments_btn_add_homework")
                        ) {
                            Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("تکلیف جدید")
                        }
                        OutlinedButton(
                            onClick = { showCreateExam = true },
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("assignments_btn_add_exam")
                        ) {
                            Icon(Icons.Filled.School, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("امتحان جدید")
                        }
                    }
                }

                // Feedback Banner
                if (uiState.statusMessageFa != null || uiState.errorMessageFa != null) {
                    item {
                        val isError = uiState.errorMessageFa != null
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
                                    text = uiState.errorMessageFa ?: uiState.statusMessageFa.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = callbacks.onDismissMessages) { Text("بستن") }
                            }
                        }
                    }
                }

                // Search Field
                item {
                    OutlinedTextField(
                        value = uiState.searchQuery,
                        onValueChange = callbacks.onSearchQueryChanged,
                        placeholder = { Text("جست‌وجو در عنوان، درس یا توضیحات…") },
                        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("assignments_search_input")
                    )
                }
            }

            // Interactive Filter Chips (preserves filter_all, filter_homework, filter_exams)
            item {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val primaryFilters = listOf(
                        Triple(AssignmentExamFilter.ALL, stringResource(R.string.filter_all), "filter_all"),
                        Triple(AssignmentExamFilter.HOMEWORK, stringResource(R.string.filter_homework), "filter_homework"),
                        Triple(AssignmentExamFilter.EXAMS, stringResource(R.string.filter_exams), "filter_exams")
                    )
                    primaryFilters.forEach { (filter, label, tag) ->
                        FilterChip(
                            selected = activeFilter == filter,
                            onClick = {
                                fallbackFilter = filter
                                callbacks?.onSelectFilter(filter)
                            },
                            label = { Text(label, style = MaterialTheme.typography.labelLarge) },
                            modifier = Modifier.testTag(tag)
                        )
                    }
                    if (uiState != null && callbacks != null) {
                        FilterChip(
                            selected = activeFilter == AssignmentExamFilter.OVERDUE_ONLY,
                            onClick = { callbacks.onSelectFilter(AssignmentExamFilter.OVERDUE_ONLY) },
                            label = { Text("معوق (${JalaliDate.toPersianDigits(uiState.overdueCount.toString())})") }
                        )
                        FilterChip(
                            selected = activeFilter == AssignmentExamFilter.COMPLETED_ONLY,
                            onClick = { callbacks.onSelectFilter(AssignmentExamFilter.COMPLETED_ONLY) },
                            label = { Text("انجام‌شده") }
                        )
                    }
                }
            }

            val assignments = uiState?.filteredAssignments.orEmpty()
            val exams = uiState?.filteredExams.orEmpty()

            if (assignments.isEmpty() && exams.isEmpty()) {
                item {
                    Card(
                        shape = MaterialTheme.shapes.large,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(56.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.secondaryContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.TaskAlt,
                                    contentDescription = stringResource(R.string.assignments_title),
                                    tint = MaterialTheme.colorScheme.secondary,
                                    modifier = Modifier.size(28.dp)
                                )
                            }
                            Text(
                                text = stringResource(R.string.assignments_empty_title),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                textAlign = TextAlign.Center
                            )
                            Text(
                                text = stringResource(R.string.assignments_empty_body),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            } else {
                if (assignments.isNotEmpty() && callbacks != null) {
                    item {
                        Text(
                            text = "تکالیف (${JalaliDate.toPersianDigits(assignments.size.toString())})",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    items(assignments, key = { "asg_${it.entity.id}" }) { item ->
                        AssignmentCard(
                            item = item,
                            onToggleComplete = { callbacks.onToggleAssignmentCompleted(item) },
                            onRecordActualMinutes = { actualMinutesAssignment = item },
                            onEdit = { editingAssignment = item },
                            onDelete = { callbacks.onDeleteAssignment(item.entity.id) },
                            onAttach = {
                                attachTarget = item.entity.id to null
                                photoPickerLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                )
                            },
                            onDeleteAttachment = callbacks.onDeleteAttachment,
                            onScheduleReminder = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                                ) {
                                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                                reminderTarget = ReminderTargetState(
                                    title = "تکلیف: ${item.entity.title}",
                                    triggerDateJalali = item.entity.dueDateJalali,
                                    assignmentId = item.entity.id,
                                    examId = null
                                )
                            },
                            onCancelReminder = callbacks.onCancelReminder
                        )
                    }
                }

                if (exams.isNotEmpty() && callbacks != null) {
                    item {
                        Text(
                            text = "امتحانات (${JalaliDate.toPersianDigits(exams.size.toString())})",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    items(exams, key = { "exm_${it.entity.id}" }) { item ->
                        ExamCard(
                            item = item,
                            onEdit = { editingExam = item },
                            onRecordScore = { scoringExam = item },
                            onDelete = { callbacks.onDeleteExam(item.entity.id) },
                            onAttach = {
                                attachTarget = null to item.entity.id
                                photoPickerLauncher.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                )
                            },
                            onDeleteAttachment = callbacks.onDeleteAttachment,
                            onScheduleReminder = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                                ) {
                                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                                reminderTarget = ReminderTargetState(
                                    title = "امتحان: ${item.entity.title}",
                                    triggerDateJalali = item.entity.examDateJalali,
                                    assignmentId = null,
                                    examId = item.entity.id
                                )
                            },
                            onCancelReminder = callbacks.onCancelReminder
                        )
                    }
                }
            }
        }
    }

    if (uiState != null && callbacks != null) {
        val defaultDate = formatJalaliIntAscii(uiState.todayJalaliInt)
        if (showCreateAssignment || editingAssignment != null) {
            AssignmentEditorDialog(
                subjects = uiState.subjects,
                defaultDateStr = defaultDate,
                editingItem = editingAssignment,
                onDismiss = {
                    showCreateAssignment = false
                    editingAssignment = null
                },
                onSave = callbacks.onSaveAssignment
            )
        }
        if (showCreateExam || editingExam != null) {
            ExamEditorDialog(
                subjects = uiState.subjects,
                defaultDateStr = defaultDate,
                editingItem = editingExam,
                onDismiss = {
                    showCreateExam = false
                    editingExam = null
                },
                onSave = callbacks.onSaveExam
            )
        }
        val assignmentForMinutes = actualMinutesAssignment
        if (assignmentForMinutes != null) {
            val assignment = assignmentForMinutes
            var minutesInput by remember(assignment.entity.id) {
                mutableStateOf<String>(assignment.entity.actualMinutes?.toString() ?: "")
            }
            var selectedStatus by remember(assignment.entity.id) {
                mutableStateOf<AssignmentStatus>(assignment.entity.status)
            }
            AlertDialog(
                onDismissRequest = { actualMinutesAssignment = null },
                title = { Text("ثبت زمان واقعی مطالعه و وضعیت") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(assignment.entity.title, style = MaterialTheme.typography.titleSmall)
                        OutlinedTextField(
                            value = minutesInput,
                            onValueChange = { raw -> minutesInput = raw.filter { it.isDigit() }.take(4) },
                            label = { Text("زمان واقعی مطالعه (دقیقه)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(
                                AssignmentStatus.PENDING to "در انتظار",
                                AssignmentStatus.IN_PROGRESS to "در حال انجام",
                                AssignmentStatus.COMPLETED to "انجام‌شده"
                            ).forEach { (st, label) ->
                                FilterChip(
                                    selected = selectedStatus == st,
                                    onClick = { selectedStatus = st },
                                    label = { Text(label) }
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    Button(onClick = {
                        val parsedMinutes = minutesInput.toIntOrNull()?.takeIf { it > 0 }
                        callbacks.onUpdateAssignmentActualMinutes(
                            assignment.entity.id,
                            selectedStatus,
                            parsedMinutes
                        )
                        actualMinutesAssignment = null
                    }) { Text("ثبت") }
                },
                dismissButton = {
                    TextButton(onClick = { actualMinutesAssignment = null }) { Text("انصراف") }
                }
            )
        }
        scoringExam?.let { exam ->
            ExamScoreDialog(
                exam = exam,
                onDismiss = { scoringExam = null },
                onSaveScore = { s, m -> callbacks.onRecordExamScore(exam.entity.id, s, m) },
                onClearScore = { callbacks.onClearExamScore(exam.entity.id) }
            )
        }
        reminderTarget?.let { target ->
            ReminderScheduleDialog(
                ownerTitle = target.title,
                onDismiss = { reminderTarget = null },
                onConfirmDelayMinutes = { mins ->
                    callbacks.onScheduleReminder(
                        target.title,
                        target.triggerDateJalali,
                        mins,
                        target.assignmentId,
                        target.examId
                    )
                }
            )
        }
    }
}

private data class ReminderTargetState(
    val title: String,
    val triggerDateJalali: Int,
    val assignmentId: Long?,
    val examId: Long?
)

@Composable
private fun AssignmentCard(
    item: AssignmentViewItem,
    onToggleComplete: () -> Unit,
    onRecordActualMinutes: () -> Unit = {},
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onAttach: () -> Unit,
    onDeleteAttachment: (Long) -> Unit,
    onScheduleReminder: () -> Unit,
    onCancelReminder: (Long) -> Unit
) {
    val isDone = item.entity.status == AssignmentStatus.COMPLETED
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onToggleComplete, modifier = Modifier.size(48.dp)) {
                    Icon(
                        imageVector = if (isDone) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked,
                        contentDescription = if (isDone) "انجام‌شده" else "تکمیل تکلیف",
                        tint = if (isDone) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.entity.title,
                        style = MaterialTheme.typography.titleSmall,
                        textDecoration = if (isDone) TextDecoration.LineThrough else TextDecoration.None
                    )
                    Text(
                        text = "${item.displaySubjectTitle} • موعد: ${JalaliDate.toPersianDigits(formatJalaliIntAscii(item.entity.dueDateJalali))}",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (item.isOverdue) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Surface(
                    color = if (item.isOverdue) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(
                        text = when {
                            isDone -> "انجام شد"
                            item.isOverdue -> "${JalaliDate.toPersianDigits((-item.daysRemaining).toString())} روز تأخیر"
                            item.daysRemaining == 0 -> "امروز"
                            else -> "${JalaliDate.toPersianDigits(item.daysRemaining.toString())} روز"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            if (item.attachments.isNotEmpty() || item.activeReminders.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item.attachments.forEach { att ->
                        Surface(
                            color = if (att.lifecycleState == AttachmentLifecycleState.MISSING_FILE) {
                                MaterialTheme.colorScheme.errorContainer
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant
                            },
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (att.lifecycleState == AttachmentLifecycleState.MISSING_FILE) "پیوست مفقود" else "پیوست (${att.fileSizeBytes / 1024}KB)",
                                    style = MaterialTheme.typography.labelSmall
                                )
                                TextButton(onClick = { onDeleteAttachment(att.id) }) { Text("حذف") }
                            }
                        }
                    }
                    item.activeReminders.forEach { rem ->
                        Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(8.dp)) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("یادآور فعال", style = MaterialTheme.typography.labelSmall)
                                TextButton(onClick = { onCancelReminder(rem.id) }) { Text("لغو") }
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                IconButton(onClick = onAttach) { Icon(Icons.Filled.AttachFile, contentDescription = "افزودن پیوست") }
                IconButton(onClick = onScheduleReminder) { Icon(Icons.Filled.NotificationsActive, contentDescription = "یادآور") }
                TextButton(onClick = onRecordActualMinutes) { Text(if (item.entity.actualMinutes != null) "${item.entity.actualMinutes} دق" else "زمان واقعی") }
                IconButton(onClick = onEdit) { Icon(Icons.Filled.Edit, contentDescription = "ویرایش") }
                IconButton(onClick = onDelete) { Icon(Icons.Filled.Delete, contentDescription = "حذف") }
            }
        }
    }
}

@Composable
private fun ExamCard(
    item: ExamViewItem,
    onEdit: () -> Unit,
    onRecordScore: () -> Unit,
    onDelete: () -> Unit,
    onAttach: () -> Unit,
    onDeleteAttachment: (Long) -> Unit,
    onScheduleReminder: () -> Unit,
    onCancelReminder: (Long) -> Unit
) {
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.School,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.size(24.dp)
                )
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(item.entity.title, style = MaterialTheme.typography.titleSmall)
                    Text(
                        text = "${item.displaySubjectTitle} • تاریخ: ${JalaliDate.toPersianDigits(formatJalaliIntAscii(item.entity.examDateJalali))}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (item.entity.scoreObtained != null && item.entity.maxScore != null) {
                        val pct = item.scorePercentage?.let { " (${"%.0f".format(it)}٪)" }.orEmpty()
                        Text(
                            text = "نمره: ${item.entity.scoreObtained} از ${item.entity.maxScore}$pct",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
                Surface(
                    color = if (item.isPast) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.tertiaryContainer,
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(
                        text = when {
                            item.isPast -> "برگزار شد"
                            item.daysRemaining == 0 -> "امروز"
                            else -> "${JalaliDate.toPersianDigits(item.daysRemaining.toString())} روز مانده"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            if (item.attachments.isNotEmpty() || item.activeReminders.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item.attachments.forEach { att ->
                        Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(8.dp)) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("پیوست (${att.fileSizeBytes / 1024}KB)", style = MaterialTheme.typography.labelSmall)
                                TextButton(onClick = { onDeleteAttachment(att.id) }) { Text("حذف") }
                            }
                        }
                    }
                    item.activeReminders.forEach { rem ->
                        Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(8.dp)) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("یادآور فعال", style = MaterialTheme.typography.labelSmall)
                                TextButton(onClick = { onCancelReminder(rem.id) }) { Text("لغو") }
                            }
                        }
                    }
                }
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                IconButton(onClick = onRecordScore) { Icon(Icons.Filled.Grade, contentDescription = "ثبت نمره") }
                IconButton(onClick = onAttach) { Icon(Icons.Filled.AttachFile, contentDescription = "افزودن پیوست") }
                IconButton(onClick = onScheduleReminder) { Icon(Icons.Filled.NotificationsActive, contentDescription = "یادآور") }
                IconButton(onClick = onEdit) { Icon(Icons.Filled.Edit, contentDescription = "ویرایش") }
                IconButton(onClick = onDelete) { Icon(Icons.Filled.Delete, contentDescription = "حذف") }
            }
        }
    }
}
