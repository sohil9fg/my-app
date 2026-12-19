package com.hadafmand.app.core.holidays

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.hadafmand.app.HadafmandApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Structured diff comparing a candidate holiday pack against the currently active pack.
 * Displayed transparently to the student BEFORE any user-approved replacement occurs.
 */
data class HolidayPackDiffReport(
    val currentPackVersion: String,
    val candidatePackVersion: String,
    val sourceAuthority: String,
    val candidateSha256: String,
    val addedHolidays: List<OfficialHolidayEntry>,
    val removedHolidays: List<OfficialHolidayEntry>,
    val modifiedHolidays: List<Pair<OfficialHolidayEntry, OfficialHolidayEntry>>,
    val lunarUncertainHolidaysCount: Int,
    val rawCandidateJson: String
) {
    val hasChanges: Boolean
        get() = addedHolidays.isNotEmpty() ||
            removedHolidays.isNotEmpty() ||
            modifiedHolidays.isNotEmpty() ||
            currentPackVersion != candidatePackVersion
}

/**
 * Persistent preferences for the optional, opt-in lightweight monthly holiday pack check.
 */
data class MonthlyCalendarCheckSettings(
    val isEnabled: Boolean = false,
    val lastCheckedAtUtcMillis: Long? = null,
    val lastCheckSummary: String? = null
)

/**
 * Pluggable source fetcher for verified official calendar packs.
 *
 * Policy guarantee: Never assumes undocumented private APIs (e.g., Badesaba scraping), never
 * invokes LLMs in the background, and never sends personal student data.
 */
fun interface OfficialCalendarFeedSource {
    suspend fun fetchCandidatePackJson(): String?
}

private val Context.monthlyCalendarCheckDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "hadafmand_monthly_calendar_check",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

/**
 * Manages the optional, opt-in monthly official calendar check:
 * - Default disabled (`isEnabled = false`).
 * - Schedules a lightweight `PeriodicWorkRequest` (30 days, `NetworkType.CONNECTED`,
 *   `requiresBatteryNotLow = true`) ONLY when opted in by the user.
 * - Produces a structured [HolidayPackDiffReport] and NEVER overwrites active Layer 1 holidays
 *   without explicit user confirmation via [approveAndInstallPendingCandidate].
 */
class MonthlyCalendarCheckManager(
    private val context: Context,
    private val holidayPackManager: OfficialHolidayPackManager,
    private val dataStore: DataStore<Preferences> = context.applicationContext.monthlyCalendarCheckDataStore,
    private val workManagerProvider: () -> WorkManager = { WorkManager.getInstance(context.applicationContext) },
    private val feedSource: OfficialCalendarFeedSource = OfficialCalendarFeedSource { null },
    private val nowUtcMillisProvider: () -> Long = { System.currentTimeMillis() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private object Keys {
        val ENABLED = booleanPreferencesKey("monthly_calendar_check_enabled")
        val LAST_CHECKED = longPreferencesKey("monthly_calendar_last_checked_utc")
        val LAST_SUMMARY = stringPreferencesKey("monthly_calendar_last_summary")
    }

    private val _pendingDiffReport = MutableStateFlow<HolidayPackDiffReport?>(null)
    val pendingDiffReport: Flow<HolidayPackDiffReport?> = _pendingDiffReport.asStateFlow()

    val settingsFlow: Flow<MonthlyCalendarCheckSettings> = dataStore.data
        .catch { cause ->
            if (cause is IOException) emit(emptyPreferences()) else throw cause
        }
        .map { prefs ->
            MonthlyCalendarCheckSettings(
                isEnabled = prefs[Keys.ENABLED] ?: false,
                lastCheckedAtUtcMillis = prefs[Keys.LAST_CHECKED],
                lastCheckSummary = prefs[Keys.LAST_SUMMARY]
            )
        }

    /**
     * Restores persisted monthly calendar check preferences during `.hdfbak` backup restore
     * and reconciles the WorkManager schedule accordingly.
     */
    suspend fun restoreSettingsForBackup(settings: MonthlyCalendarCheckSettings) = withContext(ioDispatcher) {
        dataStore.edit { prefs ->
            prefs[Keys.ENABLED] = settings.isEnabled
            if (settings.lastCheckedAtUtcMillis != null) {
                prefs[Keys.LAST_CHECKED] = settings.lastCheckedAtUtcMillis
            } else {
                prefs.remove(Keys.LAST_CHECKED)
            }
            if (!settings.lastCheckSummary.isNullOrBlank()) {
                prefs[Keys.LAST_SUMMARY] = settings.lastCheckSummary
            } else {
                prefs.remove(Keys.LAST_SUMMARY)
            }
        }
        runCatching { setMonthlyCheckEnabled(settings.isEnabled) }
    }

    suspend fun setMonthlyCheckEnabled(enabled: Boolean) = withContext(ioDispatcher) {
        dataStore.edit { prefs ->
            prefs[Keys.ENABLED] = enabled
        }
        val wm = workManagerProvider()
        if (enabled) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true)
                .build()
            val request = PeriodicWorkRequestBuilder<MonthlyCalendarCheckWorker>(
                repeatInterval = 30L,
                repeatIntervalTimeUnit = TimeUnit.DAYS,
                flexTimeInterval = 2L,
                flexTimeIntervalUnit = TimeUnit.DAYS
            )
                .setConstraints(constraints)
                .addTag(UNIQUE_WORK_NAME)
                .build()
            wm.enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
        } else {
            wm.cancelUniqueWork(UNIQUE_WORK_NAME)
        }
    }

    /**
     * Evaluates a candidate JSON holiday pack (either from an explicit user-imported file or an
     * optional verified feed) and stages a [HolidayPackDiffReport] for explicit user approval.
     * Does NOT mutate the active holiday pack.
     */
    suspend fun evaluateCandidatePackJson(candidateJson: String): HolidayPackDiffReport = withContext(ioDispatcher) {
        val activePack = holidayPackManager.getActivePackSnapshot() ?: holidayPackManager.loadActivePack()
        val parsed = HolidayPackParser.parseAndValidate(
            jsonText = candidateJson,
            packSource = HolidayPackSource.IMPORTED_STORAGE
        )
        val diff = computeDiff(
            currentPack = activePack,
            candidatePack = parsed,
            rawCandidateJson = candidateJson
        )
        _pendingDiffReport.value = diff
        recordCheckSummary(
            if (diff.hasChanges) {
                "نسخه جدید ${diff.candidatePackVersion} آماده بررسی و تأیید شما است."
            } else {
                "بسته تقویم فعلی (${activePack.packVersion}) به‌روز است."
            }
        )
        diff
    }

    /**
     * Runs one check pass using the configured [feedSource]. Safe offline: if no feed is
     * available or returns null, records a clean status without mutating active holidays.
     */
    suspend fun runScheduledCheckOnce(): HolidayPackDiffReport? = withContext(ioDispatcher) {
        val settings = settingsFlow.first()
        if (!settings.isEnabled) return@withContext null
        val candidateJson = try {
            feedSource.fetchCandidatePackJson()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            recordCheckSummary("منبع رسمی آنلاین در دسترس نبود؛ بسته محلی بدون تغییر حفظ شد.")
            return@withContext null
        }
        if (candidateJson.isNullOrBlank()) {
            recordCheckSummary("به‌روزرسانی جدیدی از منابع رسمی معتبر یافت نشد.")
            return@withContext null
        }
        evaluateCandidatePackJson(candidateJson)
    }

    /**
     * Installs the staged [HolidayPackDiffReport] strictly AFTER explicit user approval.
     */
    suspend fun approveAndInstallPendingCandidate(): OfficialHolidayPack? = withContext(ioDispatcher) {
        val pending = _pendingDiffReport.value ?: return@withContext null
        val installed = pending.rawCandidateJson.byteInputStream(Charsets.UTF_8).use { stream ->
            holidayPackManager.importFromStream(stream)
        }
        _pendingDiffReport.value = null
        recordCheckSummary("بسته تقویم نسخه ${installed.packVersion} با تأیید شما نصب شد.")
        installed
    }

    fun dismissPendingCandidate() {
        _pendingDiffReport.value = null
    }

    private suspend fun recordCheckSummary(summary: String) {
        dataStore.edit { prefs ->
            prefs[Keys.LAST_CHECKED] = nowUtcMillisProvider()
            prefs[Keys.LAST_SUMMARY] = summary
        }
    }

    companion object {
        const val UNIQUE_WORK_NAME: String = "hadafmand_monthly_calendar_check"

        fun computeDiff(
            currentPack: OfficialHolidayPack,
            candidatePack: OfficialHolidayPack,
            rawCandidateJson: String
        ): HolidayPackDiffReport {
            val currentAll = currentPack.allHolidays()
            val candidateAll = candidatePack.allHolidays()
            val currentByKey = currentAll.associateBy { "${it.jalaliDateInt}|${it.titleFa}" }
            val candidateByKey = candidateAll.associateBy { "${it.jalaliDateInt}|${it.titleFa}" }

            val added = candidateByKey.filterKeys { it !in currentByKey }.values.sortedBy { it.jalaliDateInt }
            val removed = currentByKey.filterKeys { it !in candidateByKey }.values.sortedBy { it.jalaliDateInt }
            val modified = candidateByKey.entries.mapNotNull { (key, cand) ->
                val cur = currentByKey[key] ?: return@mapNotNull null
                if (cur != cand) cur to cand else null
            }
            val lunarUncertain = candidateAll.count { it.uncertaintyDays >= 1 }

            return HolidayPackDiffReport(
                currentPackVersion = currentPack.packVersion,
                candidatePackVersion = candidatePack.packVersion,
                sourceAuthority = candidatePack.sourceAuthority,
                candidateSha256 = candidatePack.packPayloadSha256,
                addedHolidays = added,
                removedHolidays = removed,
                modifiedHolidays = modified,
                lunarUncertainHolidaysCount = lunarUncertain,
                rawCandidateJson = rawCandidateJson
            )
        }
    }
}

/**
 * Lightweight monthly WorkManager worker. Never invokes LLMs and never auto-overwrites holidays.
 */
class MonthlyCalendarCheckWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? HadafmandApplication ?: return Result.success()
        return try {
            app.container.monthlyCalendarCheckManager.runScheduledCheckOnce()
            Result.success()
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            Result.retry()
        }
    }
}
