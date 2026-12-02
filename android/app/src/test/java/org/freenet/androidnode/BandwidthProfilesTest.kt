package org.freenet.androidnode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BandwidthProfilesTest {
    private val unmeteredWifi = ConnectivitySnapshot(
        available = true,
        validated = true,
        wifi = true,
        metered = false,
        vpn = false,
        networkType = "Wi-Fi",
        activeNetwork = "wifi-1",
    )
    private val meteredWifi = unmeteredWifi.copy(metered = true)
    private val cellular = ConnectivitySnapshot(
        available = true,
        validated = true,
        wifi = false,
        metered = true,
        vpn = false,
        networkType = "Cellular",
        activeNetwork = "cell-1",
    )
    private val vpnOverWifi = ConnectivitySnapshot(
        available = true,
        validated = true,
        wifi = false,
        metered = false,
        vpn = true,
        networkType = "VPN",
        activeNetwork = "vpn-1",
    )
    private val vpnOverCellular = vpnOverWifi.copy(metered = true)

    @Test
    fun defaultsUseHomeOnWifiAndMobileMeteredOffWifi() {
        val state = NodePolicyState()
        assertEquals(BandwidthPreset.Home, state.wifiBandwidth.preset)
        assertEquals(1_000_000L, state.wifiBandwidth.uploadCapBytesPerSec)
        assertEquals(BandwidthPreset.MobileMetered, state.offWifiBandwidth.preset)
        assertEquals(250_000L, state.offWifiBandwidth.uploadCapBytesPerSec)
        assertFalse(state.treatMeteredWifiAsOffWifi)

        assertTrue(state.networkEligible(unmeteredWifi))
        assertTrue(state.networkEligible(meteredWifi))
        assertTrue(state.networkEligible(cellular))
        assertEquals(1_000_000L, state.activeBandwidthProfile(unmeteredWifi).uploadCapBytesPerSec)
        assertEquals(250_000L, state.activeBandwidthProfile(cellular).uploadCapBytesPerSec)
    }

    @Test
    fun presetByteValuesMatchFreenetCore() {
        assertNull(BandwidthProfile(BandwidthPreset.Off).uploadCapBytesPerSec)
        assertNull(BandwidthProfile(BandwidthPreset.Unlimited).uploadCapBytesPerSec)
        assertEquals(1_000_000L, BandwidthProfile(BandwidthPreset.Home).uploadCapBytesPerSec)
        assertEquals(500_000L, BandwidthProfile(BandwidthPreset.SharedSlow).uploadCapBytesPerSec)
        assertEquals(250_000L, BandwidthProfile(BandwidthPreset.MobileMetered).uploadCapBytesPerSec)
        assertEquals(
            750_000L,
            BandwidthProfile(BandwidthPreset.Custom, 750_000L).uploadCapBytesPerSec,
        )
    }

    @Test
    fun offWifiOffProfileBlocksCellularAndOptionallyMeteredWifi() {
        val wifiOnly = NodePolicyState(
            wifiBandwidth = BandwidthProfile(BandwidthPreset.Home),
            offWifiBandwidth = BandwidthProfile(BandwidthPreset.Off),
            treatMeteredWifiAsOffWifi = false,
        )
        assertTrue(wifiOnly.networkEligible(unmeteredWifi))
        assertTrue(wifiOnly.networkEligible(meteredWifi))
        assertTrue(wifiOnly.networkEligible(vpnOverWifi))
        assertFalse(wifiOnly.networkEligible(cellular))
        assertFalse(wifiOnly.networkEligible(vpnOverCellular))
        assertEquals(1_000_000L, wifiOnly.activeBandwidthProfile(unmeteredWifi).uploadCapBytesPerSec)
        assertTrue(wifiOnly.networkBlockReason(cellular).contains("Off Wi-Fi is set to Off"))

        val strictWifiOnly = wifiOnly.copy(treatMeteredWifiAsOffWifi = true)
        assertTrue(strictWifiOnly.networkEligible(unmeteredWifi))
        assertFalse(strictWifiOnly.networkEligible(meteredWifi))
        assertTrue(
            strictWifiOnly.networkBlockReason(meteredWifi).contains("metered"),
        )
    }

    @Test
    fun customSpeedParsingFormattingAndClampingRespectFreenetBounds() {
        assertEquals(10_000L, BandwidthLimits.parseCustomSpeed("10", SpeedUnit.KBps))
        assertEquals(250_000L, BandwidthLimits.parseCustomSpeed("250", SpeedUnit.KBps))
        assertEquals(1_500_000L, BandwidthLimits.parseCustomSpeed("1.5", SpeedUnit.MBps))
        assertEquals(1_500_000L, BandwidthLimits.parseCustomSpeed("1,5", SpeedUnit.MBps))
        assertNull(BandwidthLimits.parseCustomSpeed("9", SpeedUnit.KBps))
        assertNull(BandwidthLimits.parseCustomSpeed("0", SpeedUnit.MBps))
        assertNull(BandwidthLimits.parseCustomSpeed("-50", SpeedUnit.KBps))
        assertNull(BandwidthLimits.parseCustomSpeed("10001", SpeedUnit.MBps))
        assertNull(BandwidthLimits.parseCustomSpeed("", SpeedUnit.KBps))

        assertEquals("250 KB/s", BandwidthLimits.formatSpeed(250_000L))
        assertEquals("1 MB/s", BandwidthLimits.formatSpeed(1_000_000L))
        assertEquals("1.5 MB/s", BandwidthLimits.formatSpeed(1_500_000L))
        assertEquals("2 GB/s", BandwidthLimits.formatSpeed(2_000_000_000L))
        assertEquals("10 KB/s", BandwidthLimits.formatSpeed(1L))
    }

    @Test
    fun configTomlAndBandwidthApiEncodeCapAndUnlimitedCleanly() {
        val base = "mode = \"network\"\nmax-number-of-connections = 10\n"
        val capped = ConfigToml.applyBandwidthLimit(base, 250_000L)
        assertEquals(250_000L, ConfigToml.parseLong(capped, ConfigToml.BANDWIDTH_LIMIT_KEY))

        val updated = ConfigToml.applyBandwidthLimit(capped, 1_000_000L)
        assertEquals(1_000_000L, ConfigToml.parseLong(updated, ConfigToml.BANDWIDTH_LIMIT_KEY))

        val uncapped = ConfigToml.applyBandwidthLimit(updated, null)
        assertNull(ConfigToml.parseLong(uncapped, ConfigToml.BANDWIDTH_LIMIT_KEY))

        assertEquals(
            "{\"upload_cap_bytes_per_sec\":250000}",
            BandwidthApi.buildRequestBody(250_000L),
        )
        assertEquals(
            "{\"upload_cap_bytes_per_sec\":null}",
            BandwidthApi.buildRequestBody(null),
        )
        assertEquals(
            "{\"upload_cap_bytes_per_sec\":null}",
            BandwidthApi.buildRequestBody(0L),
        )
    }

    @Test
    fun expectedStartFailureRecognizesGatewayFileNotReadyErrorFromR2Report() {
        assertTrue(
            isExpectedStartFailure(
                "Start error: Gateway file is not ready; check the network and retry",
            ),
        )
        assertTrue(
            isExpectedStartFailure("gateway index is unavailable and no saved copy exists"),
        )
    }

    @Test
    fun powerPolicyOrderIsManualAlwaysScheduleCharging() {
        assertEquals(
            listOf(
                NodePowerPolicy.Manual,
                NodePowerPolicy.Always,
                NodePowerPolicy.Schedule,
                NodePowerPolicy.Charging,
            ),
            NodePowerPolicy.entries,
        )
    }

    @Test
    fun currentNetworkProfileSummaryShowsActiveProfileForWifiHotspotVpnAndCellular() {
        val defaults = NodePolicyState()
        assertEquals(
            "Current network: Wi-Fi (unmetered) → On Wi-Fi · Home (1 MB/s)",
            currentNetworkProfileSummary(unmeteredWifi, defaults),
        )
        assertEquals(
            "Current network: Wi-Fi (metered) → On Wi-Fi · Home (1 MB/s)",
            currentNetworkProfileSummary(meteredWifi, defaults),
        )
        assertEquals(
            "Current network: Wi-Fi (metered) → Off Wi-Fi · Mobile / Metered (250 KB/s)",
            currentNetworkProfileSummary(
                meteredWifi,
                defaults.copy(treatMeteredWifiAsOffWifi = true),
            ),
        )
        assertEquals(
            "Current network: VPN (unmetered) → On Wi-Fi · Home (1 MB/s)",
            currentNetworkProfileSummary(vpnOverWifi, defaults),
        )
        assertEquals(
            "Current network: VPN (metered) → Off Wi-Fi · Mobile / Metered (250 KB/s)",
            currentNetworkProfileSummary(vpnOverCellular, defaults),
        )
        assertEquals(
            "Current network: Cellular → Off Wi-Fi · Off (don't run)",
            currentNetworkProfileSummary(
                cellular,
                defaults.copy(offWifiBandwidth = BandwidthProfile(BandwidthPreset.Off)),
            ),
        )
        assertEquals(
            "Current network: Offline",
            currentNetworkProfileSummary(ConnectivitySnapshot.unavailable(), defaults),
        )
        assertEquals(
            "Current network: Wi-Fi (no internet) → waiting",
            currentNetworkProfileSummary(unmeteredWifi.copy(validated = false), defaults),
        )
    }
}
