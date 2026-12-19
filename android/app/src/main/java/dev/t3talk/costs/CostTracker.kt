package dev.t3talk.costs

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToLong

internal enum class LimitAction(val label: String) {
    WARN("Warnen"),
    CONFIRM("Vor Anruf bestätigen"),
    BLOCK_OR_FALLBACK("API sperren / Android-Stimme"),
}

internal data class CostPolicy(
    val dailyLimitUsd: Double? = 2.0,
    val monthlyLimitUsd: Double? = 20.0,
    val limitAction: LimitAction = LimitAction.CONFIRM,
    val standbyIdleSec: Int = 0,
    val autoHangupIdleMin: Int = 10,
    val cameraReminderMin: Int = 5,
    val currentKeyOnly: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        if (dailyLimitUsd != null) put("dailyLimitUsd", dailyLimitUsd) else put("dailyLimitUsd", JSONObject.NULL)
        if (monthlyLimitUsd != null) put("monthlyLimitUsd", monthlyLimitUsd) else put("monthlyLimitUsd", JSONObject.NULL)
        put("limitAction", limitAction.name)
        put("standbyIdleSec", standbyIdleSec)
        put("autoHangupIdleMin", autoHangupIdleMin)
        put("cameraReminderMin", cameraReminderMin)
        put("currentKeyOnly", currentKeyOnly)
    }

    companion object {
        fun fromJson(raw: String?): CostPolicy {
            val obj = runCatching { JSONObject(raw.orEmpty()) }.getOrNull() ?: return CostPolicy()
            val daily = if (obj.has("dailyLimitUsd") && !obj.isNull("dailyLimitUsd")) {
                obj.optDouble("dailyLimitUsd").takeIf { it.isFinite() && it > 0.0 }
            } else if (!obj.has("dailyLimitUsd")) 2.0 else null
            val monthly = if (obj.has("monthlyLimitUsd") && !obj.isNull("monthlyLimitUsd")) {
                obj.optDouble("monthlyLimitUsd").takeIf { it.isFinite() && it > 0.0 }
            } else if (!obj.has("monthlyLimitUsd")) 20.0 else null
            val action = LimitAction.entries.firstOrNull { it.name == obj.optString("limitAction") }
                ?: LimitAction.CONFIRM
            return CostPolicy(
                dailyLimitUsd = daily,
                monthlyLimitUsd = monthly,
                limitAction = action,
                standbyIdleSec = obj.optInt("standbyIdleSec", 0).takeIf { it == 0 || it in 5..60 } ?: 0,
                autoHangupIdleMin = obj.optInt("autoHangupIdleMin", 10).coerceIn(0, 60),
                cameraReminderMin = obj.optInt("cameraReminderMin", 5).coerceIn(0, 60),
                currentKeyOnly = if (obj.has("currentKeyOnly")) obj.optBoolean("currentKeyOnly", true) else true,
            )
        }
    }
}

internal data class CostRecord(
    val id: String,
    val startedAtMs: Long,
    val durationSec: Long,
    val activeSec: Long,
    val pausedSec: Long,
    val videoSec: Long,
    val costUsd: Double,
    val model: String,
    val keyFingerprint: String,
    val confirmed: Boolean,
    val instantConnect: Boolean,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("startedAtMs", startedAtMs)
        .put("durationSec", durationSec)
        .put("activeSec", activeSec)
        .put("pausedSec", pausedSec)
        .put("videoSec", videoSec)
        .put("costUsd", costUsd)
        .put("model", model)
        .put("keyFingerprint", keyFingerprint)
        .put("confirmed", confirmed)
        .put("instantConnect", instantConnect)

    companion object {
        fun fromJson(obj: JSONObject): CostRecord? = runCatching {
            val id = obj.optString("id").takeIf { it.isNotBlank() } ?: return null
            CostRecord(
                id = id,
                startedAtMs = obj.getLong("startedAtMs"),
                durationSec = obj.optLong("durationSec", 0L).coerceAtLeast(0L),
                activeSec = obj.optLong("activeSec", 0L).coerceAtLeast(0L),
                pausedSec = obj.optLong("pausedSec", 0L).coerceAtLeast(0L),
                videoSec = obj.optLong("videoSec", 0L).coerceAtLeast(0L),
                costUsd = obj.optDouble("costUsd", 0.0).coerceAtLeast(0.0),
                model = obj.optString("model", "gpt-live-1.2"),
                keyFingerprint = obj.optString("keyFingerprint"),
                confirmed = obj.optBoolean("confirmed", false),
                instantConnect = obj.optBoolean("instantConnect", false),
            )
        }.getOrNull()
    }
}

internal data class CostSummary(
    val todayUsd: Double,
    val last7DaysUsd: Double,
    val monthUsd: Double,
    val totalUsd: Double,
    val callCount: Int,
    val todayActiveSec: Long,
    val todayVideoSec: Long,
    val monthActiveSec: Long,
    val monthVideoSec: Long,
    val lastCall: CostRecord?,
)

internal sealed interface AllowanceResult {
    data object Ok : AllowanceResult
    data class Warning(val percent: Int, val reason: String) : AllowanceResult
    data class NeedsConfirmation(val reason: String) : AllowanceResult
    data class Blocked(val reason: String) : AllowanceResult
}

internal interface CostStorage {
    fun read(key: String): String?
    fun write(key: String, value: String?)
}

private class PrefsCostStorage(private val prefs: SharedPreferences) : CostStorage {
    override fun read(key: String): String? = prefs.getString(key, null)
    override fun write(key: String, value: String?) {
        val edit = prefs.edit()
        if (value == null) edit.remove(key) else edit.putString(key, value)
        edit.apply()
    }
}

/**
 * Local per-call and per-key GPT-Live cost ledger and budget safeguard engine.
 *
 * OpenAI's `/v1/organization/costs` endpoint requires an org-wide Admin key (HTTP 403 for
 * project keys), so Purple Prompt measures active and paused seconds directly from GPT-Live's
 * `session.usage.updated` / `session.closed` events plus local camera send uptime.
 */
internal class CostTracker(
    private val storage: CostStorage,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    constructor(context: Context) : this(
        PrefsCostStorage(context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)),
    )

    private val lock = Any()
    private val records = mutableListOf<CostRecord>()
    var policy: CostPolicy = CostPolicy()
        private set

    init {
        load()
    }

    private fun load() = synchronized(lock) {
        policy = CostPolicy.fromJson(storage.read(KEY_POLICY))
        records.clear()
        val arr = runCatching { JSONArray(storage.read(KEY_RECORDS).orEmpty()) }.getOrNull() ?: return@synchronized
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i)?.let(CostRecord::fromJson) ?: continue
            records.add(item)
        }
        records.sortByDescending { it.startedAtMs }
        trimRecordsLocked()
    }

    private fun persistRecordsLocked() {
        trimRecordsLocked()
        val arr = JSONArray()
        records.forEach { arr.put(it.toJson()) }
        storage.write(KEY_RECORDS, arr.toString())
    }

    private fun trimRecordsLocked() {
        if (records.size > MAX_RECORDS) {
            records.subList(MAX_RECORDS, records.size).clear()
        }
    }

    fun updatePolicy(next: CostPolicy) = synchronized(lock) {
        policy = next
        storage.write(KEY_POLICY, next.toJson().toString())
    }

    fun recordCall(record: CostRecord) = synchronized(lock) {
        val index = records.indexOfFirst { it.id == record.id }
        if (index >= 0) records[index] = record else records.add(0, record)
        records.sortByDescending { it.startedAtMs }
        persistRecordsLocked()
    }

    fun clearHistory() = synchronized(lock) {
        records.clear()
        storage.write(KEY_RECORDS, null)
    }

    fun hasRecords(): Boolean = synchronized(lock) { records.isNotEmpty() }

    fun recent(limit: Int = 10, keyFingerprint: String? = null): List<CostRecord> = synchronized(lock) {
        filterLocked(keyFingerprint).take(limit.coerceAtLeast(0))
    }

    fun summary(keyFingerprint: String? = null, extraLiveUsd: Double = 0.0, extraLiveActiveSec: Long = 0L, extraLiveVideoSec: Long = 0L): CostSummary =
        synchronized(lock) {
            val now = nowMs()
            val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            val month = YearMonth.from(today)
            val weekStart = now - 7L * 86_400_000L

            var todayUsd = extraLiveUsd.coerceAtLeast(0.0)
            var weekUsd = extraLiveUsd.coerceAtLeast(0.0)
            var monthUsd = extraLiveUsd.coerceAtLeast(0.0)
            var totalUsd = extraLiveUsd.coerceAtLeast(0.0)
            var todayActive = extraLiveActiveSec.coerceAtLeast(0L)
            var todayVideo = extraLiveVideoSec.coerceAtLeast(0L)
            var monthActive = extraLiveActiveSec.coerceAtLeast(0L)
            var monthVideo = extraLiveVideoSec.coerceAtLeast(0L)

            val filtered = filterLocked(keyFingerprint)
            for (r in filtered) {
                totalUsd += r.costUsd
                if (r.startedAtMs >= weekStart) weekUsd += r.costUsd
                val date = Instant.ofEpochMilli(r.startedAtMs).atZone(zone).toLocalDate()
                if (date == today) {
                    todayUsd += r.costUsd
                    todayActive += r.activeSec
                    todayVideo += r.videoSec
                }
                if (YearMonth.from(date) == month) {
                    monthUsd += r.costUsd
                    monthActive += r.activeSec
                    monthVideo += r.videoSec
                }
            }
            CostSummary(
                todayUsd = todayUsd,
                last7DaysUsd = weekUsd,
                monthUsd = monthUsd,
                totalUsd = totalUsd,
                callCount = filtered.size,
                todayActiveSec = todayActive,
                todayVideoSec = todayVideo,
                monthActiveSec = monthActive,
                monthVideoSec = monthVideo,
                lastCall = filtered.firstOrNull(),
            )
        }

    fun checkStartAllowance(keyFingerprint: String?): AllowanceResult {
        val current = policy
        val stats = summary(if (current.currentKeyOnly) keyFingerprint else null)
        val dailyRatio = current.dailyLimitUsd?.let { stats.todayUsd / it } ?: 0.0
        val monthlyRatio = current.monthlyLimitUsd?.let { stats.monthUsd / it } ?: 0.0
        val maxRatio = max(dailyRatio, monthlyRatio)
        val exceededDaily = current.dailyLimitUsd != null && stats.todayUsd >= current.dailyLimitUsd
        val exceededMonthly = current.monthlyLimitUsd != null && stats.monthUsd >= current.monthlyLimitUsd
        return when {
            exceededDaily || exceededMonthly -> {
                val reason = if (exceededDaily) {
                    "Tageslimit (${formatUsd(current.dailyLimitUsd!!)}) erreicht: ${formatUsd(stats.todayUsd)} verbraucht."
                } else {
                    "Monatslimit (${formatUsd(current.monthlyLimitUsd!!)}) erreicht: ${formatUsd(stats.monthUsd)} verbraucht."
                }
                when (current.limitAction) {
                    LimitAction.WARN -> AllowanceResult.Warning(100, reason)
                    LimitAction.CONFIRM -> AllowanceResult.NeedsConfirmation(reason)
                    LimitAction.BLOCK_OR_FALLBACK -> AllowanceResult.Blocked(reason)
                }
            }
            maxRatio >= 0.80 -> {
                val pct = (maxRatio * 100.0).roundToLong().toInt()
                val label = if (dailyRatio >= monthlyRatio) {
                    "Tagesbudget zu $pct % erreicht (${formatUsd(stats.todayUsd)} / ${formatUsd(current.dailyLimitUsd!!)})."
                } else {
                    "Monatsbudget zu $pct % erreicht (${formatUsd(stats.monthUsd)} / ${formatUsd(current.monthlyLimitUsd!!)})."
                }
                AllowanceResult.Warning(pct, label)
            }
            else -> AllowanceResult.Ok
        }
    }

    private fun filterLocked(keyFingerprint: String?): List<CostRecord> =
        if (keyFingerprint.isNullOrBlank()) records.toList()
        else records.filter { it.keyFingerprint == keyFingerprint }

    companion object {
        const val PREFS_NAME = "talk_costs"
        private const val KEY_POLICY = "policy"
        private const val KEY_RECORDS = "records"
        private const val MAX_RECORDS = 500

        // Published OpenAI gpt-live-1.2 per-minute rates, billed per second.
        const val AUDIO_USD_PER_MIN = 0.05
        const val VIDEO_SURCHARGE_USD_PER_MIN = 0.02
        const val STANDBY_USD_PER_MIN = 0.02
        const val MIN_INIT_SECONDS = 15L

        val DAILY_PRESETS: List<Double?> = listOf(null, 1.0, 2.0, 5.0, 10.0, 25.0)
        val MONTHLY_PRESETS: List<Double?> = listOf(null, 5.0, 10.0, 20.0, 50.0, 100.0)
        val STANDBY_PRESETS = listOf(0, 15, 30, 60)
        val HANGUP_PRESETS = listOf(0, 5, 10, 15)
        val CAMERA_REMINDER_PRESETS = listOf(0, 3, 5, 10)

        fun estimateUsd(
            activeSec: Long,
            pausedSec: Long = 0L,
            videoSec: Long = 0L,
            applyInitMinimum: Boolean = true,
        ): Double {
            val safePaused = pausedSec.coerceAtLeast(0L)
            val safeActive = if (applyInitMinimum && safePaused == 0L) {
                max(activeSec.coerceAtLeast(0L), MIN_INIT_SECONDS)
            } else {
                activeSec.coerceAtLeast(0L)
            }
            val safeVideo = videoSec.coerceAtLeast(0L)
            return (safeActive / 60.0) * AUDIO_USD_PER_MIN +
                (safePaused / 60.0) * STANDBY_USD_PER_MIN +
                (safeVideo / 60.0) * VIDEO_SURCHARGE_USD_PER_MIN
        }

        fun formatUsd(amount: Double): String {
            val rounded = if (amount.isFinite() && amount > 0.0) amount else 0.0
            val formatted = String.format(Locale.GERMANY, "%.2f", rounded)
            return "$formatted $"
        }

        fun formatUsdPrecise(amount: Double): String {
            val rounded = if (amount.isFinite() && amount > 0.0) amount else 0.0
            val pattern = if (rounded in 0.0001..0.0999) "%.3f" else "%.2f"
            return String.format(Locale.GERMANY, pattern, rounded) + " $"
        }

        fun formatMinutes(seconds: Long): String {
            val mins = seconds.coerceAtLeast(0L) / 60.0
            return if (mins < 0.1 && seconds > 0L) "<0,1 Min"
            else String.format(Locale.GERMANY, "%.1f Min", mins)
        }
    }
}

/**
 * Tracks active, paused, and camera-sharing seconds for a single GPT-Live call without summing
 * cumulative `session.usage.updated` snapshots.
 */
internal class CallMeter(
    val id: String,
    val startedAtMs: Long,
    val model: String,
    val keyFingerprint: String,
    val instantConnect: Boolean,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private var connected = false
    private var connectedAtMs = 0L
    private var endedAtMs = 0L
    private var reportedActiveSec: Long? = null
    private var reportedPausedSec: Long? = null
    private var reportedTotalSec: Long? = null
    private var confirmed = false
    private var videoStartedAtMs: Long? = null
    private var accumulatedVideoMs = 0L
    private var pausedAtMs: Long? = null
    private var accumulatedPausedMs = 0L

    val inStandby: Boolean get() = pausedAtMs != null

    fun markConnected(atMs: Long = clockMs()) {
        if (!connected) {
            connected = true
            connectedAtMs = atMs
        }
    }

    fun onUsage(totalSec: Double?, activeSec: Double?, pausedSec: Double?, isFinal: Boolean) {
        if (totalSec != null && totalSec.isFinite() && totalSec >= 0.0) {
            reportedTotalSec = max(reportedTotalSec ?: 0L, totalSec.roundToLong())
        }
        if (activeSec != null && activeSec.isFinite() && activeSec >= 0.0) {
            reportedActiveSec = max(reportedActiveSec ?: 0L, activeSec.roundToLong())
        }
        if (pausedSec != null && pausedSec.isFinite() && pausedSec >= 0.0) {
            reportedPausedSec = max(reportedPausedSec ?: 0L, pausedSec.roundToLong())
        }
        if (isFinal) confirmed = true
    }

    fun onStandby(paused: Boolean, atMs: Long = clockMs()) {
        if (paused && pausedAtMs == null) {
            pausedAtMs = atMs
        } else if (!paused && pausedAtMs != null) {
            accumulatedPausedMs += (atMs - pausedAtMs!!).coerceAtLeast(0L)
            pausedAtMs = null
        }
    }

    fun onVideo(sending: Boolean, atMs: Long = clockMs()) {
        if (sending && videoStartedAtMs == null) {
            videoStartedAtMs = atMs
        } else if (!sending && videoStartedAtMs != null) {
            accumulatedVideoMs += (atMs - videoStartedAtMs!!).coerceAtLeast(0L)
            videoStartedAtMs = null
        }
    }

    fun videoSeconds(atMs: Long = clockMs()): Long {
        val current = videoStartedAtMs?.let { (atMs - it).coerceAtLeast(0L) } ?: 0L
        return (accumulatedVideoMs + current) / 1000L
    }

    fun snapshot(atMs: Long = clockMs()): CostRecord? {
        if (!connected && reportedTotalSec == null && reportedActiveSec == null) return null
        val refEnd = if (endedAtMs > 0L) endedAtMs else atMs
        val wallSec = if (connectedAtMs > 0L) ((refEnd - connectedAtMs).coerceAtLeast(0L) / 1000L) else 0L
        val localPaused = (accumulatedPausedMs + (pausedAtMs?.let { (refEnd - it).coerceAtLeast(0L) } ?: 0L)) / 1000L
        val pausedSec = reportedPausedSec ?: localPaused
        val activeSec = reportedActiveSec
            ?: reportedTotalSec?.let { (it - pausedSec).coerceAtLeast(0L) }
            ?: (wallSec - pausedSec).coerceAtLeast(0L)
        val totalSec = reportedTotalSec ?: max(wallSec, activeSec + pausedSec)
        val videoSec = videoSeconds(refEnd)
        val applyInit = !confirmed
        return CostRecord(
            id = id,
            startedAtMs = startedAtMs,
            durationSec = totalSec,
            activeSec = activeSec,
            pausedSec = pausedSec,
            videoSec = videoSec,
            costUsd = CostTracker.estimateUsd(activeSec, pausedSec, videoSec, applyInitMinimum = applyInit),
            model = model,
            keyFingerprint = keyFingerprint,
            confirmed = confirmed,
            instantConnect = instantConnect,
        )
    }

    fun finish(atMs: Long = clockMs()): CostRecord? {
        if (endedAtMs == 0L) endedAtMs = atMs
        onVideo(false, endedAtMs)
        onStandby(false, endedAtMs)
        return snapshot(endedAtMs)
    }
}
