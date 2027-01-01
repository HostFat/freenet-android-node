package org.freenet.androidnode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DeviceHealthAndUsageTest {
    @Test
    fun lowBatteryUsesHysteresisAndIgnoresChargingOrOff() {
        assertFalse(
            BatteryLimits.isLowBattery(
                batteryPercent = 10,
                isCharging = true,
                minPercent = 20,
                currentlyPausedForBattery = false,
            ),
        )
        assertFalse(
            BatteryLimits.isLowBattery(
                batteryPercent = 5,
                isCharging = false,
                minPercent = 0,
                currentlyPausedForBattery = false,
            ),
        )
        assertFalse(
            BatteryLimits.isLowBattery(
                batteryPercent = 20,
                isCharging = false,
                minPercent = 20,
                currentlyPausedForBattery = false,
            ),
        )
        assertTrue(
            BatteryLimits.isLowBattery(
                batteryPercent = 19,
                isCharging = false,
                minPercent = 20,
                currentlyPausedForBattery = false,
            ),
        )
        // Stays paused until battery recovers by +5% hysteresis (25%)
        assertTrue(
            BatteryLimits.isLowBattery(
                batteryPercent = 24,
                isCharging = false,
                minPercent = 20,
                currentlyPausedForBattery = true,
            ),
        )
        assertFalse(
            BatteryLimits.isLowBattery(
                batteryPercent = 25,
                isCharging = false,
                minPercent = 20,
                currentlyPausedForBattery = true,
            ),
        )
    }

    @Test
    fun thermalPauseUsesSevereThresholdAndModerateRecoveryHysteresis() {
        assertFalse(
            BatteryLimits.isThermalPaused(
                thermalStatus = BatteryLimits.ThermalModerate,
                pauseOnHot = true,
                currentlyPausedForThermal = false,
            ),
        )
        assertTrue(
            BatteryLimits.isThermalPaused(
                thermalStatus = BatteryLimits.ThermalSevere,
                pauseOnHot = true,
                currentlyPausedForThermal = false,
            ),
        )
        assertTrue(
            BatteryLimits.isThermalPaused(
                thermalStatus = BatteryLimits.ThermalSevere,
                pauseOnHot = true,
                currentlyPausedForThermal = true,
            ),
        )
        assertFalse(
            BatteryLimits.isThermalPaused(
                thermalStatus = BatteryLimits.ThermalModerate,
                pauseOnHot = true,
                currentlyPausedForThermal = true,
            ),
        )
        assertFalse(
            BatteryLimits.isThermalPaused(
                thermalStatus = 5,
                pauseOnHot = false,
                currentlyPausedForThermal = true,
            ),
        )
    }

    @Test
    fun dataUsageAccumulatesWifiAndOffWifiAndRollsOverPeriods() {
        var state = DataUsageState()
        state = state.recordDelta(1_000L, onWifi = true, currentDayKey = "2026-12-01", currentMonthKey = "2026-12")
        state = state.recordDelta(500L, onWifi = false, currentDayKey = "2026-12-01", currentMonthKey = "2026-12")
        assertEquals(1_000L, state.todayWifiBytes)
        assertEquals(500L, state.todayOffWifiBytes)
        assertEquals(1_000L, state.monthWifiBytes)
        assertEquals(500L, state.monthOffWifiBytes)

        // Next day in same month resets today, keeps month
        state = state.recordDelta(250L, onWifi = false, currentDayKey = "2026-12-02", currentMonthKey = "2026-12")
        assertEquals(0L, state.todayWifiBytes)
        assertEquals(250L, state.todayOffWifiBytes)
        assertEquals(1_000L, state.monthWifiBytes)
        assertEquals(750L, state.monthOffWifiBytes)

        // Next month resets both
        state = state.recordDelta(0L, onWifi = true, currentDayKey = "2027-01-01", currentMonthKey = "2027-01")
        assertEquals(0L, state.todayWifiBytes)
        assertEquals(0L, state.todayOffWifiBytes)
        assertEquals(0L, state.monthWifiBytes)
        assertEquals(0L, state.monthOffWifiBytes)
    }

    @Test
    fun quickSettingsTileReflectsNodeStatusAndPeerCount() {
        val stopped = NodeUiState(serviceActive = false, state = NodePhase.Stopped)
        assertFalse(FreenetQuickSettingsTileService.isTileActive(stopped))
        assertEquals("Stopped", FreenetQuickSettingsTileService.tileSubtitle(stopped))

        val connected = NodeUiState(
            serviceActive = true,
            state = NodePhase.RunningNetwork,
            peers = 6,
        )
        assertTrue(FreenetQuickSettingsTileService.isTileActive(connected))
        assertEquals("Connected · 6 peers", FreenetQuickSettingsTileService.tileSubtitle(connected))

        val waiting = NodeUiState(serviceActive = true, state = NodePhase.Waiting)
        assertTrue(FreenetQuickSettingsTileService.isTileActive(waiting))
        assertEquals("Waiting", FreenetQuickSettingsTileService.tileSubtitle(waiting))
    }

    @Test
    fun extractsFreenetLinksFromSharedPlainTextAndLocalContractUrls() {
        val riverId = "raAqMhMG7KUpXBU2SxgCQ3Vh4PYjttxdSWd9ftV7RLv"
        val expected = "http://127.0.0.1:7509/v1/contract/web/$riverId/"
        assertEquals(
            expected,
            FreenetOpenLink.extractFromText("Join River here: https://freenet.org/open#$riverId/!"),
        )
        assertEquals(
            expected,
            FreenetOpenLink.extractFromText("Try freenet:$riverId, it works"),
        )
        assertEquals(
            expected,
            FreenetOpenLink.extractFromText("http://127.0.0.1:7509/v1/contract/web/$riverId"),
        )
        assertNull(FreenetOpenLink.extractFromText("Hello world https://example.com"))
    }

    @Test
    fun measuresDirectoryBytesRecursively() {
        val tmp = Files.createTempDirectory("freenet-storage-test").toFile()
        try {
            val nested = File(tmp, "a/b").apply { mkdirs() }
            File(tmp, "one.bin").writeBytes(ByteArray(120))
            File(nested, "two.bin").writeBytes(ByteArray(380))
            assertEquals(500L, NodeStorageStats.directoryBytes(tmp))
            assertEquals(0L, NodeStorageStats.directoryBytes(File(tmp, "missing")))
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun manualStopPolicyNoticeAppearsOnlyWhenAutomaticPolicyIsSuspendedAndStopped() {
        val stopped = NodeUiState(serviceActive = false, state = NodePhase.Stopped)
        val running = NodeUiState(serviceActive = true, state = NodePhase.RunningNetwork)

        assertEquals(
            "Stopped manually. Always is paused until you tap Start.",
            manualStopPolicyNotice(
                stopped,
                NodePolicyState(power = NodePowerPolicy.Always, suspendedByUser = true),
            ),
        )
        assertEquals(
            "Stopped manually. Charging is paused until you tap Start.",
            manualStopPolicyNotice(
                stopped,
                NodePolicyState(power = NodePowerPolicy.Charging, suspendedByUser = true),
            ),
        )
        assertEquals(
            "Stopped manually. Schedule is paused until you tap Start.",
            manualStopPolicyNotice(
                stopped,
                NodePolicyState(power = NodePowerPolicy.Schedule, suspendedByUser = true),
            ),
        )
        assertNull(
            manualStopPolicyNotice(
                stopped,
                NodePolicyState(power = NodePowerPolicy.Manual, suspendedByUser = true),
            ),
        )
        assertNull(
            manualStopPolicyNotice(
                stopped,
                NodePolicyState(power = NodePowerPolicy.Always, suspendedByUser = false),
            ),
        )
        assertNull(
            manualStopPolicyNotice(
                running,
                NodePolicyState(power = NodePowerPolicy.Always, suspendedByUser = true),
            ),
        )
    }

    @Test
    fun savedGatewaysFallbackVerifiesKeysAndSyncsAcrossRoots() {
        val tmp = Files.createTempDirectory("freenet-gateways-test").toFile()
        try {
            val configDir = File(tmp, "config").apply { mkdirs() }
            val workingDir = File(tmp, "work").apply { mkdirs() }
            assertFalse(PrebuiltNodeProcess.hasReadySavedGateways(configDir, workingDir))

            val index = """
                [[gateways]]
                hostname = "1.2.3.4:31337"
                public_key = "keys/gw1.pub"
            """.trimIndent()
            File(configDir, "gateways.toml").writeText(index)
            // Missing key file -> not ready
            assertFalse(PrebuiltNodeProcess.hasReadySavedGateways(configDir, workingDir))

            // Present in configDir only -> synced to workingDir and ready
            val keyFile = File(configDir, "keys/gw1.pub").apply {
                parentFile?.mkdirs()
                writeText("-----BEGIN PUBLIC KEY-----\nTEST\n-----END PUBLIC KEY-----\n")
            }
            assertTrue(PrebuiltNodeProcess.hasReadySavedGateways(configDir, workingDir))
            assertTrue(File(workingDir, "keys/gw1.pub").isFile)
            assertEquals(keyFile.readText(), File(workingDir, "keys/gw1.pub").readText())
        } finally {
            tmp.deleteRecursively()
        }
    }

    @Test
    fun screenPowerLimitsThrottleOnlyOnBatteryAndRespectLowerExistingCap() {
        assertEquals(
            64_000L,
            ScreenPowerLimits.effectiveUploadCap(
                baseCapBytesPerSec = 1_000_000L,
                screenOffThrottleActive = true,
                isCharging = false,
                saverEnabled = true,
            ),
        )
        assertEquals(
            64_000L,
            ScreenPowerLimits.effectiveUploadCap(
                baseCapBytesPerSec = null,
                screenOffThrottleActive = true,
                isCharging = false,
                saverEnabled = true,
            ),
        )
        assertEquals(
            32_000L,
            ScreenPowerLimits.effectiveUploadCap(
                baseCapBytesPerSec = 32_000L,
                screenOffThrottleActive = true,
                isCharging = false,
                saverEnabled = true,
            ),
        )
        assertEquals(
            1_000_000L,
            ScreenPowerLimits.effectiveUploadCap(
                baseCapBytesPerSec = 1_000_000L,
                screenOffThrottleActive = true,
                isCharging = true,
                saverEnabled = true,
            ),
        )
        assertEquals(
            1_000_000L,
            ScreenPowerLimits.effectiveUploadCap(
                baseCapBytesPerSec = 1_000_000L,
                screenOffThrottleActive = true,
                isCharging = false,
                saverEnabled = false,
            ),
        )
        assertEquals("Off", ScreenPowerLimits.autoPauseOptionLabel(0))
        assertEquals("15m", ScreenPowerLimits.autoPauseOptionLabel(15))
        assertEquals(30, ScreenPowerLimits.sanitizeAutoPauseMinutes(30))
        assertEquals(0, ScreenPowerLimits.sanitizeAutoPauseMinutes(-5))
    }

    @Test
    fun processCpuMonitorParsesProcStatRssAndFormatsTelemetry() {
        val statLine = "12345 (libfreenet (1)) S 1 12345 12345 0 -1 4194304 100 0 0 0 450 150 0 0 20 0 12 0 99999"
        assertEquals(600L, ProcessCpuMonitor.parseProcStatTicks(statLine))
        assertNull(ProcessCpuMonitor.parseProcStatTicks("malformed"))

        val statusText = """
            Name:	libfreenet.so
            State:	S (sleeping)
            VmSize:	512000 kB
            VmRSS:	120832 kB
            Threads:	14
        """.trimIndent()
        assertEquals(120832L, ProcessCpuMonitor.parseVmRssKb(statusText))

        assertEquals(
            15.0,
            ProcessCpuMonitor.computeCpuPercent(deltaTicks = 150L, deltaWallMs = 10_000L, ticksPerSecond = 100L),
            0.001,
        )
        assertEquals(
            0.0,
            ProcessCpuMonitor.computeCpuPercent(deltaTicks = -5L, deltaWallMs = 10_000L, ticksPerSecond = 100L),
            0.001,
        )

        val line = ProcessCpuMonitor.formatTelemetryLine(
            nodePid = 12345,
            nodeCpuPercent = 14.24,
            nodeRssKb = 120832L,
            appCpuPercent = 0.5,
            appRssKb = 94208L,
            peers = 8,
            screenInteractive = false,
            isCharging = false,
            effectiveUploadCapBytesPerSec = 64_000L,
        )
        assertTrue(line.contains("node=14.2%"))
        assertTrue(line.contains("pid=12345"))
        assertTrue(line.contains("rss=118MB"))
        assertTrue(line.contains("app=0.5%"))
        assertTrue(line.contains("peers=8"))
        assertTrue(line.contains("screen=off"))
        assertTrue(line.contains("charging=false"))
        assertTrue(line.contains("cap=64 KB/s"))

        assertEquals("warn", PrebuiltNodeProcess.resolveRustLogLevel(verboseCoreLogs = false))
        assertEquals("info", PrebuiltNodeProcess.resolveRustLogLevel(verboseCoreLogs = true))
    }
}
