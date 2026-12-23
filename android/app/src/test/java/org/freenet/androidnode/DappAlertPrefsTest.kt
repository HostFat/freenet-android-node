package org.freenet.androidnode

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DappAlertPrefsTest {
    private val sampleContract = "raAqMhMG7KUpXBU2SxgCQ3Vh4PYjttxdSWd9ftV7RLv"

    @Test
    fun extractsContractIdFromLocalOpenAndRawStrings() {
        assertEquals(
            sampleContract,
            DappAlertPrefs.extractContractId("http://127.0.0.1:7509/v1/contract/web/$sampleContract/"),
        )
        assertEquals(
            sampleContract,
            DappAlertPrefs.extractContractId("https://freenet.org/open#$sampleContract/"),
        )
        assertEquals(
            sampleContract,
            DappAlertPrefs.extractContractId(sampleContract),
        )
        assertNull(DappAlertPrefs.extractContractId("https://example.com/not-freenet"))
    }

    @Test
    fun roundTripsRulesAndBuildsWatcherConfigJson() {
        val rule = DappAlertRule(
            id = "tf-1",
            name = "TerraFlux",
            url = "http://127.0.0.1:7509/v1/contract/web/$sampleContract/#flag=IT",
            contractId = sampleContract,
            mode = DappAlertMode.TerraFlux,
            enabled = true,
            cooldownMinutes = 5,
            nationId = 5,
            nationCode = "IT",
            notifyDefense = true,
            notifyVotes = true,
            notifyTeam = false,
            notifyAttack = true,
        )
        val encoded = DappAlertPrefs.encodeRules(listOf(rule))
        val decoded = DappAlertPrefs.decodeRules(encoded)
        assertEquals(listOf(rule), decoded)

        val watcherJson = DappAlertPrefs.toWatcherConfigJson(
            DappAlertSettings(masterEnabled = true, rules = decoded),
            websocketPort = 7509,
        )
        val root = JSONObject(watcherJson)
        assertEquals(7509, root.getInt("websocketPort"))
        assertEquals(1, root.getJSONArray("rules").length())
        val item = root.getJSONArray("rules").getJSONObject(0)
        assertEquals("terraflux", item.getString("mode"))
        assertEquals(5, item.getInt("nationId"))
        assertTrue(item.getBoolean("notifyDefense"))
        assertFalse(item.getBoolean("notifyTeam"))
    }

    @Test
    fun parsesWatcherStatusAndAlertsEnvelopes() {
        val status = DappWatcherBridge.parseStatus(
            """{"ok":true,"data":{"running":true,"connected":true,"watchedCount":2,"lastError":null}}""",
        )
        assertTrue(status.running)
        assertTrue(status.connected)
        assertEquals(2, status.watchedCount)
        assertNull(status.lastError)

        val statusWithError = DappWatcherBridge.parseStatus(
            """{"ok":true,"data":{"running":true,"connected":false,"watchedCount":1,"lastError":"ws disconnected"}}""",
        )
        assertEquals("ws disconnected", statusWithError.lastError)

        val failedWithNullError = DappWatcherBridge.parseStatus(
            """{"ok":false,"error":null}""",
        )
        assertEquals("Watcher error", failedWithNullError.lastError)

        val alerts = DappWatcherBridge.parseAlerts(
            """{"ok":true,"data":[{"ruleId":"r1","eventKey":"k1","title":"Attack!","body":"Push 40","openUrl":"http://127.0.0.1:7509/","urgent":true}]}""",
        )
        assertEquals(1, alerts.size)
        assertEquals("Attack!", alerts[0].title)
        assertTrue(alerts[0].urgent)
    }
}
