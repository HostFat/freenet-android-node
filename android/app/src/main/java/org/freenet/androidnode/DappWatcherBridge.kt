package org.freenet.androidnode

import android.util.Log
import org.json.JSONObject

internal data class DappAlertEvent(
    val ruleId: String,
    val eventKey: String,
    val title: String,
    val body: String,
    val openUrl: String,
    val urgent: Boolean,
)

internal data class WatcherStatusSnapshot(
    val available: Boolean = false,
    val running: Boolean = false,
    val connected: Boolean = false,
    val watchedCount: Int = 0,
    val lastError: String? = null,
)

/**
 * Safe JNI wrapper around the lightweight `libfreenet_watcher.so` contract alert watcher.
 * Gracefully degrades (never crashes) in unit tests or builds without the native library.
 */
internal object DappWatcherBridge {
    private const val TAG = "DappWatcherBridge"

    @Volatile
    var isAvailable: Boolean = false
        private set

    init {
        isAvailable = try {
            System.loadLibrary("freenet_watcher")
            true
        } catch (err: UnsatisfiedLinkError) {
            runCatching { Log.w(TAG, "libfreenet_watcher.so not loaded: ${err.message}") }
            false
        } catch (err: Throwable) {
            runCatching { Log.w(TAG, "Failed to load libfreenet_watcher.so: ${err.message}") }
            false
        }
    }

    private external fun nativeStartWatcher(configJson: String): String
    private external fun nativeStopWatcher(): String
    private external fun nativePollAlerts(): String
    private external fun nativeWatcherStatus(): String

    fun startWatcher(configJson: String): WatcherStatusSnapshot {
        if (!isAvailable) {
            return WatcherStatusSnapshot(
                available = false,
                lastError = "Native watcher library is not packaged in this build",
            )
        }
        return runCatching { parseStatus(nativeStartWatcher(configJson)) }
            .getOrElse { WatcherStatusSnapshot(available = true, lastError = it.message) }
    }

    fun stopWatcher(): WatcherStatusSnapshot {
        if (!isAvailable) return WatcherStatusSnapshot(available = false)
        return runCatching { parseStatus(nativeStopWatcher()) }
            .getOrElse { WatcherStatusSnapshot(available = true, lastError = it.message) }
    }

    fun pollAlerts(): List<DappAlertEvent> {
        if (!isAvailable) return emptyList()
        return runCatching { parseAlerts(nativePollAlerts()) }.getOrDefault(emptyList())
    }

    fun status(): WatcherStatusSnapshot {
        if (!isAvailable) return WatcherStatusSnapshot(available = false)
        return runCatching { parseStatus(nativeWatcherStatus()) }
            .getOrElse { WatcherStatusSnapshot(available = true, lastError = it.message) }
    }

    internal fun parseStatus(rawJson: String): WatcherStatusSnapshot {
        val root = JSONObject(rawJson)
        if (!root.optBoolean("ok", false)) {
            val err = if (root.isNull("error")) "" else root.optString("error")
            return WatcherStatusSnapshot(
                available = true,
                lastError = err.ifBlank { "Watcher error" },
            )
        }
        val data = root.optJSONObject("data") ?: return WatcherStatusSnapshot(available = true)
        return WatcherStatusSnapshot(
            available = true,
            running = data.optBoolean("running", false),
            connected = data.optBoolean("connected", false),
            watchedCount = data.optInt("watchedCount", 0),
            lastError = if (data.isNull("lastError")) {
                null
            } else {
                data.optString("lastError").takeIf { it.isNotBlank() }
            },
        )
    }

    internal fun parseAlerts(rawJson: String): List<DappAlertEvent> {
        val root = JSONObject(rawJson)
        if (!root.optBoolean("ok", false)) return emptyList()
        val arr = root.optJSONArray("data") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                add(
                    DappAlertEvent(
                        ruleId = item.optString("ruleId"),
                        eventKey = item.optString("eventKey"),
                        title = item.optString("title"),
                        body = item.optString("body"),
                        openUrl = item.optString("openUrl"),
                        urgent = item.optBoolean("urgent", false),
                    ),
                )
            }
        }
    }
}
