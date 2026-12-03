package org.freenet.androidnode

import android.content.Context
import java.io.File

internal enum class LogSource {
    Node,
    Errors,
    Launcher,
}

internal object NodeLogFiles {
    private val ANSI_PATTERN = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")
    private const val DISPLAY_MAX_LINES = 300
    private const val FILTER_MAX_LINES = 400
    private const val DISPLAY_READ_BYTES = 256 * 1024
    private const val FILTER_READ_BYTES = 1024 * 1024
    private const val EXPORT_SECTION_BYTES = 256 * 1024
    private const val DISPLAY_MAX_FILES = 2
    private const val FILTER_MAX_FILES = 4

    fun logDirectory(context: Context): File =
        if (BuildConfig.PREBUILT_NODE) {
            File(context.applicationContext.filesDir, "freenet/prebuilt/logs")
        } else {
            File(context.applicationContext.filesDir, "freenet/logs")
        }

    internal fun isCoreErrorLog(name: String): Boolean =
        name.startsWith("freenet.error.") && name.endsWith(".log")

    internal fun isCoreMainLog(name: String): Boolean =
        name.startsWith("freenet.") && name.endsWith(".log") && !isCoreErrorLog(name)

    internal fun stripAnsi(value: String): String = value.replace(ANSI_PATTERN, "")

    internal fun listCoreFiles(logDir: File, errorsOnly: Boolean): List<File> {
        val entries = logDir.listFiles() ?: return emptyList()
        return entries
            .filter { file ->
                file.isFile && file.length() > 0L && if (errorsOnly) {
                    isCoreErrorLog(file.name)
                } else {
                    isCoreMainLog(file.name)
                }
            }
            .sortedWith(
                compareByDescending<File> { it.lastModified() }
                    .thenByDescending { it.name },
            )
    }

    internal fun readSource(
        logDir: File,
        source: LogSource,
        filterQuery: String,
        launcherLogsProvider: () -> String,
        appEventsProvider: () -> String?,
    ): String {
        val query = filterQuery.trim()
        return when (source) {
            LogSource.Node -> formatCoreLogs(
                logDir = logDir,
                errorsOnly = false,
                query = query,
                label = "Node",
            )
            LogSource.Errors -> formatCoreLogs(
                logDir = logDir,
                errorsOnly = true,
                query = query,
                label = "Errors",
            )
            LogSource.Launcher -> formatLauncherLogs(
                launcherText = launcherLogsProvider(),
                appEvents = appEventsProvider(),
                query = query,
            )
        }
    }

    fun readSource(
        context: Context,
        source: LogSource,
        filterQuery: String,
    ): String = readSource(
        logDir = logDirectory(context),
        source = source,
        filterQuery = filterQuery,
        launcherLogsProvider = { formatRecentLogs() },
        appEventsProvider = { ServiceEventLog.recent() },
    )

    internal fun buildExportText(
        logDir: File,
        source: LogSource,
        filterQuery: String,
        launcherLogsProvider: () -> String,
        appEventsProvider: () -> String?,
    ): String {
        val query = filterQuery.trim()
        if (query.isNotEmpty()) {
            return readSource(
                logDir = logDir,
                source = source,
                filterQuery = query,
                launcherLogsProvider = launcherLogsProvider,
                appEventsProvider = appEventsProvider,
            )
        }
        val launcher = formatLauncherLogs(
            launcherText = launcherLogsProvider(),
            appEvents = appEventsProvider(),
            query = "",
        )
        val errors = readCoreTailRaw(logDir, errorsOnly = true, maxFiles = 3, maxBytes = EXPORT_SECTION_BYTES)
            .ifBlank { "(no error log entries)" }
        val node = readCoreTailRaw(logDir, errorsOnly = false, maxFiles = 2, maxBytes = EXPORT_SECTION_BYTES)
            .ifBlank { "(no core node log entries)" }
        return buildString {
            appendLine("=== LAUNCHER & ANDROID EVENTS ===")
            appendLine(launcher)
            appendLine()
            appendLine("=== FREENET CORE ERRORS (WARN/ERROR) ===")
            appendLine(errors)
            appendLine()
            appendLine("=== FREENET CORE NODE LOG ===")
            append(node)
        }
    }

    fun buildExportText(
        context: Context,
        source: LogSource,
        filterQuery: String,
    ): String = buildExportText(
        logDir = logDirectory(context),
        source = source,
        filterQuery = filterQuery,
        launcherLogsProvider = { formatRecentLogs() },
        appEventsProvider = { ServiceEventLog.recent() },
    )

    private fun formatLauncherLogs(
        launcherText: String,
        appEvents: String?,
        query: String,
    ): String {
        val combined = buildString {
            append(launcherText.trim())
            if (!appEvents.isNullOrBlank()) {
                if (isNotEmpty()) append("\n\n--- Android service events ---\n")
                append(appEvents.trim())
            }
        }
        if (combined.isBlank()) return "No launcher log entries yet."
        if (query.isEmpty()) return combined
        val matched = combined.lineSequence()
            .filter { it.contains(query, ignoreCase = true) }
            .toList()
        if (matched.isEmpty()) {
            return "# Filter \"$query\" in Launcher logs: 0 matches"
        }
        val shown = matched.takeLast(FILTER_MAX_LINES)
        return buildString {
            appendLine("# Filter \"$query\" in Launcher logs: ${matched.size} matches")
            append(shown.joinToString("\n"))
        }
    }

    private fun formatCoreLogs(
        logDir: File,
        errorsOnly: Boolean,
        query: String,
        label: String,
    ): String {
        val files = listCoreFiles(logDir, errorsOnly)
        if (files.isEmpty()) {
            return if (errorsOnly) {
                "No freenet-core warning/error logs yet."
            } else {
                "No freenet-core log files found yet.\nStart the node so freenet writes to ${logDir.name}/freenet.*.log."
            }
        }
        val maxFiles = if (query.isEmpty()) DISPLAY_MAX_FILES else FILTER_MAX_FILES
        val maxBytes = if (query.isEmpty()) DISPLAY_READ_BYTES else FILTER_READ_BYTES
        val selected = files.take(maxFiles)
        val raw = readFilesTailChronological(selected, maxBytes)
        if (raw.isBlank()) {
            return "No $label log entries yet."
        }
        val cleaned = filterLogNoise(stripAnsi(raw))
        val lines = cleaned.lines().filter { it.isNotBlank() }
        if (query.isEmpty()) {
            val shown = lines.takeLast(DISPLAY_MAX_LINES)
            val newest = selected.first()
            val header = "# ${newest.name} (${formatTrafficBytes(newest.length())}) — last ${shown.size} lines"
            return "$header\n${shown.joinToString("\n")}"
        }
        val matched = lines.filter { it.contains(query, ignoreCase = true) }
        if (matched.isEmpty()) {
            return "# Filter \"$query\" in $label logs: 0 matches (scanned ${selected.size} file(s))"
        }
        val shown = matched.takeLast(FILTER_MAX_LINES)
        val suffix = if (matched.size > shown.size) ", showing last ${shown.size}" else ""
        return "# Filter \"$query\" in $label logs: ${matched.size} matches$suffix (scanned ${selected.size} file(s))\n" +
            shown.joinToString("\n")
    }

    private fun readCoreTailRaw(
        logDir: File,
        errorsOnly: Boolean,
        maxFiles: Int,
        maxBytes: Int,
    ): String {
        val files = listCoreFiles(logDir, errorsOnly).take(maxFiles)
        if (files.isEmpty()) return ""
        return filterLogNoise(stripAnsi(readFilesTailChronological(files, maxBytes))).trim()
    }

    private fun readFilesTailChronological(filesNewestFirst: List<File>, maxTotalBytes: Int): String {
        var remaining = maxTotalBytes
        val chunksNewestFirst = ArrayList<String>(filesNewestFirst.size)
        for (file in filesNewestFirst) {
            if (remaining <= 0) break
            val length = file.length()
            val budget = remaining
            var chunk = readLogTail(file, budget)
            if (length > budget && chunk.contains('\n')) {
                chunk = chunk.substringAfter('\n')
            }
            if (chunk.isNotBlank()) {
                chunksNewestFirst.add(chunk.trimEnd())
                remaining -= minOf(length, budget.toLong()).toInt()
            }
        }
        return chunksNewestFirst.asReversed().joinToString("\n")
    }
}
