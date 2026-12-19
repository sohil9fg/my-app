package com.hadafmand.app.ui.smart

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.storage.FindingConfidenceLevel
import com.hadafmand.app.core.storage.OperationAuditEntry
import com.hadafmand.app.core.storage.OperationAuditStore
import com.hadafmand.app.core.storage.ResearchProject
import com.hadafmand.app.data.local.dao.StudyPlanWithItems
import com.hadafmand.app.data.local.entity.PlanItemStatus
import com.hadafmand.app.data.local.entity.SubjectEntity
import com.hadafmand.app.data.repository.AcademicRepository
import com.hadafmand.app.data.repository.BaselineVsActivePlanComparison
import com.hadafmand.app.domain.analytics.StudyAnalyticsEngine
import com.hadafmand.app.domain.analytics.StudyAnalyticsSnapshot
import com.hadafmand.app.domain.assistant.AssistantResponse
import com.hadafmand.app.domain.assistant.LocalAssistantUseCase
import com.hadafmand.app.domain.assistant.PendingAssistantAction
import com.hadafmand.app.domain.assistant.ValidatedUndoResult
import com.hadafmand.app.domain.planner.ManageStudyPlanUseCase
import com.hadafmand.app.domain.research.ManageResearchUseCase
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
import java.util.UUID

enum class SmartHubSection {
    PLANNER,
    ANALYTICS,
    ASSISTANT,
    LOCAL_AI,
    RESEARCH
}

data class AssistantChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val isFromUser: Boolean,
    val textFa: String,
    val auditEntryId: String? = null,
    val canUndo: Boolean = false,
    val isGuardrailRejection: Boolean = false
)

data class SmartHubUiState(
    val selectedSection: SmartHubSection = SmartHubSection.PLANNER,
    val selectedPlanDateJalali: Int = 14040701,
    val activePlan: StudyPlanWithItems? = null,
    val planVersions: List<StudyPlanWithItems> = emptyList(),
    val baselineComparison: BaselineVsActivePlanComparison? = null,
    val subjects: List<SubjectEntity> = emptyList(),
    val analytics: StudyAnalyticsSnapshot? = null,
    val chatMessages: List<AssistantChatMessage> = emptyList(),
    val pendingAssistantAction: PendingAssistantAction? = null,
    val recentAuditEntries: List<OperationAuditEntry> = emptyList(),
    val researchProjects: List<ResearchProject> = emptyList(),
    val isBusy: Boolean = false,
    val statusMessageFa: String? = null,
    val errorMessageFa: String? = null
)

@OptIn(ExperimentalCoroutinesApi::class)
class SmartHubViewModel(
    private val studyPlanUseCase: ManageStudyPlanUseCase,
    private val analyticsEngine: StudyAnalyticsEngine,
    private val assistantUseCase: LocalAssistantUseCase,
    private val researchUseCase: ManageResearchUseCase,
    private val academicRepository: AcademicRepository,
    private val auditStore: OperationAuditStore,
    private val calendarEngine: JalaliCalendarEngine,
    private val schoolClock: SchoolClock
) : ViewModel() {

    private val selectedSectionFlow = MutableStateFlow(SmartHubSection.PLANNER)
    private val selectedPlanDateFlow = MutableStateFlow(schoolClock.todayJalaliDateInt())
    private val baselineComparisonFlow = MutableStateFlow<BaselineVsActivePlanComparison?>(null)
    private val chatMessagesFlow = MutableStateFlow(
        listOf(
            AssistantChatMessage(
                isFromUser = false,
                textFa = "سلام! من دستیار محلی و آفلاین هدفمند هستم. می‌توانید بپرسید «امروز چه خبره؟»، «امتحان‌های پیش‌رو»، «تکالیف معوق» یا دستور دهید «تکلیف ریاضی برای فردا اضافه کن» یا «برنامه امروز رو سبک‌تر کن»."
            )
        )
    )
    private val pendingActionFlow = MutableStateFlow<PendingAssistantAction?>(null)
    private val isBusyFlow = MutableStateFlow(false)
    private val statusMessageFlow = MutableStateFlow<String?>(null)
    private val errorMessageFlow = MutableStateFlow<String?>(null)

    private val activePlanFlow = selectedPlanDateFlow.flatMapLatest { dateInt ->
        studyPlanUseCase.observeActivePlan(dateInt)
    }

    private val planVersionsFlow = selectedPlanDateFlow.flatMapLatest { dateInt ->
        studyPlanUseCase.observeAllVersions(dateInt)
    }

    private val plannerDataFlow = combine(
        selectedPlanDateFlow,
        activePlanFlow,
        planVersionsFlow,
        baselineComparisonFlow
    ) { dateInt, active, versions, comparison ->
        PlannerBundle(dateInt, active, versions, comparison)
    }

    private val assistantDataFlow = combine(
        chatMessagesFlow,
        pendingActionFlow,
        auditStore.entriesFlow
    ) { messages, pending, audits ->
        Triple(messages, pending, audits.take(20))
    }

    private val coreDataFlow = combine(
        selectedSectionFlow,
        academicRepository.observeActiveSubjects(),
        analyticsEngine.observeAnalyticsSnapshot(),
        researchUseCase.observeProjects()
    ) { section, subjects, analytics, projects ->
        CoreBundle(section, subjects, analytics, projects)
    }

    private val feedbackFlow = combine(
        isBusyFlow,
        statusMessageFlow,
        errorMessageFlow
    ) { busy, status, err -> Triple(busy, status, err) }

    val uiState: StateFlow<SmartHubUiState> = combine(
        coreDataFlow,
        plannerDataFlow,
        assistantDataFlow,
        feedbackFlow
    ) { core, planner, (messages, pending, audits), (busy, status, err) ->
        SmartHubUiState(
            selectedSection = core.section,
            selectedPlanDateJalali = planner.dateInt,
            activePlan = planner.activePlan,
            planVersions = planner.versions,
            baselineComparison = planner.comparison,
            subjects = core.subjects,
            analytics = core.analytics,
            chatMessages = messages,
            pendingAssistantAction = pending,
            recentAuditEntries = audits,
            researchProjects = core.projects,
            isBusy = busy,
            statusMessageFa = status,
            errorMessageFa = err
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = SmartHubUiState(selectedPlanDateJalali = schoolClock.todayJalaliDateInt())
    )

    init {
        refreshBaselineComparison(selectedPlanDateFlow.value)
    }

    fun selectSection(section: SmartHubSection) {
        selectedSectionFlow.value = section
    }

    fun shiftPlanDate(deltaDays: Int) {
        val current = calendarEngine.parseJalaliDateInt(selectedPlanDateFlow.value)
        val next = calendarEngine.plusDays(current, deltaDays).toInt()
        selectedPlanDateFlow.value = next
        refreshBaselineComparison(next)
    }

    fun jumpPlanToToday() {
        val today = schoolClock.todayJalaliDateInt()
        selectedPlanDateFlow.value = today
        refreshBaselineComparison(today)
    }

    fun generateOrRescheduleDailyPlan(lightenFactor: Double = 1.0) {
        val targetDate = selectedPlanDateFlow.value
        runAction(
            successMessage = if (lightenFactor < 1.0) {
                "نسخه سبک‌تر برنامه تولید شد و نسخه پایه اولیه (Baseline) حفظ گردید."
            } else {
                "برنامه مطالعاتی هوشمند تولید و فعال شد."
            }
        ) {
            studyPlanUseCase.generateOrRescheduleDailyPlan(
                planDateJalali = targetDate,
                lightenFactor = lightenFactor
            )
            baselineComparisonFlow.value = studyPlanUseCase.compareBaselineWithActive(targetDate)
        }
    }

    fun generateWeeklyPlan() {
        val startDate = selectedPlanDateFlow.value
        runAction(successMessage = "برنامه ۷ روز آینده با رعایت تداخل کلاس‌ها و تعطیلات تولید شد.") {
            studyPlanUseCase.generateWeeklyPlans(startDateJalali = startDate)
            baselineComparisonFlow.value = studyPlanUseCase.compareBaselineWithActive(startDate)
        }
    }

    fun updatePlanItemStatus(planItemId: Long, status: PlanItemStatus, reasonNote: String? = null) {
        runAction(successMessage = "وضعیت آیتم برنامه به‌روزرسانی شد.") {
            studyPlanUseCase.updatePlanItemStatus(planItemId, status, reasonNote)
            baselineComparisonFlow.value = studyPlanUseCase.compareBaselineWithActive(selectedPlanDateFlow.value)
        }
    }

    fun activatePlanVersion(studyPlanId: Long) {
        runAction(successMessage = "نسخه انتخاب‌شده برنامه فعال شد.") {
            studyPlanUseCase.activatePlanVersion(studyPlanId)
            baselineComparisonFlow.value = studyPlanUseCase.compareBaselineWithActive(selectedPlanDateFlow.value)
        }
    }

    fun logStudySession(
        subjectId: Long?,
        subjectNameSnapshot: String?,
        focusedMinutes: Int,
        selfFocusRating: Int?,
        notes: String?
    ) {
        runAction(successMessage = "جلسه مطالعه واقعی ثبت شد و نمودارها به‌روزرسانی شدند.") {
            analyticsEngine.logStudySession(
                subjectId = subjectId,
                subjectNameSnapshot = subjectNameSnapshot,
                focusedMinutes = focusedMinutes,
                selfFocusRating = selfFocusRating,
                notes = notes?.trim()?.takeIf { it.isNotEmpty() }
            )
            baselineComparisonFlow.value = studyPlanUseCase.compareBaselineWithActive(selectedPlanDateFlow.value)
        }
    }

    fun submitAssistantPrompt(rawPrompt: String) {
        val trimmed = rawPrompt.trim()
        if (trimmed.isEmpty()) return
        chatMessagesFlow.value = chatMessagesFlow.value + AssistantChatMessage(
            isFromUser = true,
            textFa = trimmed
        )
        viewModelScope.launch {
            isBusyFlow.value = true
            errorMessageFlow.value = null
            try {
                when (val response = assistantUseCase.handleUserPrompt(trimmed)) {
                    is AssistantResponse.ReadOnlyAnswer -> {
                        chatMessagesFlow.value = chatMessagesFlow.value + AssistantChatMessage(
                            isFromUser = false,
                            textFa = response.answerFa
                        )
                    }
                    is AssistantResponse.ClarificationNeeded -> {
                        chatMessagesFlow.value = chatMessagesFlow.value + AssistantChatMessage(
                            isFromUser = false,
                            textFa = response.questionFa
                        )
                    }
                    is AssistantResponse.RejectedByGuardrail -> {
                        chatMessagesFlow.value = chatMessagesFlow.value + AssistantChatMessage(
                            isFromUser = false,
                            textFa = "درخواست رد شد: ${response.reasonFa}",
                            isGuardrailRejection = true
                        )
                    }
                    is AssistantResponse.ConfirmationRequired -> {
                        pendingActionFlow.value = response.pendingAction
                    }
                    is AssistantResponse.ExecutedSuccess -> {
                        chatMessagesFlow.value = chatMessagesFlow.value + AssistantChatMessage(
                            isFromUser = false,
                            textFa = response.summaryFa,
                            auditEntryId = response.auditEntryId,
                            canUndo = response.canUndo
                        )
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                errorMessageFlow.value = t.message ?: "خطا در پردازش درخواست دستیار."
            } finally {
                isBusyFlow.value = false
            }
        }
    }

    fun confirmPendingAssistantAction() {
        val pending = pendingActionFlow.value ?: return
        viewModelScope.launch {
            isBusyFlow.value = true
            errorMessageFlow.value = null
            try {
                pendingActionFlow.value = null
                when (val result = assistantUseCase.confirmAndExecute(pending)) {
                    is AssistantResponse.ExecutedSuccess -> {
                        chatMessagesFlow.value = chatMessagesFlow.value + AssistantChatMessage(
                            isFromUser = false,
                            textFa = result.summaryFa,
                            auditEntryId = result.auditEntryId,
                            canUndo = result.canUndo
                        )
                        refreshBaselineComparison(selectedPlanDateFlow.value)
                    }
                    is AssistantResponse.RejectedByGuardrail -> {
                        chatMessagesFlow.value = chatMessagesFlow.value + AssistantChatMessage(
                            isFromUser = false,
                            textFa = result.reasonFa,
                            isGuardrailRejection = true
                        )
                    }
                    else -> Unit
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                errorMessageFlow.value = t.message ?: "اجرای عملیات تأییدشده با خطا مواجه شد."
            } finally {
                isBusyFlow.value = false
            }
        }
    }

    fun cancelPendingAssistantAction() {
        pendingActionFlow.value = null
        chatMessagesFlow.value = chatMessagesFlow.value + AssistantChatMessage(
            isFromUser = false,
            textFa = "عملیات پیشنهادی لغو شد و هیچ تغییری در داده‌ها اعمال نگردید."
        )
    }

    fun undoAssistantAction(auditEntryId: String) {
        viewModelScope.launch {
            isBusyFlow.value = true
            errorMessageFlow.value = null
            try {
                when (val res = assistantUseCase.undoAuditEntry(auditEntryId)) {
                    is ValidatedUndoResult.Undone -> {
                        statusMessageFlow.value = res.messageFa
                        chatMessagesFlow.value = chatMessagesFlow.value + AssistantChatMessage(
                            isFromUser = false,
                            textFa = "بازگردانی انجام شد: ${res.messageFa}"
                        )
                    }
                    is ValidatedUndoResult.ConflictDetected -> {
                        errorMessageFlow.value = res.reasonFa
                    }
                    is ValidatedUndoResult.NotUndoable -> {
                        errorMessageFlow.value = res.reasonFa
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                errorMessageFlow.value = t.message ?: "خطا در بازگردانی عملیات."
            } finally {
                isBusyFlow.value = false
            }
        }
    }

    // --- Isolated Research Workspace ---
    fun createResearchProposal(topic: String, question: String, scope: String) {
        runAction(successMessage = "طرح پژوهش ایجاد شد و منتظر تأیید پیشینی شماست.") {
            researchUseCase.createProposal(topic, question, scope)
        }
    }

    fun decideResearchApproval(projectId: String, approved: Boolean) {
        runAction(
            successMessage = if (approved) "طرح پژوهش تأیید شد؛ اکنون می‌توانید منبع و یافته ثبت کنید." else "طرح پژوهش رد شد."
        ) {
            researchUseCase.decideApproval(projectId, approved)
        }
    }

    fun addResearchSource(projectId: String, title: String, author: String, year: String?) {
        runAction(successMessage = "منبع علمی به پروژه پژوهش اضافه شد.") {
            researchUseCase.addSource(projectId, title, author, year)
        }
    }

    fun addResearchFinding(
        projectId: String,
        claim: String,
        evidence: String,
        confidence: FindingConfidenceLevel
    ) {
        runAction(successMessage = "یافته پژوهشی ثبت شد.") {
            researchUseCase.addFinding(projectId, claim, evidence, confidence)
        }
    }

    fun addResearchUncertainty(projectId: String, uncertainty: String) {
        runAction(successMessage = "نکته عدم‌قطعیت ثبت شد.") {
            researchUseCase.addUncertainty(projectId, uncertainty)
        }
    }

    fun finalizeResearchReport(projectId: String) {
        runAction(successMessage = "گزارش ساختاری Markdown پژوهش نهایی شد.") {
            researchUseCase.finalizeReport(projectId)
        }
    }

    fun deleteResearchProject(projectId: String) {
        runAction(successMessage = "پروژه پژوهش حذف شد.") {
            researchUseCase.deleteProject(projectId)
        }
    }

    fun exportResearchPackToUri(context: Context, projectId: String, uri: Uri) {
        runAction(successMessage = "بسته پژوهشی قابل حمل (JSON) با موفقیت ذخیره شد.") {
            val json = researchUseCase.exportPortablePackJson(projectId)
            context.applicationContext.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(json.toByteArray(StandardCharsets.UTF_8))
                out.flush()
            } ?: throw IllegalStateException("امکان نوشتن در فایل خروجی وجود ندارد.")
        }
    }

    fun importResearchPackFromUri(context: Context, uri: Uri) {
        runAction(successMessage = "بسته پژوهشی وارد و ذخیره شد.") {
            val raw = withContext(Dispatchers.IO) {
                context.applicationContext.contentResolver.openInputStream(uri)?.use { input ->
                    val bytes = BoundedStreamReader.readBytesBounded(
                        input = input,
                        maxBytes = 5L * 1024L * 1024L,
                        limitExceededMessageFa = "حجم فایل بسته پژوهشی بیش از سقف مجاز (۵ مگابایت) است."
                    )
                    String(bytes, StandardCharsets.UTF_8)
                } ?: throw IllegalStateException("امکان خواندن فایل بسته پژوهشی وجود ندارد.")
            }
            researchUseCase.importPortablePackJson(raw)
        }
    }

    fun dismissMessages() {
        statusMessageFlow.value = null
        errorMessageFlow.value = null
    }

    private fun refreshBaselineComparison(dateInt: Int) {
        viewModelScope.launch {
            runCatching {
                baselineComparisonFlow.value = studyPlanUseCase.compareBaselineWithActive(dateInt)
            }
        }
    }

    private fun runAction(successMessage: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            isBusyFlow.value = true
            statusMessageFlow.value = null
            errorMessageFlow.value = null
            try {
                block()
                statusMessageFlow.value = successMessage
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                errorMessageFlow.value = t.message ?: "خطا در انجام عملیات."
            } finally {
                isBusyFlow.value = false
            }
        }
    }

    private data class PlannerBundle(
        val dateInt: Int,
        val activePlan: StudyPlanWithItems?,
        val versions: List<StudyPlanWithItems>,
        val comparison: BaselineVsActivePlanComparison?
    )

    private data class CoreBundle(
        val section: SmartHubSection,
        val subjects: List<SubjectEntity>,
        val analytics: StudyAnalyticsSnapshot,
        val projects: List<ResearchProject>
    )

    companion object {
        fun factory(
            studyPlanUseCase: ManageStudyPlanUseCase,
            analyticsEngine: StudyAnalyticsEngine,
            assistantUseCase: LocalAssistantUseCase,
            researchUseCase: ManageResearchUseCase,
            academicRepository: AcademicRepository,
            auditStore: OperationAuditStore,
            calendarEngine: JalaliCalendarEngine,
            schoolClock: SchoolClock
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                return SmartHubViewModel(
                    studyPlanUseCase = studyPlanUseCase,
                    analyticsEngine = analyticsEngine,
                    assistantUseCase = assistantUseCase,
                    researchUseCase = researchUseCase,
                    academicRepository = academicRepository,
                    auditStore = auditStore,
                    calendarEngine = calendarEngine,
                    schoolClock = schoolClock
                ) as T
            }
        }
    }
}
