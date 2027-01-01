package org.freenet.androidnode

import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.util.Locale

/**
 * Lightweight `/proc/<pid>/stat` + `/proc/<pid>/status` sampler for recording
 * periodic node & app CPU/RSS telemetry lines in [ServiceEventLog].
 */
internal class ProcessCpuMonitor(
    private val clockTicksPerSecond: Long = readClockTicksPerSecond(),
) {
    private data class Sample(
        val pid: Int,
        val cpuTicks: Long,
        val elapsedMs: Long,
    )

    private var lastNodeSample: Sample? = null
    private var lastAppSample: Sample? = null

    fun reset() {
        lastNodeSample = null
        lastAppSample = null
    }

    /**
     * Captures the current counters and returns a formatted telemetry line once
     * a previous baseline exists (returns `null` on the very first baseline read).
     */
    fun sampleAndFormat(
        nodePid: Int?,
        peers: Int,
        screenInteractive: Boolean,
        isCharging: Boolean,
        effectiveUploadCapBytesPerSec: Long?,
        nowElapsedMs: Long = SystemClock.elapsedRealtime(),
    ): String? {
        val appPid = runCatching { Process.myPid() }.getOrDefault(-1)
        val nodeTicks = nodePid?.let { readProcCpuTicks(it) }
        val appTicks = if (appPid > 0) readProcCpuTicks(appPid) else null
        val nodeRssKb = nodePid?.let { readProcVmRssKb(it) }
        val appRssKb = if (appPid > 0) readProcVmRssKb(appPid) else null

        val prevNode = lastNodeSample
        val prevApp = lastAppSample

        val nodeCpuPct = if (
            nodePid != null &&
            nodeTicks != null &&
            prevNode != null &&
            prevNode.pid == nodePid &&
            nowElapsedMs > prevNode.elapsedMs
        ) {
            computeCpuPercent(
                deltaTicks = nodeTicks - prevNode.cpuTicks,
                deltaWallMs = nowElapsedMs - prevNode.elapsedMs,
                ticksPerSecond = clockTicksPerSecond,
            )
        } else {
            null
        }

        val appCpuPct = if (
            appPid > 0 &&
            appTicks != null &&
            prevApp != null &&
            prevApp.pid == appPid &&
            nowElapsedMs > prevApp.elapsedMs
        ) {
            computeCpuPercent(
                deltaTicks = appTicks - prevApp.cpuTicks,
                deltaWallMs = nowElapsedMs - prevApp.elapsedMs,
                ticksPerSecond = clockTicksPerSecond,
            )
        } else {
            null
        }

        lastNodeSample = if (nodePid != null && nodeTicks != null) {
            Sample(nodePid, nodeTicks, nowElapsedMs)
        } else {
            null
        }
        lastAppSample = if (appPid > 0 && appTicks != null) {
            Sample(appPid, appTicks, nowElapsedMs)
        } else {
            null
        }

        if (nodeCpuPct == null && appCpuPct == null) {
            return null
        }

        return formatTelemetryLine(
            nodePid = nodePid,
            nodeCpuPercent = nodeCpuPct,
            nodeRssKb = nodeRssKb,
            appCpuPercent = appCpuPct,
            appRssKb = appRssKb,
            peers = peers,
            screenInteractive = screenInteractive,
            isCharging = isCharging,
            effectiveUploadCapBytesPerSec = effectiveUploadCapBytesPerSec,
        )
    }

    companion object {
        private const val DEFAULT_CLK_TCK = 100L
        private val VM_RSS_REGEX = Regex("""(?m)^VmRSS:\s*(\d+)\s*kB""")

        private fun readClockTicksPerSecond(): Long = runCatching {
            Os.sysconf(OsConstants._SC_CLK_TCK).takeIf { it > 0L } ?: DEFAULT_CLK_TCK
        }.getOrDefault(DEFAULT_CLK_TCK)

        private fun readProcCpuTicks(pid: Int): Long? = runCatching {
            val file = File("/proc/$pid/stat")
            if (!file.isFile) return null
            parseProcStatTicks(file.readText())
        }.getOrNull()

        private fun readProcVmRssKb(pid: Int): Long? = runCatching {
            val file = File("/proc/$pid/status")
            if (!file.isFile) return null
            parseVmRssKb(file.readText())
        }.getOrNull()

        /**
         * Parses `utime + stime` ticks from a Linux `/proc/<pid>/stat` line.
         * Uses the last `')'` to safely skip process names containing spaces
         * or parentheses.
         */
        internal fun parseProcStatTicks(statLine: String): Long? {
            val closeParen = statLine.lastIndexOf(')')
            if (closeParen < 0 || closeParen + 2 >= statLine.length) return null
            val fields = statLine.substring(closeParen + 2).trim().split(Regex("\\s+"))
            // After "(comm) ", field 0 is state (stat #3), so utime (#14) is index 11
            // and stime (#15) is index 12.
            if (fields.size <= 12) return null
            val utime = fields[11].toLongOrNull() ?: return null
            val stime = fields[12].toLongOrNull() ?: return null
            return (utime + stime).coerceAtLeast(0L)
        }

        internal fun parseVmRssKb(statusText: String): Long? =
            VM_RSS_REGEX.find(statusText)?.groupValues?.get(1)?.toLongOrNull()

        /**
         * Computes single-core normalized CPU percentage over a wall interval
         * (e.g. `100.0` = 1 full core saturated).
         */
        internal fun computeCpuPercent(
            deltaTicks: Long,
            deltaWallMs: Long,
            ticksPerSecond: Long = DEFAULT_CLK_TCK,
        ): Double {
            if (deltaTicks <= 0L || deltaWallMs <= 0L || ticksPerSecond <= 0L) return 0.0
            val cpuSeconds = deltaTicks.toDouble() / ticksPerSecond.toDouble()
            val wallSeconds = deltaWallMs.toDouble() / 1_000.0
            return ((cpuSeconds / wallSeconds) * 100.0).coerceAtLeast(0.0)
        }

        internal fun formatTelemetryLine(
            nodePid: Int?,
            nodeCpuPercent: Double?,
            nodeRssKb: Long?,
            appCpuPercent: Double?,
            appRssKb: Long?,
            peers: Int,
            screenInteractive: Boolean,
            isCharging: Boolean,
            effectiveUploadCapBytesPerSec: Long?,
        ): String {
            val nodeCpu = nodeCpuPercent?.let { String.format(Locale.US, "%.1f%%", it) } ?: "n/a"
            val nodeRss = nodeRssKb?.let { "${it / 1024}MB" } ?: "n/a"
            val appCpu = appCpuPercent?.let { String.format(Locale.US, "%.1f%%", it) } ?: "n/a"
            val appRss = appRssKb?.let { "${it / 1024}MB" } ?: "n/a"
            val cap = effectiveUploadCapBytesPerSec?.let { BandwidthLimits.formatSpeed(it) } ?: "unlimited"
            val screen = if (screenInteractive) "on" else "off"
            return "cpu node=$nodeCpu (pid=${nodePid ?: "none"} rss=$nodeRss) " +
                "app=$appCpu (rss=$appRss) peers=$peers screen=$screen " +
                "charging=$isCharging cap=$cap"
        }
    }
}
