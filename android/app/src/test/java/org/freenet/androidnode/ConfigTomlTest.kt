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
    fun telemetryMigrationEnablesOnceAndRespectsLaterOptOut() {
        val legacyConfig = "mode = \"network\"\ntelemetry-enabled = false\n"
        val migrated = ConfigToml.migrateDefaultTelemetryEnabled(legacyConfig, alreadyMigrated = false)
        assertEquals(true, ConfigToml.parseBoolean(migrated, ConfigToml.TELEMETRY_ENABLED_KEY))

        val optedOut = ConfigToml.upsertBoolean(migrated, ConfigToml.TELEMETRY_ENABLED_KEY, false)
        val preserved = ConfigToml.migrateDefaultTelemetryEnabled(optedOut, alreadyMigrated = true)
        assertEquals(false, ConfigToml.parseBoolean(preserved, ConfigToml.TELEMETRY_ENABLED_KEY))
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

        val withDefaultHost = ConfigToml.upsertString(
            base,
            ConfigToml.TELEMETRY_ENDPOINT_KEY,
            ConfigToml.DEFAULT_TELEMETRY_ENDPOINT,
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
}
