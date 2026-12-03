package com.hadafmand.app.ui.profile

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

data class BackupCallbacks(
    val onExportBackupToUri: (Uri, String) -> Unit,
    val onInspectBackupFromUri: (Uri, String) -> Unit,
    val onConfirmRestore: () -> Unit,
    val onCancelRestore: () -> Unit,
    val onRunHealthCheck: () -> Unit,
    val onDismissMessages: () -> Unit
)

@Composable
fun BackupSectionCard(
    uiState: BackupUiState,
    callbacks: BackupCallbacks,
    modifier: Modifier = Modifier
) {
    var showExportPassDialog by remember { mutableStateOf(false) }
    var showRestorePassDialog by remember { mutableStateOf(false) }
    var pendingExportPassphrase by remember { mutableStateOf("") }
    var pendingRestorePassphrase by remember { mutableStateOf("") }

    val exportFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val pass = pendingExportPassphrase
        pendingExportPassphrase = ""
        if (uri != null && pass.isNotEmpty()) {
            callbacks.onExportBackupToUri(uri, pass)
        }
    }

    val restoreFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val pass = pendingRestorePassphrase
        pendingRestorePassphrase = ""
        if (uri != null && pass.isNotEmpty()) {
            callbacks.onInspectBackupFromUri(uri, pass)
        }
    }

    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = modifier
            .fillMaxWidth()
            .testTag("profile_backup_card")
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Filled.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Text(
                    text = "پشتیبان‌گیری رمزنگاری‌شده (.hdfbak) و نگهداری",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            }
            Text(
                text = "رمزنگاری محلی AES-256-GCM با PBKDF2-HMAC-SHA256 (۶۰۰٬۰۰۰ دور) و احراز هویت هدر ۴۵ بایتی. بازیابی ابتدا پیش‌نمایش نشان می‌دهد و به‌صورت نسلی (Generational) و امن انجام می‌شود.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (uiState.statusMessageFa != null || uiState.errorMessageFa != null) {
                val isError = uiState.errorMessageFa != null
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(modifier = Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = uiState.errorMessageFa ?: uiState.statusMessageFa.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = callbacks.onDismissMessages) { Text("بستن") }
                    }
                }
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { showExportPassDialog = true },
                    enabled = !uiState.isBusy,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("profile_btn_export_backup")
                ) {
                    Icon(Icons.Filled.SaveAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("ایجاد پشتیبان")
                }
                OutlinedButton(
                    onClick = { showRestorePassDialog = true },
                    enabled = !uiState.isBusy,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("profile_btn_restore_backup")
                ) {
                    Icon(Icons.Filled.Restore, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("بازیابی پشتیبان")
                }
            }

            HorizontalDivider()
            OutlinedButton(
                onClick = callbacks.onRunHealthCheck,
                enabled = !uiState.isBusy,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("profile_btn_health_check")
            ) {
                Icon(Icons.Filled.Build, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("پاک‌سازی پیوست‌های بی‌سرپرست و همگام‌سازی یادآورها")
            }
        }
    }

    if (showExportPassDialog) {
        var pass by remember { mutableStateOf("") }
        var confirmPass by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showExportPassDialog = false },
            title = { Text("تعیین گذرواژه پشتیبان رمزنگاری‌شده") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "گذرواژه باید حداقل ۱۲ کاراکتر و شامل حداقل ۴ کاراکتر متفاوت باشد. در صورت فراموشی، بازیابی فایل ممکن نیست.",
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = pass,
                        onValueChange = { pass = it },
                        label = { Text("گذرواژه قوی (حداقل ۱۲ کاراکتر)") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = confirmPass,
                        onValueChange = { confirmPass = it },
                        label = { Text("تکرار گذرواژه") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = pass.length >= 12 && pass == confirmPass,
                    onClick = {
                        pendingExportPassphrase = pass
                        showExportPassDialog = false
                        exportFileLauncher.launch("hadafmand_backup.hdfbak")
                    }
                ) { Text("انتخاب مسیر ذخیره") }
            },
            dismissButton = { TextButton(onClick = { showExportPassDialog = false }) { Text("لغو") } }
        )
    }

    if (showRestorePassDialog) {
        var pass by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showRestorePassDialog = false },
            title = { Text("ورود گذرواژه فایل پشتیبان") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("ابتدا فایل پشتیبان رمزگشایی و پیش‌نمایش آن بدون تغییر داده‌های فعلی نمایش داده می‌شود.", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = pass,
                        onValueChange = { pass = it },
                        label = { Text("گذرواژه فایل .hdfbak") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    enabled = pass.isNotEmpty(),
                    onClick = {
                        pendingRestorePassphrase = pass
                        showRestorePassDialog = false
                        restoreFileLauncher.launch(arrayOf("*/*"))
                    }
                ) { Text("انتخاب فایل و پیش‌نمایش") }
            },
            dismissButton = { TextButton(onClick = { showRestorePassDialog = false }) { Text("لغو") } }
        )
    }

    // Non-destructive Preview Confirmation Dialog BEFORE executing destructive restore
    uiState.pendingRestorePreview?.let { preview ->
        val totalRows = preview.tableRowCounts.values.sum()
        AlertDialog(
            onDismissRequest = callbacks.onCancelRestore,
            title = { Text("تأیید نهایی بازیابی پشتیبان") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("فایل پشتیبان با موفقیت رمزگشایی و اعتبارسنجی شد:", fontWeight = FontWeight.Bold)
                    Text("• نسخه قالب: ${preview.formatVersion} | اسکیما: v${preview.schemaVersion}")
                    Text("• دورهای KDF: ${preview.kdfIterations}")
                    Text("• مجموع رکوردهای دیتابیس: $totalRows")
                    Text("• فایل‌های پیوست: ${preview.attachmentFileCount}")
                    Text("• رویدادهای لایه ۲ و ۳ تقویم: ${preview.overlayCount}")
                    Text("• پروژه‌های پژوهش: ${preview.researchProjectCount}")
                    Text(
                        text = "با تأیید، داده‌های فعلی به‌صورت تراکنشی و نسلی با محتوای این پشتیبان جایگزین می‌شوند.",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            },
            confirmButton = {
                Button(onClick = callbacks.onConfirmRestore) { Text("تأیید و بازیابی کامل") }
            },
            dismissButton = {
                TextButton(onClick = callbacks.onCancelRestore) { Text("انصراف") }
            }
        )
    }
}
