package org.freenet.androidnode

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
import java.security.MessageDigest

internal fun shouldPromptRestartForConfigFile(
    fingerprintChanged: Boolean,
    userInitiatedEdit: Boolean,
    networkLive: Boolean,
): Boolean = fingerprintChanged && userInitiatedEdit && networkLive

internal object ConfigToml {
    const val MIN_KEY = "min-number-of-connections"
    const val MAX_KEY = "max-number-of-connections"
    const val NETWORK_PORT_KEY = "network-port"
    const val BANDWIDTH_LIMIT_KEY = "total_bandwidth_limit"
    const val LOG_LEVEL_KEY = "log_level"
    const val MAX_BLOCKING_THREADS_KEY = "max_blocking_threads"
    const val MAX_HOSTING_DISK_KEY = "max-hosting-disk"
    const val MODULE_CACHE_BUDGET_KEY = "module-cache-budget-bytes"
    const val MOBILE_DEFAULT_LOG_LEVEL = "warn"
    const val MOBILE_DEFAULT_BLOCKING_THREADS = 4
    const val LEGACY_MOBILE_MAX_HOSTING_DISK_BYTES = 1024L * 1024L * 1024L
    const val MOBILE_DEFAULT_MAX_HOSTING_DISK_BYTES = 256L * 1024L * 1024L
    const val MOBILE_DEFAULT_MODULE_CACHE_BUDGET_BYTES = 128L * 1024L * 1024L
    const val TELEMETRY_ENABLED_KEY = "telemetry-enabled"
    const val TELEMETRY_PROMPTED_KEY = "telemetry-prompted"
    const val TELEMETRY_ENDPOINT_KEY = "telemetry-endpoint"
    const val CONFIG_FORMAT_KEY = "config-format"
    const val PRESENCE_CONFIG_FORMAT = 3
    const val HTTPS_TELEMETRY_ENDPOINT = "https://telemetry.freenet.org"
    const val DEFAULT_TELEMETRY_ENDPOINT = "http://telemetry.freenet.org:4318"
    const val LEGACY_TELEMETRY_ENDPOINT = "http://nova.locut.us:4318"
    const val FILE_PROVIDER_SUFFIX = ".fileprovider"

    internal data class TelemetryPreference(
        val enabled: Boolean? = null,
        val prompted: Boolean = false,
        val endpoint: String? = null,
    )

    fun file(context: Context): File =
        if (BuildConfig.PREBUILT_NODE) {
            File(context.applicationContext.filesDir, "freenet/prebuilt/config/config.toml")
        } else {
            File(context.applicationContext.filesDir, "freenet/config/config.toml")
        }

    fun read(context: Context): String {
        val target = file(context)
        return if (target.exists()) target.readText() else ""
    }

    fun write(context: Context, text: String) {
        val target = file(context)
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "config.${android.os.Process.myPid()}.toml.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) {
            target.writeText(text)
            tmp.delete()
        }
    }

    fun fingerprint(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte) }
    }

    fun fingerprint(context: Context): String = fingerprint(read(context))

    fun isComplete(text: String): Boolean =
        Regex("(?m)^[ \\t]*mode[ \\t]*=").containsMatchIn(text)

    /** Null when the text is a complete, syntactically valid Freenet config. */
    fun validationError(text: String): String? {
        if (!isComplete(text)) return "missing mode"
        val nativeResult = NodeBackend.validateConfig(text)
            ?: return fallbackValidationError(text)
        val raw = nativeResult.getOrElse { error ->
            return error.message ?: "invalid TOML"
        }
        val envelope = runCatching { org.json.JSONObject(raw) }.getOrNull()
            ?: return "invalid TOML"
        if (envelope.optBoolean("ok")) return null
        return envelope.optJSONObject("error")?.optString("message")
            ?.ifBlank { null }
            ?: "invalid TOML"
    }

    /**
     * Lightweight TOML structural validator used when JNI is absent (prebuilt
     * builds and local unit tests). Properly skips `#` comments, basic strings
     * with backslash escapes, literal strings, and multiline strings.
     */
    internal fun fallbackValidationError(text: String): String? {
        var square = 0
        var curly = 0
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            when {
                c == '#' -> {
                    while (i < n && text[i] != '\n') i += 1
                    continue
                }
                c == '"' && i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"' -> {
                    i += 3
                    var closed = false
                    while (i < n) {
                        if (text[i] == '\\') {
                            i += 2
                            continue
                        }
                        if (text[i] == '"' && i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"') {
                            i += 3
                            closed = true
                            break
                        }
                        i += 1
                    }
                    if (!closed) return "unterminated multiline string"
                    continue
                }
                c == '\'' && i + 2 < n && text[i + 1] == '\'' && text[i + 2] == '\'' -> {
                    i += 3
                    var closed = false
                    while (i < n) {
                        if (text[i] == '\'' && i + 2 < n && text[i + 1] == '\'' && text[i + 2] == '\'') {
                            i += 3
                            closed = true
                            break
                        }
                        i += 1
                    }
                    if (!closed) return "unterminated multiline literal string"
                    continue
                }
                c == '"' -> {
                    i += 1
                    var closed = false
                    while (i < n) {
                        val ch = text[i]
                        if (ch == '\n' || ch == '\r') break
                        if (ch == '\\') {
                            i += 2
                            continue
                        }
                        if (ch == '"') {
                            i += 1
                            closed = true
                            break
                        }
                        i += 1
                    }
                    if (!closed) return "unterminated string"
                    continue
                }
                c == '\'' -> {
                    i += 1
                    var closed = false
                    while (i < n) {
                        val ch = text[i]
                        if (ch == '\n' || ch == '\r') break
                        if (ch == '\'') {
                            i += 1
                            closed = true
                            break
                        }
                        i += 1
                    }
                    if (!closed) return "unterminated literal string"
                    continue
                }
                c == '[' -> square += 1
                c == ']' -> square -= 1
                c == '{' -> curly += 1
                c == '}' -> curly -= 1
            }
            if (square < 0 || curly < 0) return "unbalanced brackets"
            i += 1
        }
        return if (square == 0 && curly == 0) null else "unbalanced brackets"
    }

    fun upsertInt(text: String, key: String, value: Int): String =
        upsertLong(text, key, value.toLong())

    fun upsertLong(text: String, key: String, value: Long): String =
        upsertRawValue(text, key, value.toString())

    fun upsertBoolean(text: String, key: String, value: Boolean): String =
        upsertRawValue(text, key, value.toString())

    fun upsertString(text: String, key: String, value: String): String {
        val escaped = value.replace("\\", "\\\\").replace("\"", "\\\"")
        return upsertRawValue(text, key, "\"$escaped\"")
    }

    private fun upsertRawValue(text: String, key: String, rawValue: String): String {
        val line = "$key = $rawValue"
        val regex = Regex("(?m)^[ \\t]*${Regex.escape(key)}[ \\t]*=[ \\t]*.*$")
        return if (regex.containsMatchIn(text)) {
            regex.replaceFirst(text, Regex.escapeReplacement(line))
        } else if (text.isBlank()) {
            "$line\n"
        } else {
            text.trimEnd() + "\n$line\n"
        }
    }

    fun parseInt(text: String, key: String): Int? {
        val regex = Regex("(?m)^[ \\t]*${Regex.escape(key)}[ \\t]*=[ \\t]*(\\d+)")
        return regex.find(text)?.groupValues?.get(1)?.toIntOrNull()
    }

    fun parseLong(text: String, key: String): Long? {
        val regex = Regex("(?m)^[ \\t]*${Regex.escape(key)}[ \\t]*=[ \\t]*(\\d+)")
        return regex.find(text)?.groupValues?.get(1)?.toLongOrNull()
    }

    fun parseBoolean(text: String, key: String): Boolean? {
        val regex = Regex("(?m)^[ \\t]*${Regex.escape(key)}[ \\t]*=[ \\t]*(true|false)\\b")
        return regex.find(text)?.groupValues?.get(1)?.toBooleanStrictOrNull()
    }

    fun parseString(text: String, key: String): String? {
        val regex = Regex("(?m)^[ \\t]*${Regex.escape(key)}[ \\t]*=[ \\t]*\"([^\"]*)\"")
        return regex.find(text)?.groupValues?.get(1)
    }

    /**
     * Reads the user's explicit telemetry preference before regenerating
     * `config.toml` across a `freenet-core` upgrade. Mirrors freenet-core's
     * format-3 opt-in semantics: a pre-format-3 `telemetry-enabled = true`
     * without `telemetry-prompted = true` was an old written default, not an
     * explicit opt-in, so it is not carried forward.
     */
    fun extractTelemetryPreference(text: String): TelemetryPreference {
        val format = parseInt(text, CONFIG_FORMAT_KEY) ?: 0
        val rawEnabled = parseBoolean(text, TELEMETRY_ENABLED_KEY)
            ?: parseBoolean(text, "telemetry_enabled")
        val rawPrompted = parseBoolean(text, TELEMETRY_PROMPTED_KEY)
            ?: parseBoolean(text, "telemetry_prompted")
            ?: false
        val endpoint = (
            parseString(text, TELEMETRY_ENDPOINT_KEY)
                ?: parseString(text, "telemetry_endpoint")
            )?.trim()?.takeIf { it.isNotEmpty() }

        val explicitEnabled = when {
            rawEnabled == null -> null
            rawEnabled == false -> false
            rawPrompted || format >= PRESENCE_CONFIG_FORMAT -> true
            else -> null
        }
        val preservePrompted = rawPrompted || (explicitEnabled == true)
        return TelemetryPreference(
            enabled = explicitEnabled,
            prompted = preservePrompted,
            endpoint = endpoint,
        )
    }

    fun applyTelemetryPreference(text: String, preference: TelemetryPreference?): String {
        if (preference == null) return text
        var updated = text
        if (preference.enabled != null) {
            updated = upsertBoolean(updated, TELEMETRY_ENABLED_KEY, preference.enabled)
        }
        if (preference.prompted) {
            updated = upsertBoolean(updated, TELEMETRY_PROMPTED_KEY, true)
        }
        if (!preference.endpoint.isNullOrBlank()) {
            updated = upsertString(updated, TELEMETRY_ENDPOINT_KEY, preference.endpoint)
        }
        return updated
    }

    fun applyTelemetryEndpoint(
        text: String,
        resolvedEndpoint: String?,
        previousResolvedEndpoint: String?,
    ): String {
        val target = resolvedEndpoint?.trim()?.takeIf { it.isNotEmpty() } ?: return text
        val existing = parseString(text, TELEMETRY_ENDPOINT_KEY)?.trim()
        val normalizedExisting = existing?.trimEnd('/')
        val canReplace = existing.isNullOrEmpty() ||
            normalizedExisting.equals(HTTPS_TELEMETRY_ENDPOINT, ignoreCase = true) ||
            normalizedExisting.equals(DEFAULT_TELEMETRY_ENDPOINT, ignoreCase = true) ||
            normalizedExisting.equals(LEGACY_TELEMETRY_ENDPOINT, ignoreCase = true) ||
            (!previousResolvedEndpoint.isNullOrBlank() && existing == previousResolvedEndpoint.trim())
        return if (canReplace) upsertString(text, TELEMETRY_ENDPOINT_KEY, target) else text
    }

    /**
     * One-time upgrade helper for phones migrating from older defaults
     * (`log_level = "info"`, unset or 1 GiB `max-hosting-disk`, unset 64 MiB
     * `module-cache-budget-bytes`, or the brief `max_blocking_threads = 2`
     * experiment). Custom operator overrides are kept.
     */
    fun migrateMobileCpuDefaults(text: String): String {
        var updated = text
        val currentLogLevel = (parseString(updated, LOG_LEVEL_KEY) ?: parseString(updated, "log-level"))
            ?.trim()
            ?.lowercase()
        if (currentLogLevel == "info") {
            updated = upsertString(updated, LOG_LEVEL_KEY, MOBILE_DEFAULT_LOG_LEVEL)
        }
        val currentThreads = parseInt(updated, MAX_BLOCKING_THREADS_KEY)
            ?: parseInt(updated, "max-blocking-threads")
        if (currentThreads == null || currentThreads < MOBILE_DEFAULT_BLOCKING_THREADS) {
            updated = upsertInt(updated, MAX_BLOCKING_THREADS_KEY, MOBILE_DEFAULT_BLOCKING_THREADS)
        }
        val currentHostingDisk = parseLong(updated, MAX_HOSTING_DISK_KEY)
            ?: parseLong(updated, "max_hosting_disk")
        if (currentHostingDisk == null || currentHostingDisk == LEGACY_MOBILE_MAX_HOSTING_DISK_BYTES) {
            updated = upsertLong(updated, MAX_HOSTING_DISK_KEY, MOBILE_DEFAULT_MAX_HOSTING_DISK_BYTES)
        }
        val currentModuleCache = parseLong(updated, MODULE_CACHE_BUDGET_KEY)
            ?: parseLong(updated, "module_cache_budget_bytes")
        if (currentModuleCache == null) {
            updated = upsertLong(
                updated,
                MODULE_CACHE_BUDGET_KEY,
                MOBILE_DEFAULT_MODULE_CACHE_BUDGET_BYTES,
            )
        }
        return updated
    }

    fun removeKey(text: String, key: String): String {
        val regex = Regex("(?m)^[ \\t]*${Regex.escape(key)}[ \\t]*=[ \\t]*.*\\n?")
        return regex.replace(text, "")
    }

    fun applyBandwidthLimit(text: String, capBytesPerSec: Long?): String =
        if (capBytesPerSec == null || capBytesPerSec <= 0L) {
            removeKey(text, BANDWIDTH_LIMIT_KEY)
        } else {
            upsertLong(text, BANDWIDTH_LIMIT_KEY, BandwidthLimits.coerce(capBytesPerSec))
        }

    fun syncBandwidthLimitToFile(context: Context, capBytesPerSec: Long?) {
        val current = read(context)
        if (!isComplete(current)) return
        val updated = applyBandwidthLimit(current, capBytesPerSec)
        if (updated != current) {
            write(context, updated)
        }
    }

    fun applyNetworkPort(text: String, mode: UdpPortMode, port: Int): String =
        when (mode) {
            UdpPortMode.Custom -> upsertInt(text, NETWORK_PORT_KEY, UdpPorts.coerce(port))
            UdpPortMode.Random -> removeKey(text, NETWORK_PORT_KEY)
            UdpPortMode.Saved -> text
        }

    fun syncUdpPortToFile(context: Context, mode: UdpPortMode, port: Int) {
        val current = read(context)
        if (!isComplete(current)) return
        val updated = applyNetworkPort(current, mode, port)
        if (updated != current) {
            write(context, updated)
        }
    }

    fun syncLimitsToFile(context: Context, min: Int, max: Int) {
        val current = read(context)
        if (!isComplete(current)) return
        val updated = upsertInt(upsertInt(current, MIN_KEY, min), MAX_KEY, max)
        write(context, updated)
    }

    fun editorIntent(context: Context): Intent? {
        val target = file(context)
        if (!isComplete(read(context))) return null
        val uri = FileProvider.getUriForFile(
            context,
            context.packageName + FILE_PROVIDER_SUFFIX,
            target,
        )
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val edit = Intent(Intent.ACTION_EDIT)
            .setDataAndType(uri, "text/plain")
            .addFlags(flags)
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "text/plain")
            .addFlags(flags)
        val chosen = when {
            canHandle(context, edit) -> edit
            canHandle(context, view) -> view
            else -> return null
        }
        grantToHandlers(context, chosen, uri, flags)
        return Intent.createChooser(chosen, context.getString(R.string.open_config_external))
            .addFlags(flags)
    }

    fun openInExternalEditor(context: Context): Boolean {
        val intent = editorIntent(context) ?: return false
        context.startActivity(intent)
        return true
    }

    private fun queryHandlers(context: Context, intent: Intent): List<android.content.pm.ResolveInfo> {
        val pm = context.packageManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(
                intent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
        }
    }

    private fun canHandle(context: Context, intent: Intent): Boolean =
        queryHandlers(context, intent).isNotEmpty()

    private fun grantToHandlers(context: Context, intent: Intent, uri: Uri, grantFlags: Int) {
        for (info in queryHandlers(context, intent)) {
            context.grantUriPermission(info.activityInfo.packageName, uri, grantFlags)
        }
    }
}
