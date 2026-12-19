package com.hadafmand.app.ui.screens

import android.net.Uri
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.EventNote
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Insights
import androidx.compose.material.icons.filled.Science
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.hadafmand.app.R
import com.hadafmand.app.core.storage.FindingConfidenceLevel
import com.hadafmand.app.data.local.entity.PlanItemStatus
import com.hadafmand.app.ui.localai.LocalAiChatCallbacks
import com.hadafmand.app.ui.localai.LocalAiChatSection
import com.hadafmand.app.ui.localai.LocalAiChatUiState
import com.hadafmand.app.ui.smart.SmartAnalyticsSection
import com.hadafmand.app.ui.smart.SmartAssistantSection
import com.hadafmand.app.ui.smart.SmartHubSection
import com.hadafmand.app.ui.smart.SmartHubUiState
import com.hadafmand.app.ui.smart.SmartPlannerSection
import com.hadafmand.app.ui.smart.SmartResearchSection

data class SmartHubCallbacks(
    val onSelectSection: (SmartHubSection) -> Unit,
    val onShiftPlanDate: (Int) -> Unit,
    val onJumpPlanToToday: () -> Unit,
    val onGenerateDailyPlan: (Double) -> Unit,
    val onGenerateWeeklyPlan: () -> Unit,
    val onUpdatePlanItemStatus: (Long, PlanItemStatus, String?) -> Unit,
    val onActivatePlanVersion: (Long) -> Unit,
    val onLogStudySession: (Long?, String?, Int, Int?, String?) -> Unit,
    val onSubmitAssistantPrompt: (String) -> Unit,
    val onConfirmPendingAction: () -> Unit,
    val onCancelPendingAction: () -> Unit,
    val onUndoAssistantAction: (String) -> Unit,
    val onCreateResearchProposal: (String, String, String) -> Unit,
    val onDecideResearchApproval: (String, Boolean) -> Unit,
    val onAddResearchSource: (String, String, String, String?) -> Unit,
    val onAddResearchFinding: (String, String, String, FindingConfidenceLevel) -> Unit,
    val onAddResearchUncertainty: (String, String) -> Unit = { _, _ -> },
    val onFinalizeResearchReport: (String) -> Unit,
    val onDeleteResearchProject: (String) -> Unit,
    val onExportResearchPack: (String, Uri) -> Unit,
    val onImportResearchPack: (Uri) -> Unit,
    val onDismissMessages: () -> Unit
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SmartScreen(
    uiState: SmartHubUiState? = null,
    callbacks: SmartHubCallbacks? = null,
    localAiChatUiState: LocalAiChatUiState? = null,
    localAiChatCallbacks: LocalAiChatCallbacks? = null,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .testTag("screen_smart"),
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
                        text = stringResource(R.string.smart_title),
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = stringResource(R.string.smart_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (uiState != null && callbacks != null) {
                // 5-Segment Smart Hub Selector (preserving all existing sections + Hadafmand Local AI Chat)
                item {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val tabs = listOf(
                            Triple(SmartHubSection.PLANNER, "برنامه‌ریز", "smart_tab_planner"),
                            Triple(SmartHubSection.ANALYTICS, "گزارش و یادگیری", "smart_tab_analytics"),
                            Triple(SmartHubSection.ASSISTANT, "دستیار محلی", "smart_tab_assistant"),
                            Triple(SmartHubSection.LOCAL_AI, "هوش مصنوعی محلی", "smart_tab_local_ai"),
                            Triple(SmartHubSection.RESEARCH, "پژوهش", "smart_tab_research")
                        )
                        tabs.forEach { (section, label, tag) ->
                            FilterChip(
                                selected = uiState.selectedSection == section,
                                onClick = { callbacks.onSelectSection(section) },
                                label = { Text(label) },
                                modifier = Modifier.testTag(tag)
                            )
                        }
                    }
                }

                if (uiState.statusMessageFa != null || uiState.errorMessageFa != null) {
                    item {
                        val isError = uiState.errorMessageFa != null
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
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

                item(key = "smart_active_section_${uiState.selectedSection.name}") {
                    when (uiState.selectedSection) {
                        SmartHubSection.PLANNER -> SmartPlannerSection(uiState = uiState, callbacks = callbacks)
                        SmartHubSection.ANALYTICS -> SmartAnalyticsSection(uiState = uiState, callbacks = callbacks)
                        SmartHubSection.ASSISTANT -> SmartAssistantSection(uiState = uiState, callbacks = callbacks)
                        SmartHubSection.LOCAL_AI -> {
                            if (localAiChatUiState != null && localAiChatCallbacks != null) {
                                LocalAiChatSection(
                                    uiState = localAiChatUiState,
                                    callbacks = localAiChatCallbacks
                                )
                            } else {
                                Card(modifier = Modifier.fillMaxWidth()) {
                                    Text(
                                        text = "هوش مصنوعی محلی هدفمند آماده است.",
                                        style = MaterialTheme.typography.bodyMedium,
                                        modifier = Modifier.padding(16.dp)
                                    )
                                }
                            }
                        }
                        SmartHubSection.RESEARCH -> SmartResearchSection(uiState = uiState, callbacks = callbacks)
                    }
                }
            } else {
                // Lightweight fallback for standalone navigation shell tests
                item {
                    Card(
                        shape = MaterialTheme.shapes.large,
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Filled.AutoAwesome,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                    modifier = Modifier.size(22.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.smart_scope_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer
                                )
                            }
                            Text(
                                text = stringResource(R.string.smart_scope_body),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                        }
                    }
                }
                item {
                    SmartPillarCard(
                        icon = Icons.AutoMirrored.Filled.EventNote,
                        title = stringResource(R.string.smart_pillar_planner_title),
                        description = stringResource(R.string.smart_pillar_planner_desc)
                    )
                }
                item {
                    SmartPillarCard(
                        icon = Icons.Filled.Insights,
                        title = stringResource(R.string.smart_pillar_memory_title),
                        description = stringResource(R.string.smart_pillar_memory_desc)
                    )
                }
                item {
                    SmartPillarCard(
                        icon = Icons.Filled.Science,
                        title = stringResource(R.string.smart_pillar_research_title),
                        description = stringResource(R.string.smart_pillar_research_desc)
                    )
                }
            }
        }
    }
}

@Composable
private fun SmartPillarCard(
    icon: ImageVector,
    title: String,
    description: String
) {
    Card(
        shape = MaterialTheme.shapes.medium,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.Top
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = title,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(text = title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                Text(text = description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
