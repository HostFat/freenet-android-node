package org.freenet.androidnode

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class NodePowerPolicy(val displayName: String, val shortLabel: String) {
    Manual("Manual", "Manual"),
    Always("Always (best effort)", "Always"),
    Schedule("On a schedule", "Schedule"),
    Charging("Charging", "Charging"),
}

enum class NetworkDataPolicy(val displayName: String, val shortLabel: String) {
    UnmeteredOnly("Unmetered only", "Unmetered"),
    AnyValidated("Any validated network", "Any validated"),
}

enum class UdpPortMode(val displayName: String, val shortLabel: String) {
    Saved("Saved", "Saved"),
    Custom("Custom", "Custom"),
    Random("Random", "Random"),
}

internal object UdpPorts {
    const val Floor = 1
    const val Ceiling = 65535
    const val Default = 31337

    fun coerce(value: Int): Int = value.coerceIn(Floor, Ceiling)
}

internal object ConnectionLimits {
    const val Floor = 1
    const val Ceiling = 2000
    const val DefaultMin = 6
    const val DefaultMax = 12

    fun hasHigherThanRecommended(min: Int, max: Int): Boolean =
        min > DefaultMin || max > DefaultMax

    fun coerce(value: Int): Int = value.coerceIn(Floor, Ceiling)

    fun clampLoaded(min: Int, max: Int): Pair<Int, Int> {
        val lo = coerce(min)
        val hi = coerce(max)
        return if (lo <= hi) lo to hi else hi to hi
    }

    fun clampMin(min: Int, max: Int): Pair<Int, Int> {
        val lo = coerce(min)
        val hi = coerce(max)
        return if (lo <= hi) lo to hi else hi to hi
    }

    fun clampMax(min: Int, max: Int): Pair<Int, Int> {
        val lo = coerce(min)
        val hi = coerce(max)
        return if (lo <= hi) lo to hi else hi to hi
    }
}

internal fun networkNodeIsLive(state: NodePhase, mode: NodeMode): Boolean =
    mode == NodeMode.Network && state.isLive

internal fun nodeIsLive(state: NodePhase): Boolean = state.isLive

internal const val RIVER_CHAT_INVITE_URL = "https://freenet.org/quickstart"

internal fun showRiverChatInvite(state: NodePhase, mode: NodeMode): Boolean =
    mode == NodeMode.Network && state == NodePhase.RunningNetwork

internal fun connectionLimitsAreDirty(
    draftMin: Int,
    draftMax: Int,
    savedMin: Int,
    savedMax: Int,
): Boolean {
    val (min, max) = ConnectionLimits.clampLoaded(draftMin, draftMax)
    return min != savedMin || max != savedMax
}

internal fun isGatewayOnlyHint(natHint: String?): Boolean =
    natHint?.contains("gateways", ignoreCase = true) == true

/** Matches the "Connected" status label: network mode with at least one peer. */
internal fun nodeIsConnected(state: NodePhase, peers: Int): Boolean =
    state == NodePhase.RunningNetwork && peers > 0

internal fun shouldRestartForNetworkChange(
    previous: ConnectivitySnapshot?,
    current: ConnectivitySnapshot,
    nodeActive: Boolean,
): Boolean {
    if (previous == null || !nodeActive) return false
    val handleChanged = previous.activeNetwork != null &&
        current.activeNetwork != null &&
        previous.activeNetwork != current.activeNetwork
    return previous.available != current.available ||
        previous.networkType != current.networkType ||
        previous.vpn != current.vpn ||
        handleChanged
}

/**
 * During a network handoff (e.g. Wi-Fi → Cellular), Android often emits a brief
 * unavailable or unvalidated snapshot before the replacement interface comes up.
 * Deferring immediate policy teardown gives the settle timer a chance to observe
 * the replacement network instead of killing an in-progress launch.
 */
internal fun shouldDeferUnvalidatedNetworkDrop(
    networkChanged: Boolean,
    current: ConnectivitySnapshot,
): Boolean = networkChanged && (!current.available || !current.validated)

/**
 * Brief cellular/Wi-Fi validation or availability blips (e.g. 5-15s 4G signal
 * dips on the same interface) should not tear down and restart a running node
 * immediately. Defer policy teardown for a short grace period so the node
 * rides through transient glitches without restarting.
 */
internal fun shouldDeferTransientNetworkLoss(
    previous: ConnectivitySnapshot?,
    current: ConnectivitySnapshot,
    nodeActive: Boolean,
): Boolean {
    if (!nodeActive || previous == null) return false
    if (current.available && current.validated) return false
    return previous.available && previous.validated
}

/**
 * When a prebuilt connectivity restart has been scheduled for a network switch,
 * skip an immediate policy reconcile if the new interface is eligible (or still
 * settling) so the settle timer performs a single clean stop/start instead of
 * triggering a back-to-back double restart.
 */
internal fun shouldSkipImmediateReconcileAfterConnectivityRestart(
    scheduledRestart: Boolean,
    networkChanged: Boolean,
    current: ConnectivitySnapshot,
    policyEligible: Boolean,
): Boolean =
    scheduledRestart && (shouldDeferUnvalidatedNetworkDrop(networkChanged, current) || policyEligible)

/**
 * In automatic mode, retry expected startup failures (including a transient
 * PORT_IN_USE from a slow shutdown) with backoff instead of leaving the
 * controller stuck in Waiting forever.
 */
internal fun shouldScheduleAutomaticRetry(
    expectedFailure: Boolean,
    userRequestedShutdown: Boolean,
): Boolean = expectedFailure && !userRequestedShutdown

/**
 * In Manual mode, if startup fails transiently (e.g. gateway/DNS fetch error)
 * right as connectivity drops or switches interface mid-launch, retry once the
 * new network settles rather than abandoning the user's explicit Start request.
 */
internal fun shouldRetryManualStartAfterNetworkTransition(
    initialConnectivity: ConnectivitySnapshot,
    currentConnectivity: ConnectivitySnapshot,
    expectedFailure: Boolean,
    errorCode: String?,
): Boolean {
    if (!expectedFailure || errorCode == "PORT_IN_USE") return false
    if (!currentConnectivity.available || !currentConnectivity.validated) return true
    return shouldRestartForNetworkChange(
        previous = initialConnectivity,
        current = currentConnectivity,
        nodeActive = true,
    )
}

internal fun isolatedRestartAllowed(attempt: Int, maxAttempts: Int): Boolean =
    attempt < maxAttempts

internal fun networkStatusLabel(
    state: NodePhase,
    mode: NodeMode,
    peers: Int,
    serviceActive: Boolean,
    natHint: String? = null,
): String =
    when {
        !serviceActive || state == NodePhase.Stopped || state == NodePhase.Failed -> "Stopped"
        state == NodePhase.Paused -> "Paused"
        state == NodePhase.Waiting -> "Waiting"
        mode == NodeMode.Local &&
            (state == NodePhase.RunningLocal || state == NodePhase.Starting) ->
            if (state == NodePhase.Starting) "Starting local" else "Local"
        state == NodePhase.Starting || state == NodePhase.Stopping -> "Connecting"
        // peerCount also counts gateway connections, so the dashboard hint wins.
        state == NodePhase.RunningNetwork && isGatewayOnlyHint(natHint) -> "Gateway only"
        nodeIsConnected(state, peers) -> "Connected"
        state == NodePhase.RunningNetwork -> "Connecting"
        else -> state.wire
    }

internal fun menuBlockReason(
    status: NodePhase,
    detail: String,
    lastNetworkError: String?,
    udpPortInUse: Boolean = false,
): String? {
    if (udpPortInUse) return null
    val cleanDetail = detail.trim()
    val cleanError = lastNetworkError?.trim().orEmpty()
    return when (status) {
        NodePhase.Waiting, NodePhase.Paused -> cleanDetail.ifEmpty { null }
        NodePhase.Stopped -> cleanError.ifEmpty { null }
        else -> null
    }
}

internal fun manualStopPolicyNotice(
    state: NodeUiState,
    policies: NodePolicyState,
): String? {
    if (!policies.automatic || !policies.suspendedByUser) return null
    if (state.serviceActive && state.state != NodePhase.Stopped && state.state != NodePhase.Paused) {
        return null
    }
    return "Stopped manually. ${policies.power.shortLabel} is paused until you tap Start."
}

internal fun formatTrafficBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return "%.1f KB".format(java.util.Locale.US, kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return "%.1f MB".format(java.util.Locale.US, mb)
    return "%.2f GB".format(java.util.Locale.US, mb / 1024.0)
}

internal fun formatLastUp(nowMs: Long, lastUpEpochMs: Long): String {
    if (lastUpEpochMs <= 0L) return "never"
    if (nowMs - lastUpEpochMs < 60_000L) return "just now"
    return java.text.DateFormat.getDateTimeInstance(
        java.text.DateFormat.MEDIUM,
        java.text.DateFormat.SHORT,
    ).format(java.util.Date(lastUpEpochMs))
}

internal const val NATIVE_ERROR_UDP_PORT_IN_USE = "UDP_PORT_IN_USE"

internal fun nativeErrorCode(response: String): String? {
    val fromJson = runCatching {
        org.json.JSONObject(response).optJSONObject("error")?.optString("code")
            ?.takeIf { it.isNotBlank() }
    }.getOrNull()
    if (fromJson != null) return fromJson
    return Regex("\"code\"\\s*:\\s*\"([A-Z0-9_]+)\"").find(response)?.groupValues?.get(1)
}

internal fun isUdpPortInUseResponse(response: String): Boolean =
    nativeErrorCode(response) == NATIVE_ERROR_UDP_PORT_IN_USE

internal fun identityRestoreSucceeded(message: String): Boolean =
    message.startsWith("Identity restored")

internal fun udpPortSettingsAreDirty(
    draftMode: UdpPortMode,
    draftPort: Int,
    savedMode: UdpPortMode,
    savedPort: Int,
): Boolean {
    if (draftMode != savedMode) return true
    return draftMode == UdpPortMode.Custom && UdpPorts.coerce(draftPort) != savedPort
}

data class NodePolicyState(
    val power: NodePowerPolicy = NodePowerPolicy.Manual,
    val networkData: NetworkDataPolicy = NetworkDataPolicy.AnyValidated,
    val wifiBandwidth: BandwidthProfile = BandwidthProfile.DefaultWifi,
    val offWifiBandwidth: BandwidthProfile = BandwidthProfile.DefaultOffWifi,
    val treatMeteredWifiAsOffWifi: Boolean = false,
    val suspendedByUser: Boolean = false,
    val minConnections: Int = ConnectionLimits.DefaultMin,
    val maxConnections: Int = ConnectionLimits.DefaultMax,
    val udpPortMode: UdpPortMode = UdpPortMode.Random,
    val udpPort: Int = UdpPorts.Default,
    val startOnBoot: Boolean = false,
    val autoRestartOnCrash: Boolean = false,
    val notifyConnected: Boolean = false,
    val notifyStopped: Boolean = false,
    val notifyUdpBusy: Boolean = true,
    val notifyUpdate: Boolean = true,
    val lastNetworkUpEpochMs: Long = 0L,
    val scheduleEveryHours: Int = ConnectionSchedule.DefaultHours,
    val scheduleOnMinutes: Int = ConnectionSchedule.DefaultMinutes,
    val scheduleWindowStartedEpochMs: Long = 0L,
    val scheduleWindowEndedEpochMs: Long = 0L,
    val scheduleConnectedSinceEpochMs: Long = 0L,
    val minBatteryPercent: Int = BatteryLimits.DefaultMinPercent,
    val pauseOnHot: Boolean = true,
    val screenOffBandwidthSaver: Boolean = ScreenPowerLimits.DefaultBandwidthSaverEnabled,
    val screenOffAutoPauseMinutes: Int = ScreenPowerLimits.DefaultAutoPauseMinutes,
    val verboseCoreLogs: Boolean = false,
    val autoStartOnLink: Boolean = true,
) {
    val automatic: Boolean
        get() = power != NodePowerPolicy.Manual

    val hasNetworkOffProfile: Boolean
        get() = !wifiBandwidth.allowsRunning || !offWifiBandwidth.allowsRunning

    fun powerEligible(charging: Boolean): Boolean = when (power) {
        NodePowerPolicy.Manual -> true
        NodePowerPolicy.Charging -> charging
        NodePowerPolicy.Always -> true
        NodePowerPolicy.Schedule -> true
    }

    internal fun activeBandwidthProfile(connectivity: ConnectivitySnapshot): BandwidthProfile =
        if (connectivity.usesWifiProfile(treatMeteredWifiAsOffWifi)) {
            wifiBandwidth
        } else {
            offWifiBandwidth
        }

    internal fun networkEligible(connectivity: ConnectivitySnapshot): Boolean {
        if (!connectivity.available || !connectivity.validated) return false
        if (networkData == NetworkDataPolicy.UnmeteredOnly && connectivity.metered) return false
        return activeBandwidthProfile(connectivity).allowsRunning
    }

    internal fun networkBlockReason(connectivity: ConnectivitySnapshot): String = when {
        !connectivity.available -> "The node is waiting because there is no network."
        !connectivity.validated -> "The node is waiting because this network has no confirmed internet."
        !activeBandwidthProfile(connectivity).allowsRunning -> {
            if (connectivity.usesWifiProfile(treatMeteredWifiAsOffWifi)) {
                "The node is waiting because On Wi-Fi is set to Off."
            } else if (connectivity.wifi && connectivity.metered && treatMeteredWifiAsOffWifi) {
                "The node is waiting because this Wi-Fi is metered and Off Wi-Fi is set to Off."
            } else {
                "The node is waiting because you are off Wi-Fi and Off Wi-Fi is set to Off."
            }
        }
        networkData == NetworkDataPolicy.UnmeteredOnly && connectivity.metered ->
            connectivity.policyBlockReason(NetworkDataPolicy.UnmeteredOnly)
        else -> "Network mode is allowed"
    }
}

object NodePolicyRepository {
    private const val PREFERENCES_NAME = "node_policies"
    private const val POWER_KEY = "power_policy"
    private const val NETWORK_DATA_KEY = "network_data_policy"
    private const val WIFI_BANDWIDTH_PRESET_KEY = "wifi_bandwidth_preset"
    private const val WIFI_BANDWIDTH_CUSTOM_KEY = "wifi_bandwidth_custom_bps"
    private const val OFF_WIFI_BANDWIDTH_PRESET_KEY = "off_wifi_bandwidth_preset"
    private const val OFF_WIFI_BANDWIDTH_CUSTOM_KEY = "off_wifi_bandwidth_custom_bps"
    private const val TREAT_METERED_WIFI_AS_OFF_WIFI_KEY = "treat_metered_wifi_as_off_wifi"
    private const val SUSPENDED_KEY = "suspended_by_user"
    private const val MIN_CONNECTIONS_KEY = "min_connections"
    private const val MAX_CONNECTIONS_KEY = "max_connections"
    private const val UDP_PORT_MODE_KEY = "udp_port_mode"
    private const val UDP_PORT_KEY = "udp_port"
    private const val START_ON_BOOT_KEY = "start_on_boot"
    private const val AUTO_RESTART_ON_CRASH_KEY = "auto_restart_on_crash"
    private const val NOTIFY_CONNECTED_KEY = "notify_connected"
    private const val NOTIFY_STOPPED_KEY = "notify_stopped"
    private const val NOTIFY_UDP_BUSY_KEY = "notify_udp_busy"
    private const val NOTIFY_UPDATE_KEY = "notify_update"
    private const val LAST_NETWORK_UP_KEY = "last_network_up_ms"
    private const val SCHEDULE_EVERY_HOURS_KEY = "schedule_every_hours"
    private const val SCHEDULE_ON_MINUTES_KEY = "schedule_on_minutes"
    private const val SCHEDULE_WINDOW_STARTED_KEY = "schedule_window_started_ms"
    private const val SCHEDULE_WINDOW_ENDED_KEY = "schedule_window_ended_ms"
    private const val SCHEDULE_CONNECTED_SINCE_KEY = "schedule_connected_since_ms"
    private const val MIN_BATTERY_PERCENT_KEY = "min_battery_percent"
    private const val PAUSE_ON_HOT_KEY = "pause_on_hot"
    private const val SCREEN_OFF_BANDWIDTH_SAVER_KEY = "screen_off_bandwidth_saver"
    private const val SCREEN_OFF_AUTO_PAUSE_MINUTES_KEY = "screen_off_auto_pause_minutes"
    private const val VERBOSE_CORE_LOGS_KEY = "verbose_core_logs"
    private const val AUTO_START_ON_LINK_KEY = "auto_start_on_link"

    private val lock = Any()
    private val mutableState = MutableStateFlow(NodePolicyState())
    val state: StateFlow<NodePolicyState> = mutableState.asStateFlow()

    @Volatile
    private var initialized = false

    fun initialize(context: Context) {
        if (initialized) return
        synchronized(lock) {
            initializeLocked(context)
        }
    }

    private fun initializeLocked(context: Context) {
        if (initialized) return
        val preferences = context.applicationContext.getSharedPreferences(
            PREFERENCES_NAME,
            Context.MODE_PRIVATE,
        )
        val (minConnections, maxConnections) = ConnectionLimits.clampLoaded(
            preferences.getInt(MIN_CONNECTIONS_KEY, ConnectionLimits.DefaultMin),
            preferences.getInt(MAX_CONNECTIONS_KEY, ConnectionLimits.DefaultMax),
        )
        val legacyNetworkData = preferences.getString(NETWORK_DATA_KEY, null)
            ?.let { stored -> enumValues<NetworkDataPolicy>().find { it.name == stored } }
            ?: NetworkDataPolicy.AnyValidated
        val hasStoredProfiles = preferences.contains(WIFI_BANDWIDTH_PRESET_KEY) ||
            preferences.contains(OFF_WIFI_BANDWIDTH_PRESET_KEY)
        val wifiBandwidth = if (hasStoredProfiles) {
            val preset = preferences.getString(WIFI_BANDWIDTH_PRESET_KEY, null)
                ?.let { stored -> enumValues<BandwidthPreset>().find { it.name == stored } }
                ?: BandwidthProfile.DefaultWifi.preset
            val custom = BandwidthLimits.coerce(
                preferences.getLong(WIFI_BANDWIDTH_CUSTOM_KEY, BandwidthLimits.DefaultCustomBytesPerSec),
            )
            BandwidthProfile(preset, custom)
        } else {
            BandwidthProfile.DefaultWifi
        }
        val offWifiBandwidth = if (hasStoredProfiles) {
            val preset = preferences.getString(OFF_WIFI_BANDWIDTH_PRESET_KEY, null)
                ?.let { stored -> enumValues<BandwidthPreset>().find { it.name == stored } }
                ?: BandwidthProfile.DefaultOffWifi.preset
            val custom = BandwidthLimits.coerce(
                preferences.getLong(OFF_WIFI_BANDWIDTH_CUSTOM_KEY, BandwidthLimits.DefaultCustomBytesPerSec),
            )
            BandwidthProfile(preset, custom)
        } else if (legacyNetworkData == NetworkDataPolicy.UnmeteredOnly) {
            BandwidthProfile(BandwidthPreset.Off)
        } else {
            BandwidthProfile.DefaultOffWifi
        }
        val treatMeteredWifiAsOffWifi = if (preferences.contains(TREAT_METERED_WIFI_AS_OFF_WIFI_KEY)) {
            preferences.getBoolean(TREAT_METERED_WIFI_AS_OFF_WIFI_KEY, false)
        } else {
            legacyNetworkData == NetworkDataPolicy.UnmeteredOnly
        }
        val effectiveNetworkData = deriveLegacyNetworkData(offWifiBandwidth, treatMeteredWifiAsOffWifi)
        mutableState.value = NodePolicyState(
            power = preferences.getString(POWER_KEY, null)
                ?.let { stored -> enumValues<NodePowerPolicy>().find { it.name == stored } }
                ?: NodePowerPolicy.Manual,
            networkData = effectiveNetworkData,
            wifiBandwidth = wifiBandwidth,
            offWifiBandwidth = offWifiBandwidth,
            treatMeteredWifiAsOffWifi = treatMeteredWifiAsOffWifi,
            suspendedByUser = preferences.getBoolean(SUSPENDED_KEY, false),
            minConnections = minConnections,
            maxConnections = maxConnections,
            udpPortMode = preferences.getString(UDP_PORT_MODE_KEY, null)
                ?.let { stored -> enumValues<UdpPortMode>().find { it.name == stored } }
                ?: UdpPortMode.Random,
            udpPort = UdpPorts.coerce(
                preferences.getInt(UDP_PORT_KEY, UdpPorts.Default),
            ),
            startOnBoot = preferences.getBoolean(START_ON_BOOT_KEY, false),
            autoRestartOnCrash = preferences.getBoolean(AUTO_RESTART_ON_CRASH_KEY, false),
            notifyConnected = preferences.getBoolean(NOTIFY_CONNECTED_KEY, false),
            notifyStopped = preferences.getBoolean(NOTIFY_STOPPED_KEY, false),
            notifyUdpBusy = preferences.getBoolean(NOTIFY_UDP_BUSY_KEY, true),
            notifyUpdate = preferences.getBoolean(NOTIFY_UPDATE_KEY, true),
            lastNetworkUpEpochMs = preferences.getLong(LAST_NETWORK_UP_KEY, 0L),
            scheduleEveryHours = ConnectionSchedule.coerceHours(
                preferences.getInt(SCHEDULE_EVERY_HOURS_KEY, ConnectionSchedule.DefaultHours),
            ),
            scheduleOnMinutes = ConnectionSchedule.coerceMinutes(
                preferences.getInt(SCHEDULE_ON_MINUTES_KEY, ConnectionSchedule.DefaultMinutes),
            ),
            scheduleWindowStartedEpochMs = preferences.getLong(SCHEDULE_WINDOW_STARTED_KEY, 0L),
            scheduleWindowEndedEpochMs = preferences.getLong(SCHEDULE_WINDOW_ENDED_KEY, 0L),
            scheduleConnectedSinceEpochMs = preferences.getLong(SCHEDULE_CONNECTED_SINCE_KEY, 0L),
            minBatteryPercent = BatteryLimits.sanitize(
                preferences.getInt(MIN_BATTERY_PERCENT_KEY, BatteryLimits.DefaultMinPercent),
            ),
            pauseOnHot = preferences.getBoolean(PAUSE_ON_HOT_KEY, true),
            screenOffBandwidthSaver = preferences.getBoolean(
                SCREEN_OFF_BANDWIDTH_SAVER_KEY,
                ScreenPowerLimits.DefaultBandwidthSaverEnabled,
            ),
            screenOffAutoPauseMinutes = ScreenPowerLimits.sanitizeAutoPauseMinutes(
                preferences.getInt(
                    SCREEN_OFF_AUTO_PAUSE_MINUTES_KEY,
                    ScreenPowerLimits.DefaultAutoPauseMinutes,
                ),
            ),
            verboseCoreLogs = preferences.getBoolean(VERBOSE_CORE_LOGS_KEY, false),
            autoStartOnLink = preferences.getBoolean(AUTO_START_ON_LINK_KEY, true),
        )
        initialized = true
    }

    private inline fun updateLocked(
        context: Context,
        transform: (NodePolicyState) -> NodePolicyState,
    ) {
        synchronized(lock) {
            initializeLocked(context)
            val current = mutableState.value
            val next = transform(current)
            if (next != current) {
                persistLocked(context, next)
            }
        }
    }

    fun setPower(context: Context, power: NodePowerPolicy) {
        updateLocked(context) { current ->
            val enteringSchedule = power == NodePowerPolicy.Schedule && current.power != power
            current.copy(
                power = power,
                suspendedByUser = false,
                scheduleWindowStartedEpochMs = if (enteringSchedule) 0L else current.scheduleWindowStartedEpochMs,
                scheduleWindowEndedEpochMs = if (enteringSchedule) 0L else current.scheduleWindowEndedEpochMs,
                scheduleConnectedSinceEpochMs = if (enteringSchedule) 0L else current.scheduleConnectedSinceEpochMs,
            )
        }
        if (power != NodePowerPolicy.Schedule) NodeScheduleAlarm.cancel(context)
    }

    fun setScheduleEveryHours(context: Context, hours: Int) {
        updateLocked(context) { it.copy(scheduleEveryHours = ConnectionSchedule.coerceHours(hours)) }
    }

    fun setScheduleOnMinutes(context: Context, minutes: Int) {
        updateLocked(context) { it.copy(scheduleOnMinutes = ConnectionSchedule.coerceMinutes(minutes)) }
    }

    fun noteScheduleConnected(context: Context, nowMs: Long): Boolean = synchronized(lock) {
        initializeLocked(context)
        val current = mutableState.value
        if (current.power != NodePowerPolicy.Schedule || current.suspendedByUser) return false
        if (current.scheduleWindowStartedEpochMs <= 0L) return false
        if (current.scheduleConnectedSinceEpochMs > 0L) return false
        val giveUpAt = scheduleOnUntilMs(
            current.scheduleOnMinutes,
            current.scheduleWindowStartedEpochMs,
            connectedSinceMs = 0L,
        )
        if (nowMs >= giveUpAt) return false
        persistLocked(context, current.copy(scheduleConnectedSinceEpochMs = nowMs))
        true
    }

    fun beginScheduleWindow(context: Context, nowMs: Long) {
        updateLocked(context) {
            it.copy(
                scheduleWindowStartedEpochMs = nowMs,
                scheduleWindowEndedEpochMs = 0L,
                scheduleConnectedSinceEpochMs = 0L,
            )
        }
    }

    fun finishScheduleWindow(context: Context, plannedEndMs: Long) {
        updateLocked(context) {
            it.copy(
                scheduleWindowStartedEpochMs = 0L,
                scheduleWindowEndedEpochMs = plannedEndMs,
                scheduleConnectedSinceEpochMs = 0L,
            )
        }
    }

    fun setNetworkData(context: Context, networkData: NetworkDataPolicy) {
        updateLocked(context) { current ->
            when (networkData) {
                NetworkDataPolicy.UnmeteredOnly -> current.copy(
                    networkData = NetworkDataPolicy.UnmeteredOnly,
                    offWifiBandwidth = current.offWifiBandwidth.copy(preset = BandwidthPreset.Off),
                    treatMeteredWifiAsOffWifi = true,
                )
                NetworkDataPolicy.AnyValidated -> current.copy(
                    networkData = NetworkDataPolicy.AnyValidated,
                    offWifiBandwidth = if (current.offWifiBandwidth.allowsRunning) {
                        current.offWifiBandwidth
                    } else {
                        BandwidthProfile.DefaultOffWifi
                    },
                    treatMeteredWifiAsOffWifi = false,
                )
            }
        }
    }

    fun setWifiBandwidth(context: Context, profile: BandwidthProfile) {
        val sanitized = profile.copy(customBytesPerSec = BandwidthLimits.coerce(profile.customBytesPerSec))
        updateLocked(context) { current ->
            current.copy(
                wifiBandwidth = sanitized,
                networkData = deriveLegacyNetworkData(
                    current.offWifiBandwidth,
                    current.treatMeteredWifiAsOffWifi,
                ),
            )
        }
    }

    fun setOffWifiBandwidth(context: Context, profile: BandwidthProfile) {
        val sanitized = profile.copy(customBytesPerSec = BandwidthLimits.coerce(profile.customBytesPerSec))
        updateLocked(context) { current ->
            current.copy(
                offWifiBandwidth = sanitized,
                networkData = deriveLegacyNetworkData(sanitized, current.treatMeteredWifiAsOffWifi),
            )
        }
    }

    fun setTreatMeteredWifiAsOffWifi(context: Context, enabled: Boolean) {
        updateLocked(context) { current ->
            current.copy(
                treatMeteredWifiAsOffWifi = enabled,
                networkData = deriveLegacyNetworkData(current.offWifiBandwidth, enabled),
            )
        }
    }

    private fun deriveLegacyNetworkData(
        offWifiBandwidth: BandwidthProfile,
        treatMeteredWifiAsOffWifi: Boolean,
    ): NetworkDataPolicy = if (!offWifiBandwidth.allowsRunning && treatMeteredWifiAsOffWifi) {
        NetworkDataPolicy.UnmeteredOnly
    } else {
        NetworkDataPolicy.AnyValidated
    }

    fun setMinConnections(context: Context, minConnections: Int) {
        updateLocked(context) { current ->
            val (min, max) = ConnectionLimits.clampMin(minConnections, current.maxConnections)
            current.copy(minConnections = min, maxConnections = max)
        }
    }

    fun setMaxConnections(context: Context, maxConnections: Int) {
        updateLocked(context) { current ->
            val (min, max) = ConnectionLimits.clampMax(current.minConnections, maxConnections)
            current.copy(minConnections = min, maxConnections = max)
        }
    }

    fun setConnectionLimits(context: Context, minConnections: Int, maxConnections: Int) {
        updateLocked(context) { current ->
            val (min, max) = ConnectionLimits.clampLoaded(minConnections, maxConnections)
            current.copy(minConnections = min, maxConnections = max)
        }
    }

    fun setStartOnBoot(context: Context, enabled: Boolean) {
        updateLocked(context) { it.copy(startOnBoot = enabled) }
    }

    fun setAutoRestartOnCrash(context: Context, enabled: Boolean) {
        updateLocked(context) { it.copy(autoRestartOnCrash = enabled) }
    }

    fun setNotifyConnected(context: Context, enabled: Boolean) {
        updateLocked(context) { it.copy(notifyConnected = enabled) }
    }

    fun setNotifyStopped(context: Context, enabled: Boolean) {
        updateLocked(context) { it.copy(notifyStopped = enabled) }
    }

    fun setNotifyUdpBusy(context: Context, enabled: Boolean) {
        updateLocked(context) { it.copy(notifyUdpBusy = enabled) }
    }

    fun setNotifyUpdate(context: Context, enabled: Boolean) {
        updateLocked(context) { it.copy(notifyUpdate = enabled) }
    }

    fun setMinBatteryPercent(context: Context, percent: Int) {
        val sanitized = BatteryLimits.sanitize(percent)
        updateLocked(context) { it.copy(minBatteryPercent = sanitized) }
    }

    fun setPauseOnHot(context: Context, enabled: Boolean) {
        updateLocked(context) { it.copy(pauseOnHot = enabled) }
    }

    fun setScreenOffBandwidthSaver(context: Context, enabled: Boolean) {
        updateLocked(context) { it.copy(screenOffBandwidthSaver = enabled) }
    }

    fun setScreenOffAutoPauseMinutes(context: Context, minutes: Int) {
        val sanitized = ScreenPowerLimits.sanitizeAutoPauseMinutes(minutes)
        updateLocked(context) { it.copy(screenOffAutoPauseMinutes = sanitized) }
    }

    fun setVerboseCoreLogs(context: Context, enabled: Boolean) {
        updateLocked(context) { it.copy(verboseCoreLogs = enabled) }
    }

    fun setAutoStartOnLink(context: Context, enabled: Boolean) {
        updateLocked(context) { it.copy(autoStartOnLink = enabled) }
    }

    fun recordNetworkUp(context: Context) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            initializeLocked(context)
            val current = mutableState.value
            if (now - current.lastNetworkUpEpochMs < LAST_UP_WRITE_INTERVAL_MS) return
            persistLocked(context, current.copy(lastNetworkUpEpochMs = now))
        }
    }

    fun setUdpPortSettings(context: Context, mode: UdpPortMode, port: Int) {
        updateLocked(context) {
            it.copy(
                udpPortMode = mode,
                udpPort = UdpPorts.coerce(port),
            )
        }
    }

    fun setSuspended(context: Context, suspended: Boolean) {
        updateLocked(context) { it.copy(suspendedByUser = suspended) }
    }

    fun stopAutomaticScheduling(context: Context) {
        updateLocked(context) {
            it.copy(
                power = NodePowerPolicy.Manual,
                suspendedByUser = false,
            )
        }
        NodeScheduleAlarm.cancel(context)
    }

    private fun persistLocked(context: Context, next: NodePolicyState) {
        context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(POWER_KEY, next.power.name)
            .putString(NETWORK_DATA_KEY, next.networkData.name)
            .putString(WIFI_BANDWIDTH_PRESET_KEY, next.wifiBandwidth.preset.name)
            .putLong(WIFI_BANDWIDTH_CUSTOM_KEY, next.wifiBandwidth.customBytesPerSec)
            .putString(OFF_WIFI_BANDWIDTH_PRESET_KEY, next.offWifiBandwidth.preset.name)
            .putLong(OFF_WIFI_BANDWIDTH_CUSTOM_KEY, next.offWifiBandwidth.customBytesPerSec)
            .putBoolean(TREAT_METERED_WIFI_AS_OFF_WIFI_KEY, next.treatMeteredWifiAsOffWifi)
            .putBoolean(SUSPENDED_KEY, next.suspendedByUser)
            .putInt(MIN_CONNECTIONS_KEY, next.minConnections)
            .putInt(MAX_CONNECTIONS_KEY, next.maxConnections)
            .putString(UDP_PORT_MODE_KEY, next.udpPortMode.name)
            .putInt(UDP_PORT_KEY, next.udpPort)
            .putBoolean(START_ON_BOOT_KEY, next.startOnBoot)
            .putBoolean(AUTO_RESTART_ON_CRASH_KEY, next.autoRestartOnCrash)
            .putBoolean(NOTIFY_CONNECTED_KEY, next.notifyConnected)
            .putBoolean(NOTIFY_STOPPED_KEY, next.notifyStopped)
            .putBoolean(NOTIFY_UDP_BUSY_KEY, next.notifyUdpBusy)
            .putBoolean(NOTIFY_UPDATE_KEY, next.notifyUpdate)
            .putLong(LAST_NETWORK_UP_KEY, next.lastNetworkUpEpochMs)
            .putInt(SCHEDULE_EVERY_HOURS_KEY, next.scheduleEveryHours)
            .putInt(SCHEDULE_ON_MINUTES_KEY, next.scheduleOnMinutes)
            .putLong(SCHEDULE_WINDOW_STARTED_KEY, next.scheduleWindowStartedEpochMs)
            .putLong(SCHEDULE_WINDOW_ENDED_KEY, next.scheduleWindowEndedEpochMs)
            .putLong(SCHEDULE_CONNECTED_SINCE_KEY, next.scheduleConnectedSinceEpochMs)
            .putInt(MIN_BATTERY_PERCENT_KEY, next.minBatteryPercent)
            .putBoolean(PAUSE_ON_HOT_KEY, next.pauseOnHot)
            .putBoolean(SCREEN_OFF_BANDWIDTH_SAVER_KEY, next.screenOffBandwidthSaver)
            .putInt(SCREEN_OFF_AUTO_PAUSE_MINUTES_KEY, next.screenOffAutoPauseMinutes)
            .putBoolean(VERBOSE_CORE_LOGS_KEY, next.verboseCoreLogs)
            .putBoolean(AUTO_START_ON_LINK_KEY, next.autoStartOnLink)
            .apply()
        mutableState.value = next
    }

    private const val LAST_UP_WRITE_INTERVAL_MS = 60_000L
}

/**
 * One-time recommendation shown only to users who already had the app
 * installed before the 6/12 mobile connection-limit update AND currently have
 * higher limits configured. Never shown on fresh installs and never repeated.
 */
internal object ConnectionLimitsRecommendation {
    private const val PREFS = "connection_limits_recommendation"
    private const val SEEN_KEY = "seen_mobile_6_12_v1"

    internal fun shouldOffer(
        alreadySeen: Boolean,
        isExistingInstall: Boolean,
        minConnections: Int,
        maxConnections: Int,
    ): Boolean =
        !alreadySeen &&
            isExistingInstall &&
            ConnectionLimits.hasHigherThanRecommended(minConnections, maxConnections)

    fun pendingLimits(
        context: Context,
        minConnections: Int,
        maxConnections: Int,
    ): Pair<Int, Int>? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val alreadySeen = prefs.getBoolean(SEEN_KEY, false)
        if (alreadySeen) return null
        val isExistingInstall = AlphaDisclaimerAcceptance.isAccepted(context)
        if (shouldOffer(alreadySeen = false, isExistingInstall, minConnections, maxConnections)) {
            return minConnections to maxConnections
        }
        // Fresh installs (or existing installs already at or below 6/12) are
        // marked seen immediately so the prompt never triggers later.
        markSeen(context)
        return null
    }

    fun markSeen(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(SEEN_KEY, true)
            .apply()
    }
}
