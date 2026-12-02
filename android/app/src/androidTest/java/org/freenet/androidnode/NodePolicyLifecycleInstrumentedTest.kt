package org.freenet.androidnode

import android.os.BatteryManager
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NodePolicyLifecycleInstrumentedTest {
    @Test
    fun chargingStartStopAlwaysAndNetworkPolicyFollowPersistedPolicies() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val connectivity = AndroidConnectivityMonitor(context) {}.currentSnapshot()
        val battery = context.getSystemService(BatteryManager::class.java)
        assertTrue(connectivity.policyBlockReason(), connectivity.networkModeAllowed)
        assertTrue("This device proof requires the plugged-in device to be charging", battery.isCharging)

        NodeRepository.stop(context)
        awaitUiState(NodePhase.Stopped, SHORT_TIMEOUT_MS)
        NodeRepository.setNetworkDataPolicy(context, NetworkDataPolicy.UnmeteredOnly)

        try {
            NodeRepository.setPowerPolicy(context, NodePowerPolicy.Charging)
            awaitUiState(NodePhase.RunningNetwork, START_TIMEOUT_MS)
            assertEquals(NodePowerPolicy.Charging, NodePolicyRepository.state.value.power)

            NodeRepository.stop(context)
            awaitUiState(NodePhase.Stopped, SHUTDOWN_TIMEOUT_MS)
            assertEquals(NodePowerPolicy.Charging, NodePolicyRepository.state.value.power)
            assertTrue(NodePolicyRepository.state.value.suspendedByUser)
            assertEquals(NodePhase.Stopped, nativeState())

            NodeRepository.startNetwork(context)
            awaitUiState(NodePhase.RunningNetwork, START_TIMEOUT_MS)
            assertEquals(NodePowerPolicy.Charging, NodePolicyRepository.state.value.power)
            assertFalse(NodePolicyRepository.state.value.suspendedByUser)

            NodeRepository.setPowerPolicy(context, NodePowerPolicy.Always)
            awaitUiState(NodePhase.RunningNetwork, SHORT_TIMEOUT_MS)
            NodeRepository.setNetworkDataPolicy(context, NetworkDataPolicy.AnyValidated)
            assertEquals(
                NetworkDataPolicy.AnyValidated,
                NodePolicyRepository.state.value.networkData,
            )
        } finally {
            NodeRepository.stop(context)
            awaitUiState(NodePhase.Stopped, SHUTDOWN_TIMEOUT_MS)
            NodeRepository.setNetworkDataPolicy(context, NetworkDataPolicy.AnyValidated)
        }

        assertEquals(NodePowerPolicy.Always, NodePolicyRepository.state.value.power)
        assertTrue(NodePolicyRepository.state.value.suspendedByUser)
        assertEquals(NodePhase.Stopped, nativeState())
        NodePolicyRepository.setPower(context, NodePowerPolicy.Manual)
    }

    private fun awaitUiState(expected: NodePhase, timeoutMs: Long) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            val state = NodeRepository.state.value
            if (state.state == expected) return
            if (state.state == NodePhase.Failed) error(state.detail)
            SystemClock.sleep(POLL_INTERVAL_MS)
        }
        error("Timed out waiting for $expected; current=${NodeRepository.state.value}")
    }

    private fun nativeState(): NodePhase = parseNodeStatus(
        NativeBridge.nodeStatus().getOrThrow(),
    ).state

    companion object {
        private const val POLL_INTERVAL_MS = 250L
        private const val SHORT_TIMEOUT_MS = 10_000L
        private const val START_TIMEOUT_MS = 90_000L
        private const val SHUTDOWN_TIMEOUT_MS = 30_000L
    }
}
