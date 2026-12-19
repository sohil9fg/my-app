package com.hadafmand.app.core.holidays

import android.content.Context
import android.os.Build
import com.hadafmand.app.core.calendar.JalaliCalendarEngine
import com.hadafmand.app.core.calendar.JalaliDateIntValidator
import kotlinx.coroutines.CancellationException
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
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Strictly separated Three-Tier Calendar Layers (PRD v1.6):
 * - [NATIONAL_OFFICIAL]: Read-only official country holidays from [OfficialHolidayPackManager].
 * - [SCHOOL_CLOSURE]: School-specific or emergency closures (air pollution, snow, energy, school decision).
 * - [PERSONAL_FREE_DAY]: Student's personal rest/travel/review day affecting only Study Planner.
 */
enum class CalendarHolidayLayer {
    NATIONAL_OFFICIAL,
    SCHOOL_CLOSURE,
    PERSONAL_FREE_DAY
}

/**
 * Persisted Layer 2 ([CalendarHolidayLayer.SCHOOL_CLOSURE]) or Layer 3
 * ([CalendarHolidayLayer.PERSONAL_FREE_DAY]) user calendar day entry.
 *
 * Strictly NEVER stores [CalendarHolidayLayer.NATIONAL_OFFICIAL] records.
 */
data class CalendarDayOverlay(
    val id: String,
    val jalaliDateInt: Int,
    val layer: CalendarHolidayLayer,
    val title: String,
    val notes: String? = null,
    val createdAtUtcMillis: Long
) {
    init {
        require(id.isNotBlank()) { "Overlay id must not be blank" }
        require(layer != CalendarHolidayLayer.NATIONAL_OFFICIAL) {
            "Layer 1 NATIONAL_OFFICIAL holidays are strictly read-only and cannot be stored in user overlays"
        }
        require(title.isNotBlank()) { "Overlay title must not be blank" }
    }
}

/**
 * Atomic, crash-safe, offline-first file store for Layer 2 (`SCHOOL_CLOSURE`) and Layer 3
 * (`PERSONAL_FREE_DAY`) calendar entries inside `filesDir/calendar_overlays/overlays.json`.
 *
 * Guarantees strict isolation from Layer 1 (`OfficialHolidayPackManager`):
 * - Deleting or updating Layer 1 holiday packs never erases Layer 2 or Layer 3 overlays.
 * - Deleting or adding Layer 2/3 overlays never alters Layer 1 official holidays.
 */
class CalendarOverlayStore(
    private val storageDir: File,
    private val calendarEngine: JalaliCalendarEngine,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nowUtcMillisProvider: () -> Long = { System.currentTimeMillis() }
) {
    constructor(
        context: Context,
        calendarEngine: JalaliCalendarEngine,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        nowUtcMillisProvider: () -> Long = { System.currentTimeMillis() }
    ) : this(
        storageDir = File(context.applicationContext.filesDir, OVERLAYS_DIR_NAME),
        calendarEngine = calendarEngine,
        ioDispatcher = ioDispatcher,
        nowUtcMillisProvider = nowUtcMillisProvider
    )

    private val mutex = Mutex()
    private val overlaysFlow = MutableStateFlow<List<CalendarDayOverlay>>(emptyList())
    @Volatile
    private var loaded = false

    fun observeAllOverlays(): Flow<List<CalendarDayOverlay>> = overlaysFlow.asStateFlow()

    suspend fun ensureLoaded(): List<CalendarDayOverlay> = withContext(ioDispatcher) {
        mutex.withLock {
            if (!loaded) {
                overlaysFlow.value = readFromDiskLocked()
                loaded = true
            }
            overlaysFlow.value
        }
    }

    suspend fun getAllOverlays(): List<CalendarDayOverlay> = ensureLoaded()

    suspend fun addOverlay(
        jalaliDateInt: Int,
        layer: CalendarHolidayLayer,
        title: String,
        notes: String? = null
    ): CalendarDayOverlay = withContext(ioDispatcher) {
        require(layer != CalendarHolidayLayer.NATIONAL_OFFICIAL) {
            "لایه تعطیلات رسمی کشور (NATIONAL_OFFICIAL) فقط-خواندنی است و قابل تغییر دستی نیست."
        }
        JalaliDateIntValidator.requireValid(jalaliDateInt, calendarEngine)
        val cleanedTitle = title.trim()
        require(cleanedTitle.isNotEmpty() && cleanedTitle.length <= MAX_TITLE_LENGTH) {
            "عنوان باید بین ۱ تا $MAX_TITLE_LENGTH کاراکتر باشد."
        }
        val cleanedNotes = notes?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_NOTES_LENGTH)

        mutex.withLock {
            if (!loaded) {
                overlaysFlow.value = readFromDiskLocked()
                loaded = true
            }
            val current = overlaysFlow.value
            val entry = CalendarDayOverlay(
                id = "ovl_${UUID.randomUUID().toString().replace("-", "").take(16)}",
                jalaliDateInt = jalaliDateInt,
                layer = layer,
                title = cleanedTitle,
                notes = cleanedNotes,
                createdAtUtcMillis = nowUtcMillisProvider()
            )
            val updated = (current + entry).sortedWith(
                compareBy<CalendarDayOverlay> { it.jalaliDateInt }.thenBy { it.createdAtUtcMillis }
            )
            writeToDiskAtomicallyLocked(updated)
            overlaysFlow.value = updated
            entry
        }
    }

    suspend fun removeOverlay(id: String): Boolean = withContext(ioDispatcher) {
        mutex.withLock {
            if (!loaded) {
                overlaysFlow.value = readFromDiskLocked()
                loaded = true
            }
            val current = overlaysFlow.value
            val updated = current.filterNot { it.id == id }
            if (updated.size == current.size) return@withLock false
            writeToDiskAtomicallyLocked(updated)
            overlaysFlow.value = updated
            true
        }
    }

    /** Uses the same lock as add/restore/delete, so a changed overlay cannot be undone by a stale snapshot. */
    suspend fun removeOverlayIfUnchanged(expected: CalendarDayOverlay): Boolean = withContext(ioDispatcher) {
        mutex.withLock {
            if (!loaded) {
                overlaysFlow.value = readFromDiskLocked()
                loaded = true
            }
            val current = overlaysFlow.value
            if (current.singleOrNull { it.id == expected.id } != expected) return@withLock false
            val updated = current.filterNot { it.id == expected.id }
            writeToDiskAtomicallyLocked(updated)
            overlaysFlow.value = updated
            true
        }
    }

    suspend fun replaceAllOverlaysForRestore(overlays: List<CalendarDayOverlay>) = withContext(ioDispatcher) {
        mutex.withLock {
            val validated = overlays.map { item ->
                JalaliDateIntValidator.requireValid(item.jalaliDateInt, calendarEngine)
                require(item.layer != CalendarHolidayLayer.NATIONAL_OFFICIAL)
                item
            }.sortedWith(compareBy<CalendarDayOverlay> { it.jalaliDateInt }.thenBy { it.createdAtUtcMillis })
            writeToDiskAtomicallyLocked(validated)
            overlaysFlow.value = validated
            loaded = true
        }
    }

    fun exportToJsonString(overlays: List<CalendarDayOverlay>): String {
        val root = JSONObject()
        root.put("schemaVersion", 1)
        val arr = JSONArray()
        for (item in overlays) {
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("jalaliDateInt", item.jalaliDateInt)
                    put("layer", item.layer.name)
                    put("title", item.title)
                    if (item.notes != null) put("notes", item.notes) else put("notes", JSONObject.NULL)
                    put("createdAtUtcMillis", item.createdAtUtcMillis)
                }
            )
        }
        root.put("overlays", arr)
        return root.toString()
    }

    fun parseFromJsonString(json: String): List<CalendarDayOverlay> {
        val root = JSONObject(json)
        val arr = root.optJSONArray("overlays") ?: return emptyList()
        val result = mutableListOf<CalendarDayOverlay>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val layer = CalendarHolidayLayer.valueOf(obj.getString("layer"))
            if (layer == CalendarHolidayLayer.NATIONAL_OFFICIAL) continue
            val dateInt = obj.getInt("jalaliDateInt")
            JalaliDateIntValidator.requireValid(dateInt, calendarEngine)
            result += CalendarDayOverlay(
                id = obj.getString("id"),
                jalaliDateInt = dateInt,
                layer = layer,
                title = obj.getString("title"),
                notes = if (obj.isNull("notes")) null else obj.optString("notes").takeIf { it.isNotBlank() },
                createdAtUtcMillis = obj.getLong("createdAtUtcMillis")
            )
        }
        return result
    }

    private fun readFromDiskLocked(): List<CalendarDayOverlay> {
        val file = File(storageDir, OVERLAYS_FILE_NAME)
        if (!file.exists() || !file.isFile) return emptyList()
        return try {
            parseFromJsonString(file.readText(Charsets.UTF_8))
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun writeToDiskAtomicallyLocked(overlays: List<CalendarDayOverlay>) {
        if (!storageDir.exists() && !storageDir.mkdirs()) {
            throw IOException("Unable to create calendar overlays directory")
        }
        val target = File(storageDir, OVERLAYS_FILE_NAME)
        val tmp = File(storageDir, "$OVERLAYS_FILE_NAME.tmp_${UUID.randomUUID().toString().take(8)}")
        try {
            val bytes = exportToJsonString(overlays).toByteArray(Charsets.UTF_8)
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                fos.fd.sync()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                    return
                } catch (_: Throwable) {
                    // fallback below
                }
            }
            if (!tmp.renameTo(target)) {
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) {
                    throw IOException("Failed to atomically replace calendar overlays file")
                }
            }
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    companion object {
        const val OVERLAYS_DIR_NAME: String = "calendar_overlays"
        const val OVERLAYS_FILE_NAME: String = "overlays.json"
        const val MAX_TITLE_LENGTH: Int = 120
        const val MAX_NOTES_LENGTH: Int = 500
    }
}
