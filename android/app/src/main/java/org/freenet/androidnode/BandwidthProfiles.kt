package org.freenet.androidnode

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Bandwidth presets matching freenet-core's live upload cap control (#6375),
 * plus [Off] to stop/prevent running the node on a given network class.
 */
enum class BandwidthPreset(
    val displayName: String,
    val subtitle: String,
    val bytesPerSec: Long?,
) {
    Off("Off", "Don't run", null),
    Unlimited("Unlimited", "No cap", null),
    Home("Home", "1 MB/s", 1_000_000L),
    SharedSlow("Shared / Slow", "500 KB/s", 500_000L),
    MobileMetered("Mobile / Metered", "250 KB/s", 250_000L),
    Custom("Custom…", "Set speed", null),
}

enum class SpeedUnit(val label: String, val bytesPerUnit: Long) {
    KBps("KB/s", 1_000L),
    MBps("MB/s", 1_000_000L),
}

internal object BandwidthLimits {
    const val MinBytesPerSec = 10_000L
    const val MaxBytesPerSec = 10_000_000_000L
    const val DefaultCustomBytesPerSec = 500_000L

    fun coerce(bytesPerSec: Long): Long =
        bytesPerSec.coerceIn(MinBytesPerSec, MaxBytesPerSec)

    fun parseCustomSpeed(rawNumber: String, unit: SpeedUnit): Long? {
        val normalized = rawNumber.trim().replace(',', '.')
        if (normalized.isEmpty()) return null
        val parsed = normalized.toDoubleOrNull() ?: return null
        if (!parsed.isFinite() || parsed <= 0.0) return null
        val bytes = Math.round(parsed * unit.bytesPerUnit.toDouble())
        if (bytes < MinBytesPerSec || bytes > MaxBytesPerSec) return null
        return bytes
    }

    fun formatSpeed(bytesPerSec: Long): String {
        val clamped = coerce(bytesPerSec)
        return when {
            clamped >= 1_000_000_000L -> formatScaled(clamped / 1_000_000_000.0, "GB/s")
            clamped >= 1_000_000L -> formatScaled(clamped / 1_000_000.0, "MB/s")
            else -> formatScaled(clamped / 1_000.0, "KB/s")
        }
    }

    fun initialEditorValue(bytesPerSec: Long): Pair<String, SpeedUnit> {
        val clamped = coerce(bytesPerSec)
        return if (clamped >= 1_000_000L && clamped % 100_000L == 0L) {
            trimTrailingZero(clamped / 1_000_000.0) to SpeedUnit.MBps
        } else {
            trimTrailingZero(clamped / 1_000.0) to SpeedUnit.KBps
        }
    }

    private fun formatScaled(value: Double, unit: String): String =
        "${trimTrailingZero(value)} $unit"

    private fun trimTrailingZero(value: Double): String {
        val rounded = Math.round(value * 10.0) / 10.0
        return if (rounded % 1.0 == 0.0) {
            rounded.toLong().toString()
        } else {
            String.format(Locale.US, "%.1f", rounded)
        }
    }
}

data class BandwidthProfile(
    val preset: BandwidthPreset,
    val customBytesPerSec: Long = BandwidthLimits.DefaultCustomBytesPerSec,
) {
    val allowsRunning: Boolean
        get() = preset != BandwidthPreset.Off

    /**
     * Upload cap in bytes/sec for freenet-core (`total_bandwidth_limit` /
     * `upload_cap_bytes_per_sec`), or `null` when unlimited (or off).
     */
    val uploadCapBytesPerSec: Long?
        get() = when (preset) {
            BandwidthPreset.Off, BandwidthPreset.Unlimited -> null
            BandwidthPreset.Custom -> BandwidthLimits.coerce(customBytesPerSec)
            else -> preset.bytesPerSec
        }

    fun summaryLabel(): String = when (preset) {
        BandwidthPreset.Off -> "Off (don't run)"
        BandwidthPreset.Unlimited -> "Unlimited"
        BandwidthPreset.Custom ->
            "Custom (${BandwidthLimits.formatSpeed(BandwidthLimits.coerce(customBytesPerSec))})"
        else -> "${preset.displayName} (${preset.subtitle})"
    }

    companion object {
        val DefaultWifi = BandwidthProfile(BandwidthPreset.Unlimited)
        val DefaultOffWifi = BandwidthProfile(BandwidthPreset.MobileMetered)
    }
}

internal fun ConnectivitySnapshot.usesWifiProfile(treatMeteredWifiAsOffWifi: Boolean): Boolean {
    if (!available) return false
    val onWifiLike = wifi || networkType == "Ethernet" || (vpn && !metered)
    return onWifiLike && (!treatMeteredWifiAsOffWifi || !metered)
}

internal fun currentNetworkProfileSummary(
    snapshot: ConnectivitySnapshot?,
    policies: NodePolicyState,
): String {
    if (snapshot == null || !snapshot.available) {
        return "Current network: Offline"
    }
    if (!snapshot.validated) {
        return "Current network: ${snapshot.networkType} (no internet) → waiting"
    }
    val networkLabel = when {
        snapshot.vpn -> "VPN (${if (snapshot.metered) "metered" else "unmetered"})"
        snapshot.wifi -> "Wi-Fi (${if (snapshot.metered) "metered" else "unmetered"})"
        snapshot.networkType == "Cellular" ->
            if (snapshot.metered) "Cellular" else "Cellular (unmetered)"
        else -> snapshot.networkType
    }
    val onWifi = snapshot.usesWifiProfile(policies.treatMeteredWifiAsOffWifi)
    val bucket = if (onWifi) "On Wi-Fi" else "Off Wi-Fi"
    val profile = if (onWifi) policies.wifiBandwidth else policies.offWifiBandwidth
    return "Current network: $networkLabel → $bucket · ${profile.summaryLabel()}"
}

/**
 * Calls freenet-core's live upload bandwidth cap endpoint
 * (`POST /v1/config/bandwidth-limit`, #6375) so changes apply immediately
 * without restarting the running node.
 */
internal object BandwidthApi {
    private const val CONNECT_TIMEOUT_MS = 4_000
    private const val READ_TIMEOUT_MS = 4_000
    private const val MAX_RESPONSE_CHARS = 4_096

    internal fun buildRequestBody(capBytesPerSec: Long?): String {
        val coerced = capBytesPerSec?.takeIf { it > 0L }?.let(BandwidthLimits::coerce)
        val json = JSONObject()
        if (coerced == null) {
            json.put("upload_cap_bytes_per_sec", JSONObject.NULL)
        } else {
            json.put("upload_cap_bytes_per_sec", coerced)
        }
        return json.toString()
    }

    fun applyLiveUploadCap(capBytesPerSec: Long?, port: Int = 7509): Result<Long?> = runCatching {
        val origin = "http://127.0.0.1:$port"
        val url = URL("$origin/v1/config/bandwidth-limit")
        val payload = buildRequestBody(capBytesPerSec).toByteArray(Charsets.UTF_8)
        val connection = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            useCaches = false
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Origin", origin)
            setRequestProperty("Accept", "application/json")
            setFixedLengthStreamingMode(payload.size)
        }
        try {
            connection.outputStream.use { it.write(payload) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader()?.use {
                readBoundedText(it, MAX_RESPONSE_CHARS)
            }.orEmpty()
            if (code !in 200..299) {
                throw IOException("Bandwidth limit HTTP $code: ${body.take(200)}")
            }
            val responseJson = runCatching { JSONObject(body) }.getOrNull()
            responseJson?.optLong("recommended_min_bytes_per_sec", 0L)?.takeIf { it > 0L }
        } finally {
            connection.disconnect()
        }
    }
}
