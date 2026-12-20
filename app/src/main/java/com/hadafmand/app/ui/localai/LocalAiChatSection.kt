package com.hadafmand.app.ui.localai

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AddComment
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Undo
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hadafmand.app.core.localai.files.LocalFileProcessor
import com.hadafmand.app.core.localai.runtime.RuntimePhase
import com.hadafmand.app.core.localai.storage.AiAttachmentKind
import com.hadafmand.app.core.localai.storage.AiConversationSummary
import com.hadafmand.app.core.localai.storage.AiMessage
import com.hadafmand.app.core.localai.storage.AiMessageRole
import com.hadafmand.app.core.localai.storage.AiMessageStatus

data class LocalAiChatCallbacks(
    val onSendMessage: (String) -> Unit,
    val onConsumePreservedDraft: () -> Unit = {},
    val onStopGeneration: () -> Unit,
    val onRetryLastMessage: () -> Unit,
    val onNewConversation: () -> Unit,
    val onSelectConversation: (String) -> Unit,
    val onRenameConversation: (String, String) -> Unit,
    val onDeleteConversation: (String) -> Unit,
    val onAttachDocumentUri: (android.net.Uri) -> Unit,
    val onAttachVisionImageUri: (android.net.Uri) -> Unit,
    val onClearAttachmentDraft: () -> Unit,
    val onConfirmToolAction: () -> Unit,
    val onCancelToolAction: () -> Unit,
    val onUndoToolAction: () -> Unit,
    val onDismissNotices: () -> Unit,
    val onOpenModelManager: () -> Unit,
    val onDownloadStarterModel: () -> Unit = {},
    val onDismissStarterOffer: () -> Unit = {},
    val onPauseStarterDownload: () -> Unit = {},
    val onCancelStarterDownload: () -> Unit = {}
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LocalAiChatSection(
    uiState: LocalAiChatUiState,
    callbacks: LocalAiChatCallbacks,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var inputText by remember { mutableStateOf("") }
    val preservedDraftText = uiState.session.preservedDraftText
    androidx.compose.runtime.LaunchedEffect(preservedDraftText) {
        if (!preservedDraftText.isNullOrEmpty() && inputText.isBlank()) {
            inputText = preservedDraftText
            callbacks.onConsumePreservedDraft()
        }
    }
    var showHistoryDialog by remember { mutableStateOf(false) }
    var showVisionUnavailableDialog by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<AiConversationSummary?>(null) }
    var renameInput by remember { mutableStateOf("") }

    val documentPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            callbacks.onAttachDocumentUri(uri)
        }
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            callbacks.onAttachVisionImageUri(uri)
        }
    }

    val activeModel = uiState.modelState?.activeInstalledModel
    val supportsVision = uiState.modelState?.activeModelSupportsVision == true
    val activeConv = uiState.session.activeConversation

    LaunchedEffect(uiState.showVisionModelManagementPrompt) {
        if (uiState.showVisionModelManagementPrompt) {
            showVisionUnavailableDialog = true
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag("local_ai_chat_section"),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Model Status & Offline Guarantee Card
        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(
                containerColor = if (activeModel != null) {
                    MaterialTheme.colorScheme.secondaryContainer
                } else {
                    MaterialTheme.colorScheme.errorContainer
                }
            ),
            modifier = Modifier.fillMaxWidth()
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
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Memory,
                            contentDescription = "وضعیت مدل محلی",
                            tint = if (activeModel != null) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.onErrorContainer
                            },
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column {
                            Text(
                                text = activeModel?.displayNameFa ?: if (uiState.modelState?.installedModels?.isNotEmpty() == true)
                                    "مدل نصب‌شده در وضعیت فعلی قابل اجرا نیست" else "هیچ مدل محلی نصب نشده است",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = if (activeModel != null) {
                                    val visionTag = if (supportsVision) "چندوجهی (متن + تصویر)" else "فقط متنی (بدون تحلیل تصویر)"
                                    val backendTag = uiState.runtime.textAccelerator?.let { " • اجرا: ${it.name}" }.orEmpty()
                                    "${uiState.runtime.phase.labelFa}$backendTag • $visionTag"
                                } else {
                                    "برای گفت‌وگوی کاملاً آفلاین، یک مدل LiteRT-LM نصب یا وارد کنید."
                                },
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = callbacks.onOpenModelManager,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("local_ai_open_models_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Tune,
                            contentDescription = "مدیریت مدل‌ها",
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("مدیریت مدل‌ها")
                    }
                }

                if (uiState.runtime.phase == RuntimePhase.LOADING) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("local_ai_image_generation_card")
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Filled.Image,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "تولید تصویر آفلاین",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onTertiaryContainer
                    )
                }
                Text(
                    text = uiState.imageGenerationAvailability.messageFa,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer
                )
                Text(
                    text = "مدل‌های Vision موجود فقط تصویر را تحلیل می‌کنند؛ تولید تصویر تا تأیید مدل و موتور محلی فعال نمی‌شود. در صورت فعال‌سازی، خروجی فقط رمزگذاری‌شده در حافظهٔ خصوصی برنامه ذخیره خواهد شد.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer
                )
                TextButton(
                    onClick = callbacks.onOpenModelManager,
                    modifier = Modifier.testTag("local_ai_image_generation_models_button")
                ) {
                    Text("مشاهدهٔ مدل‌های محلی")
                }
            }
        }

        val starterState = uiState.modelState
        if (starterState != null && starterState.installedModels.isEmpty() && !starterState.preferences.starterOfferDismissed) {
            val starterId = com.hadafmand.app.core.localai.model.ModelCatalog.QWEN3_0_6B_INT4.id
            val evaluation = starterState.selectionDecision.evaluations.firstOrNull { it.spec.id == starterId }
            val progress = starterState.downloadProgressByModelId[starterId]
            val activeDownload = progress?.status in setOf(
                com.hadafmand.app.core.localai.model.ModelDownloadStatus.DOWNLOADING,
                com.hadafmand.app.core.localai.model.ModelDownloadStatus.RETRYING,
                com.hadafmand.app.core.localai.model.ModelDownloadStatus.VALIDATING,
                com.hadafmand.app.core.localai.model.ModelDownloadStatus.INSTALLING)
            Card(modifier = Modifier.fillMaxWidth().testTag("local_ai_starter_offer")) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("شروع گفت‌وگوی سبک و محلی", style = MaterialTheme.typography.titleSmall)
                    Text("مدل Qwen3 INT4 حدود ۳۴۵ مگابایت دریافت می‌کند؛ پس از نصب، گفت‌وگو بدون اینترنت انجام می‌شود. کیفیت و مصرف حافظه در هدفمند روی گوشی واقعی هنوز تأیید نشده است.", style = MaterialTheme.typography.bodySmall)
                    Text("منبع: ${starterState.preferences.preferredDownloadSource.labelFa}؛ فقط Wi-Fi: ${if (starterState.preferences.wifiOnlyDownloads) "روشن" else "خاموش"}", style = MaterialTheme.typography.bodySmall)
                    if (evaluation?.isRunnable != true) {
                        Text(evaluation?.blockingReasonsFa?.firstOrNull() ?: "این گوشی در وضعیت فعلی برای بارگذاری مدل آغازین مناسب نیست.", color = MaterialTheme.colorScheme.error)
                    }
                    progress?.let {
                        Text(it.messageFa.orEmpty(), style = MaterialTheme.typography.bodySmall)
                        LinearProgressIndicator(progress = { it.fraction }, modifier = Modifier.fillMaxWidth())
                    }
                    if (progress?.status == com.hadafmand.app.core.localai.model.ModelDownloadStatus.INSTALLING) {
                        Text("در حال ثبت امن نصب…", style = MaterialTheme.typography.bodySmall)
                    } else if (activeDownload) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(onClick = callbacks.onPauseStarterDownload) { Text("توقف موقت") }
                            TextButton(onClick = callbacks.onCancelStarterDownload) { Text("لغو دریافت") }
                        }
                    } else {
                        Button(onClick = callbacks.onDownloadStarterModel, enabled = evaluation?.isRunnable == true,
                            modifier = Modifier.testTag("local_ai_starter_consent")) {
                            Text(if (progress != null) "ادامه با رضایت من" else "موافقم؛ دریافت مدل سبک")
                        }
                        TextButton(onClick = callbacks.onDismissStarterOffer) { Text("بعداً") }
                    }
                    TextButton(onClick = callbacks.onOpenModelManager) { Text("تنظیم شبکه، منبع و سایر مدل‌ها") }
                }
            }
        }

        // 2. Conversation Header & History Actions
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = activeConv?.title ?: "گفت‌وگوی جدید",
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    onClick = { showHistoryDialog = true },
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("local_ai_history_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.History,
                        contentDescription = "تاریخچه مکالمات",
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("تاریخچه (${uiState.conversationSummaries.size})")
                }
                TextButton(
                    onClick = callbacks.onNewConversation,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("local_ai_new_chat_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.AddComment,
                        contentDescription = "گفت‌وگوی جدید",
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("جدید")
                }
            }
        }

        // 3. Transient Notices & Errors
        val noticeText = uiState.session.transientNoticeFa ?: uiState.attachmentErrorFa
        if (noticeText != null) {
            val isError = uiState.attachmentErrorFa != null
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.tertiaryContainer
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("local_ai_notice_banner")
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = noticeText,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = callbacks.onDismissNotices) {
                        Text("بستن")
                    }
                }
            }
        }

        // 4. Executed Tool Banner with Validated Undo
        uiState.session.lastExecutedToolBanner?.let { banner ->
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("local_ai_tool_undo_banner")
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = banner.summaryFa,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f)
                    )
                    if (banner.canUndo && banner.auditEntryId != null) {
                        TextButton(
                            onClick = callbacks.onUndoToolAction,
                            modifier = Modifier.testTag("local_ai_tool_undo_button")
                        ) {
                            Icon(Icons.Filled.Undo, contentDescription = "بازگردانی", modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("بازگردانی")
                        }
                    }
                }
            }
        }

        // 5. Explicit User Confirmation Card for Authorized Educational Actions
        uiState.session.pendingToolAction?.let { pending ->
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
                shape = MaterialTheme.shapes.large,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("local_ai_tool_confirm_card")
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "نیاز به تأیید صریح شما: ${pending.titleFa}",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = pending.previewDetailsFa,
                        style = MaterialTheme.typography.bodySmall
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = callbacks.onConfirmToolAction,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("local_ai_tool_confirm_button")
                        ) {
                            Text("تأیید و اجرا")
                        }
                        OutlinedButton(
                            onClick = callbacks.onCancelToolAction,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("local_ai_tool_cancel_button")
                        ) {
                            Text("لغو")
                        }
                    }
                }
            }
        }

        // 6. Conversation Message Thread
        val messages = activeConv?.messages.orEmpty()
        if (messages.isEmpty() && !uiState.session.isGenerating) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)),
                shape = MaterialTheme.shapes.large,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "هوش مصنوعی محلی و کاملاً آفلاین هدفمند",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "تمام پردازش‌ها، تحلیل فایل‌های متنی (TXT/CSV/DOCX/PDF دارای لایه متنی) و تحلیل تصویر (با مدل چندوجهی) مستقیماً روی گوشی شما اجرا می‌شوند و هیچ پیامی به اینترنت ارسال نمی‌شود.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val suggestions = listOf(
                            "یک برنامه مرور سریع برای امتحان ریاضی پیشنهاد بده",
                            "مفهوم مشتق را خیلی ساده توضیح بده",
                            "خلاصه امروز من چیست؟"
                        )
                        suggestions.forEach { prompt ->
                            AssistChip(
                                onClick = { inputText = prompt },
                                label = { Text(prompt, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            )
                        }
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                messages.forEach { message ->
                    LocalAiMessageBubble(
                        message = message,
                        showRetry = message.role == AiMessageRole.ASSISTANT &&
                            (message.status == AiMessageStatus.FAILED || message.status == AiMessageStatus.CANCELLED) &&
                            message.id == messages.lastOrNull()?.id &&
                            !uiState.session.isGenerating,
                        onRetry = callbacks.onRetryLastMessage
                    )
                }

                if (uiState.session.isGenerating) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("local_ai_streaming_bubble")
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = uiState.session.streamingAssistantText.ifBlank { "در حال پردازش روی دستگاه…" },
                                style = MaterialTheme.typography.bodyMedium
                            )
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            OutlinedButton(
                                onClick = callbacks.onStopGeneration,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("local_ai_stop_button")
                            ) {
                                Icon(Icons.Filled.StopCircle, contentDescription = "توقف تولید پاسخ", modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("توقف تولید پاسخ")
                            }
                        }
                    }
                }
            }
        }

        // 7. Pending Attachment Draft Preview (honest extraction vs analysis distinction)
        if (uiState.isPreparingAttachment) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        if (!uiState.attachmentDraft.isEmpty || uiState.attachmentStatusFa != null) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHighest),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("local_ai_attachment_preview")
            ) {
                Row(
                    modifier = Modifier.padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        uiState.attachmentDraft.extractedFile?.let { doc ->
                            Text(
                                text = "مرحله ۱ (استخراج متن فایل): ${doc.displayName} • ${doc.fileType.labelFa}",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = doc.previewSnippet,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        uiState.attachmentDraft.visionImage?.let { img ->
                            Text(
                                text = "تصویر آماده تحلیل چندوجهی: ${img.displayName} (${img.widthPx}×${img.heightPx})",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        if (uiState.attachmentStatusFa != null) {
                            Text(
                                text = uiState.attachmentStatusFa,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                    IconButton(
                        onClick = callbacks.onClearAttachmentDraft,
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(Icons.Filled.Close, contentDescription = "حذف پیوست")
                    }
                }
            }
        }

        // 8. Input Composer
        Card(
            shape = MaterialTheme.shapes.large,
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    placeholder = { Text("پرسش درسی، عمومی یا درباره فایل پیوست‌شده را بنویسید…") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("local_ai_message_input"),
                    maxLines = 4,
                    enabled = !uiState.session.isGenerating
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        IconButton(
                            onClick = {
                                documentPickerLauncher.launch(LocalFileProcessor.SAF_MIME_TYPES)
                            },
                            enabled = !uiState.session.isGenerating && !uiState.isPreparingAttachment,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("local_ai_attach_file_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.AttachFile,
                                contentDescription = "پیوست فایل متنی (TXT، CSV، DOCX، PDF)"
                            )
                        }
                        IconButton(
                            onClick = {
                                val hasInstalledVision = uiState.modelState?.installedModels?.any { it.supportsVision } == true
                                if (!supportsVision && !hasInstalledVision) {
                                    showVisionUnavailableDialog = true
                                } else {
                                    photoPickerLauncher.launch(
                                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                    )
                                }
                            },
                            enabled = !uiState.session.isGenerating && !uiState.isPreparingAttachment,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("local_ai_attach_image_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Image,
                                contentDescription = "پیوست تصویر برای تحلیل محلی؛ سازگاری مدل Vision بررسی می‌شود",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }

                    if (uiState.session.isGenerating) {
                        FilledIconButton(
                            onClick = callbacks.onStopGeneration,
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = MaterialTheme.colorScheme.error
                            ),
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("local_ai_composer_stop_button")
                        ) {
                            Icon(Icons.Filled.StopCircle, contentDescription = "توقف")
                        }
                    } else {
                        FilledIconButton(
                            onClick = {
                                val textToSend = inputText
                                inputText = ""
                                callbacks.onSendMessage(textToSend)
                            },
                            enabled = inputText.isNotBlank() || !uiState.attachmentDraft.isEmpty,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("local_ai_send_button")
                        ) {
                            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "ارسال پیام")
                        }
                    }
                }
            }
        }
    }

    if (showHistoryDialog) {
        AlertDialog(
            onDismissRequest = { showHistoryDialog = false },
            title = { Text("تاریخچه مکالمات رمزنگاری‌شده") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (uiState.conversationSummaries.isEmpty()) {
                        Text(
                            text = "مکالمه ذخیره‌شده‌ای وجود ندارد.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    } else {
                        uiState.conversationSummaries.take(12).forEach { summary ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TextButton(
                                    onClick = {
                                        callbacks.onSelectConversation(summary.id)
                                        showHistoryDialog = false
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Column(modifier = Modifier.fillMaxWidth()) {
                                        Text(
                                            text = summary.title,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                        Text(
                                            text = "${summary.messageCount} پیام",
                                            style = MaterialTheme.typography.labelSmall
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = {
                                        renameTarget = summary
                                        renameInput = summary.title
                                    },
                                    modifier = Modifier.size(48.dp)
                                ) {
                                    Icon(Icons.Filled.Edit, contentDescription = "تغییر نام مکالمه")
                                }
                                IconButton(
                                    onClick = { callbacks.onDeleteConversation(summary.id) },
                                    modifier = Modifier.size(48.dp)
                                ) {
                                    Icon(Icons.Filled.Delete, contentDescription = "حذف مکالمه")
                                }
                            }
                            HorizontalDivider()
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showHistoryDialog = false }) {
                    Text("بستن")
                }
            }
        )
    }

    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("تغییر عنوان مکالمه") },
            text = {
                OutlinedTextField(
                    value = renameInput,
                    onValueChange = { renameInput = it },
                    singleLine = true,
                    label = { Text("عنوان جدید") },
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        callbacks.onRenameConversation(target.id, renameInput)
                        renameTarget = null
                    },
                    enabled = renameInput.isNotBlank()
                ) {
                    Text("ذخیره")
                }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) {
                    Text("انصراف")
                }
            }
        )
    }

    if (showVisionUnavailableDialog) {
        val explanationFa = uiState.attachmentErrorFa?.takeIf { it.isNotBlank() } ?: if (activeModel == null) {
            "هنوز مدل Vision سازگار نصب نشده است. برای تحلیل آفلاین تصویر، SmolVLM2 500M یا Gemma 4 E2B را از صفحه مدیریت مدل‌ها نصب کنید."
        } else {
            "برای تحلیل تصویر، یک مدل چندوجهی سازگار مانند SmolVLM2 500M یا Gemma 4 E2B باید نصب و قابل اجرا باشد."
        }
        AlertDialog(
            onDismissRequest = {
                showVisionUnavailableDialog = false
                callbacks.onDismissNotices()
            },
            modifier = Modifier.testTag("local_ai_vision_unavailable_dialog"),
            title = { Text("تحلیل تصویر در دسترس نیست") },
            text = { Text(explanationFa) },
            confirmButton = {
                Button(
                    onClick = {
                        showVisionUnavailableDialog = false
                        callbacks.onDismissNotices()
                        callbacks.onOpenModelManager()
                    },
                    modifier = Modifier.testTag("local_ai_vision_open_models_button")
                ) {
                    Text("رفتن به مدیریت مدل‌ها")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showVisionUnavailableDialog = false },
                    modifier = Modifier.testTag("local_ai_vision_dismiss_button")
                ) {
                    Text("متوجه شدم")
                }
            }
        )
    }
}

@Composable
private fun LocalAiMessageBubble(
    message: AiMessage,
    showRetry: Boolean,
    onRetry: () -> Unit
) {
    val isUser = message.role == AiMessageRole.USER
    val bgColor = when {
        isUser -> MaterialTheme.colorScheme.primaryContainer
        message.status == AiMessageStatus.FAILED -> MaterialTheme.colorScheme.errorContainer
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val fgColor = when {
        isUser -> MaterialTheme.colorScheme.onPrimaryContainer
        message.status == AiMessageStatus.FAILED -> MaterialTheme.colorScheme.onErrorContainer
        else -> MaterialTheme.colorScheme.onSurface
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.Start else Alignment.End
    ) {
        Surface(
            color = bgColor,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(0.92f)
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = if (isUser) "شما" else "هوش مصنوعی محلی هدفمند",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = fgColor.copy(alpha = 0.8f)
                )
                if (message.attachments.isNotEmpty()) {
                    message.attachments.forEach { att ->
                        val kindLabel = if (att.kind == AiAttachmentKind.IMAGE_VISION) "تصویر" else "متن فایل"
                        Surface(
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.65f),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = "$kindLabel: ${att.displayName}",
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
                Text(
                    text = message.content,
                    style = MaterialTheme.typography.bodyMedium,
                    color = fgColor
                )
                if (showRetry) {
                    Spacer(modifier = Modifier.height(2.dp))
                    TextButton(
                        onClick = onRetry,
                        modifier = Modifier.testTag("local_ai_retry_button")
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = "تلاش مجدد", modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("تلاش مجدد")
                    }
                }
            }
        }
    }
}
