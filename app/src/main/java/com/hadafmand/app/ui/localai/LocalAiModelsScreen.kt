package com.hadafmand.app.ui.localai

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.hadafmand.app.core.localai.model.AcceleratorPreference
import com.hadafmand.app.core.localai.model.ModelCompatibilityEvaluation
import com.hadafmand.app.core.localai.model.ModelCompatibilityStatus
import com.hadafmand.app.core.localai.model.ModelDownloadProgress
import com.hadafmand.app.core.localai.model.ModelDownloadStatus
import com.hadafmand.app.core.localai.model.ModelSelectionMode
import com.hadafmand.app.core.localai.model.ModelSpec
import com.hadafmand.app.core.localai.preferences.AttachmentRetentionPolicy
import java.util.Locale

data class LocalAiModelsCallbacks(
    val onSetSelectionMode: (ModelSelectionMode) -> Unit,
    val onSetAccelerator: (AcceleratorPreference) -> Unit,
    val onSetWifiOnlyDownloads: (Boolean) -> Unit = {},
    val onSetDownloadSource: (com.hadafmand.app.core.localai.model.ModelDownloadSourceId) -> Unit = {},
    val onSetMirrorDownloadsEnabled: (Boolean) -> Unit = {},
    val onStartDownload: (ModelSpec) -> Unit,
    val onPauseDownload: (String) -> Unit,
    val onCancelDownload: (String) -> Unit,
    val onImportSafUri: (android.net.Uri, ModelSpec?) -> Unit,
    val onActivateModel: (String) -> Unit,
    val onDeleteModel: (String) -> Unit,
    val onSetSaveHistory: (Boolean) -> Unit,
    val onClearAllHistory: () -> Unit,
    val onSetAiMemoryEnabled: (Boolean) -> Unit,
    val onAddMemoryFact: (String, String) -> Unit,
    val onDeleteMemoryFact: (String) -> Unit,
    val onClearAllAiMemory: () -> Unit,
    val onSetAttachmentPolicy: (AttachmentRetentionPolicy) -> Unit,
    val onClearAllAttachments: () -> Unit,
    val onDismissMessages: () -> Unit
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun LocalAiModelsScreen(
    uiState: LocalAiModelsUiState,
    callbacks: LocalAiModelsCallbacks,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    BackHandler { onNavigateBack() }

    var safTargetSpec by remember { mutableStateOf<ModelSpec?>(null) }
    var pendingDeleteModelId by remember { mutableStateOf<String?>(null) }
    var newMemoryText by remember { mutableStateOf("") }

    val safModelLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            callbacks.onImportSafUri(uri, safTargetSpec)
        }
        safTargetSpec = null
    }

    val modelState = uiState.modelState

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .testTag("screen_local_ai_models"),
        topBar = {
            TopAppBar(
                title = { Text("مدیریت مدل‌های هوش مصنوعی محلی") },
                navigationIcon = {
                    IconButton(
                        onClick = onNavigateBack,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("local_ai_models_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "بازگشت"
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 600.dp)
                    .testTag("local_ai_models_list"),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                if (uiState.cryptoHealthWarningFa != null) {
                    item(key = "crypto_health_warning") {
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("local_ai_crypto_warning_banner")
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Warning,
                                    contentDescription = "هشدار رمزنگاری",
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = uiState.cryptoHealthWarningFa,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                        }
                    }
                }

                if (uiState.statusMessageFa != null || uiState.errorMessageFa != null) {
                    item(key = "models_feedback") {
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

                // 1. Device Capability Profiler Report
                if (modelState != null) {
                    item(key = "profiler_card") {
                        val report = modelState.capabilityReport
                        val hw = report.hardware
                        Card(
                            shape = MaterialTheme.shapes.large,
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("local_ai_profiler_card")
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Filled.Memory, contentDescription = null, modifier = Modifier.size(20.dp))
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = "ارزیابی سخت‌افزار دستگاه — ${report.tier.labelFa}",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                Text(
                                    text = "گفت‌وگو: ${report.featureMatrix.textChat.labelFa} • تحلیل تصویر: ${report.featureMatrix.imageAnalysis.labelFa} • استخراج فایل: ${report.featureMatrix.fileTextExtraction.labelFa}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                HorizontalDivider()
                                Text(
                                    text = "مشخصات واقعی دستگاه (بدون تخمین جعلی):",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = "• رم کل: ${formatGb(hw.totalRamBytes)} | رم آزاد فعلی: ${formatGb(hw.availableRamBytes)} (${hw.memoryPressure.labelFa})",
                                    style = MaterialTheme.typography.bodySmall
                                )
                                Text(
                                    text = "• فضای آزاد داخلی: ${formatGb(hw.freeInternalStorageBytes)} | معماری: ${hw.supportedAbis.firstOrNull() ?: "نامشخص"} | هسته: ${hw.cpuCoreCount}",
                                    style = MaterialTheme.typography.bodySmall
                                )
                                Text(
                                    text = "• وضعیت دما: ${hw.thermalStatus.labelFa} | نسخه موتور LiteRT-LM: ${hw.runtimeVersion}",
                                    style = MaterialTheme.typography.bodySmall
                                )
                                val measured = report.measuredPerformance
                                if (measured != null) {
                                    val ttftPart = measured.timeToFirstTokenMs?.let { " • اولین نشانه: ${it}ms" }.orEmpty()
                                    val cpsPart = measured.measuredCharsPerSecond?.let {
                                        " • سرعت اندازه‌گیری‌شده: ${String.format(Locale.US, "%.1f", it)} کاراکتر/ثانیه"
                                    }.orEmpty()
                                    val memPart = when {
                                        measured.processPssBytes != null -> " • حافظه کل فرآیند (PSS): ${formatGb(measured.processPssBytes)}"
                                        measured.nativeHeapBytes != null -> " • حافظه بومی (Native): ${formatGb(measured.nativeHeapBytes)}"
                                        else -> ""
                                    }
                                    Text(
                                        text = "• کارایی اندازه‌گیری‌شده روی همین گوشی: زمان بارگذاری ${measured.modelLoadTimeMs}ms$ttftPart$cpsPart$memPart",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                    val estTps = measured.estimatedTokensPerSecond ?: measured.tokensPerSecond
                                    if (estTps != null) {
                                        Text(
                                            text = "• سرعت تخمینی توکن (تقریبی از تعداد کاراکتر): ~${String.format(Locale.US, "%.1f", estTps)} توکن/ثانیه",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                } else {
                                    Text(
                                        text = "• کارایی واقعی اجرا: پس از اولین پاسخ مدل روی همین گوشی ثبت می‌شود.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                                report.disclaimersFa.take(2).forEach { note ->
                                    Text(
                                        text = "ⓘ $note",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }

                    // 2. Selection Mode & Accelerator Preference
                    item(key = "selection_mode_card") {
                        Card(
                            shape = MaterialTheme.shapes.large,
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(
                                    text = "نحوه انتخاب مدل و شتاب‌دهنده پردازش",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    ModelSelectionMode.entries.forEach { mode ->
                                        FilterChip(
                                            selected = modelState.preferences.selectionMode == mode,
                                            onClick = { callbacks.onSetSelectionMode(mode) },
                                            label = { Text(mode.labelFa) },
                                            modifier = Modifier.testTag("local_ai_mode_${mode.name.lowercase()}")
                                        )
                                    }
                                }
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    AcceleratorPreference.entries.forEach { pref ->
                                        FilterChip(
                                            selected = modelState.preferences.acceleratorPreference == pref,
                                            onClick = { callbacks.onSetAccelerator(pref) },
                                            label = { Text(pref.labelFa) }
                                        )
                                    }
                                }
                                HorizontalDivider()
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "دانلود مدل فقط با Wi-Fi (شبکه نامحدود)",
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        Text(
                                            text = "در صورت فعال بودن، دانلود مدل‌های حجیم روی اینترنت همراه متوقف می‌شود.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Switch(
                                        checked = modelState.preferences.wifiOnlyDownloads,
                                        onCheckedChange = callbacks.onSetWifiOnlyDownloads,
                                        modifier = Modifier.testTag("local_ai_toggle_wifi_only")
                                    )
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("فعال‌کردن منبع اختیاری HF-Mirror و جایگزینی هنگام خطای شبکه", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                    Switch(checked = modelState.preferences.mirrorDownloadsEnabled,
                                        onCheckedChange = callbacks.onSetMirrorDownloadsEnabled)
                                }
                                Text("این آینه برای فایل بررسی‌شده به منبع اصلی برگشته است؛ دسترسی مستقل روی اینترنت ایران تأیید نشده. ModelScope فعلاً به‌دلیل خطای 403 فعال نیست.", style = MaterialTheme.typography.bodySmall)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    com.hadafmand.app.core.localai.model.ModelDownloadSourceId.entries.forEach { source ->
                                        FilterChip(selected = modelState.preferences.preferredDownloadSource == source,
                                            enabled = source == com.hadafmand.app.core.localai.model.ModelDownloadSourceId.HUGGING_FACE || modelState.preferences.mirrorDownloadsEnabled,
                                            onClick = { callbacks.onSetDownloadSource(source) }, label = { Text(source.labelFa) })
                                    }
                                }
                                OutlinedButton(
                                    onClick = {
                                        safTargetSpec = null
                                        safModelLauncher.launch(arrayOf("*/*"))
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .testTag("local_ai_import_saf_button")
                                ) {
                                    Icon(Icons.Filled.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("وارد کردن فایل محلی .litertlm از حافظه گوشی (SAF)")
                                }
                            }
                        }
                    }

                    // 3. Catalog Model Cards
                    item(key = "catalog_header") {
                        Text(
                            text = "کاتالوگ مدل‌های آزاد (Apache 2.0) — دانلود فقط با رضایت شما",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    modelState.selectionDecision.evaluations.sortedBy { it.spec.requiredTier.rank }.forEach { eval ->
                        val installedRec = modelState.installedModels.firstOrNull { it.modelId == eval.spec.id }
                        val isActive = modelState.activeInstalledModel?.modelId == eval.spec.id
                        val downloadProgress = modelState.downloadProgressByModelId[eval.spec.id]
                        item(key = "model_card_${eval.spec.id}") {
                            ModelCatalogCard(
                                eval = eval,
                                isInstalled = installedRec != null,
                                isActive = isActive,
                                downloadProgress = downloadProgress,
                                onDownload = { callbacks.onStartDownload(eval.spec) },
                                onPause = { callbacks.onPauseDownload(eval.spec.id) },
                                onCancel = { callbacks.onCancelDownload(eval.spec.id) },
                                onImportForSpec = {
                                    safTargetSpec = eval.spec
                                    safModelLauncher.launch(arrayOf("*/*"))
                                },
                                onActivate = { callbacks.onActivateModel(eval.spec.id) },
                                onRequestDelete = { pendingDeleteModelId = eval.spec.id }
                            )
                        }
                    }

                    // Also show any custom SAF-imported models not in catalog
                    val catalogIds = modelState.selectionDecision.evaluations.map { it.spec.id }.toSet()
                    val customModels = modelState.installedModels.filter { it.modelId !in catalogIds }
                    customModels.forEach { custom ->
                        val isActive = modelState.activeInstalledModel?.modelId == custom.modelId
                        item(key = "custom_model_${custom.modelId}") {
                            Card(
                                shape = MaterialTheme.shapes.large,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(14.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        text = "${custom.displayNameFa} (${custom.fileName})",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Text(
                                        text = "حجم: ${formatGb(custom.fileSizeBytes)} • فقط متنی • واردشده از SAF",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (!isActive) {
                                            Button(onClick = { callbacks.onActivateModel(custom.modelId) }) {
                                                Text("فعال‌سازی")
                                            }
                                        }
                                        OutlinedButton(onClick = { pendingDeleteModelId = custom.modelId }) {
                                            Text("حذف فیزیکی")
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 4. Separated Privacy & Retention Controls (Settings A, B, C)
                    item(key = "privacy_controls_card") {
                        val prefs = modelState.preferences
                        Card(
                            shape = MaterialTheme.shapes.large,
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("local_ai_privacy_card")
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Filled.Security, contentDescription = null, modifier = Modifier.size(20.dp))
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = "حریم خصوصی و نگهداری داده‌های هوش مصنوعی",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold
                                    )
                                }

                                // Setting A: History
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("الف) ذخیره تاریخچه مکالمات (رمزنگاری‌شده)", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                        Text("خاموش کردن = حالت گفت‌وگوی موقت بدون ذخیره روی دیسک.", style = MaterialTheme.typography.bodySmall)
                                    }
                                    Switch(
                                        checked = prefs.saveConversationHistory,
                                        onCheckedChange = callbacks.onSetSaveHistory,
                                        modifier = Modifier.testTag("local_ai_toggle_history")
                                    )
                                }
                                OutlinedButton(
                                    onClick = callbacks.onClearAllHistory,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .testTag("local_ai_clear_history_button")
                                ) {
                                    Text("پاک‌سازی کامل تاریخچه مکالمات")
                                }

                                HorizontalDivider()

                                // Setting B: AI Memory
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text("ب) حافظه گفت‌وگوی هوشمند (مستقل از تاریخچه)", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                        Text("فقط نکات آموزشی تأییدشده توسط شما را برای پاسخ‌های آینده نگه می‌دارد.", style = MaterialTheme.typography.bodySmall)
                                    }
                                    Switch(
                                        checked = prefs.aiConversationalMemoryEnabled,
                                        onCheckedChange = callbacks.onSetAiMemoryEnabled,
                                        modifier = Modifier.testTag("local_ai_toggle_memory")
                                    )
                                }
                                if (prefs.aiConversationalMemoryEnabled) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        OutlinedTextField(
                                            value = newMemoryText,
                                            onValueChange = { newMemoryText = it },
                                            label = { Text("افزودن ترجیح آموزشی (مثلاً: پایه دهم تجربی)") },
                                            singleLine = true,
                                            modifier = Modifier.weight(1f)
                                        )
                                        IconButton(
                                            onClick = {
                                                if (newMemoryText.isNotBlank()) {
                                                    callbacks.onAddMemoryFact("ترجیح آموزشی", newMemoryText)
                                                    newMemoryText = ""
                                                }
                                            },
                                            modifier = Modifier.size(48.dp)
                                        ) {
                                            Icon(Icons.Filled.Add, contentDescription = "افزودن به حافظه")
                                        }
                                    }
                                    uiState.memoryFacts.forEach { fact ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = "• ${fact.factText}",
                                                style = MaterialTheme.typography.bodySmall,
                                                modifier = Modifier.weight(1f)
                                            )
                                            IconButton(
                                                onClick = { callbacks.onDeleteMemoryFact(fact.id) },
                                                modifier = Modifier.size(48.dp)
                                            ) {
                                                Icon(Icons.Filled.Delete, contentDescription = "حذف مورد حافظه")
                                            }
                                        }
                                    }
                                }
                                OutlinedButton(
                                    onClick = callbacks.onClearAllAiMemory,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .testTag("local_ai_clear_memory_button")
                                ) {
                                    Text("پاک‌سازی حافظه گفت‌وگوی هوشمند (${uiState.memoryFacts.size} مورد)")
                                }

                                HorizontalDivider()

                                // Setting C: Attachment Retention
                                Text(
                                    text = "ج) سیاست نگهداری پیوست‌ها (فایل و تصویر)",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.SemiBold
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    AttachmentRetentionPolicy.entries.forEach { policy ->
                                        FilterChip(
                                            selected = prefs.attachmentRetentionPolicy == policy,
                                            onClick = { callbacks.onSetAttachmentPolicy(policy) },
                                            label = { Text(policy.labelFa) }
                                        )
                                    }
                                }
                                OutlinedButton(
                                    onClick = callbacks.onClearAllAttachments,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .testTag("local_ai_clear_attachments_button")
                                ) {
                                    Text("حذف فیزیکی پیوست‌های ذخیره‌شده (${uiState.storedAttachmentCount} فایل)")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    pendingDeleteModelId?.let { targetId ->
        AlertDialog(
            onDismissRequest = { pendingDeleteModelId = null },
            title = { Text("حذف فیزیکی مدل محلی") },
            text = { Text("آیا مطمئن هستید که می‌خواهید فایل این مدل را از حافظه داخلی گوشی حذف کنید؟ فضای ذخیره‌سازی پس از حذف آزاد می‌شود.") },
            confirmButton = {
                Button(
                    onClick = {
                        callbacks.onDeleteModel(targetId)
                        pendingDeleteModelId = null
                    }
                ) {
                    Text("حذف مدل")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteModelId = null }) {
                    Text("انصراف")
                }
            }
        )
    }
}

@Composable
private fun ModelCatalogCard(
    eval: ModelCompatibilityEvaluation,
    isInstalled: Boolean,
    isActive: Boolean,
    downloadProgress: ModelDownloadProgress?,
    onDownload: () -> Unit,
    onPause: () -> Unit,
    onCancel: () -> Unit,
    onImportForSpec: () -> Unit,
    onActivate: () -> Unit,
    onRequestDelete: () -> Unit
) {
    val spec = eval.spec
    val isDownloading = downloadProgress?.status == ModelDownloadStatus.DOWNLOADING ||
        downloadProgress?.status == ModelDownloadStatus.RETRYING ||
        downloadProgress?.status == ModelDownloadStatus.VALIDATING ||
        downloadProgress?.status == ModelDownloadStatus.INSTALLING
    val isPaused = downloadProgress?.status == ModelDownloadStatus.PAUSED

    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = if (isActive) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            }
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("model_card_${spec.id}")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = spec.displayNameFa,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "نسخه ${spec.version} • ${spec.license} • حجم ${formatGb(spec.fileSizeBytes)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (isActive) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Filled.CheckCircle,
                            contentDescription = "مدل فعال",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("فعال", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }

            Text(
                text = "رده ${spec.requiredTier.name} • سازگاری تخمینی: ${eval.status.labelFa} • قابلیت تصویر: ${if (spec.supportsVision) "دارد (Vision)" else "ندارد (فقط متنی)"}",
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                color = when (eval.status) {
                    ModelCompatibilityStatus.INCOMPATIBLE -> MaterialTheme.colorScheme.error
                    ModelCompatibilityStatus.RECOMMENDED -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurface
                }
            )

            eval.blockingReasonsFa.forEach { reason ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }

            spec.limitationsFa.forEach { limit ->
                Text(
                    text = "• $limit",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (isDownloading || isPaused) {
                LinearProgressIndicator(
                    progress = { downloadProgress.fraction },
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    text = "${downloadProgress.messageFa} (${(downloadProgress.fraction * 100f).toInt()}٪)",
                    style = MaterialTheme.typography.labelSmall
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                when {
                    isInstalled -> {
                        if (!isActive) {
                            Button(
                                onClick = onActivate,
                                enabled = eval.isRunnable,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                            ) {
                                Text("فعال‌سازی مدل")
                            }
                        }
                        OutlinedButton(
                            onClick = onRequestDelete,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                        ) {
                            Icon(Icons.Filled.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("حذف فیزیکی")
                        }
                    }

                    isDownloading && downloadProgress?.status == ModelDownloadStatus.INSTALLING -> {
                        Text("در حال ثبت امن نصب؛ لطفاً تا پایان این مرحله صبر کنید.", style = MaterialTheme.typography.bodySmall)
                    }
                    isDownloading -> {
                        OutlinedButton(
                            onClick = onPause,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                        ) {
                            Icon(Icons.Filled.Pause, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("توقف موقت")
                        }
                        TextButton(
                            onClick = onCancel,
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) {
                            Text("لغو")
                        }
                    }

                    else -> {
                        if (spec.canDirectDownload) {
                            Button(
                                onClick = onDownload,
                                enabled = eval.isRunnable,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("download_model_${spec.id}")
                            ) {
                                Icon(Icons.Filled.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(if (isPaused) "ادامه دانلود" else "دانلود امن (HTTPS)")
                            }
                        }
                        if (isPaused) {
                            TextButton(
                                onClick = onCancel,
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) {
                                Text("لغو")
                            }
                        } else {
                            OutlinedButton(
                                onClick = onImportForSpec,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                            ) {
                                Text("ورود با SAF")
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatGb(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024.0) {
        String.format(Locale.US, "%.2f گیگابایت", mb / 1024.0)
    } else {
        String.format(Locale.US, "%.0f مگابایت", mb)
    }
}
