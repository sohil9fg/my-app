package com.hadafmand.app.ui.assignments

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.hadafmand.app.data.local.entity.AssignmentPriority
import com.hadafmand.app.data.local.entity.ExamType
import com.hadafmand.app.data.local.entity.SubjectEntity
import com.hadafmand.app.domain.assignments.AssignmentViewItem
import com.hadafmand.app.domain.assignments.ExamViewItem

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AssignmentEditorDialog(
    subjects: List<SubjectEntity>,
    defaultDateStr: String,
    editingItem: AssignmentViewItem? = null,
    onDismiss: () -> Unit,
    onSave: (
        editingId: Long?,
        subjectId: Long?,
        subjectNameSnapshot: String?,
        title: String,
        description: String?,
        dueDateInput: String,
        priority: AssignmentPriority,
        estimatedMinutes: Int?
    ) -> Unit
) {
    var selectedSubjectId by remember { mutableStateOf(editingItem?.entity?.subjectId ?: subjects.firstOrNull()?.id) }
    var title by remember { mutableStateOf(editingItem?.entity?.title.orEmpty()) }
    var description by remember { mutableStateOf(editingItem?.entity?.description.orEmpty()) }
    var dueDate by remember {
        mutableStateOf(
            editingItem?.entity?.dueDateJalali?.let(::formatJalaliIntAscii) ?: defaultDateStr
        )
    }
    var priority by remember { mutableStateOf(editingItem?.entity?.priority ?: AssignmentPriority.MEDIUM) }
    var estimatedMinutesText by remember {
        mutableStateOf(editingItem?.entity?.estimatedMinutes?.toString() ?: "45")
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (editingItem == null) "افزودن تکلیف جدید" else "ویرایش تکلیف") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (subjects.isNotEmpty()) {
                    Text("درس:", style = MaterialTheme.typography.labelMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        subjects.take(8).forEach { sub ->
                            FilterChip(
                                selected = selectedSubjectId == sub.id,
                                onClick = { selectedSubjectId = sub.id },
                                label = { Text(sub.title) }
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("عنوان تکلیف") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = dueDate,
                    onValueChange = { dueDate = it },
                    label = { Text("تاریخ تحویل شمسی (YYYY/MM/DD)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    AssignmentPriority.entries.forEach { p ->
                        val label = when (p) {
                            AssignmentPriority.LOW -> "عادی"
                            AssignmentPriority.MEDIUM -> "متوسط"
                            AssignmentPriority.HIGH -> "مهم"
                            AssignmentPriority.URGENT -> "فوری"
                        }
                        FilterChip(
                            selected = priority == p,
                            onClick = { priority = p },
                            label = { Text(label) }
                        )
                    }
                }
                OutlinedTextField(
                    value = estimatedMinutesText,
                    onValueChange = { estimatedMinutesText = it },
                    label = { Text("زمان تخمینی (دقیقه)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("توضیحات (اختیاری)") },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (title.isNotBlank()) {
                        val sub = subjects.firstOrNull { it.id == selectedSubjectId }
                        onSave(
                            editingItem?.entity?.id,
                            sub?.id,
                            sub?.title ?: editingItem?.displaySubjectTitle ?: "عمومی",
                            title,
                            description.takeIf { it.isNotBlank() },
                            dueDate,
                            priority,
                            estimatedMinutesText.trim().toIntOrNull()
                        )
                        onDismiss()
                    }
                }
            ) {
                Text("ذخیره")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("لغو") }
        }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ExamEditorDialog(
    subjects: List<SubjectEntity>,
    defaultDateStr: String,
    editingItem: ExamViewItem? = null,
    onDismiss: () -> Unit,
    onSave: (
        editingId: Long?,
        subjectId: Long?,
        subjectNameSnapshot: String?,
        title: String,
        syllabusNotes: String?,
        examDateInput: String,
        examType: ExamType,
        durationMinutes: Int?
    ) -> Unit
) {
    var selectedSubjectId by remember { mutableStateOf(editingItem?.entity?.subjectId ?: subjects.firstOrNull()?.id) }
    var title by remember { mutableStateOf(editingItem?.entity?.title.orEmpty()) }
    var syllabus by remember { mutableStateOf(editingItem?.entity?.syllabusNotes.orEmpty()) }
    var examDate by remember {
        mutableStateOf(
            editingItem?.entity?.examDateJalali?.let(::formatJalaliIntAscii) ?: defaultDateStr
        )
    }
    var examType by remember { mutableStateOf(editingItem?.entity?.examType ?: ExamType.CLASS_EXAM) }
    var durationText by remember { mutableStateOf(editingItem?.entity?.durationMinutes?.toString() ?: "60") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (editingItem == null) "افزودن امتحان جدید" else "ویرایش امتحان") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (subjects.isNotEmpty()) {
                    Text("درس:", style = MaterialTheme.typography.labelMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        subjects.take(8).forEach { sub ->
                            FilterChip(
                                selected = selectedSubjectId == sub.id,
                                onClick = { selectedSubjectId = sub.id },
                                label = { Text(sub.title) }
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("عنوان امتحان") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = examDate,
                    onValueChange = { examDate = it },
                    label = { Text("تاریخ امتحان شمسی (YYYY/MM/DD)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        ExamType.QUIZ to "کوییز",
                        ExamType.CLASS_EXAM to "امتحان کلاسی",
                        ExamType.MIDTERM to "میان‌ترم",
                        ExamType.FINAL to "پایان‌ترم"
                    ).forEach { (type, label) ->
                        FilterChip(
                            selected = examType == type,
                            onClick = { examType = type },
                            label = { Text(label) }
                        )
                    }
                }
                OutlinedTextField(
                    value = durationText,
                    onValueChange = { durationText = it },
                    label = { Text("مدت امتحان (دقیقه)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = syllabus,
                    onValueChange = { syllabus = it },
                    label = { Text("بودجه‌بندی / فصل‌ها (اختیاری)") },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (title.isNotBlank()) {
                        val sub = subjects.firstOrNull { it.id == selectedSubjectId }
                        onSave(
                            editingItem?.entity?.id,
                            sub?.id,
                            sub?.title ?: editingItem?.displaySubjectTitle ?: "عمومی",
                            title,
                            syllabus.takeIf { it.isNotBlank() },
                            examDate,
                            examType,
                            durationText.trim().toIntOrNull()
                        )
                        onDismiss()
                    }
                }
            ) {
                Text("ذخیره")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("لغو") }
        }
    )
}

@Composable
fun ExamScoreDialog(
    exam: ExamViewItem,
    onDismiss: () -> Unit,
    onSaveScore: (Double, Double) -> Unit,
    onClearScore: () -> Unit
) {
    var scoreText by remember { mutableStateOf(exam.entity.scoreObtained?.toString().orEmpty()) }
    var maxScoreText by remember { mutableStateOf(exam.entity.maxScore?.toString() ?: "20") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("ثبت نمره: ${exam.entity.title}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = scoreText,
                    onValueChange = { scoreText = it },
                    label = { Text("نمره کسب‌شده") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = maxScoreText,
                    onValueChange = { maxScoreText = it },
                    label = { Text("سقف نمره (مثلاً ۲۰ یا ۱۰۰)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val s = scoreText.trim().toDoubleOrNull()
                    val m = maxScoreText.trim().toDoubleOrNull()
                    if (s != null && m != null && m > 0.0 && s in 0.0..m) {
                        onSaveScore(s, m)
                        onDismiss()
                    }
                }
            ) {
                Text("ثبت نمره")
            }
        },
        dismissButton = {
            Row {
                if (exam.entity.scoreObtained != null) {
                    TextButton(onClick = { onClearScore(); onDismiss() }) { Text("پاک کردن نمره") }
                }
                TextButton(onClick = onDismiss) { Text("لغو") }
            }
        }
    )
}

@Composable
fun ReminderScheduleDialog(
    ownerTitle: String,
    onDismiss: () -> Unit,
    onConfirmDelayMinutes: (Long) -> Unit
) {
    var selectedDelay by remember { mutableStateOf(60L) }
    val presets = listOf(15L to "۱۵ دقیقه بعد", 60L to "۱ ساعت بعد", 180L to "۳ ساعت بعد", 1440L to "فردا همین ساعت")

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("تنظیم یادآور آفلاین") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("برای: $ownerTitle", style = MaterialTheme.typography.bodyMedium)
                presets.forEach { (mins, label) ->
                    FilterChip(
                        selected = selectedDelay == mins,
                        onClick = { selectedDelay = mins },
                        label = { Text(label) }
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = { onConfirmDelayMinutes(selectedDelay); onDismiss() }) {
                Text("ثبت یادآور")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("لغو") }
        }
    )
}

internal fun formatJalaliIntAscii(dateInt: Int): String {
    val y = dateInt / 10000
    val m = (dateInt % 10000) / 100
    val d = dateInt % 100
    return "%04d/%02d/%02d".format(y, m, d)
}
