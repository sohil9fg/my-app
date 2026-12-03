package com.hadafmand.app.domain.research

import com.hadafmand.app.core.calendar.SchoolClock
import com.hadafmand.app.core.storage.FindingConfidenceLevel
import com.hadafmand.app.core.storage.ResearchApprovalStatus
import com.hadafmand.app.core.storage.ResearchFinding
import com.hadafmand.app.core.storage.ResearchProject
import com.hadafmand.app.core.storage.ResearchSource
import com.hadafmand.app.core.storage.ResearchStore
import kotlinx.coroutines.flow.Flow

/**
 * Isolated offline Scientific Research Workspace UseCase (Stage 10).
 *
 * Strictly decoupled from the academic Room database:
 * - Requires explicit pre-execution Approval (`PENDING_APPROVAL` -> `APPROVED` or `REJECTED`).
 * - Tracks structured sources, evidence-backed findings with confidence levels, and explicit uncertainties.
 * - Compiles structured Markdown reports and supports portable JSON pack export/import.
 */
class ManageResearchUseCase(
    private val researchStore: ResearchStore,
    private val schoolClock: SchoolClock
) {

    fun observeProjects(): Flow<List<ResearchProject>> = researchStore.projectsFlow

    suspend fun loadAll(): List<ResearchProject> = researchStore.ensureLoaded()

    suspend fun createProposal(
        topic: String,
        researchQuestion: String,
        scopeDescription: String
    ): ResearchProject {
        require(topic.trim().isNotEmpty()) { "موضوع پژوهش نمی‌تواند خالی باشد." }
        require(researchQuestion.trim().isNotEmpty()) { "پرسش پژوهش نمی‌تواند خالی باشد." }
        val now = schoolClock.currentEpochUtcMillis()
        val project = ResearchProject(
            topic = topic.trim(),
            researchQuestion = researchQuestion.trim(),
            scopeDescription = scopeDescription.trim().ifEmpty { "پژوهش دانش‌آموزی آفلاین" },
            approvalStatus = ResearchApprovalStatus.PENDING_APPROVAL,
            createdAtUtcMillis = now,
            updatedAtUtcMillis = now
        )
        return researchStore.upsertProject(project)
    }

    suspend fun decideApproval(
        projectId: String,
        approved: Boolean,
        decisionNote: String? = null
    ): ResearchProject {
        val existing = researchStore.getProjectById(projectId)
            ?: throw IllegalArgumentException("پروژه پژوهشی یافت نشد.")
        val nextStatus = if (approved) ResearchApprovalStatus.APPROVED else ResearchApprovalStatus.REJECTED
        return researchStore.upsertProject(
            existing.copy(
                approvalStatus = nextStatus,
                approvalDecisionNote = decisionNote?.trim()?.takeIf { it.isNotEmpty() }
            )
        )
    }

    suspend fun addSource(
        projectId: String,
        title: String,
        authorOrPublisher: String,
        year: String? = null,
        referenceOrUrl: String? = null,
        credibilityNote: String? = null
    ): ResearchProject {
        val existing = researchStore.getProjectById(projectId)
            ?: throw IllegalArgumentException("پروژه پژوهشی یافت نشد.")
        require(existing.approvalStatus == ResearchApprovalStatus.APPROVED || existing.approvalStatus == ResearchApprovalStatus.COMPLETED) {
            "ابتدا طرح پژوهش باید تأیید شود."
        }
        require(title.trim().isNotEmpty()) { "عنوان منبع نمی‌تواند خالی باشد." }
        val source = ResearchSource(
            title = title.trim(),
            authorOrPublisher = authorOrPublisher.trim().ifEmpty { "نامشخص" },
            year = year?.trim()?.takeIf { it.isNotEmpty() },
            referenceOrUrl = referenceOrUrl?.trim()?.takeIf { it.isNotEmpty() },
            credibilityNote = credibilityNote?.trim()?.takeIf { it.isNotEmpty() }
        )
        val updated = existing.copy(sources = existing.sources + source)
        return researchStore.upsertProject(updated.copy(structuredReportMarkdown = compileMarkdownReport(updated)))
    }

    suspend fun addFinding(
        projectId: String,
        claim: String,
        evidenceSummary: String,
        confidenceLevel: FindingConfidenceLevel,
        linkedSourceIds: List<String> = emptyList()
    ): ResearchProject {
        val existing = researchStore.getProjectById(projectId)
            ?: throw IllegalArgumentException("پروژه پژوهشی یافت نشد.")
        require(existing.approvalStatus == ResearchApprovalStatus.APPROVED || existing.approvalStatus == ResearchApprovalStatus.COMPLETED) {
            "ابتدا طرح پژوهش باید تأیید شود."
        }
        require(claim.trim().isNotEmpty()) { "متن یافته نمی‌تواند خالی باشد." }
        val finding = ResearchFinding(
            claim = claim.trim(),
            evidenceSummary = evidenceSummary.trim(),
            confidenceLevel = confidenceLevel,
            linkedSourceIds = linkedSourceIds
        )
        val updated = existing.copy(findings = existing.findings + finding)
        return researchStore.upsertProject(updated.copy(structuredReportMarkdown = compileMarkdownReport(updated)))
    }

    suspend fun addUncertainty(projectId: String, uncertaintyNote: String): ResearchProject {
        val existing = researchStore.getProjectById(projectId)
            ?: throw IllegalArgumentException("پروژه پژوهشی یافت نشد.")
        require(uncertaintyNote.trim().isNotEmpty()) { "متن عدم‌قطعیت نمی‌تواند خالی باشد." }
        val updated = existing.copy(uncertainties = existing.uncertainties + uncertaintyNote.trim())
        return researchStore.upsertProject(updated.copy(structuredReportMarkdown = compileMarkdownReport(updated)))
    }

    suspend fun finalizeReport(projectId: String): ResearchProject {
        val existing = researchStore.getProjectById(projectId)
            ?: throw IllegalArgumentException("پروژه پژوهشی یافت نشد.")
        require(existing.approvalStatus == ResearchApprovalStatus.APPROVED || existing.approvalStatus == ResearchApprovalStatus.COMPLETED) {
            "برای نهایی‌سازی گزارش، پژوهش باید در وضعیت تأییدشده باشد."
        }
        val report = compileMarkdownReport(existing)
        return researchStore.upsertProject(
            existing.copy(
                approvalStatus = ResearchApprovalStatus.COMPLETED,
                structuredReportMarkdown = report
            )
        )
    }

    suspend fun deleteProject(projectId: String): Boolean = researchStore.deleteProject(projectId)

    suspend fun exportPortablePackJson(projectId: String): String {
        val project = researchStore.getProjectById(projectId)
            ?: throw IllegalArgumentException("پروژه پژوهشی یافت نشد.")
        return researchStore.exportProjectPackJson(project)
    }

    suspend fun importPortablePackJson(rawJson: String): ResearchProject {
        val parsed = researchStore.parseProjectPackJson(rawJson)
        return researchStore.upsertProject(parsed)
    }

    fun compileMarkdownReport(project: ResearchProject): String = buildString {
        appendLine("# گزارش پژوهش: ${project.topic}")
        appendLine()
        appendLine("## پرسش پژوهش")
        appendLine(project.researchQuestion)
        appendLine()
        appendLine("## دامنه و چارچوب")
        appendLine(project.scopeDescription)
        appendLine()
        appendLine("## یافته‌ها و شواهد")
        if (project.findings.isEmpty()) {
            appendLine("- هنوز یافته‌ای ثبت نشده است.")
        } else {
            project.findings.forEachIndexed { idx, f ->
                val confLabel = when (f.confidenceLevel) {
                    FindingConfidenceLevel.HIGH -> "اطمینان بالا"
                    FindingConfidenceLevel.MEDIUM -> "اطمینان متوسط"
                    FindingConfidenceLevel.LOW_NEEDS_VERIFICATION -> "نیازمند بررسی بیشتر"
                }
                appendLine("${idx + 1}. **${f.claim}** _($confLabel)_")
                if (f.evidenceSummary.isNotBlank()) {
                    appendLine("   - شواهد: ${f.evidenceSummary}")
                }
            }
        }
        appendLine()
        appendLine("## نکات نیازمند بررسی و عدم‌قطعیت‌ها")
        if (project.uncertainties.isEmpty()) {
            appendLine("- موردی ثبت نشده است.")
        } else {
            project.uncertainties.forEach { appendLine("- $it") }
        }
        appendLine()
        appendLine("## منابع و مراجع")
        if (project.sources.isEmpty()) {
            appendLine("- منبعی ثبت نشده است.")
        } else {
            project.sources.forEachIndexed { idx, s ->
                val yearPart = s.year?.let { " ($it)" } ?: ""
                appendLine("${idx + 1}. ${s.title} — ${s.authorOrPublisher}$yearPart")
            }
        }
    }.trim()
}
