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

enum class AuditActorSource {
    USER_UI,
    LOCAL_ASSISTANT,
    PLANNER_ENGINE,
    BACKUP_RESTORE
}

enum class AuditExecutionStatus {
    COMMITTED,
    UNDONE,
    REJECTED,
    FAILED
}

data class OperationAuditEntry(
    val id: String,
    val operationType: String,
    val entityType: String,
    val entityId: Long?,
    val summaryFa: String,
    val beforeStateJson: String?,
    val afterStateJson: String?,
    val actorSource: AuditActorSource,
    val executionStatus: AuditExecutionStatus,
    val createdAtUtcMillis: Long,
    val undoneAtUtcMillis: Long? = null
)

/**
 * Append-only, crash-safe local operation audit log stored under `filesDir/audit/operation_audit_log.json`.
 * Keeps Room Schema v1 untouched while enabling full traceability and conflict-checked Validated Undo.
 */
class OperationAuditStore(
    private val storageDir: File,
    private val nowUtcMillisProvider: () -> Long = { System.currentTimeMillis() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES
) {
    private val mutex = Mutex()
    private val _entries = MutableStateFlow<List<OperationAuditEntry>>(emptyList())
    val entriesFlow: Flow<List<OperationAuditEntry>> = _entries.asStateFlow()

    @Volatile
    private var loaded: Boolean = false

    suspend fun ensureLoaded(): List<OperationAuditEntry> = withContext(ioDispatcher) {
        mutex.withLock {
            if (!loaded) {
                val disk = readFromDiskLocked()
                _entries.value = disk
                loaded = true
            }
            _entries.value
        }
    }

    suspend fun record(
        operationType: String,
        entityType: String,
        entityId: Long?,
        summaryFa: String,
        beforeStateJson: String?,
        afterStateJson: String?,
        actorSource: AuditActorSource,
        executionStatus: AuditExecutionStatus = AuditExecutionStatus.COMMITTED
    ): OperationAuditEntry = withContext(ioDispatcher) {
        mutex.withLock {
            ensureLoadedLocked()
            val entry = OperationAuditEntry(
                id = UUID.randomUUID().toString(),
                operationType = operationType.trim(),
                entityType = entityType.trim(),
                entityId = entityId,
                summaryFa = summaryFa.trim(),
                beforeStateJson = beforeStateJson,
                afterStateJson = afterStateJson,
                actorSource = actorSource,
                executionStatus = executionStatus,
                createdAtUtcMillis = nowUtcMillisProvider(),
                undoneAtUtcMillis = null
            )
            val updated = (listOf(entry) + _entries.value).take(maxEntries)
            persistLocked(updated)
            _entries.value = updated
            entry
        }
    }

    suspend fun markUndone(auditId: String): OperationAuditEntry? = withContext(ioDispatcher) {
        mutex.withLock {
            ensureLoadedLocked()
            val now = nowUtcMillisProvider()
            var target: OperationAuditEntry? = null
            val updated = _entries.value.map { item ->
                if (item.id == auditId) {
                    val modified = item.copy(
                        executionStatus = AuditExecutionStatus.UNDONE,
                        undoneAtUtcMillis = maxOf(now, item.createdAtUtcMillis)
                    )
                    target = modified
                    modified
                } else {
                    item
                }
            }
            if (target != null) {
                persistLocked(updated)
                _entries.value = updated
            }
            target
        }
    }

    suspend fun getEntryById(auditId: String): OperationAuditEntry? = withContext(ioDispatcher) {
        ensureLoaded().firstOrNull { it.id == auditId }
    }

    suspend fun exportAll(): List<OperationAuditEntry> = ensureLoaded()

    suspend fun replaceAll(entries: List<OperationAuditEntry>) = withContext(ioDispatcher) {
        mutex.withLock {
            val bounded = entries.sortedByDescending { it.createdAtUtcMillis }.take(maxEntries)
            persistLocked(bounded)
            _entries.value = bounded
            loaded = true
        }
    }

    private fun ensureLoadedLocked() {
        if (!loaded) {
            _entries.value = readFromDiskLocked()
            loaded = true
        }
    }

    private fun activeFile(): File = File(storageDir, FILE_NAME)

    private fun readFromDiskLocked(): List<OperationAuditEntry> {
        val file = activeFile()
        if (!file.exists() || !file.isFile) return emptyList()
        return try {
            val raw = file.readText(StandardCharsets.UTF_8)
            val root = JSONObject(raw)
            val arr = root.optJSONArray("entries") ?: return emptyList()
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val actor = runCatching {
                        AuditActorSource.valueOf(obj.optString("actorSource"))
                    }.getOrDefault(AuditActorSource.USER_UI)
                    val status = runCatching {
                        AuditExecutionStatus.valueOf(obj.optString("executionStatus"))
                    }.getOrDefault(AuditExecutionStatus.COMMITTED)
                    add(
                        OperationAuditEntry(
                            id = obj.optString("id"),
                            operationType = obj.optString("operationType"),
                            entityType = obj.optString("entityType"),
                            entityId = if (obj.has("entityId") && !obj.isNull("entityId")) obj.optLong("entityId") else null,
                            summaryFa = obj.optString("summaryFa"),
                            beforeStateJson = obj.optString("beforeStateJson").takeIf { obj.has("beforeStateJson") && !obj.isNull("beforeStateJson") },
                            afterStateJson = obj.optString("afterStateJson").takeIf { obj.has("afterStateJson") && !obj.isNull("afterStateJson") },
                            actorSource = actor,
                            executionStatus = status,
                            createdAtUtcMillis = obj.optLong("createdAtUtcMillis"),
                            undoneAtUtcMillis = if (obj.has("undoneAtUtcMillis") && !obj.isNull("undoneAtUtcMillis")) obj.optLong("undoneAtUtcMillis") else null
                        )
                    )
                }
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun persistLocked(entries: List<OperationAuditEntry>) {
        if (!storageDir.exists()) {
            storageDir.mkdirs()
        }
        val arr = JSONArray()
        for (item in entries) {
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("operationType", item.operationType)
                    put("entityType", item.entityType)
                    put("entityId", item.entityId ?: JSONObject.NULL)
                    put("summaryFa", item.summaryFa)
                    put("beforeStateJson", item.beforeStateJson ?: JSONObject.NULL)
                    put("afterStateJson", item.afterStateJson ?: JSONObject.NULL)
                    put("actorSource", item.actorSource.name)
                    put("executionStatus", item.executionStatus.name)
                    put("createdAtUtcMillis", item.createdAtUtcMillis)
                    put("undoneAtUtcMillis", item.undoneAtUtcMillis ?: JSONObject.NULL)
                }
            )
        }
        val payload = JSONObject().apply {
            put("schemaVersion", 1)
            put("entries", arr)
        }.toString().toByteArray(StandardCharsets.UTF_8)

        val tmp = File(storageDir, "$FILE_NAME.tmp")
        FileOutputStream(tmp).use { fos ->
            fos.write(payload)
            fos.flush()
            fos.fd.sync()
        }
        val target = activeFile()
        if (!tmp.renameTo(target)) {
            FileOutputStream(target).use { fos ->
                fos.write(payload)
                fos.flush()
                fos.fd.sync()
            }
            tmp.delete()
        }
    }

    companion object {
        const val DEFAULT_SUBDIR: String = "audit"
        const val FILE_NAME: String = "operation_audit_log.json"
        const val DEFAULT_MAX_ENTRIES: Int = 500
    }
}
