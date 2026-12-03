package com.hadafmand.app.core.storage

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

enum class ResearchApprovalStatus {
    PENDING_APPROVAL,
    APPROVED,
    REJECTED,
    COMPLETED
}

enum class FindingConfidenceLevel {
    HIGH,
    MEDIUM,
    LOW_NEEDS_VERIFICATION
}

data class ResearchSource(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val authorOrPublisher: String,
    val year: String? = null,
    val referenceOrUrl: String? = null,
    val credibilityNote: String? = null
)

data class ResearchFinding(
    val id: String = UUID.randomUUID().toString(),
    val claim: String,
    val evidenceSummary: String,
    val confidenceLevel: FindingConfidenceLevel = FindingConfidenceLevel.MEDIUM,
    val linkedSourceIds: List<String> = emptyList()
)

data class ResearchProject(
    val id: String = UUID.randomUUID().toString(),
    val topic: String,
    val researchQuestion: String,
    val scopeDescription: String,
    val approvalStatus: ResearchApprovalStatus = ResearchApprovalStatus.PENDING_APPROVAL,
    val approvalDecisionNote: String? = null,
    val sources: List<ResearchSource> = emptyList(),
    val findings: List<ResearchFinding> = emptyList(),
    val uncertainties: List<String> = emptyList(),
    val structuredReportMarkdown: String = "",
    val createdAtUtcMillis: Long,
    val updatedAtUtcMillis: Long
)

/**
 * Isolated offline scientific research workspace store (`filesDir/research/research_store.json`).
 *
 * Strictly decoupled from the core academic Room database so exploratory student research never
 * pollutes academic entities or triggers unintended side effects.
 */
class ResearchStore(
    private val storageDir: File,
    private val nowUtcMillisProvider: () -> Long = { System.currentTimeMillis() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val mutex = Mutex()
    private val _projects = MutableStateFlow<List<ResearchProject>>(emptyList())
    val projectsFlow: Flow<List<ResearchProject>> = _projects.asStateFlow()

    @Volatile
    private var loaded: Boolean = false

    suspend fun ensureLoaded(): List<ResearchProject> = withContext(ioDispatcher) {
        mutex.withLock {
            if (!loaded) {
                _projects.value = readFromDiskLocked()
                loaded = true
            }
            _projects.value
        }
    }

    suspend fun upsertProject(project: ResearchProject): ResearchProject = withContext(ioDispatcher) {
        mutex.withLock {
            ensureLoadedLocked()
            val now = nowUtcMillisProvider()
            val normalized = project.copy(
                topic = project.topic.trim(),
                researchQuestion = project.researchQuestion.trim(),
                scopeDescription = project.scopeDescription.trim(),
                updatedAtUtcMillis = maxOf(now, project.createdAtUtcMillis)
            )
            val updated = (_projects.value.filterNot { it.id == normalized.id } + normalized)
                .sortedByDescending { it.updatedAtUtcMillis }
            persistLocked(updated)
            _projects.value = updated
            normalized
        }
    }

    suspend fun deleteProject(projectId: String): Boolean = withContext(ioDispatcher) {
        mutex.withLock {
            ensureLoadedLocked()
            val updated = _projects.value.filterNot { it.id == projectId }
            val removed = updated.size != _projects.value.size
            if (removed) {
                persistLocked(updated)
                _projects.value = updated
            }
            removed
        }
    }

    suspend fun getProjectById(projectId: String): ResearchProject? =
        ensureLoaded().firstOrNull { it.id == projectId }

    suspend fun exportAll(): List<ResearchProject> = ensureLoaded()

    suspend fun replaceAll(projects: List<ResearchProject>) = withContext(ioDispatcher) {
        mutex.withLock {
            val sorted = projects.sortedByDescending { it.updatedAtUtcMillis }
            persistLocked(sorted)
            _projects.value = sorted
            loaded = true
        }
    }

    fun exportProjectPackJson(project: ResearchProject): String =
        JSONObject().apply {
            put("packType", "hadafmand_research_pack_v1")
            put("project", serializeProject(project))
        }.toString(2)

    fun parseProjectPackJson(rawJson: String): ResearchProject {
        val root = JSONObject(rawJson)
        require(root.optString("packType") == "hadafmand_research_pack_v1") {
            "فرمت بسته پژوهشی معتبر نیست."
        }
        val projObj = root.optJSONObject("project")
            ?: throw IllegalArgumentException("بسته پژوهشی فاقد بخش project است.")
        return deserializeProject(projObj)
    }

    private fun ensureLoadedLocked() {
        if (!loaded) {
            _projects.value = readFromDiskLocked()
            loaded = true
        }
    }

    private fun activeFile(): File = File(storageDir, FILE_NAME)

    private fun readFromDiskLocked(): List<ResearchProject> {
        val file = activeFile()
        if (!file.exists() || !file.isFile) return emptyList()
        return try {
            val root = JSONObject(file.readText(StandardCharsets.UTF_8))
            val arr = root.optJSONArray("projects") ?: return emptyList()
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    runCatching { deserializeProject(obj) }.getOrNull()?.let(::add)
                }
            }.sortedByDescending { it.updatedAtUtcMillis }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun persistLocked(projects: List<ResearchProject>) {
        if (!storageDir.exists()) {
            storageDir.mkdirs()
        }
        val arr = JSONArray()
        projects.forEach { arr.put(serializeProject(it)) }
        val bytes = JSONObject().apply {
            put("schemaVersion", 1)
            put("projects", arr)
        }.toString().toByteArray(StandardCharsets.UTF_8)

        val tmp = File(storageDir, "$FILE_NAME.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(bytes)
            fos.flush()
            fos.fd.sync()
        }
        val target = activeFile()
        if (!tmp.renameTo(target)) {
            FileOutputStream(target).use { fos ->
                fos.write(bytes)
                fos.flush()
                fos.fd.sync()
            }
            tmp.delete()
        }
    }

    private fun serializeProject(p: ResearchProject): JSONObject = JSONObject().apply {
        put("id", p.id)
        put("topic", p.topic)
        put("researchQuestion", p.researchQuestion)
        put("scopeDescription", p.scopeDescription)
        put("approvalStatus", p.approvalStatus.name)
        put("approvalDecisionNote", p.approvalDecisionNote ?: JSONObject.NULL)
        put("sources", JSONArray().apply {
            p.sources.forEach { s ->
                put(
                    JSONObject().apply {
                        put("id", s.id)
                        put("title", s.title)
                        put("authorOrPublisher", s.authorOrPublisher)
                        put("year", s.year ?: JSONObject.NULL)
                        put("referenceOrUrl", s.referenceOrUrl ?: JSONObject.NULL)
                        put("credibilityNote", s.credibilityNote ?: JSONObject.NULL)
                    }
                )
            }
        })
        put("findings", JSONArray().apply {
            p.findings.forEach { f ->
                put(
                    JSONObject().apply {
                        put("id", f.id)
                        put("claim", f.claim)
                        put("evidenceSummary", f.evidenceSummary)
                        put("confidenceLevel", f.confidenceLevel.name)
                        put("linkedSourceIds", JSONArray(f.linkedSourceIds))
                    }
                )
            }
        })
        put("uncertainties", JSONArray(p.uncertainties))
        put("structuredReportMarkdown", p.structuredReportMarkdown)
        put("createdAtUtcMillis", p.createdAtUtcMillis)
        put("updatedAtUtcMillis", p.updatedAtUtcMillis)
    }

    private fun deserializeProject(obj: JSONObject): ResearchProject {
        val status = runCatching {
            ResearchApprovalStatus.valueOf(obj.optString("approvalStatus"))
        }.getOrDefault(ResearchApprovalStatus.PENDING_APPROVAL)

        val sourcesArr = obj.optJSONArray("sources")
        val sources = buildList {
            if (sourcesArr != null) {
                for (i in 0 until sourcesArr.length()) {
                    val s = sourcesArr.optJSONObject(i) ?: continue
                    add(
                        ResearchSource(
                            id = s.optString("id").ifBlank { UUID.randomUUID().toString() },
                            title = s.optString("title"),
                            authorOrPublisher = s.optString("authorOrPublisher"),
                            year = s.optString("year").takeIf { s.has("year") && !s.isNull("year") && it.isNotBlank() },
                            referenceOrUrl = s.optString("referenceOrUrl").takeIf { s.has("referenceOrUrl") && !s.isNull("referenceOrUrl") && it.isNotBlank() },
                            credibilityNote = s.optString("credibilityNote").takeIf { s.has("credibilityNote") && !s.isNull("credibilityNote") && it.isNotBlank() }
                        )
                    )
                }
            }
        }

        val findingsArr = obj.optJSONArray("findings")
        val findings = buildList {
            if (findingsArr != null) {
                for (i in 0 until findingsArr.length()) {
                    val f = findingsArr.optJSONObject(i) ?: continue
                    val conf = runCatching {
                        FindingConfidenceLevel.valueOf(f.optString("confidenceLevel"))
                    }.getOrDefault(FindingConfidenceLevel.MEDIUM)
                    val linked = buildList {
                        val lArr = f.optJSONArray("linkedSourceIds")
                        if (lArr != null) {
                            for (j in 0 until lArr.length()) {
                                add(lArr.optString(j))
                            }
                        }
                    }
                    add(
                        ResearchFinding(
                            id = f.optString("id").ifBlank { UUID.randomUUID().toString() },
                            claim = f.claimOrEmpty(),
                            evidenceSummary = f.optString("evidenceSummary"),
                            confidenceLevel = conf,
                            linkedSourceIds = linked
                        )
                    )
                }
            }
        }

        val uncArr = obj.optJSONArray("uncertainties")
        val uncertainties = buildList {
            if (uncArr != null) {
                for (i in 0 until uncArr.length()) {
                    uncArr.optString(i).takeIf { it.isNotBlank() }?.let(::add)
                }
            }
        }

        val createdAt = obj.optLong("createdAtUtcMillis", nowUtcMillisProvider())
        val updatedAt = maxOf(createdAt, obj.optLong("updatedAtUtcMillis", createdAt))

        return ResearchProject(
            id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
            topic = obj.optString("topic"),
            researchQuestion = obj.optString("researchQuestion"),
            scopeDescription = obj.optString("scopeDescription"),
            approvalStatus = status,
            approvalDecisionNote = obj.optString("approvalDecisionNote").takeIf { obj.has("approvalDecisionNote") && !obj.isNull("approvalDecisionNote") && it.isNotBlank() },
            sources = sources,
            findings = findings,
            uncertainties = uncertainties,
            structuredReportMarkdown = obj.optString("structuredReportMarkdown"),
            createdAtUtcMillis = createdAt,
            updatedAtUtcMillis = updatedAt
        )
    }

    private fun JSONObject.claimOrEmpty(): String = optString("claim")

    companion object {
        const val DEFAULT_SUBDIR: String = "research"
        const val FILE_NAME: String = "research_store.json"
    }
}
