package org.freenet.androidnode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConfigTomlTest {
    @Test
    fun upsertReplacesExistingKeyAndAppendsMissingKey() {
        val original = "min-number-of-connections = 10\nmax-number-of-connections = 25\n"
        val updated = ConfigToml.upsertInt(original, ConfigToml.MIN_KEY, 15)
        assertEquals(15, ConfigToml.parseInt(updated, ConfigToml.MIN_KEY))
        assertEquals(25, ConfigToml.parseInt(updated, ConfigToml.MAX_KEY))

        val appended = ConfigToml.upsertInt("mode = \"network\"\n", ConfigToml.MAX_KEY, 200)
        assertEquals(200, ConfigToml.parseInt(appended, ConfigToml.MAX_KEY))
    }

    @Test
    fun peerLimitStubIsNotAFreenetConfig() {
        assertEquals(
            false,
            ConfigToml.isComplete("min-number-of-connections = 1\nmax-number-of-connections = 1\n"),
        )
        assertEquals(true, ConfigToml.isComplete("mode = \"network\"\nmin-number-of-connections = 10\n"))
        assertEquals(false, ConfigToml.isComplete("# mode = \"network\"\n"))
    }

    @Test
    fun validationRejectsBrokenTomlAndIncompleteFiles() {
        assertEquals("missing mode", ConfigToml.validationError("min-number-of-connections = 1\n"))
        assertEquals(null, ConfigToml.validationError("mode = \"network\"\n"))
        assertEquals(
            false,
            ConfigToml.validationError("mode = \"network\"\nbroken = [\n").isNullOrEmpty(),
        )
    }

    @Test
    fun parseIgnoresMissingKeys() {
        assertNull(ConfigToml.parseInt("bandwidth-limit = 1\n", ConfigToml.MIN_KEY))
        assertEquals(10, ConfigToml.parseInt("  min-number-of-connections = 10\n", ConfigToml.MIN_KEY))
    }

    @Test
    fun fingerprintChangesWhenTextChanges() {
        val first = ConfigToml.fingerprint("min-number-of-connections = 10\n")
        val second = ConfigToml.fingerprint("min-number-of-connections = 11\n")
        assertEquals(false, first == second)
        assertEquals(first, ConfigToml.fingerprint("min-number-of-connections = 10\n"))
    }

    @Test
    fun removeKeyDropsNetworkPortAssignment() {
        val original = "mode = \"network\"\nnetwork-port = 55012\nws-api-port = 7509\n"
        val stripped = ConfigToml.removeKey(original, ConfigToml.NETWORK_PORT_KEY)
        assertNull(ConfigToml.parseInt(stripped, ConfigToml.NETWORK_PORT_KEY))
        assertEquals(7509, ConfigToml.parseInt(stripped, "ws-api-port"))
    }

    @Test
    fun restartPromptIgnoresNodeRewriteOfConfigFile() {
        assertEquals(
            false,
            shouldPromptRestartForConfigFile(
                fingerprintChanged = true,
                userInitiatedEdit = false,
                networkLive = true,
            ),
        )
    }

    @Test
    fun restartPromptAfterUserEditWhileNetworkNodeIsLive() {
        assertEquals(
            true,
            shouldPromptRestartForConfigFile(
                fingerprintChanged = true,
                userInitiatedEdit = true,
                networkLive = true,
            ),
        )
        assertEquals(
            false,
            shouldPromptRestartForConfigFile(
                fingerprintChanged = true,
                userInitiatedEdit = true,
                networkLive = false,
            ),
        )
        assertEquals(
            false,
            shouldPromptRestartForConfigFile(
                fingerprintChanged = false,
                userInitiatedEdit = true,
                networkLive = true,
            ),
        )
    }

    @Test
    fun telemetryPreferencePreservesExplicitChoiceAndIgnoresLegacyDefault() {
        val dashboardOptIn = """
            mode = "network"
            config-format = 3
            telemetry-enabled = true
            telemetry-prompted = true
        """.trimIndent()
        val optInPref = ConfigToml.extractTelemetryPreference(dashboardOptIn)
        assertEquals(true, optInPref.enabled)
        assertEquals(true, optInPref.prompted)
        val regeneratedOptIn = ConfigToml.applyTelemetryPreference("mode = \"network\"\n", optInPref)
        assertEquals(true, ConfigToml.parseBoolean(regeneratedOptIn, ConfigToml.TELEMETRY_ENABLED_KEY))
        assertEquals(true, ConfigToml.parseBoolean(regeneratedOptIn, ConfigToml.TELEMETRY_PROMPTED_KEY))

        val dashboardOptOut = """
            mode = "network"
            config-format = 3
            telemetry-enabled = false
            telemetry-prompted = true
        """.trimIndent()
        val optOutPref = ConfigToml.extractTelemetryPreference(dashboardOptOut)
        assertEquals(false, optOutPref.enabled)
        assertEquals(true, optOutPref.prompted)
        val regeneratedOptOut = ConfigToml.applyTelemetryPreference("mode = \"network\"\n", optOutPref)
        assertEquals(false, ConfigToml.parseBoolean(regeneratedOptOut, ConfigToml.TELEMETRY_ENABLED_KEY))
        assertEquals(true, ConfigToml.parseBoolean(regeneratedOptOut, ConfigToml.TELEMETRY_PROMPTED_KEY))

        val legacyDefault = "mode = \"network\"\ntelemetry-enabled = true\n"
        val legacyPref = ConfigToml.extractTelemetryPreference(legacyDefault)
        assertNull(legacyPref.enabled)
        assertEquals(false, legacyPref.prompted)
        val regeneratedLegacy = ConfigToml.applyTelemetryPreference("mode = \"network\"\n", legacyPref)
        assertNull(ConfigToml.parseBoolean(regeneratedLegacy, ConfigToml.TELEMETRY_ENABLED_KEY))
        assertNull(ConfigToml.parseBoolean(regeneratedLegacy, ConfigToml.TELEMETRY_PROMPTED_KEY))

        val legacyOptOut = "mode = \"network\"\ntelemetry-enabled = false\n"
        val legacyOptOutPref = ConfigToml.extractTelemetryPreference(legacyOptOut)
        assertEquals(false, legacyOptOutPref.enabled)
        assertEquals(false, legacyOptOutPref.prompted)

        val format3ManualOptIn = "mode = \"network\"\nconfig-format = 3\ntelemetry-enabled = true\n"
        val manualPref = ConfigToml.extractTelemetryPreference(format3ManualOptIn)
        assertEquals(true, manualPref.enabled)
        assertEquals(true, manualPref.prompted)
    }

    @Test
    fun telemetryEndpointResolvesDefaultsAndRefreshesManagedIpWithoutOverwritingCustom() {
        val base = "mode = \"network\"\ntelemetry-enabled = true\n"
        val resolved = ConfigToml.applyTelemetryEndpoint(
            base,
            resolvedEndpoint = "http://5.9.111.215:4318",
            previousResolvedEndpoint = null,
        )
        assertEquals(
            "http://5.9.111.215:4318",
            ConfigToml.parseString(resolved, ConfigToml.TELEMETRY_ENDPOINT_KEY),
        )

        val refreshed = ConfigToml.applyTelemetryEndpoint(
            resolved,
            resolvedEndpoint = "http://5.9.111.216:4318",
            previousResolvedEndpoint = "http://5.9.111.215:4318",
        )
        assertEquals(
            "http://5.9.111.216:4318",
            ConfigToml.parseString(refreshed, ConfigToml.TELEMETRY_ENDPOINT_KEY),
        )

        for (defaultEndpoint in listOf(
            ConfigToml.HTTPS_TELEMETRY_ENDPOINT,
            "${ConfigToml.HTTPS_TELEMETRY_ENDPOINT}/",
            ConfigToml.DEFAULT_TELEMETRY_ENDPOINT,
            ConfigToml.LEGACY_TELEMETRY_ENDPOINT,
        )) {
            val withDefaultHost = ConfigToml.upsertString(
                base,
                ConfigToml.TELEMETRY_ENDPOINT_KEY,
                defaultEndpoint,
            )
            val fromDefaultHost = ConfigToml.applyTelemetryEndpoint(
                withDefaultHost,
                resolvedEndpoint = "http://5.9.111.215:4318",
                previousResolvedEndpoint = null,
            )
            assertEquals(
                "http://5.9.111.215:4318",
                ConfigToml.parseString(fromDefaultHost, ConfigToml.TELEMETRY_ENDPOINT_KEY),
            )
        }

        val custom = ConfigToml.upsertString(
            base,
            ConfigToml.TELEMETRY_ENDPOINT_KEY,
            "http://192.168.1.50:4318",
        )
        val customKept = ConfigToml.applyTelemetryEndpoint(
            custom,
            resolvedEndpoint = "http://5.9.111.215:4318",
            previousResolvedEndpoint = "http://5.9.111.215:4318",
        )
        assertEquals(
            "http://192.168.1.50:4318",
            ConfigToml.parseString(customKept, ConfigToml.TELEMETRY_ENDPOINT_KEY),
        )
    }

    @Test
    fun mobileCpuDefaultsMigrationUpdatesOldDefaultsAndPreservesCustomOverrides() {
        val legacy = """
            mode = "network"
            log_level = "info"
            max_blocking_threads = 2
            max-hosting-disk = 1073741824
        """.trimIndent()
        val migrated = ConfigToml.migrateMobileCpuDefaults(legacy)
        assertEquals("warn", ConfigToml.parseString(migrated, ConfigToml.LOG_LEVEL_KEY))
        assertEquals(4, ConfigToml.parseInt(migrated, ConfigToml.MAX_BLOCKING_THREADS_KEY))
        assertEquals(
            ConfigToml.MOBILE_DEFAULT_MAX_HOSTING_DISK_BYTES,
            ConfigToml.parseLong(migrated, ConfigToml.MAX_HOSTING_DISK_KEY),
        )
        assertEquals(
            ConfigToml.MOBILE_DEFAULT_MODULE_CACHE_BUDGET_BYTES,
            ConfigToml.parseLong(migrated, ConfigToml.MODULE_CACHE_BUDGET_KEY),
        )

        val custom = """
            mode = "network"
            log_level = "debug"
            max_blocking_threads = 6
            max-hosting-disk = 2147483648
            module-cache-budget-bytes = 268435456
        """.trimIndent()
        val preserved = ConfigToml.migrateMobileCpuDefaults(custom)
        assertEquals("debug", ConfigToml.parseString(preserved, ConfigToml.LOG_LEVEL_KEY))
        assertEquals(6, ConfigToml.parseInt(preserved, ConfigToml.MAX_BLOCKING_THREADS_KEY))
        assertEquals(2147483648L, ConfigToml.parseLong(preserved, ConfigToml.MAX_HOSTING_DISK_KEY))
        assertEquals(268435456L, ConfigToml.parseLong(preserved, ConfigToml.MODULE_CACHE_BUDGET_KEY))
    }
}
