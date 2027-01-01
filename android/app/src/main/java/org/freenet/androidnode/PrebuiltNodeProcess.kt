package org.freenet.androidnode

import android.content.Context
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * Runs the official `freenet` binary, shipped as `libfreenet.so` in jniLibs,
 * as a child process in network mode. It speaks the same JSON envelope as the
 * JNI bridge so NodeService and NodeRepository stay uniform.
 */
internal object PrebuiltNodeProcess {
    private const val TAG = "PrebuiltNode"
    private const val STARTUP_GRACE_MS = 8_000L
    private const val STOP_TIMEOUT_SECONDS = 4L
    private const val FORCE_KILL_WAIT_MS = 3_000L
    private const val PORT_RELEASE_WAIT_MS = 3_000L
    private const val PORT_POLL_INTERVAL_MS = 100L
    private const val DEFAULT_WEBSOCKET_PORT = 7509
    private const val SIGNAL_TERM = 15
    private const val SIGNAL_KILL = 9
    private const val RECENT_LINES = 200
    private const val MAX_LOG_BYTES = 2L * 1024 * 1024
    private const val MAX_TAIL_BYTES = 64 * 1024
    private const val MAX_HTTP_CHARS = 1024 * 1024
    private const val GATEWAYS_INDEX = "https://freenet.org/keys/gateways.toml"
    private const val TELEMETRY_HOST = "telemetry.freenet.org"
    private const val TELEMETRY_PORT = "4318"
    private const val TELEMETRY_RESOLVED_ENDPOINT_KEY = "prebuilt_telemetry_resolved_endpoint"
    private const val MOBILE_CPU_DEFAULTS_MIGRATED_KEY = "prebuilt_mobile_cpu_defaults_v3"
    internal const val LAUNCH_WRAPPER_SCRIPT = "echo $$ > \"\$1\"; shift; exec \"\$@\""

    internal fun resolveRustLogLevel(verboseCoreLogs: Boolean): String =
        if (verboseCoreLogs) "info" else "warn"
    private val GATEWAY_KEY = Regex("""public[_-]key\s*=\s*"[^"]+"""")

    private val lock = Any()
    private val processLock = Any()
    private val logLock = Any()
    private val lifecycleGen = java.util.concurrent.atomic.AtomicLong(0L)
    private var process: Process? = null
    private var logFile: File? = null
    private var logWriter: BufferedWriter? = null
    private var logBytesWritten: Long = 0L
    private var udpPort: Int? = null
    private var websocketPort: Int = DEFAULT_WEBSOCKET_PORT
    private var startedAtElapsed = 0L
    private var completedStartCycles = 0L
    private var cycleCountedForCurrent = false
    private var lastExitCode: Int? = null
    private var lastDetail = "Prebuilt Freenet process is not running"
    private var pidFile: File? = null
    private val recentLines = ArrayDeque<String>()
    @Volatile
    private var stopRequested = false
    @Volatile
    private var activeDownloadThread: Thread? = null

    fun start(context: Context, configJson: String): Result<String> = runCatching {
        appendInfoLog("start requested (network)")
        val myGen = lifecycleGen.incrementAndGet()
        val config = JSONObject(configJson)
        val binary = File(context.applicationInfo.nativeLibraryDir, "libfreenet.so")
        require(binary.isFile) {
            "Prebuilt freenet binary is missing from ${binary.parent}"
        }
        binary.setExecutable(true)
        appendInfoLog("binary=${binary.absolutePath} exists=${binary.isFile}")

        val root = File(context.filesDir, "freenet/prebuilt").apply { mkdirs() }
        val pidFile = File(root, "node.pid")
        val configDir = File(root, "config").apply { mkdirs() }
        val dataDir = File(root, "data").apply { mkdirs() }
        val logDir = File(root, "logs").apply { mkdirs() }
        val nodeLog = File(logDir, "node-process.log")
        val websocketPort = config.optInt("websocketPort", DEFAULT_WEBSOCKET_PORT)
        synchronized(logLock) {
            closeLogWriterLocked()
            logFile = nodeLog
            if (nodeLog.length() > MAX_LOG_BYTES * 2) {
                nodeLog.delete()
            }
            logBytesWritten = if (nodeLog.isFile) nodeLog.length() else 0L
        }
        appendInfoLog(
            "dirs config=${configDir.isDirectory} data=${dataDir.isDirectory} " +
                "logs=${logDir.isDirectory}",
        )

        val portBlocked = synchronized(processLock) {
            if (lifecycleGen.get() != myGen) {
                return@runCatching successEnvelope("Stopped", "Start superseded before process launch")
            }
            synchronized(lock) {
                this.pidFile = pidFile
                this.websocketPort = websocketPort
            }
            stopRequested = true
            stopLocked(waitForPort = true)
            killOrphanLocked(pidFile)
            if (lifecycleGen.get() != myGen) {
                return@runCatching successEnvelope("Stopped", "Start superseded before process launch")
            }
            stopRequested = false
            !ensureWebsocketPortFreeLocked(websocketPort)
        }
        if (portBlocked) {
            val detail = "Port $websocketPort is already in use. Another Freenet node, " +
                "possibly another app, is running. Close it and retry."
            synchronized(lock) { lastDetail = detail }
            ServiceEventLog.record("start blocked: port $websocketPort in use")
            return@runCatching errorEnvelope(detail, code = "PORT_IN_USE")
        }
        val udpPortMode = UdpPortMode.entries
            .find { it.name.equals(config.optString("udpPortMode"), ignoreCase = true) }
            ?: UdpPortMode.Random
        val customPort = udpPortMode == UdpPortMode.Custom
        val coercedCustomPort = UdpPorts.coerce(config.optInt("udpPort", UdpPorts.Default))

        val contractsDir = File(dataDir, "contracts").apply { mkdirs() }
        val delegatesDir = File(dataDir, "delegates").apply { mkdirs() }
        val secretsDir = File(dataDir, "secrets").apply { mkdirs() }
        val dbDir = File(dataDir, "db").apply { mkdirs() }
        val eventLogDir = File(dataDir, "_EVENT_LOG").apply { mkdirs() }
        val wasmtimeDir = File(context.cacheDir, "wasmtime").apply { mkdirs() }
        listOf(
            File(contractsDir, "network"),
            File(delegatesDir, "network"),
            File(dbDir, "network"),
        ).forEach { it.mkdirs() }
        val minConnections = config.optInt("minConnections", ConnectionLimits.DefaultMin)
        val maxConnections = config.optInt("maxConnections", ConnectionLimits.DefaultMax)
        val uploadCapBytesPerSec = config.optLong("uploadCapBytesPerSec", 0L).takeIf { it > 0L }
        val verboseCoreLogs = config.optBoolean("verboseCoreLogs", false)
        val rustLogLevel = resolveRustLogLevel(verboseCoreLogs)
        val configFile = File(configDir, "config.toml")
        val runtimePrefs = context.getSharedPreferences(
            NodeBackup.PREFS,
            Context.MODE_PRIVATE,
        )
        val previousCore = runtimePrefs.getString(NodeBackup.CORE_VERSION_KEY, "").orEmpty()
        val previousTelemetryEndpoint = runtimePrefs.getString(TELEMETRY_RESOLVED_ENDPOINT_KEY, null)
        val coreChanged = previousCore != BuildConfig.CORE_VERSION
        val preservedTelemetry = if (configFile.isFile) {
            runCatching { ConfigToml.extractTelemetryPreference(configFile.readText()) }.getOrNull()
        } else {
            null
        }
        if (coreChanged) {
            appendInfoLog(
                "core changed from '$previousCore' to '${BuildConfig.CORE_VERSION}'; " +
                    "regenerating config and refreshing gateways (preserving saved copy until fetched)",
            )
            configFile.delete()
        }
        if (!configFile.isFile || !configFile.readText().contains("log_level")) {
            val generated = completeConfig(
                configDir = configDir,
                dataDir = dataDir,
                logDir = logDir,
                contractsDir = contractsDir,
                delegatesDir = delegatesDir,
                secretsDir = secretsDir,
                dbDir = dbDir,
                eventLogDir = eventLogDir,
                wasmtimeDir = wasmtimeDir,
                websocketPort = websocketPort,
                networkPort = if (customPort) coercedCustomPort else null,
                minConnections = minConnections,
                maxConnections = maxConnections,
                uploadCapBytesPerSec = uploadCapBytesPerSec,
                telemetryEndpoint = previousTelemetryEndpoint,
            )
            configFile.writeText(ConfigToml.applyTelemetryPreference(generated, preservedTelemetry))
            appendInfoLog("config.toml written (${configFile.length()} bytes)")
        } else {
            ensureNetworkConfigFields(
                configFile,
                secretsDir,
                minConnections,
                maxConnections,
                uploadCapBytesPerSec,
            )
            appendInfoLog(
                "connection limits set min=$minConnections max=$maxConnections " +
                    "uploadCap=${uploadCapBytesPerSec ?: "unlimited"}",
            )
            if (!runtimePrefs.getBoolean(MOBILE_CPU_DEFAULTS_MIGRATED_KEY, false)) {
                val before = configFile.readText()
                val migrated = ConfigToml.migrateMobileCpuDefaults(before)
                if (migrated != before) {
                    configFile.writeText(migrated)
                    appendInfoLog(
                        "applied mobile CPU defaults " +
                            "(log_level=warn, blocking_threads=4, max-hosting-disk=256MiB, module-cache=128MiB)",
                    )
                }
            }
        }
        if (!runtimePrefs.getBoolean(MOBILE_CPU_DEFAULTS_MIGRATED_KEY, false)) {
            runtimePrefs.edit().putBoolean(MOBILE_CPU_DEFAULTS_MIGRATED_KEY, true).apply()
        }
        applyNetworkPortMode(configFile, udpPortMode, coercedCustomPort)

        val effectiveUdpPort = when (udpPortMode) {
            UdpPortMode.Custom -> coercedCustomPort
            UdpPortMode.Saved -> ConfigToml.parseInt(configFile.readText(), ConfigToml.NETWORK_PORT_KEY)
            UdpPortMode.Random -> null
        }

        // The musl binary cannot use Android's DNS resolver, so download the
        // gateway index with the app's TLS stack and resolve hostnames (both
        // gateways and the telemetry collector) in parallel here.
        val gatewaysReady = java.util.concurrent.atomic.AtomicBoolean(false)
        val resolvedTelemetryRef = java.util.concurrent.atomic.AtomicReference<String?>(null)
        appendInfoLog("checking gateway files")
        val telemetryThread = Thread({
            runCatching {
                resolvedTelemetryRef.set(resolveTelemetryEndpoint())
            }.onFailure {
                appendInfoLog("telemetry endpoint DNS lookup failed: ${it.message}")
            }
        }, "telemetry-dns").apply {
            isDaemon = true
            start()
        }
        val downloader = Thread({
            runCatching {
                gatewaysReady.set(
                    ensureGateways(configDir, context.filesDir, refreshKeys = coreChanged),
                )
            }.onFailure {
                appendInfoLog("gateway download failed: ${it.message}")
            }
        }, "gateways-download").apply {
            isDaemon = true
            start()
        }
        activeDownloadThread = downloader
        try {
            try {
                downloader.join(25_000)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        } finally {
            if (activeDownloadThread === downloader) {
                activeDownloadThread = null
            }
        }
        if (stopRequested || lifecycleGen.get() != myGen) {
            downloader.interrupt()
            telemetryThread.interrupt()
            appendInfoLog("start cancelled while preparing gateways")
            return@runCatching successEnvelope("Stopped", "Start cancelled before process launch")
        }
        if (downloader.isAlive) {
            appendInfoLog("gateway download timed out; checking saved copy")
            downloader.interrupt()
        }
        if (!gatewaysReady.get() && hasReadySavedGateways(configDir, context.filesDir)) {
            appendInfoLog("using saved gateways.toml fallback after refresh timeout/failure")
            gatewaysReady.set(true)
        }
        if (!gatewaysReady.get()) {
            appendInfoLog("gateways.toml is not ready; refusing to start the node")
            return Result.failure(
                IllegalStateException("Gateway file is not ready; check the network and retry"),
            )
        }
        telemetryThread.join(3_000)
        if (telemetryThread.isAlive) {
            telemetryThread.interrupt()
        }
        val resolvedTelemetry = resolvedTelemetryRef.get()
        applyTelemetryConfig(
            configFile = configFile,
            resolvedEndpoint = resolvedTelemetry,
            previousResolvedEndpoint = previousTelemetryEndpoint,
        )
        runtimePrefs.edit().apply {
            if (coreChanged) {
                putString(NodeBackup.CORE_VERSION_KEY, BuildConfig.CORE_VERSION)
            }
            if (resolvedTelemetry != null) {
                putString(TELEMETRY_RESOLVED_ENDPOINT_KEY, resolvedTelemetry)
            }
        }.apply()
        Log.i(
            TAG,
            "config dir=${configDir.absolutePath} exists=${configDir.isDirectory} " +
                "file=${configFile.absolutePath} exists=${configFile.isFile} " +
                "data=${dataDir.isDirectory} logs=${logDir.isDirectory}",
        )

        val arguments = mutableListOf(
            binary.absolutePath,
            "network",
            "--config-dir", configDir.absolutePath,
            "--data-dir", dataDir.absolutePath,
            "--log-dir", logDir.absolutePath,
            "--ws-api-address", "127.0.0.1",
            "--ws-api-port", websocketPort.toString(),
            "--disable-auto-update",
            "--skip-load-from-network",
        )
        if (customPort) {
            arguments += listOf("--network-port", coercedCustomPort.toString())
        }

        val command = mutableListOf(
            "/system/bin/sh",
            "-c",
            LAUNCH_WRAPPER_SCRIPT,
            "sh",
            pidFile.absolutePath,
        )
        command += arguments
        val builder = ProcessBuilder(command)
            .directory(context.filesDir)
            .redirectErrorStream(true)
        builder.environment().apply {
            put("HOME", context.filesDir.absolutePath)
            put("XDG_CONFIG_HOME", File(context.filesDir, "freenet/config").absolutePath)
            put("XDG_DATA_HOME", File(context.filesDir, "freenet").absolutePath)
            put("XDG_CACHE_HOME", context.cacheDir.absolutePath)
            put("TMPDIR", context.cacheDir.absolutePath)
            put("RUST_LOG", rustLogLevel)
        }

        appendInfoLog("starting process (RUST_LOG=$rustLogLevel): ${arguments.joinToString(" ")}")
        val started = synchronized(processLock) {
            if (stopRequested || lifecycleGen.get() != myGen) {
                appendInfoLog("start cancelled before spawning process")
                return@runCatching successEnvelope("Stopped", "Start cancelled before process launch")
            }
            if (!ensureWebsocketPortFreeLocked(websocketPort)) {
                val detail = "Port $websocketPort is already in use. Another Freenet node, " +
                    "possibly another app, is running. Close it and retry."
                synchronized(lock) { lastDetail = detail }
                ServiceEventLog.record("start blocked: port $websocketPort in use")
                return@runCatching errorEnvelope(detail, code = "PORT_IN_USE")
            }
            val spawned = builder.start()
            synchronized(lock) {
                process = spawned
                udpPort = effectiveUdpPort
                startedAtElapsed = SystemClock.elapsedRealtime()
                cycleCountedForCurrent = false
                lastExitCode = null
                lastDetail = "Prebuilt Freenet process started"
            }
            spawned
        }
        readerThread(started)
        exitThread(started)
        appendInfoLog("process started")
        successEnvelope("Starting", "Prebuilt Freenet process started")
    }

    fun stop(): Result<String> = runCatching {
        stopRequested = true
        lifecycleGen.incrementAndGet()
        activeDownloadThread?.interrupt()
        synchronized(processLock) {
            stopLocked(waitForPort = true)
        }
    }

    private fun stopLocked(waitForPort: Boolean): String {
        val current = synchronized(lock) { process }
        val currentPidFile = synchronized(lock) { pidFile }
        val wsPort = synchronized(lock) { websocketPort }
        if (current == null || !current.isAlive) {
            if (currentPidFile != null && currentPidFile.isFile) {
                killOrphanLocked(currentPidFile)
            }
            if (waitForPort && portIsListening(wsPort)) {
                ensureWebsocketPortFreeLocked(wsPort)
            }
            synchronized(lock) {
                process = null
                lastExitCode = null
                lastDetail = "Prebuilt Freenet process is not running"
                if (currentPidFile != null && !hasAlivePidInFile(currentPidFile)) {
                    currentPidFile.delete()
                }
            }
            synchronized(logLock) { flushLogWriterLocked() }
            return successEnvelope("Stopped", "Prebuilt Freenet process was already stopped")
        }

        val initialPid = readPidFromFile(currentPidFile) ?: extractProcessPid(current)
        if (initialPid != null && initialPid != android.os.Process.myPid()) {
            runCatching { android.os.Process.sendSignal(initialPid, SIGNAL_TERM) }
        }
        runCatching { current.destroy() }
        if (!waitForProcessExit(current, STOP_TIMEOUT_SECONDS * 1_000L)) {
            val killPid = readPidFromFile(currentPidFile)
                ?: initialPid
                ?: extractProcessPid(current)
            appendInfoLog(
                "graceful stop timed out after ${STOP_TIMEOUT_SECONDS}s; " +
                    "sending SIGKILL pid=${killPid ?: "unknown"}",
            )
            if (killPid != null && killPid > 0 && killPid != android.os.Process.myPid()) {
                val expectedChildPid = extractProcessPid(current)
                if (isOwnedFreenetPid(killPid) || killPid == expectedChildPid) {
                    runCatching { android.os.Process.sendSignal(killPid, SIGNAL_KILL) }
                }
            }
            runCatching { current.destroyForcibly() }
            waitForProcessExit(current, FORCE_KILL_WAIT_MS)
            if (killPid != null && killPid > 0) {
                waitForPidExit(killPid, FORCE_KILL_WAIT_MS)
            }
        }

        val stillAlive = current.isAlive || (currentPidFile != null && hasAlivePidInFile(currentPidFile))
        if (stillAlive) {
            val detail = "Timed out stopping Freenet process"
            appendInfoLog(detail)
            synchronized(lock) {
                lastDetail = detail
            }
            synchronized(logLock) { flushLogWriterLocked() }
            return errorEnvelope(detail, code = "STOP_TIMEOUT")
        }

        if (waitForPort && portIsListening(wsPort)) {
            ensureWebsocketPortFreeLocked(wsPort)
        }
        synchronized(lock) {
            if (process === current) {
                process = null
            }
            lastExitCode = null
            lastDetail = "Prebuilt Freenet process stopped"
            currentPidFile?.delete()
        }
        synchronized(logLock) { flushLogWriterLocked() }
        return successEnvelope("Stopped", "Prebuilt Freenet process stopped")
    }

    fun status(): Result<String> = runCatching {
        val snapshot = synchronized(lock) {
            val alive = process?.isAlive == true
            val elapsed = SystemClock.elapsedRealtime() - startedAtElapsed
            if (alive && elapsed >= STARTUP_GRACE_MS && !cycleCountedForCurrent) {
                completedStartCycles += 1
                cycleCountedForCurrent = true
            }
            Snapshot(
                alive = alive,
                exitCode = lastExitCode,
                startedAt = startedAtElapsed,
                udpPort = udpPort,
                completedStartCycles = completedStartCycles,
                detail = lastDetail,
            )
        }
        when {
            !snapshot.alive && stopRequested ->
                successEnvelope("Stopped", "Prebuilt Freenet process stopped", snapshot.completedStartCycles)
            !snapshot.alive && snapshot.exitCode != null ->
                errorEnvelope("Prebuilt Freenet process exited with code ${snapshot.exitCode}")
            !snapshot.alive ->
                errorEnvelope("Prebuilt Freenet process is not running")
            else -> {
                val elapsed = SystemClock.elapsedRealtime() - snapshot.startedAt
                val starting = elapsed < STARTUP_GRACE_MS
                val state = if (starting) "Starting" else "RunningNetwork"
                val detail = if (starting) {
                    "Prebuilt Freenet process is starting"
                } else {
                    "Prebuilt Freenet process is running"
                }
                successEnvelope(state, detail, snapshot.completedStartCycles, snapshot.udpPort)
            }
        }
    }

    fun isRunning(): Boolean = synchronized(lock) { process?.isAlive == true }

    fun lastExitDetail(): String? = synchronized(lock) {
        lastDetail.takeIf {
            it != "Prebuilt Freenet process is not running" &&
                it != "Prebuilt Freenet process started" &&
                it != "Prebuilt Freenet process stopped"
        }
    }

    fun recentLogs(limit: Int): String {
        val buffered = synchronized(lock) { recentLines.toList() }
        if (buffered.isNotEmpty()) {
            return buffered.takeLast(limit).joinToString("\n")
        }
        val file = synchronized(logLock) {
            flushLogWriterLocked()
            logFile
        }
        if (file == null || !file.isFile) {
            return "No process output yet."
        }
        return filterLogNoise(readLogTail(file, MAX_TAIL_BYTES * 4))
            .lines()
            .takeLast(limit)
            .joinToString("\n")
    }

    fun updateConnectivity(@Suppress("UNUSED_PARAMETER") json: String): Result<String> =
        Result.success("""{"ok":true,"data":"connectivity is owned by the OS process"}""")

    fun appendInfoLog(detail: String) {
        Log.i(TAG, detail)
        synchronized(lock) {
            recentLines.addLast(detail)
            if (recentLines.size > RECENT_LINES) {
                recentLines.removeFirst()
            }
        }
        writeLogLine(detail, flush = true)
    }

    private fun writeLogLine(line: String, flush: Boolean) {
        synchronized(logLock) {
            val file = logFile ?: return
            runCatching {
                val payload = "$line\n"
                val payloadBytes = payload.toByteArray(Charsets.UTF_8).size.toLong()
                if (logBytesWritten + payloadBytes > MAX_LOG_BYTES) {
                    closeLogWriterLocked()
                    val previous = File(file.parentFile, "node-process.log.1")
                    previous.delete()
                    file.renameTo(previous)
                    logBytesWritten = 0L
                }
                val writer = logWriter ?: BufferedWriter(
                    OutputStreamWriter(FileOutputStream(file, true), Charsets.UTF_8),
                    16 * 1024,
                ).also { logWriter = it }
                writer.write(payload)
                logBytesWritten += payloadBytes
                if (flush) {
                    writer.flush()
                }
            }.onFailure {
                closeLogWriterLocked()
            }
        }
    }

    private fun flushLogWriterLocked() {
        runCatching { logWriter?.flush() }
    }

    private fun closeLogWriterLocked() {
        runCatching { logWriter?.flush() }
        runCatching { logWriter?.close() }
        logWriter = null
    }

    private fun ensureGateways(
        configDir: File,
        workingDir: File,
        refreshKeys: Boolean = false,
    ): Boolean {
        configDir.mkdirs()
        val gatewaysFile = File(configDir, "gateways.toml")
        appendInfoLog(
            "gateway write target: dir=${configDir.absolutePath} " +
                "exists=${configDir.exists()} isDirectory=${configDir.isDirectory} " +
                "canWrite=${configDir.canWrite()}",
        )
        val savedIndex = if (gatewaysFile.isFile && gatewaysFile.length() > 0L) {
            gatewaysFile.readText()
        } else {
            ""
        }
        val savedValid = savedIndex.isNotBlank() && GATEWAY_KEY.containsMatchIn(savedIndex)
        appendInfoLog("fetching $GATEWAYS_INDEX")
        val fetchedIndex = runCatching { httpGet(GATEWAYS_INDEX, 5_000) }
            .onFailure { appendInfoLog("gateway index download failed: ${it.message}") }
            .getOrDefault("")
        val fetchedValid = fetchedIndex.isNotBlank() && GATEWAY_KEY.containsMatchIn(fetchedIndex)
        if (!fetchedValid && !savedValid) {
            throw IllegalStateException("gateway index is unavailable and no saved copy exists")
        }
        if (fetchedValid) {
            val freshReady = runCatching {
                stageGatewayIndexAndKeys(
                    configDir = configDir,
                    workingDir = workingDir,
                    gatewaysFile = gatewaysFile,
                    rawIndex = fetchedIndex,
                    refreshKeys = refreshKeys,
                )
            }.onFailure { error ->
                appendInfoLog("fresh gateway index staging failed: ${error.message}")
            }.getOrDefault(false)
            if (freshReady) return true
            if (!savedValid) return false
            appendInfoLog("falling back to saved gateways.toml")
        }
        return stageGatewayIndexAndKeys(
            configDir = configDir,
            workingDir = workingDir,
            gatewaysFile = gatewaysFile,
            rawIndex = savedIndex,
            refreshKeys = false,
        )
    }

    private fun stageGatewayIndexAndKeys(
        configDir: File,
        workingDir: File,
        gatewaysFile: File,
        rawIndex: String,
        refreshKeys: Boolean,
    ): Boolean {
        val index = resolveGatewayHosts(rawIndex)
        val keyPaths = extractGatewayKeyPaths(index)
        require(keyPaths.isNotEmpty()) { "no gateway keys in the index" }
        val roots = listOf(configDir, workingDir).distinctBy { it.canonicalPath }
        var downloaded = 0
        var copied = 0
        for (path in keyPaths) {
            val present = roots.map { File(it, path) }
            val allPresent = present.all { it.isFile && it.length() > 0L }
            if (allPresent && !refreshKeys) {
                continue
            }
            val local = present.firstOrNull { it.isFile && it.length() > 0L }
            val pem = if (refreshKeys) {
                runCatching {
                    val fresh = httpGet("https://freenet.org/$path", 5_000)
                    require(fresh.isNotBlank()) { "empty key $path" }
                    downloaded += 1
                    fresh
                }.getOrElse { error ->
                    appendInfoLog("gateway key refresh failed for $path: ${error.message}")
                    local?.readText() ?: throw error
                }
            } else if (local != null) {
                local.readText()
            } else {
                val fresh = httpGet("https://freenet.org/$path", 5_000)
                downloaded += 1
                fresh
            }
            require(pem.isNotBlank()) { "empty key $path" }
            for (root in roots) {
                val target = File(root, path).canonicalFile
                val prefix = root.canonicalPath + File.separator
                require(target.path.startsWith(prefix)) { "unsafe key path $path" }
                target.parentFile?.mkdirs()
                target.writeText(pem)
            }
            if (local != null && !refreshKeys) {
                copied += 1
                appendInfoLog("gateway key $path copied to both roots")
            } else {
                appendInfoLog("gateway key $path (${pem.length} bytes)")
            }
        }
        val keysReady = keyPaths.all { path ->
            roots.all { root ->
                val target = File(root, path)
                target.isFile && target.length() > 0L
            }
        }
        if (!keysReady) return false
        val current = if (gatewaysFile.isFile) gatewaysFile.readText() else ""
        if (index != current) {
            writeGatewayFile(configDir, gatewaysFile, index)
        }
        appendInfoLog(
            "gateway files ready: ${keyPaths.size} keys, $downloaded downloaded, $copied copied",
        )
        return true
    }

    internal fun hasReadySavedGateways(configDir: File, workingDir: File): Boolean = runCatching {
        val gatewaysFile = File(configDir, "gateways.toml")
        if (!gatewaysFile.isFile || gatewaysFile.length() <= 0L) return@runCatching false
        val savedIndex = gatewaysFile.readText()
        if (!GATEWAY_KEY.containsMatchIn(savedIndex)) return@runCatching false
        val keyPaths = extractGatewayKeyPaths(savedIndex)
        if (keyPaths.isEmpty()) return@runCatching false
        val roots = listOf(configDir, workingDir).distinctBy { it.canonicalPath }
        for (path in keyPaths) {
            val local = roots.map { File(it, path) }
                .firstOrNull { it.isFile && it.length() > 0L }
                ?: return@runCatching false
            val pem = local.readText()
            if (pem.isBlank()) return@runCatching false
            for (root in roots) {
                val target = File(root, path).canonicalFile
                val prefix = root.canonicalPath + File.separator
                if (!target.path.startsWith(prefix)) return@runCatching false
                if (!target.isFile || target.length() <= 0L) {
                    target.parentFile?.mkdirs()
                    target.writeText(pem)
                }
            }
        }
        true
    }.getOrDefault(false)

    private fun extractGatewayKeyPaths(index: String): List<String> =
        Regex("""public[_-]key\s*=\s*"([^"]+)"""")
            .findAll(index)
            .map { it.groupValues[1] }
            .toList()

    private fun completeConfig(
        configDir: File,
        dataDir: File,
        logDir: File,
        contractsDir: File,
        delegatesDir: File,
        secretsDir: File,
        dbDir: File,
        eventLogDir: File,
        wasmtimeDir: File,
        websocketPort: Int,
        networkPort: Int?,
        minConnections: Int,
        maxConnections: Int,
        uploadCapBytesPerSec: Long?,
        telemetryEndpoint: String? = null,
    ): String = buildString {
        appendLine("mode = \"network\"")
        appendLine("network-address = \"0.0.0.0\"")
        if (networkPort != null) {
            appendLine("network-port = $networkPort")
        }
        appendLine("min-number-of-connections = $minConnections")
        appendLine("max-number-of-connections = $maxConnections")
        if (uploadCapBytesPerSec != null && uploadCapBytesPerSec > 0L) {
            appendLine("${ConfigToml.BANDWIDTH_LIMIT_KEY} = ${BandwidthLimits.coerce(uploadCapBytesPerSec)}")
        }
        appendLine("skip_load_from_network = true")
        appendLine("ws-api-address = \"127.0.0.1\"")
        appendLine("ws-api-port = $websocketPort")
        appendLine("${ConfigToml.LOG_LEVEL_KEY} = \"${ConfigToml.MOBILE_DEFAULT_LOG_LEVEL}\"")
        appendLine("is_gateway = false")
        appendLine("enable-event-log = false")
        if (!telemetryEndpoint.isNullOrBlank()) {
            appendLine("telemetry-endpoint = \"$telemetryEndpoint\"")
        }
        appendLine("${ConfigToml.MAX_BLOCKING_THREADS_KEY} = ${ConfigToml.MOBILE_DEFAULT_BLOCKING_THREADS}")
        appendLine("${ConfigToml.MAX_HOSTING_DISK_KEY} = ${ConfigToml.MOBILE_DEFAULT_MAX_HOSTING_DISK_BYTES}")
        appendLine("${ConfigToml.MODULE_CACHE_BUDGET_KEY} = ${ConfigToml.MOBILE_DEFAULT_MODULE_CACHE_BUDGET_BYTES}")
        appendLine("config_dir = \"${configDir.absolutePath}\"")
        appendLine("data_dir = \"${dataDir.absolutePath}\"")
        appendLine("log_dir = \"${logDir.absolutePath}\"")
        appendLine("contracts_dir = \"${contractsDir.absolutePath}\"")
        appendLine("delegates_dir = \"${delegatesDir.absolutePath}\"")
        appendLine("secrets_dir = \"${secretsDir.absolutePath}\"")
        appendLine("db_dir = \"${dbDir.absolutePath}\"")
        appendLine("event_log = \"${eventLogDir.absolutePath}\"")
        appendLine("wasmtime_cache_dir = \"${wasmtimeDir.absolutePath}\"")
    }

    fun isWebsocketPortBusy(port: Int = synchronized(lock) { websocketPort }): Boolean =
        portIsListening(port)

    fun currentPid(): Int? {
        val (current, currentPidFile) = synchronized(lock) { process to pidFile }
        if (current == null || !current.isAlive) return null
        val pid = readPidFromFile(currentPidFile) ?: extractProcessPid(current)
        return pid?.takeIf { it > 0 && it != android.os.Process.myPid() }
    }

    fun killOrphan(context: Context) {
        synchronized(processLock) {
            val file = File(context.filesDir, "freenet/prebuilt/node.pid")
            killOrphanLocked(file)
            val wsPort = synchronized(lock) { websocketPort }
            if (portIsListening(wsPort)) {
                ensureWebsocketPortFreeLocked(wsPort)
            } else {
                killOrphanFreenetProcessesInProc()
            }
        }
    }

    private fun killOrphanLocked(pidFile: File) {
        if (!pidFile.isFile) return
        val pid = readPidFromFile(pidFile)
        if (pid == null || pid <= 0 || pid == android.os.Process.myPid()) {
            pidFile.delete()
            return
        }
        if (!isPidAlive(pid)) {
            pidFile.delete()
            return
        }
        val cmdline = readProcCmdline(pid)
        if (!isFreenetProcessCmdline(cmdline)) {
            appendInfoLog("ignoring stale pid=$pid (not freenet: ${cmdline.take(80)})")
            pidFile.delete()
            return
        }
        appendInfoLog("terminating orphan node pid=$pid")
        val exited = terminatePid(pid, graceMs = 2_000L, forceWaitMs = FORCE_KILL_WAIT_MS)
        if (exited) {
            pidFile.delete()
        } else {
            appendInfoLog("orphan node pid=$pid did not exit after SIGKILL")
        }
    }

    private fun ensureWebsocketPortFreeLocked(port: Int): Boolean {
        if (!portIsListening(port)) return true
        if (waitForPortRelease(port, 1_500L)) return true
        val killed = killOrphanFreenetProcessesInProc()
        if (killed > 0) {
            appendInfoLog("terminated $killed orphaned libfreenet.so process(es) holding port $port")
            return waitForPortRelease(port, PORT_RELEASE_WAIT_MS)
        }
        return !portIsListening(port)
    }

    private fun killOrphanFreenetProcessesInProc(): Int {
        val procRoot = File("/proc")
        val entries = procRoot.listFiles() ?: return 0
        val myPid = android.os.Process.myPid()
        val myUid = android.os.Process.myUid()
        val activeProcessPid = synchronized(lock) {
            process?.takeIf { it.isAlive }?.let(::extractProcessPid)
        }
        var killed = 0
        for (entry in entries) {
            val pid = entry.name.toIntOrNull() ?: continue
            if (pid <= 0 || pid == myPid || pid == activeProcessPid) continue
            if (!isOwnedFreenetPid(pid, myUid)) continue
            appendInfoLog("found surviving libfreenet.so process pid=$pid; terminating")
            if (terminatePid(pid, graceMs = 2_000L, forceWaitMs = FORCE_KILL_WAIT_MS)) {
                killed += 1
            }
        }
        return killed
    }

    private fun terminatePid(pid: Int, graceMs: Long, forceWaitMs: Long): Boolean {
        runCatching { android.os.Process.sendSignal(pid, SIGNAL_TERM) }
        if (waitForPidExit(pid, graceMs)) return true
        if (isOwnedFreenetPid(pid)) {
            runCatching { android.os.Process.sendSignal(pid, SIGNAL_KILL) }
        }
        return waitForPidExit(pid, forceWaitMs)
    }

    private fun waitForProcessExit(proc: Process, timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (proc.isAlive) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0L) return !proc.isAlive
            val exited = runCatching {
                proc.waitFor(remaining.coerceAtMost(250L), TimeUnit.MILLISECONDS)
            }.getOrDefault(!proc.isAlive)
            if (exited || !proc.isAlive) return true
        }
        return true
    }

    private fun waitForPidExit(pid: Int, timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (isPidAlive(pid)) {
            if (SystemClock.elapsedRealtime() >= deadline) return false
            runCatching { Thread.sleep(PORT_POLL_INTERVAL_MS) }
        }
        return true
    }

    private fun waitForPortRelease(port: Int, timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (portIsListening(port)) {
            if (SystemClock.elapsedRealtime() >= deadline) return false
            runCatching { Thread.sleep(PORT_POLL_INTERVAL_MS) }
        }
        return true
    }

    private fun readPidFromFile(file: File?): Int? {
        if (file == null || !file.isFile) return null
        return runCatching { parsePidText(file.readText()) }.getOrNull()
    }

    private fun hasAlivePidInFile(file: File): Boolean {
        val pid = readPidFromFile(file) ?: return false
        return pid != android.os.Process.myPid() && isOwnedFreenetPid(pid)
    }

    private fun extractProcessPid(proc: Process): Int? = runCatching {
        val field = proc.javaClass.getDeclaredField("pid")
        field.isAccessible = true
        (field.get(proc) as? Number)?.toInt()?.takeIf { it > 0 }
    }.getOrNull()

    private fun readProcCmdline(pid: Int): String = runCatching {
        File("/proc/$pid/cmdline").readBytes().toString(Charsets.UTF_8).replace('\u0000', ' ')
    }.getOrDefault("")

    private fun readProcStatus(pid: Int): String? = runCatching {
        File("/proc/$pid/status").readText()
    }.getOrNull()

    private fun isPidAlive(pid: Int): Boolean {
        val entry = File("/proc/$pid")
        if (!entry.exists()) return false
        val state = readProcStatus(pid)?.let(::parseProcState)
        return state != 'Z' && state != 'X'
    }

    private fun isOwnedFreenetPid(
        pid: Int,
        myUid: Int = android.os.Process.myUid(),
    ): Boolean {
        if (!isPidAlive(pid)) return false
        if (!isFreenetProcessCmdline(readProcCmdline(pid))) return false
        val uid = readProcStatus(pid)?.let(::parseUidFromProcStatus)
        return uid == null || uid == myUid
    }

    internal fun parsePidText(text: String?): Int? =
        text?.trim()?.toIntOrNull()?.takeIf { it > 0 }

    internal fun parseUidFromProcStatus(statusText: String): Int? =
        Regex("""(?m)^Uid:\s*(\d+)""").find(statusText)?.groupValues?.get(1)?.toIntOrNull()

    internal fun parseProcState(statusText: String): Char? =
        Regex("""(?m)^State:\s*([A-Za-z])""").find(statusText)?.groupValues?.get(1)?.firstOrNull()

    internal fun isFreenetProcessCmdline(cmdline: String): Boolean =
        cmdline.contains("libfreenet.so")

    private fun writeGatewayFile(configDir: File, gatewaysFile: File, index: String) {
        runCatching {
            gatewaysFile.writeText(index)
        }.onFailure { first ->
            appendInfoLog(
                "gateways.toml write failed: ${first.message}; retrying after mkdirs",
            )
            configDir.mkdirs()
            gatewaysFile.parentFile?.mkdirs()
            gatewaysFile.writeText(index)
        }
        appendInfoLog("gateways.toml written (${index.length} bytes)")
    }

    internal fun formatResolvedHostPort(ip: String, port: String): String =
        if (ip.contains(':')) "[$ip]:$port" else "$ip:$port"

    private fun resolveTelemetryEndpoint(): String? {
        val ip = runCatching {
            val addresses = InetAddress.getAllByName(TELEMETRY_HOST)
            val preferred = addresses.firstOrNull { it is Inet4Address } ?: addresses.firstOrNull()
            preferred?.hostAddress
        }.getOrNull() ?: return null
        val endpoint = "http://${formatResolvedHostPort(ip, TELEMETRY_PORT)}"
        appendInfoLog("resolved $TELEMETRY_HOST -> $endpoint")
        return endpoint
    }

    private fun applyTelemetryConfig(
        configFile: File,
        resolvedEndpoint: String?,
        previousResolvedEndpoint: String?,
    ) {
        if (!configFile.isFile) return
        val current = configFile.readText()
        val updated = ConfigToml.applyTelemetryEndpoint(
            current,
            resolvedEndpoint = resolvedEndpoint,
            previousResolvedEndpoint = previousResolvedEndpoint,
        )
        if (updated != current) {
            configFile.writeText(updated)
            val enabled = ConfigToml.parseBoolean(updated, ConfigToml.TELEMETRY_ENABLED_KEY)
            val endpoint = ConfigToml.parseString(updated, ConfigToml.TELEMETRY_ENDPOINT_KEY)
            appendInfoLog("telemetry config synced enabled=$enabled endpoint=${endpoint ?: "default"}")
        }
    }

    private fun resolveGatewayHosts(toml: String): String =
        Regex("""hostname\s*=\s*"([^":]+):(\d+)"""").replace(toml) { match ->
            val host = match.groupValues[1]
            val port = match.groupValues[2]
            val ip = runCatching {
                val addresses = InetAddress.getAllByName(host)
                val preferred = addresses.firstOrNull { it is Inet4Address } ?: addresses.firstOrNull()
                preferred?.hostAddress
            }.getOrNull()
            if (ip != null && ip != host) {
                val formatted = formatResolvedHostPort(ip, port)
                appendInfoLog("resolved $host -> $formatted")
                "hostname = \"$formatted\""
            } else {
                match.value
            }
        }

    private fun applyNetworkPortMode(configFile: File, mode: UdpPortMode, port: Int) {
        if (!configFile.isFile) return
        val current = configFile.readText()
        val updated = ConfigToml.applyNetworkPort(current, mode, port)
        if (updated != current) {
            configFile.writeText(updated)
            appendInfoLog("network port mode ${mode.name.lowercase()} applied to config.toml")
        }
    }

    /**
     * Ensures network-mode essentials and UI-owned connection limits stay valid
     * (including healing configs left over from earlier builds that had local mode).
     */
    private fun ensureNetworkConfigFields(
        configFile: File,
        secretsDir: File,
        min: Int,
        max: Int,
        uploadCapBytesPerSec: Long?,
    ) {
        var text = configFile.readText()
        text = ConfigToml.upsertInt(text, ConfigToml.MIN_KEY, min)
        text = ConfigToml.upsertInt(text, ConfigToml.MAX_KEY, max)
        text = ConfigToml.applyBandwidthLimit(text, uploadCapBytesPerSec)
        text = Regex("""(?m)^[ \t]*mode[ \t]*=[ \t]*"local"[ \t]*$""")
            .replace(text, "mode = \"network\"")
        text = Regex("""(?m)^[ \t]*network-address[ \t]*=[ \t]*"127\.0\.0\.1"[ \t]*$""")
            .replace(text, "network-address = \"0.0.0.0\"")
        text = Regex("""(?m)^[ \t]*secrets_dir[ \t]*=[ \t]*"[^"]*secrets_local"[ \t]*$""")
            .replace(text, "secrets_dir = \"${secretsDir.absolutePath}\"")
        configFile.writeText(text)
    }

    private val ansiPattern = Regex("\u001B\\[[0-9;?]*[ -/]*[@-~]")

    internal fun stripAnsi(value: String): String =
        if (value.indexOf('\u001B') < 0) value else value.replace(ansiPattern, "")

    private fun httpGet(url: String, timeoutMs: Int): String {
        val connection = (java.net.URL(url).openConnection()
            as java.net.HttpURLConnection).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "freenet-android-node")
        }
        try {
            require(connection.responseCode in 200..299) {
                "HTTP ${connection.responseCode} from $url"
            }
            return connection.inputStream.bufferedReader().use { reader ->
                readBoundedText(reader, MAX_HTTP_CHARS)
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun readerThread(started: Process) {
        Thread({
            runCatching {
                started.inputStream.bufferedReader().useLines { lines ->
                    var written = 0
                    lines.forEach { rawLine ->
                        val line = stripAnsi(rawLine)
                        if (!isRateLimitLogLine(line)) {
                            synchronized(lock) {
                                recentLines.addLast(line)
                                if (recentLines.size > RECENT_LINES) {
                                    recentLines.removeFirst()
                                }
                            }
                        }
                        written += 1
                        writeLogLine(line, flush = written % 20 == 0)
                        if (written % 500 == 0) {
                            Log.i(TAG, line)
                        }
                    }
                }
            }
            synchronized(logLock) { flushLogWriterLocked() }
        }, "freenet-process-log").apply {
            isDaemon = true
            start()
        }
    }

    private fun exitThread(started: Process) {
        Thread({
            val code = runCatching { started.waitFor() }.getOrDefault(-1)
            synchronized(lock) {
                if (process !== started) {
                    return@Thread
                }
                if (stopRequested) {
                    lastExitCode = null
                    lastDetail = "Prebuilt Freenet process stopped"
                } else {
                    lastExitCode = code
                    val tail = recentLines.takeLast(3).joinToString(" | ")
                    lastDetail = buildString {
                        append("Prebuilt Freenet process exited with code ")
                        append(code)
                        if (tail.isNotBlank()) {
                            append(": ")
                            append(tail.take(600))
                        }
                    }
                }
            }
            Log.i(TAG, "process exited with code $code")
        }, "freenet-process-wait").apply {
            isDaemon = true
            start()
        }
    }

    private fun successEnvelope(
        state: String,
        detail: String,
        cycles: Long = 0L,
        port: Int? = null,
    ): String {
        val data = JSONObject()
            .put("state", state)
            .put("detail", detail)
            .put("completedStartCycles", cycles)
            .put("mode", NodeMode.Network.name)
            .put("peerCount", 0)
            .put("connectionAttempts", 0)
            .put("successfulConnections", 0)
            .put("bytesSent", 0)
            .put("bytesReceived", 0)
            .put("currentNetworkType", "Unavailable")
            .put("connectivityAvailable", true)
            .put("networkMetered", false)
            .put("vpnActive", false)
        if (port != null) {
            data.put("udpPort", port)
        }
        return JSONObject().put("ok", true).put("data", data).toString()
    }

    private fun portIsListening(port: Int): Boolean = runCatching {
        java.net.Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 300)
        }
        true
    }.getOrDefault(false)

    private fun errorEnvelope(
        message: String,
        code: String = "PROCESS_NOT_RUNNING",
    ): String =
        JSONObject()
            .put("ok", false)
            .put("data", JSONObject.NULL)
            .put(
                "error",
                JSONObject()
                    .put("code", code)
                    .put("message", message),
            )
            .toString()

    private data class Snapshot(
        val alive: Boolean,
        val exitCode: Int?,
        val startedAt: Long,
        val udpPort: Int?,
        val completedStartCycles: Long,
        val detail: String,
    )
}
