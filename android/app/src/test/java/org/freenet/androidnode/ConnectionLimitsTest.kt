package org.freenet.androidnode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConnectionLimitsTest {
    @Test
    fun networkPortIsChosenByTheNodeInRandomMode() {
        val base = "mode = \"network\"\nnetwork-port = 31337\nlog_level = \"info\"\n"
        val random = ConfigToml.applyNetworkPort(base, UdpPortMode.Random, 31337)
        assertEquals(false, random.contains("network-port"))
        val custom = ConfigToml.applyNetworkPort(base, UdpPortMode.Custom, 55012)
        assertEquals(true, custom.contains("network-port = 55012"))
        assertEquals(base, ConfigToml.applyNetworkPort(base, UdpPortMode.Saved, 31337))
    }

    @Test
    fun panelVersionLineShowsAppAndNode() {
        assertEquals("App 0.2.134.10 · Node 0.2.134", panelVersionLine("0.2.134.10", "0.2.134"))
        assertEquals("App 0.2.135.2" to "Node 0.2.135", panelVersionLabels("0.2.135.2", "0.2.135"))
        assertEquals("App — · Node —", panelVersionLine(null, "  "))
        assertEquals("https://github.com/HostFat/freenet-android-node", APP_REPO_URL)
        assertEquals("https://github.com/freenet/freenet-core", CORE_REPO_URL)
        assertEquals(
            "0.2.134",
            coreVersionFromBuildInfo(
                "Freenet core 0.2.134; features: redb, trace; default gateway port: 31337",
            ),
        )
    }

    @Test
    fun nodeResetKeepsIdentityAndConfigAndRefusesALiveNode() {
        assertEquals(true, canResetNode(serviceActive = false, nativeState = NodePhase.Stopped))
        assertEquals(true, canResetNode(serviceActive = false, nativeState = NodePhase.Failed))
        assertEquals(false, canResetNode(serviceActive = true, nativeState = NodePhase.Stopped))
        assertEquals(false, canResetNode(serviceActive = false, nativeState = NodePhase.RunningNetwork))
        assertEquals(false, canResetNode(serviceActive = false, nativeState = NodePhase.RunningLocal))
        val files = java.io.File("/data/user/0/app/files")
        val cache = java.io.File("/data/user/0/app/cache")
        val paths = nodeRuntimeResetPaths(files, cache).map { it.path.replace('\\', '/') }
        assertEquals(true, paths.any { it.endsWith("freenet/logs") })
        assertEquals(true, paths.any { it.endsWith("freenet/database") })
        assertEquals(false, paths.any { it.contains("identity") })
        assertEquals(false, paths.any { it.contains("config") })
    }

    @Test
    fun networkRestartDecisionRequiresAnActiveNode() {
        val wifi = ConnectivitySnapshot(
            available = true,
            validated = true,
            wifi = true,
            metered = false,
            vpn = false,
            networkType = "Wi-Fi",
            activeNetwork = "wifi",
        )
        val cellular = wifi.copy(
            wifi = false,
            metered = true,
            networkType = "Cellular",
            activeNetwork = "cell",
        )
        val meteredOnly = wifi.copy(metered = true)
        assertEquals(true, shouldRestartForNetworkChange(wifi, cellular, nodeActive = true))
        assertEquals(
            true,
            shouldRestartForNetworkChange(wifi, wifi.copy(activeNetwork = "wifi-2"), nodeActive = true),
        )
        assertEquals(false, shouldRestartForNetworkChange(wifi, meteredOnly, nodeActive = true))
        assertEquals(false, shouldRestartForNetworkChange(wifi, cellular, nodeActive = false))
        assertEquals(false, shouldRestartForNetworkChange(null, wifi, nodeActive = true))
    }

    @Test
    fun networkHandoffHelpersDeferUnvalidatedDropAndRetryManualStartupOnSwitch() {
        val wifi = ConnectivitySnapshot(
            available = true,
            validated = true,
            wifi = true,
            metered = false,
            vpn = false,
            networkType = "Wi-Fi",
            activeNetwork = "wifi-1",
        )
        val offline = ConnectivitySnapshot.unavailable()
        val unvalidatedCellular = wifi.copy(
            wifi = false,
            metered = true,
            validated = false,
            networkType = "Cellular",
            activeNetwork = "cell-1",
        )
        val validatedCellular = unvalidatedCellular.copy(validated = true)

        assertEquals(true, shouldDeferUnvalidatedNetworkDrop(networkChanged = true, current = offline))
        assertEquals(
            true,
            shouldDeferUnvalidatedNetworkDrop(networkChanged = true, current = unvalidatedCellular),
        )
        assertEquals(
            false,
            shouldDeferUnvalidatedNetworkDrop(networkChanged = true, current = validatedCellular),
        )
        assertEquals(false, shouldDeferUnvalidatedNetworkDrop(networkChanged = false, current = offline))

        assertEquals(
            true,
            shouldRetryManualStartAfterNetworkTransition(
                initialConnectivity = wifi,
                currentConnectivity = validatedCellular,
                expectedFailure = true,
                errorCode = null,
            ),
        )
        assertEquals(
            true,
            shouldRetryManualStartAfterNetworkTransition(
                initialConnectivity = wifi,
                currentConnectivity = offline,
                expectedFailure = true,
                errorCode = null,
            ),
        )
        assertEquals(
            false,
            shouldRetryManualStartAfterNetworkTransition(
                initialConnectivity = wifi,
                currentConnectivity = wifi,
                expectedFailure = true,
                errorCode = null,
            ),
        )
        assertEquals(
            false,
            shouldRetryManualStartAfterNetworkTransition(
                initialConnectivity = wifi,
                currentConnectivity = validatedCellular,
                expectedFailure = true,
                errorCode = "PORT_IN_USE",
            ),
        )
        assertEquals(
            false,
            shouldRetryManualStartAfterNetworkTransition(
                initialConnectivity = wifi,
                currentConnectivity = validatedCellular,
                expectedFailure = false,
                errorCode = null,
            ),
        )

        assertEquals(
            true,
            shouldSkipImmediateReconcileAfterConnectivityRestart(
                scheduledRestart = true,
                networkChanged = true,
                current = validatedCellular,
                policyEligible = true,
            ),
        )
        assertEquals(
            true,
            shouldSkipImmediateReconcileAfterConnectivityRestart(
                scheduledRestart = true,
                networkChanged = true,
                current = unvalidatedCellular,
                policyEligible = false,
            ),
        )
        assertEquals(
            false,
            shouldSkipImmediateReconcileAfterConnectivityRestart(
                scheduledRestart = false,
                networkChanged = true,
                current = validatedCellular,
                policyEligible = false,
            ),
        )
        assertEquals(
            true,
            shouldScheduleAutomaticRetry(expectedFailure = true, userRequestedShutdown = false),
        )
        assertEquals(
            false,
            shouldScheduleAutomaticRetry(expectedFailure = true, userRequestedShutdown = true),
        )
        assertEquals(
            false,
            shouldScheduleAutomaticRetry(expectedFailure = false, userRequestedShutdown = false),
        )
    }

    @Test
    fun idleControllerCanBeStoppedForResetOnlyWhenNotLive() {
        assertEquals(
            true,
            canStopIdleControllerForReset(
                serviceActive = true,
                uiPhase = NodePhase.Waiting,
                nativeActive = false,
            ),
        )
        assertEquals(
            true,
            canStopIdleControllerForReset(
                serviceActive = true,
                uiPhase = NodePhase.Paused,
                nativeActive = false,
            ),
        )
        assertEquals(
            false,
            canStopIdleControllerForReset(
                serviceActive = true,
                uiPhase = NodePhase.RunningNetwork,
                nativeActive = false,
            ),
        )
        assertEquals(
            false,
            canStopIdleControllerForReset(
                serviceActive = true,
                uiPhase = NodePhase.Starting,
                nativeActive = false,
            ),
        )
        assertEquals(
            false,
            canStopIdleControllerForReset(
                serviceActive = true,
                uiPhase = NodePhase.Waiting,
                nativeActive = true,
            ),
        )
        assertEquals(
            false,
            canStopIdleControllerForReset(
                serviceActive = false,
                uiPhase = NodePhase.Stopped,
                nativeActive = false,
            ),
        )
    }

    @Test
    fun isolatedRestartAttemptsAreCapped() {
        assertEquals(true, isolatedRestartAllowed(0, 3))
        assertEquals(true, isolatedRestartAllowed(2, 3))
        assertEquals(false, isolatedRestartAllowed(3, 3))
    }

    @Test
    fun gatewayOnlyHintIsCaseInsensitive() {
        assertEquals(
            "Only connected to gateways — no peer-to-peer connections yet",
            natHintFromHtml("<div>ONLY CONNECTED TO GATEWAYS</div>"),
        )
        assertEquals(
            "Connected but NAT traversal is failing",
            natHintFromHtml("<p>NAT traversal failing</p>"),
        )
        assertEquals(null, natHintFromHtml("<p>All good</p>"))
    }

    @Test
    fun freenetSitesMenuNeedsAConnectedNode() {
        assertEquals(true, nodeIsConnected(NodePhase.RunningNetwork, 1))
        assertEquals(false, nodeIsConnected(NodePhase.RunningNetwork, 0))
        assertEquals(false, nodeIsConnected(NodePhase.RunningLocal, 1))
        assertEquals(false, nodeIsConnected(NodePhase.Starting, 1))
        assertEquals(false, nodeIsConnected(NodePhase.Stopped, 0))
    }

    @Test
    fun lastKnownStatusJsonSurvivesADeadNode() {
        val json = ServiceReport.lastKnownStatusJson(
            NodeUiState(state = NodePhase.Failed, detail = "native crash", lastNetworkError = "segfault"),
        )
        assertEquals(true, json.contains("android-last-known"))
        assertEquals(true, json.contains("Failed"))
        assertEquals(true, json.contains("segfault"))
    }

    @Test
    fun crashReportIsUsefulOnlyWithAReasonOrLogs() {
        assertEquals(false, crashSnapshotIsUseful(IDLE_NODE_DETAIL, "", false))
        assertEquals(false, crashSnapshotIsUseful("", "", false))
        assertEquals(true, crashSnapshotIsUseful("Native node stopped unexpectedly", "", false))
        assertEquals(true, crashSnapshotIsUseful(IDLE_NODE_DETAIL, "ERROR panic", false))
        assertEquals(true, crashSnapshotIsUseful(IDLE_NODE_DETAIL, "", true))
    }

    @Test
    fun rateLimitNoiseIsRemovedWithoutDroppingRealLines() {
        val text = "INFO start\n" +
            "[RATE LIMIT per-callsite] summarize_contract_state: dropped 2\n" +
            "ERROR node stopped\n" +
            "[RATE LIMIT per-callsite] process_network_message: dropped 3"
        val filtered = filterLogNoise(text)
        assertEquals(true, filtered.contains("INFO start"))
        assertEquals(true, filtered.contains("ERROR node stopped"))
        assertEquals(false, filtered.contains("[RATE LIMIT per-callsite]"))
        assertEquals(true, filtered.contains("[filtered 2 rate-limit log lines]"))
    }

    @Test
    fun crashReportIsOfferedOnlyForUnexpectedNativeFailures() {
        assertEquals(true, shouldOfferCrashReport(false, false, false))
        assertEquals(false, shouldOfferCrashReport(udpPortInUse = true, policyBlocked = false, userRequestedShutdown = false))
        assertEquals(false, shouldOfferCrashReport(udpPortInUse = false, policyBlocked = true, userRequestedShutdown = false))
        assertEquals(false, shouldOfferCrashReport(udpPortInUse = false, policyBlocked = false, userRequestedShutdown = true))
        assertEquals(true, shouldNoteUnexpectedStop(NodePhase.Failed, appInitiatedStop = false, userRequestedShutdown = false))
        assertEquals(false, shouldNoteUnexpectedStop(NodePhase.Stopped, appInitiatedStop = false, userRequestedShutdown = false))
        assertEquals(false, shouldNoteUnexpectedStop(NodePhase.Failed, appInitiatedStop = true, userRequestedShutdown = false))
        assertEquals(false, shouldNoteUnexpectedStop(NodePhase.Failed, appInitiatedStop = false, userRequestedShutdown = true))
        assertEquals(false, shouldOfferCrashReport(false, false, false, expectedFailure = true))
        assertEquals(
            true,
            isExpectedStartFailure(
                "Port 7509 is already in use. Another Freenet node, possibly another app, is running.",
            ),
        )
        assertEquals(true, isExpectedStartFailure("Error: Cannot initialize node without gateways"))
        assertEquals(false, isExpectedStartFailure("Prebuilt Freenet process exited with code 1: panic"))
        val comment = presetCrashReportComment("0.2.137.1")
        assertEquals(true, comment.contains(SERVICE_REPORT_REPO))
        assertEquals(true, comment.contains("App version: 0.2.137.1"))
        assertEquals(true, comment.contains("crash report"))
    }

    @Test
    fun presetServiceReportCommentNamesTheApkAndVersion() {
        val text = presetServiceReportComment("0.2.135.1")
        assertEquals(true, text.contains(SERVICE_REPORT_REPO))
        assertEquals(true, text.contains("App version: 0.2.135.1"))
        assertEquals(true, text.contains("unofficial Android APK"))
    }

    @Test
    fun changelogShowsOnlyAfterAnUpdateNotOnFirstInstall() {
        assertEquals(null, changelogLineIfUpdated("0.2.134.10", null))
        assertEquals(null, changelogLineIfUpdated("0.2.134.10", ""))
        assertEquals(null, changelogLineIfUpdated("0.2.134.10", "0.2.134.10"))
        assertEquals(AppChangelog.LINE, changelogLineIfUpdated("0.2.134.11", "0.2.134.10"))
        assertEquals(null, changelogLineIfUpdated(null, "0.2.134.10"))
    }

    @Test
    fun defaultsAreSixAndTwelveWithCpuSaversConfigured() {
        val state = NodePolicyState()
        assertEquals(NetworkDataPolicy.AnyValidated, state.networkData)
        assertEquals(6, state.minConnections)
        assertEquals(12, state.maxConnections)
        assertEquals(false, state.autoRestartOnCrash)
        assertEquals(false, state.notifyConnected)
        assertEquals(false, state.notifyStopped)
        assertEquals(true, state.notifyUdpBusy)
        assertEquals(true, state.notifyUpdate)
        assertEquals(true, state.screenOffBandwidthSaver)
        assertEquals(0, state.screenOffAutoPauseMinutes)
        assertEquals(false, state.verboseCoreLogs)
        assertEquals(6, ConnectionLimits.DefaultMin)
        assertEquals(12, ConnectionLimits.DefaultMax)
    }

    @Test
    fun connectionLimitsRecommendationOnlyOffersOnExistingInstallWithHigherLimits() {
        assertEquals(
            true,
            ConnectionLimitsRecommendation.shouldOffer(
                alreadySeen = false,
                isExistingInstall = true,
                minConnections = 25,
                maxConnections = 200,
            ),
        )
        assertEquals(
            true,
            ConnectionLimitsRecommendation.shouldOffer(
                alreadySeen = false,
                isExistingInstall = true,
                minConnections = 10,
                maxConnections = 10,
            ),
        )
        assertEquals(
            false,
            ConnectionLimitsRecommendation.shouldOffer(
                alreadySeen = false,
                isExistingInstall = true,
                minConnections = 6,
                maxConnections = 12,
            ),
        )
        assertEquals(
            false,
            ConnectionLimitsRecommendation.shouldOffer(
                alreadySeen = false,
                isExistingInstall = true,
                minConnections = 4,
                maxConnections = 8,
            ),
        )
        assertEquals(
            false,
            ConnectionLimitsRecommendation.shouldOffer(
                alreadySeen = true,
                isExistingInstall = true,
                minConnections = 25,
                maxConnections = 200,
            ),
        )
        assertEquals(
            false,
            ConnectionLimitsRecommendation.shouldOffer(
                alreadySeen = false,
                isExistingInstall = false,
                minConnections = 25,
                maxConnections = 200,
            ),
        )
    }

    @Test
    fun transientNetworkLossDeferralProtectsActiveNodeFromValidationBlips() {
        val cellularValid = ConnectivitySnapshot(
            available = true,
            validated = true,
            wifi = false,
            metered = true,
            vpn = false,
            networkType = "Cellular",
            activeNetwork = "cell-1",
        )
        val cellularUnvalidated = cellularValid.copy(validated = false)
        assertEquals(
            true,
            shouldDeferTransientNetworkLoss(cellularValid, cellularUnvalidated, nodeActive = true),
        )
        assertEquals(
            false,
            shouldDeferTransientNetworkLoss(cellularValid, cellularUnvalidated, nodeActive = false),
        )
        assertEquals(
            false,
            shouldDeferTransientNetworkLoss(cellularUnvalidated, cellularValid, nodeActive = true),
        )
        assertEquals(
            false,
            shouldDeferTransientNetworkLoss(cellularValid, cellularValid, nodeActive = true),
        )
        assertEquals(
            false,
            shouldDeferTransientNetworkLoss(null, cellularUnvalidated, nodeActive = true),
        )
    }

    @Test
    fun defaultNetworkPolicyAllowsAnyValidatedNetworkAndStillRespectsUnmeteredOnly() {
        val meteredCellular = ConnectivitySnapshot(
            available = true,
            validated = true,
            wifi = false,
            metered = true,
            vpn = false,
            networkType = "Cellular",
            activeNetwork = "net-1",
        )
        val unvalidated = meteredCellular.copy(validated = false)

        val defaultState = NodePolicyState()
        assertEquals(true, defaultState.networkEligible(meteredCellular))
        assertEquals(true, meteredCellular.networkModeAllowed)
        assertEquals("Network mode is allowed", meteredCellular.policyBlockReason())
        assertEquals(false, defaultState.networkEligible(unvalidated))

        val unmeteredState = NodePolicyState(networkData = NetworkDataPolicy.UnmeteredOnly)
        assertEquals(false, unmeteredState.networkEligible(meteredCellular))
        assertEquals(
            "The node is waiting because this network is metered. Network data is set to Unmetered only.",
            meteredCellular.policyBlockReason(NetworkDataPolicy.UnmeteredOnly),
        )
    }

    @Test
    fun clampKeepsValuesInsideFreenetBoundsAndMinAtOrBelowMax() {
        assertEquals(1, ConnectionLimits.Floor)
        assertEquals(2000, ConnectionLimits.Ceiling)
        assertEquals(1, ConnectionLimits.coerce(0))
        assertEquals(2000, ConnectionLimits.coerce(2001))
        assertEquals(Pair(10, 25), ConnectionLimits.clampLoaded(10, 25))
        assertEquals(Pair(25, 25), ConnectionLimits.clampMin(50, 25))
        assertEquals(Pair(10, 10), ConnectionLimits.clampMax(25, 10))
        assertEquals(Pair(25, 25), ConnectionLimits.clampLoaded(50, 25))
        assertEquals(Pair(1, 2000), ConnectionLimits.clampLoaded(0, 5000))
    }

    @Test
    fun networkStatusLabelIsConnectedConnectingOrStopped() {
        assertEquals(
            "Stopped",
            networkStatusLabel(NodePhase.Stopped, NodeMode.Network, 0, false),
        )
        assertEquals(
            "Connecting",
            networkStatusLabel(NodePhase.RunningNetwork, NodeMode.Network, 0, true),
        )
        assertEquals(
            "Connected",
            networkStatusLabel(NodePhase.RunningNetwork, NodeMode.Network, 4, true),
        )
        assertEquals(
            "Paused",
            networkStatusLabel(NodePhase.Paused, NodeMode.Network, 0, true),
        )
        assertEquals(
            "Local",
            networkStatusLabel(NodePhase.RunningLocal, NodeMode.Local, 0, true),
        )
        assertEquals(
            "Gateway only",
            networkStatusLabel(
                NodePhase.RunningNetwork,
                NodeMode.Network,
                0,
                true,
                "Only connected to gateways — no peer-to-peer connections yet",
            ),
        )
        assertEquals(
            "Gateway only",
            networkStatusLabel(
                NodePhase.RunningNetwork,
                NodeMode.Network,
                2,
                true,
                "Only connected to gateways — no peer-to-peer connections yet",
            ),
        )
        assertEquals(
            "Connected",
            networkStatusLabel(
                NodePhase.RunningNetwork,
                NodeMode.Network,
                2,
                true,
                "Connected but NAT traversal is failing",
            ),
        )
    }

    @Test
    fun menuSaysWhyTheNodeIsWaitingAndStaysQuietWhenItIsSimplyOff() {
        assertEquals(
            "The node is waiting because this network is metered. Network data is set to Unmetered only.",
            menuBlockReason(
                NodePhase.Waiting,
                "The node is waiting because this network is metered. Network data is set to Unmetered only.",
                null,
            ),
        )
        assertEquals("paused by the user", menuBlockReason(NodePhase.Paused, "paused by the user", null))
        assertEquals(
            "The node is waiting because there is no network.",
            menuBlockReason(NodePhase.Stopped, "idle", "The node is waiting because there is no network."),
        )
        assertNull(menuBlockReason(NodePhase.Stopped, "The foreground service is not running", null))
        assertNull(menuBlockReason(NodePhase.Unknown, "running", null))
        assertNull(menuBlockReason(NodePhase.Waiting, "  ", null))
        assertNull(
            menuBlockReason(NodePhase.Stopped, "port in use", "port in use", udpPortInUse = true),
        )
    }

    @Test
    fun trafficAndLastUpFormatForTheMenu() {
        assertEquals("0 B", formatTrafficBytes(0))
        assertEquals("512 B", formatTrafficBytes(512))
        assertEquals("1.0 KB", formatTrafficBytes(1024))
        assertEquals("1.5 KB", formatTrafficBytes(1536))
        assertEquals("1.0 MB", formatTrafficBytes(1024L * 1024L))
        assertEquals("never", formatLastUp(1_000L, 0L))
        assertEquals("just now", formatLastUp(10_000L, 9_500L))
    }

    @Test
    fun udpPortInUseAndIdentityRestoreHelpers() {
        val busy = """{"ok":false,"data":null,"error":{"code":"UDP_PORT_IN_USE","message":"UDP port 31337 is already in use. Choose another Custom port, or use Saved or Random."}}"""
        assertEquals(NATIVE_ERROR_UDP_PORT_IN_USE, nativeErrorCode(busy))
        assertEquals(true, isUdpPortInUseResponse(busy))
        assertEquals(false, isUdpPortInUseResponse("""{"ok":false,"error":{"code":"NETWORK_POLICY_BLOCKED","message":"x"}}"""))
        assertEquals(true, identityRestoreSucceeded("Identity restored. Restart the node to use it."))
        assertEquals(false, identityRestoreSucceeded("Could not read the backup file"))
        assertEquals(true, nodeIsLive(NodePhase.RunningNetwork))
        assertEquals(true, nodeIsLive(NodePhase.RunningLocal))
        assertEquals(false, nodeIsLive(NodePhase.Stopped))
        assertEquals(false, nodeIsLive(NodePhase.Paused))
    }

    @Test
    fun riverChatInviteOnlyWhenTheNetworkNodeIsRunning() {
        assertEquals(true, showRiverChatInvite(NodePhase.RunningNetwork, NodeMode.Network))
        assertEquals(false, showRiverChatInvite(NodePhase.Starting, NodeMode.Network))
        assertEquals(false, showRiverChatInvite(NodePhase.Paused, NodeMode.Network))
        assertEquals(false, showRiverChatInvite(NodePhase.Stopped, NodeMode.Network))
        assertEquals(false, showRiverChatInvite(NodePhase.RunningLocal, NodeMode.Local))
        assertEquals("https://freenet.org/quickstart", RIVER_CHAT_INVITE_URL)
    }

    @Test
    fun restartPromptOnlyWhenTheNetworkNodeIsLive() {
        assertEquals(true, networkNodeIsLive(NodePhase.RunningNetwork, NodeMode.Network))
        assertEquals(true, networkNodeIsLive(NodePhase.Starting, NodeMode.Network))
        assertEquals(true, networkNodeIsLive(NodePhase.Stopping, NodeMode.Network))
        assertEquals(false, networkNodeIsLive(NodePhase.RunningLocal, NodeMode.Local))
        assertEquals(false, networkNodeIsLive(NodePhase.Paused, NodeMode.Network))
        assertEquals(false, networkNodeIsLive(NodePhase.Stopped, NodeMode.Network))
    }

    @Test
    fun udpPortSettingsDirtyOnlyWhenModeOrCustomPortChanges() {
        assertEquals(
            false,
            udpPortSettingsAreDirty(UdpPortMode.Saved, 31337, UdpPortMode.Saved, 31337),
        )
        assertEquals(
            true,
            udpPortSettingsAreDirty(UdpPortMode.Random, 31337, UdpPortMode.Saved, 31337),
        )
        assertEquals(
            false,
            udpPortSettingsAreDirty(UdpPortMode.Random, 1, UdpPortMode.Random, 31337),
        )
        assertEquals(
            true,
            udpPortSettingsAreDirty(UdpPortMode.Custom, 55012, UdpPortMode.Custom, 31337),
        )
        assertEquals(1, UdpPorts.coerce(0))
        assertEquals(65535, UdpPorts.coerce(70000))
    }

    @Test
    fun savePeerConnectionsOnlyWhenDraftDiffersFromSaved() {
        assertEquals(false, connectionLimitsAreDirty(10, 25, 10, 25))
        assertEquals(true, connectionLimitsAreDirty(11, 25, 10, 25))
        assertEquals(true, connectionLimitsAreDirty(10, 30, 10, 25))
        assertEquals(false, connectionLimitsAreDirty(50, 25, 25, 25))
    }

    @Test
    fun scheduleTurnsOnForTheChosenMinutesThenWaitsTheChosenHours() {
        assertEquals(1, ConnectionSchedule.coerceHours(0))
        assertEquals(24, ConnectionSchedule.coerceHours(25))
        assertEquals(5, ConnectionSchedule.coerceMinutes(4))
        assertEquals(30, ConnectionSchedule.coerceMinutes(31))
        val start = 1_700_000_000_000L
        val onMs = 5 * 60_000L
        val offMs = 3_600_000L
        assertEquals(
            SchedulePhase.StartWindow,
            schedulePhase(start, 1, 5, 0L, 0L).phase,
        )
        assertEquals(
            SchedulePhase.StayOn,
            schedulePhase(start + 60_000L, 1, 5, start, 0L).phase,
        )
        val afterOn = schedulePhase(start + onMs, 1, 5, start, 0L)
        assertEquals(SchedulePhase.Wait, afterOn.phase)
        assertEquals(start + onMs + offMs, afterOn.transitionAtEpochMs)
        assertEquals(
            SchedulePhase.StartWindow,
            schedulePhase(start + onMs + offMs, 1, 5, 0L, start + onMs).phase,
        )
        val longerWait = schedulePhase(start + onMs + 60_000L, 2, 5, 0L, start + onMs)
        assertEquals(SchedulePhase.Wait, longerWait.phase)
        assertEquals(start + onMs + 2 * offMs, longerWait.transitionAtEpochMs)
        val policy = NodePolicyState(
            power = NodePowerPolicy.Schedule,
            scheduleEveryHours = 1,
            scheduleOnMinutes = 5,
            scheduleWindowStartedEpochMs = start,
        )
        val waiting = scheduleMenuLine(start + 60_000L, policy)
        assertEquals(true, waiting != null && waiting.startsWith("Waiting for a connection until"))
        val connectedAt = start + 4 * 60_000L
        val duringConnected = schedulePhase(start + 6 * 60_000L, 1, 5, start, 0L, connectedAt)
        assertEquals(SchedulePhase.StayOn, duringConnected.phase)
        assertEquals(connectedAt + onMs, duringConnected.transitionAtEpochMs)
        val connectedDone = schedulePhase(connectedAt + onMs, 1, 5, start, 0L, connectedAt)
        assertEquals(SchedulePhase.Wait, connectedDone.phase)
        assertEquals(connectedAt + onMs + offMs, connectedDone.transitionAtEpochMs)
        val stayLine = scheduleMenuLine(
            start + 6 * 60_000L,
            policy.copy(scheduleConnectedSinceEpochMs = connectedAt),
        )
        assertEquals(true, stayLine != null && stayLine.contains("stays on until"))
        assertEquals(null, scheduleMenuLine(start, policy.copy(suspendedByUser = true)))
        assertEquals(false, scheduleConnectNowVisible(start + 60_000L, policy))
        assertEquals(true, scheduleConnectNowVisible(start + onMs, policy))
        assertEquals(
            false,
            scheduleConnectNowVisible(
                start + 6 * 60_000L,
                policy.copy(scheduleConnectedSinceEpochMs = connectedAt),
            ),
        )
        assertEquals(
            false,
            scheduleConnectNowVisible(start + onMs, policy.copy(suspendedByUser = true)),
        )
        assertEquals(
            true,
            scheduleConnectNowVisible(
                start + onMs + 60_000L,
                policy.copy(
                    scheduleWindowStartedEpochMs = 0L,
                    scheduleWindowEndedEpochMs = start + onMs,
                ),
            ),
        )
    }
}
