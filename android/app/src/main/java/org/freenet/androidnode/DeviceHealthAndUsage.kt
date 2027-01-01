package org.freenet.androidnode

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.Calendar
import java.util.Locale

internal object BatteryLimits {
    val Options = listOf(0, 10, 15, 20, 30)
    const val DefaultMinPercent = 20
    const val HysteresisPercent = 5

    // Mirrors PowerManager.THERMAL_STATUS_* constants so pure unit tests don't
    // require Android framework stubs.
    const val ThermalModerate = 2
    const val ThermalSevere = 3

    fun sanitize(percent: Int): Int =
        if (percent <= 0) 0 else percent.coerceIn(5, 95)

    fun optionLabel(percent: Int): String =
        if (percent <= 0) "Off" else "$percent%"

    /**
     * Evaluates low-battery pause with hysteresis. Always returns `false` while
     * charging or when the limit is disabled (`minPercent <= 0`).
     */
    fun isLowBattery(
        batteryPercent: Int?,
        isCharging: Boolean,
        minPercent: Int,
        currentlyPausedForBattery: Boolean,
    ): Boolean {
        val threshold = sanitize(minPercent)
        if (threshold <= 0 || isCharging) return false
        val level = batteryPercent ?: return false
        if (level !in 0..100) return false
        return if (currentlyPausedForBattery) {
            level < (threshold + HysteresisPercent).coerceAtMost(100)
        } else {
            level < threshold
        }
    }

    /**
     * Evaluates thermal-throttling pause with hysteresis: pauses at SEVERE (3)
     * or above and resumes once Android cools back down to MODERATE (2) or lower.
     */
    fun isThermalPaused(
        thermalStatus: Int,
        pauseOnHot: Boolean,
        currentlyPausedForThermal: Boolean,
    ): Boolean {
        if (!pauseOnHot) return false
        return if (currentlyPausedForThermal) {
            thermalStatus > ThermalModerate
        } else {
            thermalStatus >= ThermalSevere
        }
    }

    fun lowBatteryReason(batteryPercent: Int?, minPercent: Int): String {
        val threshold = sanitize(minPercent)
        val levelText = batteryPercent?.let { "$it%" } ?: "low"
        return "The node is waiting because battery is at $levelText " +
            "(below $threshold% limit). It will resume when charging or charged."
    }

    fun thermalReason(): String =
        "The node is waiting because the phone is hot. It will resume automatically once it cools down."

    fun currentThermalStatus(powerManager: PowerManager?): Int {
        if (powerManager == null) return 0
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            runCatching { powerManager.currentThermalStatus }.getOrDefault(0)
        } else {
            0
        }
    }
}

internal object ScreenPowerLimits {
    const val DefaultBandwidthSaverEnabled = true
    const val ThrottleDelayMs = 2L * 60L * 1000L
    const val ThrottleUploadCapBytesPerSec = 64_000L

    val AutoPauseOptions = listOf(0, 15, 30, 60)
    const val DefaultAutoPauseMinutes = 0

    fun sanitizeAutoPauseMinutes(minutes: Int): Int =
        if (minutes in AutoPauseOptions) minutes else if (minutes <= 0) 0 else minutes.coerceIn(5, 240)

    fun autoPauseOptionLabel(minutes: Int): String =
        if (minutes <= 0) "Off" else "${minutes}m"

    /**
     * Applies the screen-off upload cap (64 KB/s) only while on battery and
     * after the screen-off grace delay has elapsed. Never raises a cap that is
     * already lower than 64 KB/s.
     */
    fun effectiveUploadCap(
        baseCapBytesPerSec: Long?,
        screenOffThrottleActive: Boolean,
        isCharging: Boolean,
        saverEnabled: Boolean,
    ): Long? {
        if (!saverEnabled || !screenOffThrottleActive || isCharging) {
            return baseCapBytesPerSec
        }
        return if (baseCapBytesPerSec == null) {
            ThrottleUploadCapBytesPerSec
        } else {
            minOf(baseCapBytesPerSec, ThrottleUploadCapBytesPerSec)
        }
    }

    fun screenOffPauseReason(minutes: Int): String =
        "The node is paused because the screen has been off for $minutes min on battery. " +
            "It will resume automatically when you wake the phone."
}

internal data class DataUsageState(
    val dayKey: String = "",
    val monthKey: String = "",
    val todayWifiBytes: Long = 0L,
    val todayOffWifiBytes: Long = 0L,
    val monthWifiBytes: Long = 0L,
    val monthOffWifiBytes: Long = 0L,
) {
    fun rollover(currentDayKey: String, currentMonthKey: String): DataUsageState {
        val sameDay = dayKey == currentDayKey
        val sameMonth = monthKey == currentMonthKey
        if (sameDay && sameMonth) return this
        return copy(
            dayKey = currentDayKey,
            monthKey = currentMonthKey,
            todayWifiBytes = if (sameDay) todayWifiBytes else 0L,
            todayOffWifiBytes = if (sameDay) todayOffWifiBytes else 0L,
            monthWifiBytes = if (sameMonth) monthWifiBytes else 0L,
            monthOffWifiBytes = if (sameMonth) monthOffWifiBytes else 0L,
        )
    }

    fun recordDelta(
        deltaBytes: Long,
        onWifi: Boolean,
        currentDayKey: String,
        currentMonthKey: String,
    ): DataUsageState {
        val base = rollover(currentDayKey, currentMonthKey)
        if (deltaBytes <= 0L) return base
        return if (onWifi) {
            base.copy(
                todayWifiBytes = base.todayWifiBytes + deltaBytes,
                monthWifiBytes = base.monthWifiBytes + deltaBytes,
            )
        } else {
            base.copy(
                todayOffWifiBytes = base.todayOffWifiBytes + deltaBytes,
                monthOffWifiBytes = base.monthOffWifiBytes + deltaBytes,
            )
        }
    }
}

internal object DataUsageRepository {
    private const val PREFS = "freenet_data_usage"
    private const val KEY_DAY = "day_key"
    private const val KEY_MONTH = "month_key"
    private const val KEY_TODAY_WIFI = "today_wifi_bytes"
    private const val KEY_TODAY_OFF_WIFI = "today_off_wifi_bytes"
    private const val KEY_MONTH_WIFI = "month_wifi_bytes"
    private const val KEY_MONTH_OFF_WIFI = "month_off_wifi_bytes"
    private const val WRITE_INTERVAL_MS = 15_000L
    private const val WRITE_DELTA_BYTES = 256L * 1024L

    private val lock = Any()
    private val mutableState = MutableStateFlow(DataUsageState())
    val state: StateFlow<DataUsageState> = mutableState.asStateFlow()

    @Volatile
    private var initialized = false
    private var lastWriteElapsedMs = 0L
    private var pendingBytesSinceWrite = 0L

    fun initialize(context: Context) {
        synchronized(lock) {
            initializeLocked(context)
            refreshRolloverLocked(context)
        }
    }

    fun refresh(context: Context) {
        synchronized(lock) {
            initializeLocked(context)
            refreshRolloverLocked(context)
        }
    }

    fun recordDelta(context: Context, deltaBytes: Long, onWifi: Boolean) {
        if (deltaBytes <= 0L) return
        synchronized(lock) {
            initializeLocked(context)
            val (dayKey, monthKey) = currentPeriodKeys()
            val updated = mutableState.value.recordDelta(deltaBytes, onWifi, dayKey, monthKey)
            mutableState.value = updated
            pendingBytesSinceWrite += deltaBytes
            val now = SystemClock.elapsedRealtime()
            if (pendingBytesSinceWrite >= WRITE_DELTA_BYTES ||
                now - lastWriteElapsedMs >= WRITE_INTERVAL_MS
            ) {
                persistLocked(context, updated)
                lastWriteElapsedMs = now
                pendingBytesSinceWrite = 0L
            }
        }
    }

    fun flush(context: Context) {
        synchronized(lock) {
            if (!initialized || pendingBytesSinceWrite <= 0L) return
            persistLocked(context, mutableState.value)
            lastWriteElapsedMs = SystemClock.elapsedRealtime()
            pendingBytesSinceWrite = 0L
        }
    }

    private fun initializeLocked(context: Context) {
        if (initialized) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val (dayKey, monthKey) = currentPeriodKeys()
        val loaded = DataUsageState(
            dayKey = prefs.getString(KEY_DAY, "").orEmpty(),
            monthKey = prefs.getString(KEY_MONTH, "").orEmpty(),
            todayWifiBytes = prefs.getLong(KEY_TODAY_WIFI, 0L).coerceAtLeast(0L),
            todayOffWifiBytes = prefs.getLong(KEY_TODAY_OFF_WIFI, 0L).coerceAtLeast(0L),
            monthWifiBytes = prefs.getLong(KEY_MONTH_WIFI, 0L).coerceAtLeast(0L),
            monthOffWifiBytes = prefs.getLong(KEY_MONTH_OFF_WIFI, 0L).coerceAtLeast(0L),
        ).rollover(dayKey, monthKey)
        mutableState.value = loaded
        initialized = true
    }

    private fun refreshRolloverLocked(context: Context) {
        val (dayKey, monthKey) = currentPeriodKeys()
        val current = mutableState.value
        val rolled = current.rollover(dayKey, monthKey)
        if (rolled != current) {
            mutableState.value = rolled
            persistLocked(context, rolled)
            lastWriteElapsedMs = SystemClock.elapsedRealtime()
            pendingBytesSinceWrite = 0L
        }
    }

    private fun persistLocked(context: Context, value: DataUsageState) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DAY, value.dayKey)
            .putString(KEY_MONTH, value.monthKey)
            .putLong(KEY_TODAY_WIFI, value.todayWifiBytes)
            .putLong(KEY_TODAY_OFF_WIFI, value.todayOffWifiBytes)
            .putLong(KEY_MONTH_WIFI, value.monthWifiBytes)
            .putLong(KEY_MONTH_OFF_WIFI, value.monthOffWifiBytes)
            .apply()
    }

    private fun currentPeriodKeys(): Pair<String, String> {
        val cal = Calendar.getInstance()
        val year = cal.get(Calendar.YEAR)
        val month = cal.get(Calendar.MONTH) + 1
        val day = cal.get(Calendar.DAY_OF_MONTH)
        val monthKey = String.format(Locale.US, "%04d-%02d", year, month)
        val dayKey = String.format(Locale.US, "%04d-%02d-%02d", year, month, day)
        return dayKey to monthKey
    }
}

internal data class StorageBreakdown(
    val dbBytes: Long = 0L,
    val contractsBytes: Long = 0L,
    val delegatesBytes: Long = 0L,
    val secretsBytes: Long = 0L,
    val logsBytes: Long = 0L,
    val wasmtimeCacheBytes: Long = 0L,
    val otherBytes: Long = 0L,
) {
    val totalBytes: Long
        get() = dbBytes + contractsBytes + delegatesBytes + secretsBytes +
            logsBytes + wasmtimeCacheBytes + otherBytes
}

internal object NodeStorageStats {
    fun measure(context: Context): StorageBreakdown =
        measureDirectories(context.applicationContext.filesDir, context.applicationContext.cacheDir)

    internal fun measureDirectories(filesDir: File, cacheDir: File): StorageBreakdown {
        return if (BuildConfig.PREBUILT_NODE) {
            val root = File(filesDir, "freenet/prebuilt")
            val data = File(root, "data")
            val dbDir = File(data, "db")
            val contractsDir = File(data, "contracts")
            val delegatesDir = File(data, "delegates")
            val secretsDir = File(data, "secrets")
            val logsDir = File(root, "logs")
            val wasmtimeDir = File(cacheDir, "wasmtime")

            val db = directoryBytes(dbDir)
            val contracts = directoryBytes(contractsDir)
            val delegates = directoryBytes(delegatesDir)
            val secrets = directoryBytes(secretsDir)
            val logs = directoryBytes(logsDir)
            val wasmtime = directoryBytes(wasmtimeDir)
            val rootTotal = directoryBytes(root)
            val countedInRoot = db + contracts + delegates + secrets + logs
            val other = (rootTotal - countedInRoot).coerceAtLeast(0L)
            StorageBreakdown(
                dbBytes = db,
                contractsBytes = contracts,
                delegatesBytes = delegates,
                secretsBytes = secrets,
                logsBytes = logs,
                wasmtimeCacheBytes = wasmtime,
                otherBytes = other,
            )
        } else {
            val root = File(filesDir, "freenet")
            val db = directoryBytes(File(root, "database"))
            val contracts = directoryBytes(File(root, "contracts"))
            val logs = directoryBytes(File(root, "logs"))
            val cache = directoryBytes(File(cacheDir, "freenet"))
            val rootTotal = directoryBytes(root)
            val other = (rootTotal - (db + contracts + logs)).coerceAtLeast(0L)
            StorageBreakdown(
                dbBytes = db,
                contractsBytes = contracts,
                logsBytes = logs,
                wasmtimeCacheBytes = cache,
                otherBytes = other,
            )
        }
    }

    internal fun directoryBytes(target: File): Long {
        if (!target.exists()) return 0L
        if (target.isFile) return target.length().coerceAtLeast(0L)
        var total = 0L
        val stack = ArrayDeque<File>()
        stack.addLast(target)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val children = current.listFiles() ?: continue
            for (child in children) {
                if (child.isDirectory) {
                    stack.addLast(child)
                } else if (child.isFile) {
                    total += child.length().coerceAtLeast(0L)
                }
            }
        }
        return total
    }
}
