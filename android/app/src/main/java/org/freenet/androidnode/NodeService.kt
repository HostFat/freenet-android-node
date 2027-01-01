package org.freenet.androidnode

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlin.jvm.Volatile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class NodeService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lifecycleMutex = Mutex()
    private val connectivityChannel = Channel<ConnectivitySnapshot>(Channel.CONFLATED)

    private lateinit var nodeNotificationManager: NodeNotificationManager
    private lateinit var connectivityMonitor: AndroidConnectivityMonitor
    private lateinit var batteryManager: BatteryManager
    private var powerManager: PowerManager? = null
    private var thermalListener: Any? = null
    @Volatile
    private var lastBatteryPercent: Int? = null
    @Volatile
    private var lastChargingState: Boolean? = null
    @Volatile
    private var lastThermalStatus: Int = 0
    @Volatile
    private var pausedForBattery = false
    @Volatile
    private var pausedForThermal = false
    @Volatile
    private var screenInteractive = true
    @Volatile
    private var screenOffThrottleActive = false
    @Volatile
    private var pausedForScreenOff = false
    private var screenOffThrottleJob: Job? = null
    private var screenOffPauseJob: Job? = null
    private var transientLossGraceJob: Job? = null
    private val cpuMonitor = ProcessCpuMonitor()
    @Volatile
    private var lastTrafficSent: Long = 0L
    @Volatile
    private var lastTrafficReceived: Long = 0L
    @Volatile
    private var lastConnectivity: ConnectivitySnapshot? = null
    @Volatile
    private var lastValidatedSnapshot: ConnectivitySnapshot? = null
    private var connectivityRestartJob: Job? = null
    private var statusJob: Job? = null
    private var watchdogJob: Job? = null
    @Volatile
    private var isolatedRestartAttempt = 0
    private var foregroundStarted = false
    private var shutdownCompleted = false
    private var serviceInstanceId = 0L
    @Volatile
    private var startedAtElapsedRealtimeMs: Long? = null
    private var latestStartId = 0
    @Volatile
    private var userRequestedShutdown = false
    @Volatile
    private var appInitiatedStop = false
    @Volatile
    private var startInProgress = false
    @Volatile
    private var manualSessionActive = false
    @Volatile
    private var crashRestartAttempt = 0
    private var crashRestartJob: Job? = null
    @Volatile
    private var gatewayRetryAttempt = 0
    private var gatewayRetryJob: Job? = null
    private var scheduleJob: Job? = null
    @Volatile
    private var notifiedConnectedThisRun = false
    @Volatile
    private var lastAppliedUploadCap: Long? = null
    @Volatile
    private var hasAppliedUploadCap = false
    @Volatile
    private var lastDappWatcherConfigJson: String? = null
    private var dappAlertSeq: Int = 0

    private val powerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                Intent.ACTION_BATTERY_CHANGED -> {
                    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                    if (level >= 0 && scale > 0) {
                        lastBatteryPercent = ((level * 100) / scale).coerceIn(0, 100)
                    }
                    val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
                    val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                    val charging = plugged ||
                        status == BatteryManager.BATTERY_STATUS_CHARGING ||
                        status == BatteryManager.BATTERY_STATUS_FULL
                    val previousCharging = lastChargingState
                    lastChargingState = charging
                    if (previousCharging != charging) {
                        handleChargingStateChanged(charging)
                    }
                    val policy = NodePolicyRepository.state.value
                    if (!policy.automatic) return
                    val lowNow = BatteryLimits.isLowBattery(
                        batteryPercent = lastBatteryPercent,
                        isCharging = charging,
                        minPercent = policy.minBatteryPercent,
                        currentlyPausedForBattery = pausedForBattery,
                    )
                    if (previousCharging != charging || lowNow != pausedForBattery) {
                        serviceScope.launch {
                            lifecycleMutex.withLock {
                                reconcilePolicy(latestStartId, explicitStart = manualSessionActive)
                            }
                        }
                    }
                }
                Intent.ACTION_POWER_CONNECTED,
                Intent.ACTION_POWER_DISCONNECTED,
                BatteryManager.ACTION_CHARGING,
                BatteryManager.ACTION_DISCHARGING,
                -> {
                    val charging = batteryManager.isCharging
                    val previousCharging = lastChargingState
                    lastChargingState = charging
                    if (previousCharging != charging) {
                        handleChargingStateChanged(charging)
                    }
                    serviceScope.launch {
                        lifecycleMutex.withLock {
                            reconcilePolicy(latestStartId, explicitStart = manualSessionActive)
                        }
                    }
                }
            }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenInteractive = false
                    refreshScreenOffTimers()
                }
                Intent.ACTION_SCREEN_ON -> {
                    screenInteractive = true
                    val shouldReconcile = screenOffThrottleActive || pausedForScreenOff
                    cancelScreenOffTimers(clearState = true)
                    if (shouldReconcile && !userRequestedShutdown) {
                        ServiceEventLog.record("screen on: restoring normal node state")
                        serviceScope.launch {
                            lifecycleMutex.withLock {
                                reconcilePolicy(latestStartId, explicitStart = manualSessionActive)
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        serviceInstanceId = activeServiceInstance.incrementAndGet()
        Log.i(TAG, "NodeService created instance=$serviceInstanceId")
        NodePolicyRepository.initialize(this)
        nodeNotificationManager = NodeNotificationManager(this)
        nodeNotificationManager.ensureChannel()
        // Android gives a startForegroundService five seconds to call
        // startForeground. Do it before any disk or process work.
        startForeground(
            NodeNotificationManager.NOTIFICATION_ID,
            nodeNotificationManager.build(NodeRepository.state.value),
        )
        foregroundStarted = true
        batteryManager = getSystemService(BatteryManager::class.java)
        powerManager = getSystemService(PowerManager::class.java)
        screenInteractive = powerManager?.isInteractive ?: true
        lastChargingState = batteryManager.isCharging
        lastBatteryPercent = readBatteryPercent()
        lastThermalStatus = BatteryLimits.currentThermalStatus(powerManager)
        DataUsageRepository.initialize(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                lastThermalStatus = status
                val policy = NodePolicyRepository.state.value
                if (!policy.automatic) return@OnThermalStatusChangedListener
                val shouldPause = BatteryLimits.isThermalPaused(
                    thermalStatus = status,
                    pauseOnHot = policy.pauseOnHot,
                    currentlyPausedForThermal = pausedForThermal,
                )
                if (shouldPause != pausedForThermal) {
                    serviceScope.launch {
                        lifecycleMutex.withLock {
                            reconcilePolicy(latestStartId, explicitStart = false)
                        }
                    }
                }
            }
            thermalListener = listener
            runCatching { powerManager?.addThermalStatusListener(listener) }
        }
        serviceScope.launch {
            for (snapshot in connectivityChannel) {
                handleConnectivityChanged(snapshot)
            }
        }
        connectivityMonitor = AndroidConnectivityMonitor(this) { snapshot ->
            connectivityChannel.trySend(snapshot)
        }
        connectivityMonitor.register()
        val powerFilter = IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(BatteryManager.ACTION_CHARGING)
            addAction(BatteryManager.ACTION_DISCHARGING)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(powerReceiver, powerFilter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(powerReceiver, powerFilter)
        }
        val screenFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenReceiver, screenFilter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(screenReceiver, screenFilter)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        Log.i(TAG, "NodeService command action=${intent?.action} startId=$startId")
        if (!AlphaDisclaimerAcceptance.isAccepted(this)) {
            Log.w(TAG, "Rejecting NodeService start until the current alpha disclaimer is accepted")
            shutdownCompleted = true
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_START_NETWORK -> {
                NodePolicyRepository.setSuspended(this, false)
                userRequestedShutdown = false
                manualSessionActive = true
                screenInteractive = powerManager?.isInteractive ?: true
                cancelScreenOffTimers(clearState = true)
                crashRestartAttempt = 0
                crashRestartJob?.cancel()
                crashRestartJob = null
                gatewayRetryAttempt = 0
                gatewayRetryJob?.cancel()
                gatewayRetryJob = null
                notifiedConnectedThisRun = false
                startForegroundController("Evaluating node policies")
                serviceScope.launch {
                    lifecycleMutex.withLock { reconcilePolicy(startId, explicitStart = true) }
                }
            }

            ACTION_RECONCILE_POLICY -> {
                startForegroundController("Evaluating node policies")
                serviceScope.launch {
                    lifecycleMutex.withLock {
                        reconcilePolicy(startId, explicitStart = manualSessionActive)
                    }
                }
            }

            ACTION_STOP -> serviceScope.launch {
                lifecycleMutex.withLock {
                    userRequestedShutdown = true
                    manualSessionActive = false
                    cancelScreenOffTimers(clearState = true)
                    transientLossGraceJob?.cancel()
                    transientLossGraceJob = null
                    crashRestartJob?.cancel()
                    crashRestartJob = null
                    gatewayRetryJob?.cancel()
                    gatewayRetryJob = null
                    gatewayRetryAttempt = 0
                    val policy = NodePolicyRepository.state.value
                    if (policy.automatic) {
                        NodePolicyRepository.setSuspended(this@NodeService, true)
                        NodeScheduleAlarm.cancel(this@NodeService)
                    }
                    shutDownNode(startId, paused = false, keepController = false)
                }
            }

            ACTION_RELOAD_DAPP_ALERTS -> {
                serviceScope.launch {
                    val running = NodeRepository.state.value.state.isRunning
                    withContext(Dispatchers.IO) {
                        syncDappWatcher(running = running, forceReload = true)
                    }
                }
            }

            ACTION_RESTART_NETWORK -> {
                NodePolicyRepository.setSuspended(this, false)
                userRequestedShutdown = false
                manualSessionActive = true
                screenInteractive = powerManager?.isInteractive ?: true
                cancelScreenOffTimers(clearState = true)
                crashRestartAttempt = 0
                crashRestartJob?.cancel()
                crashRestartJob = null
                gatewayRetryAttempt = 0
                gatewayRetryJob?.cancel()
                gatewayRetryJob = null
                notifiedConnectedThisRun = false
                startForegroundImmediately()
                serviceScope.launch {
                    lifecycleMutex.withLock {
                        if (nativeIsActive()) {
                            shutDownNode(
                                startId = startId,
                                keepController = true,
                                waitingDetail = "Restarting the network node",
                            )
                        }
                        reconcilePolicy(startId, explicitStart = true)
                    }
                }
            }

            else -> {
                val policy = NodePolicyRepository.state.value
                if (policy.automatic && !policy.suspendedByUser) {
                    startForegroundController("Restoring the automatic node schedule")
                    serviceScope.launch {
                        lifecycleMutex.withLock { reconcilePolicy(startId, explicitStart = false) }
                    }
                } else {
                    shutdownCompleted = true
                    stopSelfResult(startId)
                }
            }
        }
        val currentPolicy = NodePolicyRepository.state.value
        return if (currentPolicy.automatic && !currentPolicy.suspendedByUser) {
            START_STICKY
        } else {
            START_NOT_STICKY
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        NodeRepository.publishTaskRemoved()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        Log.i(TAG, "NodeService destroyed shutdownCompleted=$shutdownCompleted")
        connectivityMonitor.unregister()
        connectivityChannel.close()
        runCatching { unregisterReceiver(powerReceiver) }
        runCatching { unregisterReceiver(screenReceiver) }
        cancelScreenOffTimers(clearState = true)
        transientLossGraceJob?.cancel()
        transientLossGraceJob = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val listener = thermalListener as? PowerManager.OnThermalStatusChangedListener
            if (listener != null) {
                runCatching { powerManager?.removeThermalStatusListener(listener) }
            }
            thermalListener = null
        }
        DataUsageRepository.flush(this)
        FreenetQuickSettingsTileService.requestUpdate(this)
        crashRestartJob?.cancel()
        gatewayRetryJob?.cancel()
        connectivityRestartJob?.cancel()
        watchdogJob?.cancel()
        scheduleJob?.cancel()
        appInitiatedStop = true
        hasAppliedUploadCap = false
        lastAppliedUploadCap = null
        lastTrafficSent = 0L
        lastTrafficReceived = 0L
        DataUsageRepository.flush(this)
        statusJob?.cancel()
        runCatching { DappWatcherBridge.stopWatcher() }
        lastDappWatcherConfigJson = null
        val dyingInstanceId = serviceInstanceId
        if (!shutdownCompleted && activeServiceInstance.get() == dyingInstanceId) {
            // The backend stop call blocks. Keep it off the main thread so a
            // wedged node cannot turn service destruction into an ANR, and guard
            // with the service instance id so a newer NodeService cannot be
            // stopped or overwritten by a stale shutdown thread.
            Thread({
                if (activeServiceInstance.get() != dyingInstanceId) return@Thread
                val response = NodeBackend.stop().getOrElse {
                    "Service stop error: ${it.message ?: "unknown error"}"
                }
                if (activeServiceInstance.get() != dyingInstanceId) return@Thread
                NodeRepository.publishLifecycleResponse(response)
                val status = runCatching {
                    parseNodeStatus(
                        NodeBackend.status().getOrElse { response },
                    )
                }.getOrElse {
                    NodeStatusSnapshot(NodePhase.Failed, response, 0, null)
                }
                if (activeServiceInstance.get() != dyingInstanceId) return@Thread
                NodeRepository.publishUnexpectedServiceDestruction(status)
            }, "freenet-service-shutdown").start()
        }
        if (foregroundStarted) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
        }
        nodeNotificationManager.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundImmediately() {
        val startedAt = startedAtElapsedRealtimeMs ?: SystemClock.elapsedRealtime()
        startedAtElapsedRealtimeMs = startedAt
        NodeRepository.publishStarting(startedAt, NodeMode.Network)
        ensureForeground()
    }

    private fun startForegroundController(detail: String) {
        if (foregroundStarted) return
        startedAtElapsedRealtimeMs = null
        NodeRepository.publishWaiting(detail)
        ensureForeground()
    }

    private fun ensureForeground() {
        startForeground(
            NodeNotificationManager.NOTIFICATION_ID,
            nodeNotificationManager.build(NodeRepository.state.value),
        )
        foregroundStarted = true
    }

    private suspend fun reconcilePolicy(startId: Int, explicitStart: Boolean) {
        try {
            val policy = NodePolicyRepository.state.value
            val connectivity = connectivityMonitor.currentSnapshot()
            val active = nativeIsActive()

            if (policy.suspendedByUser) {
                gatewayRetryJob?.cancel()
                gatewayRetryJob = null
                if (active) {
                    shutDownNode(
                        startId = startId,
                        paused = false,
                        keepController = false,
                    )
                } else {
                    shutdownCompleted = true
                    finishService(startId)
                }
                return
            }

            if (policy.power == NodePowerPolicy.Schedule) {
                val now = System.currentTimeMillis()
                if (explicitStart) {
                    NodePolicyRepository.beginScheduleWindow(this, now)
                }
                var current = NodePolicyRepository.state.value
                var phase = schedulePhase(
                    now,
                    current.scheduleEveryHours,
                    current.scheduleOnMinutes,
                    current.scheduleWindowStartedEpochMs,
                    current.scheduleWindowEndedEpochMs,
                    current.scheduleConnectedSinceEpochMs,
                )
                if (
                    phase.phase == SchedulePhase.Wait &&
                    current.scheduleWindowStartedEpochMs > 0L
                ) {
                    NodePolicyRepository.finishScheduleWindow(
                        this,
                        scheduleOnUntilMs(
                            current.scheduleOnMinutes,
                            current.scheduleWindowStartedEpochMs,
                            current.scheduleConnectedSinceEpochMs,
                        ),
                    )
                    current = NodePolicyRepository.state.value
                    phase = schedulePhase(
                        now,
                        current.scheduleEveryHours,
                        current.scheduleOnMinutes,
                        current.scheduleWindowStartedEpochMs,
                        current.scheduleWindowEndedEpochMs,
                        current.scheduleConnectedSinceEpochMs,
                    )
                }
                if (phase.phase == SchedulePhase.StartWindow) {
                    NodePolicyRepository.beginScheduleWindow(this, now)
                } else if (phase.phase == SchedulePhase.Wait) {
                    val detail = scheduleMenuLine(now, NodePolicyRepository.state.value)
                        ?: "The node is waiting to connect again."
                    if (active) {
                        shutDownNode(startId, keepController = true, waitingDetail = detail)
                    } else {
                        publishControllerState(detail)
                    }
                    return
                }
            }

            val isCharging = lastChargingState ?: batteryManager.isCharging
            refreshScreenOffTimers()
            val screenOffPaused = !screenInteractive &&
                !isCharging &&
                policy.screenOffAutoPauseMinutes > 0 &&
                pausedForScreenOff &&
                (policy.automatic || manualSessionActive)
            if (screenOffPaused) {
                val reason = ScreenPowerLimits.screenOffPauseReason(policy.screenOffAutoPauseMinutes)
                if (active) {
                    shutDownNode(
                        startId,
                        paused = true,
                        keepController = true,
                        waitingDetail = reason,
                    )
                } else {
                    publishControllerState(reason, paused = true)
                }
                return
            }

            if (policy.automatic && !policy.powerEligible(isCharging)) {
                pausedForBattery = false
                pausedForThermal = false
                val reason = "The node is waiting until the phone is charging."
                if (active) {
                    shutDownNode(startId, keepController = true, waitingDetail = reason)
                } else {
                    publishControllerState(reason)
                }
                return
            }

            if (policy.automatic) {
                val batteryPercent = lastBatteryPercent ?: readBatteryPercent()
                val lowBattery = BatteryLimits.isLowBattery(
                    batteryPercent = batteryPercent,
                    isCharging = isCharging,
                    minPercent = policy.minBatteryPercent,
                    currentlyPausedForBattery = pausedForBattery,
                )
                pausedForBattery = lowBattery
                if (lowBattery) {
                    val reason = BatteryLimits.lowBatteryReason(
                        batteryPercent,
                        policy.minBatteryPercent,
                    )
                    if (active) {
                        shutDownNode(startId, keepController = true, waitingDetail = reason)
                    } else {
                        publishControllerState(reason)
                    }
                    return
                }
                val thermalStatus = BatteryLimits.currentThermalStatus(powerManager)
                    .also { lastThermalStatus = it }
                val thermalPaused = BatteryLimits.isThermalPaused(
                    thermalStatus = thermalStatus,
                    pauseOnHot = policy.pauseOnHot,
                    currentlyPausedForThermal = pausedForThermal,
                )
                pausedForThermal = thermalPaused
                if (thermalPaused) {
                    val reason = BatteryLimits.thermalReason()
                    if (active) {
                        shutDownNode(startId, keepController = true, waitingDetail = reason)
                    } else {
                        publishControllerState(reason)
                    }
                    return
                }
            } else {
                pausedForBattery = false
                pausedForThermal = false
            }

            if (!policy.networkEligible(connectivity)) {
                val reason = policy.networkBlockReason(connectivity)
                if (policy.automatic) {
                    if (active) {
                        shutDownNode(startId, keepController = true, waitingDetail = reason)
                    } else {
                        publishControllerState(reason)
                    }
                } else if (active) {
                    shutDownNode(startId, policyReason = reason)
                } else if (explicitStart) {
                    NodeRepository.publishFailure(reason, "NETWORK_POLICY_BLOCKED: $reason")
                    logControllerDetail(reason)
                    shutdownCompleted = true
                    finishService(startId)
                } else {
                    finishService(startId)
                }
                return
            }

            if (active) {
                syncLiveBandwidthIfNeeded(policy, connectivity)
                return
            }
            if (policy.power == NodePowerPolicy.Manual && !explicitStart && !policy.startOnBoot) {
                shutdownCompleted = true
                finishService(startId)
                return
            }
            startNode(startId, policy = policy)
        } finally {
            armSchedule()
        }
    }

    private fun armSchedule() {
        val previous = scheduleJob
        scheduleJob = null
        previous?.cancel()
        val policy = NodePolicyRepository.state.value
        if (policy.power != NodePowerPolicy.Schedule || policy.suspendedByUser) {
            NodeScheduleAlarm.cancel(this)
            return
        }
        val now = System.currentTimeMillis()
        val phase = schedulePhase(
            now,
            policy.scheduleEveryHours,
            policy.scheduleOnMinutes,
            policy.scheduleWindowStartedEpochMs,
            policy.scheduleWindowEndedEpochMs,
            policy.scheduleConnectedSinceEpochMs,
        )
        val waitMs = (phase.transitionAtEpochMs - now).coerceAtLeast(1_000L)
        NodeScheduleAlarm.set(this, now + waitMs)
        scheduleJob = serviceScope.launch {
            delay(waitMs)
            serviceScope.launch {
                lifecycleMutex.withLock {
                    reconcilePolicy(latestStartId, explicitStart = false)
                }
            }
        }
    }

    private fun handleChargingStateChanged(charging: Boolean) {
        if (charging) {
            val wasThrottledOrPaused = screenOffThrottleActive || pausedForScreenOff
            cancelScreenOffTimers(clearState = true)
            if (wasThrottledOrPaused && !userRequestedShutdown) {
                ServiceEventLog.record("charging started: restoring normal node state")
                serviceScope.launch {
                    lifecycleMutex.withLock {
                        reconcilePolicy(latestStartId, explicitStart = manualSessionActive)
                    }
                }
            }
        } else {
            refreshScreenOffTimers()
        }
    }

    private fun cancelScreenOffTimers(clearState: Boolean) {
        screenOffThrottleJob?.cancel()
        screenOffThrottleJob = null
        screenOffPauseJob?.cancel()
        screenOffPauseJob = null
        if (clearState) {
            screenOffThrottleActive = false
            pausedForScreenOff = false
        }
    }

    private fun refreshScreenOffTimers() {
        val policy = NodePolicyRepository.state.value
        val isCharging = lastChargingState ?: batteryManager.isCharging
        if (screenInteractive || isCharging || userRequestedShutdown) {
            cancelScreenOffTimers(clearState = true)
            return
        }
        if (!policy.screenOffBandwidthSaver) {
            screenOffThrottleJob?.cancel()
            screenOffThrottleJob = null
            screenOffThrottleActive = false
        } else if (!screenOffThrottleActive && screenOffThrottleJob?.isActive != true) {
            screenOffThrottleJob = serviceScope.launch {
                delay(ScreenPowerLimits.ThrottleDelayMs)
                val currentPolicy = NodePolicyRepository.state.value
                val chargingNow = lastChargingState ?: batteryManager.isCharging
                if (
                    !screenInteractive &&
                    !chargingNow &&
                    currentPolicy.screenOffBandwidthSaver &&
                    !userRequestedShutdown
                ) {
                    screenOffThrottleActive = true
                    ServiceEventLog.record(
                        "screen-off saver active: throttling upload cap to " +
                            BandwidthLimits.formatSpeed(ScreenPowerLimits.ThrottleUploadCapBytesPerSec),
                    )
                    lifecycleMutex.withLock {
                        reconcilePolicy(latestStartId, explicitStart = manualSessionActive)
                    }
                }
            }
        }
        val pauseMinutes = policy.screenOffAutoPauseMinutes
        if (pauseMinutes <= 0) {
            screenOffPauseJob?.cancel()
            screenOffPauseJob = null
            pausedForScreenOff = false
        } else if (!pausedForScreenOff && screenOffPauseJob?.isActive != true) {
            screenOffPauseJob = serviceScope.launch {
                delay(pauseMinutes * 60_000L)
                val currentPolicy = NodePolicyRepository.state.value
                val chargingNow = lastChargingState ?: batteryManager.isCharging
                if (
                    !screenInteractive &&
                    !chargingNow &&
                    currentPolicy.screenOffAutoPauseMinutes > 0 &&
                    !userRequestedShutdown
                ) {
                    pausedForScreenOff = true
                    ServiceEventLog.record(
                        "screen-off auto-pause triggered after ${currentPolicy.screenOffAutoPauseMinutes}m",
                    )
                    lifecycleMutex.withLock {
                        reconcilePolicy(latestStartId, explicitStart = manualSessionActive)
                    }
                }
            }
        }
    }

    private fun computeEffectiveUploadCap(
        policy: NodePolicyState,
        connectivity: ConnectivitySnapshot,
    ): Long? {
        val baseCap = policy.activeBandwidthProfile(connectivity).uploadCapBytesPerSec
        val isCharging = lastChargingState ?: batteryManager.isCharging
        return ScreenPowerLimits.effectiveUploadCap(
            baseCapBytesPerSec = baseCap,
            screenOffThrottleActive = screenOffThrottleActive,
            isCharging = isCharging,
            saverEnabled = policy.screenOffBandwidthSaver,
        )
    }

    private suspend fun syncLiveBandwidthIfNeeded(
        policy: NodePolicyState,
        connectivity: ConnectivitySnapshot,
    ) {
        val baseCap = policy.activeBandwidthProfile(connectivity).uploadCapBytesPerSec
        val desiredCap = computeEffectiveUploadCap(policy, connectivity)
        if (hasAppliedUploadCap && desiredCap == lastAppliedUploadCap) return
        val result = withContext(Dispatchers.IO) {
            ConfigToml.syncBandwidthLimitToFile(this@NodeService, baseCap)
            BandwidthApi.applyLiveUploadCap(desiredCap)
        }
        if (result.isSuccess) {
            lastAppliedUploadCap = desiredCap
            hasAppliedUploadCap = true
            ServiceEventLog.record("live upload cap applied: ${desiredCap ?: "unlimited"}")
        } else {
            hasAppliedUploadCap = false
            ServiceEventLog.record(
                "live upload cap deferred (${desiredCap ?: "unlimited"}): " +
                    "${result.exceptionOrNull()?.message ?: "unknown"}",
            )
        }
    }

    private suspend fun startNode(
        startId: Int,
        policy: NodePolicyState = NodePolicyState(),
    ) {
        shutdownCompleted = false
        startInProgress = true
        try {
            val connectivity = connectivityMonitor.currentSnapshot()
            if (!policy.networkEligible(connectivity)) {
                val detail = policy.networkBlockReason(connectivity)
                if (policy.automatic) {
                    publishControllerState(detail)
                } else {
                    NodeRepository.publishFailure(detail, "NETWORK_POLICY_BLOCKED: $detail")
                    logControllerDetail(detail)
                    shutdownCompleted = true
                    finishService(startId)
                }
                return
            }
            val activeProfile = policy.activeBandwidthProfile(connectivity)
            val baseUploadCap = activeProfile.uploadCapBytesPerSec
            val effectiveUploadCap = computeEffectiveUploadCap(policy, connectivity)
            lastAppliedUploadCap = baseUploadCap
            hasAppliedUploadCap = effectiveUploadCap == baseUploadCap
            if (connectivity.available && connectivity.validated) {
                lastValidatedSnapshot = connectivity
            }
            lastTrafficSent = 0L
            lastTrafficReceived = 0L
            val startedAt = SystemClock.elapsedRealtime()
            startedAtElapsedRealtimeMs = startedAt
            NodeRepository.publishStarting(startedAt, NodeMode.Network)
            FreenetQuickSettingsTileService.requestUpdate(this)
            getSharedPreferences(NodeBackup.PREFS, MODE_PRIVATE).edit()
                .putBoolean("was_active", true)
                .apply()
            nodeNotificationManager.update(NodeRepository.state.value)
            val response = withContext(Dispatchers.IO) {
                if (BuildConfig.PREBUILT_NODE && NodeBackup.needsBackup(this@NodeService)) {
                    PrebuiltNodeProcess.killOrphan(this@NodeService)
                    val backup = NodeBackup.backup(this@NodeService)
                    NodeBackend.appendInfoLog(
                        backup?.let { "backup written ${it.name}" } ?: "backup skipped",
                    )
                }
                val configJson = androidNodeConfigJson(
                    this@NodeService,
                    connectivity,
                    policy.networkData,
                    policy.minConnections,
                    policy.maxConnections,
                    policy.udpPortMode,
                    policy.udpPort,
                    uploadCapBytesPerSec = baseUploadCap,
                    verboseCoreLogs = policy.verboseCoreLogs,
                )
                NodeBackend.appendInfoLog("NodeService starting network node")
                val result = NodeBackend.startNetwork(this@NodeService, configJson)
                val raw = result.getOrElse {
                    "Start error: ${it.message ?: "unknown error"}"
                }
                val startOk = result.isSuccess && responseIsSuccessful(raw)
                val failureNote = nativeErrorCode(raw) ?: result.exceptionOrNull()?.message ?: "none"
                NodeBackend.appendInfoLog("NodeService start result ok=$startOk error=$failureNote")
                raw
            }
            NodeRepository.publishLifecycleResponse(response)
            if (!responseIsSuccessful(response)) {
                val startStatus = parseNodeStatus(response)
                if (isUdpPortInUseResponse(response)) {
                    NodeRepository.publishUdpPortInUse(startStatus.detail, response)
                    if (policy.notifyUdpBusy) {
                        nodeNotificationManager.notifyUdpBusy(startStatus.detail)
                    }
                    shutdownCompleted = true
                    finishService(startId)
                    return
                }
                if (startStatus.state !in ACTIVE_NATIVE_STATES) {
                    val errorCode = nativeErrorCode(response)
                    val policyBlocked = errorCode == "NETWORK_POLICY_BLOCKED"
                    val expectedFailure = errorCode == "PORT_IN_USE" ||
                        isExpectedStartFailure(startStatus.detail)
                    if (shouldOfferCrashReport(
                            udpPortInUse = false,
                            policyBlocked = policyBlocked,
                            userRequestedShutdown = userRequestedShutdown,
                            expectedFailure = expectedFailure,
                        )
                    ) {
                        CrashReportOffer.note(this, startStatus.detail, formatServiceReportLogs())
                    }
                    if (
                        !policyBlocked &&
                        !expectedFailure &&
                        policy.autoRestartOnCrash &&
                        !userRequestedShutdown &&
                        crashRestartAttempt < MAX_CRASH_RESTARTS
                    ) {
                        scheduleCrashRestart()
                        return
                    }
                    if (policy.automatic) {
                        if (shouldScheduleAutomaticRetry(expectedFailure, userRequestedShutdown)) {
                            scheduleGatewayRetry(startStatus.detail)
                        } else {
                            publishControllerState(startStatus.detail)
                        }
                    } else if (
                        !userRequestedShutdown &&
                        shouldRetryManualStartAfterNetworkTransition(
                            initialConnectivity = connectivity,
                            currentConnectivity = connectivityMonitor.currentSnapshot(),
                            expectedFailure = expectedFailure,
                            errorCode = errorCode,
                        )
                    ) {
                        ServiceEventLog.record("retrying startup after mid-launch network change")
                        publishControllerState("Network changed during startup; retrying…")
                        scheduleConnectivityRestart()
                    } else {
                        NodeRepository.publishFailure(startStatus.detail, response)
                        if (policy.notifyStopped) {
                            nodeNotificationManager.notifyStopped(startStatus.detail)
                        }
                        shutdownCompleted = true
                        finishService(startId)
                    }
                    return
                }
            }
            crashRestartAttempt = 0
            gatewayRetryAttempt = 0
            gatewayRetryJob?.cancel()
            gatewayRetryJob = null
            appInitiatedStop = false
            beginStatusUpdates()
            // If the active interface changed while startup was running (e.g. Wi-Fi -> Cellular
            // during gateway fetch or process spawn), schedule a clean restart on the new network.
            val postStartConnectivity = connectivityMonitor.currentSnapshot()
            if (BuildConfig.PREBUILT_NODE &&
                !userRequestedShutdown &&
                shouldRestartForNetworkChange(connectivity, postStartConnectivity, nodeActive = true)
            ) {
                ServiceEventLog.record(
                    "network changed during startup " +
                        "${connectivity.networkType} -> ${postStartConnectivity.networkType}; scheduling restart",
                )
                scheduleConnectivityRestart()
            } else {
                val currentJob = coroutineContext[Job]
                if (connectivityRestartJob !== currentJob) {
                    connectivityRestartJob?.cancel()
                    connectivityRestartJob = null
                }
            }
            // A start that stays isolated usually means a stale child process
            // or a NAT mapping that did not survive an interface change.
            val currentJob = coroutineContext[Job]
            if (watchdogJob !== currentJob) {
                watchdogJob?.cancel()
            }
            watchdogJob = serviceScope.launch {
                delay(90_000)
                val current = NodeRepository.state.value
                val isolated = current.peers == 0 || isGatewayOnlyHint(current.natHint)
                if (!userRequestedShutdown &&
                    isolated &&
                    nativeIsActive() &&
                    isolatedRestartAllowed(isolatedRestartAttempt, MAX_ISOLATED_RESTARTS)
                ) {
                    isolatedRestartAttempt += 1
                    ServiceEventLog.record(
                        "watchdog restart peers=${current.peers} isolated=$isolated " +
                            "attempt=$isolatedRestartAttempt",
                    )
                    NodeRepository.publishStopping(
                        if (current.peers == 0) {
                            "No peers after startup; restarting"
                        } else {
                            "Only gateways after startup; restarting"
                        },
                    )
                    lifecycleMutex.withLock {
                        if (!userRequestedShutdown) {
                            shutDownNode(
                                latestStartId,
                                keepController = true,
                                waitingDetail = "Restarting after an isolated start",
                            )
                            reconcilePolicy(latestStartId, explicitStart = manualSessionActive)
                        }
                    }
                }
            }
        } finally {
            startInProgress = false
        }
    }

    private suspend fun scheduleConnectivityRestart() {
        val currentJob = coroutineContext[Job]
        if (connectivityRestartJob !== currentJob) {
            connectivityRestartJob?.cancel()
        }
        connectivityRestartJob = serviceScope.launch {
            try {
                delay(CONNECTIVITY_SETTLE_MS)
                if (connectivityMonitor.currentSnapshot().let { !it.available || !it.validated }) {
                    delay((TRANSIENT_NETWORK_LOSS_GRACE_MS - CONNECTIVITY_SETTLE_MS).coerceAtLeast(0L))
                }
                lifecycleMutex.withLock {
                    if (userRequestedShutdown) return@withLock
                    val latest = connectivityMonitor.currentSnapshot()
                    val policy = NodePolicyRepository.state.value
                    if (!latest.available || !latest.validated) {
                        ServiceEventLog.record("network not validated after grace; reconciling policy")
                        reconcilePolicy(latestStartId, explicitStart = false)
                        return@withLock
                    }
                    if (!policy.networkEligible(latest)) {
                        ServiceEventLog.record("network ineligible after settle; reconciling policy")
                        reconcilePolicy(latestStartId, explicitStart = false)
                        return@withLock
                    }
                    ServiceEventLog.record("restarting after a network change (${latest.networkType})")
                    if (nativeIsActive()) {
                        shutDownNode(
                            latestStartId,
                            keepController = true,
                            waitingDetail = "Restarting after a network change",
                        )
                    }
                    reconcilePolicy(latestStartId, explicitStart = manualSessionActive)
                }
            } finally {
                if (connectivityRestartJob === coroutineContext[Job]) {
                    connectivityRestartJob = null
                }
            }
        }
    }

    private fun scheduleTransientLossGrace() {
        if (transientLossGraceJob?.isActive == true) return
        transientLossGraceJob = serviceScope.launch {
            try {
                delay(TRANSIENT_NETWORK_LOSS_GRACE_MS)
                lifecycleMutex.withLock {
                    if (userRequestedShutdown) return@withLock
                    val latest = connectivityMonitor.currentSnapshot()
                    if (latest.available && latest.validated) return@withLock
                    ServiceEventLog.record(
                        "network still unvalidated after ${TRANSIENT_NETWORK_LOSS_GRACE_MS / 1_000}s; reconciling policy",
                    )
                    reconcilePolicy(latestStartId, explicitStart = manualSessionActive)
                }
            } finally {
                if (transientLossGraceJob === coroutineContext[Job]) {
                    transientLossGraceJob = null
                }
            }
        }
    }

    private suspend fun handleConnectivityChanged(snapshot: ConnectivitySnapshot) {
        val previous = lastConnectivity
        lastConnectivity = snapshot
        val response = withContext(Dispatchers.IO) {
            NodeBackend.updateConnectivity(snapshot.toJson()).getOrElse {
                "Connectivity update error: ${it.message ?: "unknown error"}"
            }
        }
        NodeRepository.publishConnectivity(snapshot, response)
        val nodeActive = nativeIsActive()
        val nodeActiveOrStarting = nodeActive || startInProgress || manualSessionActive
        val priorValidated = lastValidatedSnapshot
        if (snapshot.available && snapshot.validated) {
            transientLossGraceJob?.cancel()
            transientLossGraceJob = null
            // If we were waiting out a brief offline/unvalidated glitch and the
            // exact same interface recovered while the node is still alive,
            // cancel the pending restart and let the node keep running.
            if (
                nodeActive &&
                connectivityRestartJob?.isActive == true &&
                priorValidated != null &&
                !shouldRestartForNetworkChange(priorValidated, snapshot, nodeActive = true)
            ) {
                connectivityRestartJob?.cancel()
                connectivityRestartJob = null
                lastValidatedSnapshot = snapshot
                ServiceEventLog.record(
                    "network recovered on same interface (${snapshot.networkType}); skipped restart",
                )
                lifecycleMutex.withLock {
                    reconcilePolicy(latestStartId, explicitStart = manualSessionActive)
                }
                return
            }
            lastValidatedSnapshot = snapshot
        }
        val networkChanged = shouldRestartForNetworkChange(previous, snapshot, nodeActiveOrStarting)
        ServiceEventLog.record(
            "network ${previous?.networkType}/${previous?.validated}/${previous?.metered} -> " +
                "${snapshot.networkType}/${snapshot.validated}/${snapshot.metered} " +
                "active=$nodeActive starting=$startInProgress restart=$networkChanged",
        )
        if (BuildConfig.PREBUILT_NODE &&
            !networkChanged &&
            !userRequestedShutdown &&
            shouldDeferTransientNetworkLoss(previous, snapshot, nodeActive)
        ) {
            ServiceEventLog.record(
                "transient validation loss on ${snapshot.networkType}; deferring teardown ${TRANSIENT_NETWORK_LOSS_GRACE_MS / 1_000}s",
            )
            scheduleTransientLossGrace()
            return
        }
        if (BuildConfig.PREBUILT_NODE &&
            networkChanged &&
            !userRequestedShutdown
        ) {
            val policy = NodePolicyRepository.state.value
            val handoffInProgress = !snapshot.available || !snapshot.validated
            val policyEligible = policy.networkEligible(snapshot)
            var scheduledRestart = false
            if (handoffInProgress || policyEligible) {
                // The process has no connectivity callback. Wait for the new
                // network to settle, then restart it on the current interface.
                scheduleConnectivityRestart()
                scheduledRestart = true
            } else {
                connectivityRestartJob?.cancel()
                connectivityRestartJob = null
            }
            if (
                shouldSkipImmediateReconcileAfterConnectivityRestart(
                    scheduledRestart = scheduledRestart,
                    networkChanged = networkChanged,
                    current = snapshot,
                    policyEligible = policyEligible,
                )
            ) {
                return
            }
        }
        lifecycleMutex.withLock {
            reconcilePolicy(latestStartId, explicitStart = manualSessionActive)
        }
    }

    private data class NotificationKey(
        val state: NodePhase,
        val peers: Int,
        val gatewayOnly: Boolean,
        val detail: String,
    )

    private fun beginStatusUpdates() {
        statusJob?.cancel()
        cpuMonitor.reset()
        statusJob = serviceScope.launch(Dispatchers.IO) {
            var lastNotificationKey: NotificationKey? = null
            var natTick = 0
            var lastDashboardPoll = 0L
            var cpuBaselineCaptured = false
            var cpuSamplesLogged = 0
            var lastCpuSampleAt = 0L
            while (isActive) {
                val response = NodeBackend.status().getOrElse {
                    "Status error: ${it.message ?: "unknown error"}"
                }
                var state = NodeRepository.publishNativeStatus(
                    response = response,
                    serviceActive = true,
                    startedAtElapsedRealtimeMs = startedAtElapsedRealtimeMs,
                )
                if (state.state == NodePhase.RunningNetwork) {
                    NodePolicyRepository.recordNetworkUp(this@NodeService)
                    crashRestartAttempt = 0
                    natTick += 1
                    val now = SystemClock.elapsedRealtime()
                    if (natTick == 1) {
                        serviceScope.launch {
                            UpdateCheckRepository.checkAutomatic(
                                this@NodeService,
                                NodeRepository.state.value.highestSeenPeerVersion,
                            )
                        }
                    }
                    if (natTick == 1 || !hasAppliedUploadCap) {
                        val currentPolicy = NodePolicyRepository.state.value
                        val currentConn = connectivityMonitor.currentSnapshot()
                        if (currentPolicy.networkEligible(currentConn)) {
                            syncLiveBandwidthIfNeeded(currentPolicy, currentConn)
                        }
                    }
                    val uiForeground = NodeRepository.uiForeground
                    val screenInteractiveNow = powerManager?.isInteractive ?: true
                    screenInteractive = screenInteractiveNow
                    val hasActiveDappAlerts = lastDappWatcherConfigJson != null
                    val (_, dashboardPollIntervalMs) = statusPollIntervals(
                        uiForeground = uiForeground,
                        screenInteractive = screenInteractiveNow,
                        hasActiveDappAlerts = hasActiveDappAlerts,
                    )
                    if (!cpuBaselineCaptured) {
                        cpuMonitor.sampleAndFormat(
                            nodePid = NodeBackend.currentProcessPid(),
                            peers = state.peers,
                            screenInteractive = screenInteractiveNow,
                            isCharging = lastChargingState ?: batteryManager.isCharging,
                            effectiveUploadCapBytesPerSec = computeEffectiveUploadCap(
                                NodePolicyRepository.state.value,
                                connectivityMonitor.currentSnapshot(),
                            ),
                            nowElapsedMs = now,
                        )
                        cpuBaselineCaptured = true
                        lastCpuSampleAt = now
                    } else {
                        val cpuInterval = if (cpuSamplesLogged == 0) {
                            FIRST_CPU_TELEMETRY_DELAY_MS
                        } else {
                            CPU_TELEMETRY_INTERVAL_MS
                        }
                        if (now - lastCpuSampleAt >= cpuInterval) {
                            val telemetry = cpuMonitor.sampleAndFormat(
                                nodePid = NodeBackend.currentProcessPid(),
                                peers = state.peers,
                                screenInteractive = screenInteractiveNow,
                                isCharging = lastChargingState ?: batteryManager.isCharging,
                                effectiveUploadCapBytesPerSec = computeEffectiveUploadCap(
                                    NodePolicyRepository.state.value,
                                    connectivityMonitor.currentSnapshot(),
                                ),
                                nowElapsedMs = now,
                            )
                            if (telemetry != null) {
                                ServiceEventLog.record(telemetry)
                                cpuSamplesLogged += 1
                            }
                            lastCpuSampleAt = now
                        }
                    }
                    if (BuildConfig.PREBUILT_NODE) {
                        if (now - lastDashboardPoll >= dashboardPollIntervalMs || natTick == 1) {
                            lastDashboardPoll = now
                            DashboardStatus.read()?.let { counts ->
                                recordTrafficDelta(counts.bytesSent, counts.bytesReceived)
                                NodeRepository.publishDashboardCounts(
                                    connections = counts.connections,
                                    peers = counts.peers,
                                    bytesSent = counts.bytesSent,
                                    bytesReceived = counts.bytesReceived,
                                )
                                NodeRepository.publishNatHint(counts.natHint)
                                state = NodeRepository.state.value
                            }
                        }
                    } else {
                        recordTrafficDelta(state.bytesSent, state.bytesReceived)
                        if (natTick == 1 || now - lastDashboardPoll >= dashboardPollIntervalMs) {
                            lastDashboardPoll = now
                            NodeRepository.publishNatHint(DashboardHints.natHint())
                            state = NodeRepository.state.value
                        }
                    }
                    if (state.peers > 0) {
                        if (!isGatewayOnlyHint(state.natHint)) {
                            isolatedRestartAttempt = 0
                        }
                        val stamped = NodePolicyRepository.noteScheduleConnected(
                            this@NodeService,
                            System.currentTimeMillis(),
                        )
                        if (stamped) {
                            withContext(Dispatchers.Main.immediate) { armSchedule() }
                        }
                        if (!notifiedConnectedThisRun &&
                            natTick > 1 &&
                            !isGatewayOnlyHint(state.natHint)
                        ) {
                            notifiedConnectedThisRun = true
                            if (NodePolicyRepository.state.value.notifyConnected) {
                                nodeNotificationManager.notifyConnected(state.peers)
                            }
                        }
                    }
                    if (natTick == 1) {
                        syncDappWatcher(running = true, forceReload = false)
                    }
                    if (lastDappWatcherConfigJson != null) {
                        val alerts = DappWatcherBridge.pollAlerts()
                        for (alert in alerts) {
                            dappAlertSeq = (dappAlertSeq + 1) % 64
                            nodeNotificationManager.notifyDappAlert(
                                alertId = NodeNotificationManager.DAPP_ALERT_BASE_ID + dappAlertSeq,
                                title = alert.title,
                                text = alert.body,
                                openUrl = alert.openUrl,
                                urgent = alert.urgent,
                            )
                        }
                    }
                } else {
                    natTick = 0
                    NodeRepository.publishNatHint(null)
                    if (lastDappWatcherConfigJson != null) {
                        withContext(Dispatchers.IO) {
                            syncDappWatcher(running = false, forceReload = false)
                        }
                    }
                }
                if (
                    (state.state == NodePhase.Stopped || state.state == NodePhase.Failed) &&
                    !userRequestedShutdown
                ) {
                    serviceScope.launch {
                        lifecycleMutex.withLock { handleUnexpectedNativeStop() }
                    }
                    return@launch
                }
                val notificationKey = NotificationKey(
                    state = state.state,
                    peers = state.peers,
                    gatewayOnly = isGatewayOnlyHint(state.natHint),
                    detail = if (state.state == NodePhase.Waiting || state.state == NodePhase.Paused) {
                        state.detail
                    } else {
                        ""
                    },
                )
                if (notificationKey != lastNotificationKey) {
                    nodeNotificationManager.update(state)
                    FreenetQuickSettingsTileService.requestUpdate(this@NodeService)
                    lastNotificationKey = notificationKey
                }
                val pollDelay = if (state.state == NodePhase.Starting) {
                    STARTUP_POLL_INTERVAL_MS
                } else {
                    statusPollIntervals(
                        uiForeground = NodeRepository.uiForeground,
                        screenInteractive = powerManager?.isInteractive ?: true,
                        hasActiveDappAlerts = lastDappWatcherConfigJson != null,
                    ).first
                }
                delay(pollDelay)
            }
        }
    }

    private suspend fun shutDownNode(
        startId: Int,
        paused: Boolean = false,
        policyReason: String? = null,
        keepController: Boolean = false,
        waitingDetail: String? = null,
    ) {
        appInitiatedStop = true
        hasAppliedUploadCap = false
        lastAppliedUploadCap = null
        lastTrafficSent = 0L
        lastTrafficReceived = 0L
        DataUsageRepository.flush(this)
        getSharedPreferences(NodeBackup.PREFS, MODE_PRIVATE).edit()
            .putBoolean("was_active", false)
            .apply()
        if (!keepController) {
            manualSessionActive = false
        }
        val currentJob = coroutineContext[Job]
        if (connectivityRestartJob !== currentJob) {
            connectivityRestartJob?.cancel()
            connectivityRestartJob = null
        }
        if (watchdogJob !== currentJob) {
            watchdogJob?.cancel()
            watchdogJob = null
        }
        statusJob?.cancelAndJoin()
        statusJob = null
        withContext(Dispatchers.IO) { syncDappWatcher(running = false, forceReload = false) }
        if (!nativeIsActive()) {
            shutdownCompleted = true
            if (keepController) {
                publishControllerState(waitingDetail ?: "Waiting for node policy", paused)
            } else {
                val status = withContext(Dispatchers.IO) {
                    nativeStatus("Native node was already stopped")
                }
                if (paused) {
                    NodeRepository.publishPaused(status, "Native node was already stopped")
                } else {
                    NodeRepository.publishStopped(status, "Native node was already stopped")
                }
                finishService(startId)
            }
            return
        }

        NodeRepository.publishStopping()
        val response = withContext(Dispatchers.IO) {
            NodeBackend.stop().getOrElse {
                "Stop error: ${it.message ?: "unknown error"}"
            }
        }
        NodeRepository.publishLifecycleResponse(response)

        val deadline = SystemClock.elapsedRealtime() + SHUTDOWN_TIMEOUT_MS
        var finalStatus = NodeStatusSnapshot(NodePhase.Stopping, "Waiting for native shutdown", 0, null)
        while (SystemClock.elapsedRealtime() < deadline) {
            val statusResponse = withContext(Dispatchers.IO) {
                NodeBackend.status().getOrElse { response }
            }
            finalStatus = runCatching { parseNodeStatus(statusResponse) }
                .getOrElse { NodeStatusSnapshot(NodePhase.Failed, it.message ?: statusResponse, 0, null) }
            NodeRepository.publishNativeStatus(
                response = statusResponse,
                serviceActive = true,
                startedAtElapsedRealtimeMs = startedAtElapsedRealtimeMs,
            )
            nodeNotificationManager.update(NodeRepository.state.value)
            if (finalStatus.state == NodePhase.Stopped || finalStatus.state == NodePhase.Failed) {
                startedAtElapsedRealtimeMs = null
                shutdownCompleted = true
                if (keepController && finalStatus.state == NodePhase.Stopped) {
                    publishControllerState(waitingDetail ?: "Waiting for node policy", paused)
                } else {
                    if (paused && finalStatus.state == NodePhase.Stopped) {
                        NodeRepository.publishPaused(finalStatus, response)
                    } else if (policyReason != null && finalStatus.state == NodePhase.Stopped) {
                        NodeRepository.publishPolicyStopped(finalStatus, response, policyReason)
                    } else {
                        NodeRepository.publishStopped(finalStatus, response)
                        if (NodePolicyRepository.state.value.notifyStopped) {
                            nodeNotificationManager.notifyStopped(finalStatus.detail)
                        }
                    }
                    finishService(startId)
                }
                return
            }
            delay(SHUTDOWN_POLL_INTERVAL_MS)
        }

        NodeRepository.publishShutdownTimeout(
            "Timed out waiting for cooperative native shutdown; service remains foreground",
            response,
        )
        beginStatusUpdates()
    }

    private suspend fun handleUnexpectedNativeStop() {
        statusJob?.cancel()
        statusJob = null
        watchdogJob?.cancel()
        watchdogJob = null
        if (userRequestedShutdown || appInitiatedStop) return
        val status = NodeRepository.state.value
        if (status.state != NodePhase.Stopped && status.state != NodePhase.Failed) return
        val policy = NodePolicyRepository.state.value
        val detail = status.detail.ifBlank {
            "Native node stopped unexpectedly"
        }
        val expectedFailure = isExpectedStartFailure(detail)
        if (shouldNoteUnexpectedStop(status.state, appInitiatedStop, userRequestedShutdown) &&
            !expectedFailure
        ) {
            CrashReportOffer.note(this, detail, formatServiceReportLogs())
        }
        if (policy.autoRestartOnCrash && !expectedFailure &&
            crashRestartAttempt < MAX_CRASH_RESTARTS
        ) {
            scheduleCrashRestart()
            return
        }
        if (policy.notifyStopped) {
            nodeNotificationManager.notifyStopped(detail)
        }
        if (policy.automatic) {
            publishControllerState("Native node stopped unexpectedly")
        } else {
            NodeRepository.publishFailure(detail, NodeRepository.state.value.lastLifecycleResponse)
            shutdownCompleted = true
            finishService(latestStartId)
        }
    }

    private fun scheduleCrashRestart() {
        crashRestartJob?.cancel()
        val delayMs = CRASH_RESTART_BACKOFF_MS[
            crashRestartAttempt.coerceAtMost(CRASH_RESTART_BACKOFF_MS.lastIndex)
        ]
        crashRestartAttempt += 1
        val seconds = delayMs / 1_000
        publishControllerState(
            "Native node stopped unexpectedly. Restarting in ${seconds}s " +
                "($crashRestartAttempt/$MAX_CRASH_RESTARTS)…",
        )
        crashRestartJob = serviceScope.launch {
            delay(delayMs)
            lifecycleMutex.withLock {
                if (userRequestedShutdown) return@withLock
                val policy = NodePolicyRepository.state.value
                if (!policy.autoRestartOnCrash) {
                    if (policy.automatic) {
                        publishControllerState("Native node stopped unexpectedly")
                    } else {
                        shutdownCompleted = true
                        finishService(latestStartId)
                    }
                    return@withLock
                }
                notifiedConnectedThisRun = false
                reconcilePolicy(latestStartId, explicitStart = true)
            }
        }
    }

    private fun scheduleGatewayRetry(detail: String) {
        gatewayRetryJob?.cancel()
        val delayMs = GATEWAY_RETRY_BACKOFF_MS[
            gatewayRetryAttempt.coerceAtMost(GATEWAY_RETRY_BACKOFF_MS.lastIndex)
        ]
        gatewayRetryAttempt += 1
        val waitLabel = if (delayMs >= 60_000L) "${delayMs / 60_000L}m" else "${delayMs / 1_000L}s"
        publishControllerState("$detail. Retrying in $waitLabel…")
        gatewayRetryJob = serviceScope.launch {
            delay(delayMs)
            lifecycleMutex.withLock {
                if (userRequestedShutdown) return@withLock
                val policy = NodePolicyRepository.state.value
                if (!policy.automatic || policy.suspendedByUser) return@withLock
                notifiedConnectedThisRun = false
                reconcilePolicy(latestStartId, explicitStart = false)
            }
        }
    }

    private var lastLoggedControllerDetail: String? = null

    private fun publishControllerState(detail: String, paused: Boolean = false) {
        startedAtElapsedRealtimeMs = null
        shutdownCompleted = true
        NodeRepository.publishWaiting(detail, paused)
        nodeNotificationManager.update(NodeRepository.state.value)
        FreenetQuickSettingsTileService.requestUpdate(this)
        logControllerDetail(detail)
    }

    private fun readBatteryPercent(): Int? {
        val capacity = runCatching {
            batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        }.getOrDefault(-1)
        return capacity.takeIf { it in 0..100 }
    }

    private fun recordTrafficDelta(bytesSent: Long, bytesReceived: Long) {
        val deltaSent = if (bytesSent >= lastTrafficSent) {
            bytesSent - lastTrafficSent
        } else {
            bytesSent
        }
        val deltaReceived = if (bytesReceived >= lastTrafficReceived) {
            bytesReceived - lastTrafficReceived
        } else {
            bytesReceived
        }
        lastTrafficSent = bytesSent.coerceAtLeast(0L)
        lastTrafficReceived = bytesReceived.coerceAtLeast(0L)
        val totalDelta = deltaSent + deltaReceived
        if (totalDelta <= 0L) return
        val policy = NodePolicyRepository.state.value
        val onWifi = connectivityMonitor.currentSnapshot()
            .usesWifiProfile(policy.treatMeteredWifiAsOffWifi)
        DataUsageRepository.recordDelta(this, totalDelta, onWifi)
    }

    private fun logControllerDetail(detail: String) {
        if (detail == lastLoggedControllerDetail) return
        lastLoggedControllerDetail = detail
        NodeBackend.appendInfoLog(detail)
    }

    private fun nativeStatus(fallback: String): NodeStatusSnapshot = NodeBackend.status()
        .map(::parseNodeStatus)
        .getOrElse { NodeStatusSnapshot(NodePhase.Failed, it.message ?: fallback, 0, null) }

    private suspend fun nativeIsActive(): Boolean = withContext(Dispatchers.IO) {
        nativeStatus("Native status unavailable").state in ACTIVE_NATIVE_STATES
    }

    private fun finishService(startId: Int) {
        if (!stopSelfResult(startId)) {
            Log.i(TAG, "Keeping NodeService for a newer command after startId=$startId")
            return
        }
        manualSessionActive = false
        Log.i(TAG, "Stopping NodeService after native shutdown startId=$startId")
        if (foregroundStarted) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foregroundStarted = false
        }
        nodeNotificationManager.cancel()
        FreenetQuickSettingsTileService.requestUpdate(this)
    }

    private fun syncDappWatcher(running: Boolean, forceReload: Boolean) {
        if (!running) {
            if (lastDappWatcherConfigJson != null) {
                DappWatcherBridge.stopWatcher()
                lastDappWatcherConfigJson = null
            }
            return
        }
        val settings = DappAlertPrefs.load(this)
        if (!settings.masterEnabled || settings.rules.none { it.enabled }) {
            if (lastDappWatcherConfigJson != null) {
                DappWatcherBridge.stopWatcher()
                lastDappWatcherConfigJson = null
            }
            return
        }
        val configJson = DappAlertPrefs.toWatcherConfigJson(settings, websocketPort = 7509)
        if (forceReload || configJson != lastDappWatcherConfigJson) {
            DappWatcherBridge.startWatcher(configJson)
            lastDappWatcherConfigJson = configJson
        }
    }

    private fun responseIsSuccessful(response: String): Boolean =
        runCatching { org.json.JSONObject(response).optBoolean("ok") }.getOrDefault(false)

    companion object {
        const val ACTION_START_NETWORK = "org.freenet.androidnode.action.START_NETWORK"
        const val ACTION_RECONCILE_POLICY = "org.freenet.androidnode.action.RECONCILE_POLICY"
        const val ACTION_STOP = "org.freenet.androidnode.action.STOP"
        const val ACTION_RESTART_NETWORK = "org.freenet.androidnode.action.RESTART_NETWORK"
        const val ACTION_RELOAD_DAPP_ALERTS = "org.freenet.androidnode.action.RELOAD_DAPP_ALERTS"

        private const val STARTUP_POLL_INTERVAL_MS = 500L
        private const val SHUTDOWN_POLL_INTERVAL_MS = 250L
        internal const val STATUS_POLL_INTERVAL_MS = 2_000L
        internal const val BACKGROUND_STATUS_POLL_INTERVAL_MS = 10_000L
        internal const val BACKGROUND_ALERTS_POLL_INTERVAL_MS = 3_000L
        internal const val DASHBOARD_POLL_INTERVAL_MS = 5_000L
        internal const val BACKGROUND_DASHBOARD_POLL_INTERVAL_MS = 60_000L

        internal fun statusPollIntervals(
            uiForeground: Boolean,
            screenInteractive: Boolean,
            hasActiveDappAlerts: Boolean,
        ): Pair<Long, Long> =
            if (uiForeground && screenInteractive) {
                STATUS_POLL_INTERVAL_MS to DASHBOARD_POLL_INTERVAL_MS
            } else {
                val statusMs = if (hasActiveDappAlerts) {
                    BACKGROUND_ALERTS_POLL_INTERVAL_MS
                } else {
                    BACKGROUND_STATUS_POLL_INTERVAL_MS
                }
                statusMs to BACKGROUND_DASHBOARD_POLL_INTERVAL_MS
            }
        private const val CONNECTIVITY_SETTLE_MS = 4_000L
        private const val TRANSIENT_NETWORK_LOSS_GRACE_MS = 20_000L
        private const val FIRST_CPU_TELEMETRY_DELAY_MS = 60_000L
        private const val CPU_TELEMETRY_INTERVAL_MS = 5L * 60L * 1_000L
        private const val SHUTDOWN_TIMEOUT_MS = 30_000L
        private const val MAX_CRASH_RESTARTS = 5
        private const val MAX_ISOLATED_RESTARTS = 3
        private val CRASH_RESTART_BACKOFF_MS = longArrayOf(2_000L, 5_000L, 15_000L, 30_000L, 60_000L)
        private val GATEWAY_RETRY_BACKOFF_MS = longArrayOf(
            15_000L,
            30_000L,
            60_000L,
            120_000L,
            300_000L,
        )
        private const val TAG = "FreenetNodeService"
        private val activeServiceInstance = AtomicLong(0L)
        private val ACTIVE_NATIVE_STATES = setOf(
            NodePhase.Starting,
            NodePhase.RunningLocal,
            NodePhase.RunningNetwork,
            NodePhase.Stopping,
        )

        fun startNetworkIntent(context: Context): Intent =
            Intent(context, NodeService::class.java).setAction(ACTION_START_NETWORK)

        fun reconcilePolicyIntent(context: Context): Intent =
            Intent(context, NodeService::class.java).setAction(ACTION_RECONCILE_POLICY)

        fun stopIntent(context: Context): Intent =
            Intent(context, NodeService::class.java).setAction(ACTION_STOP)

        fun restartNetworkIntent(context: Context): Intent =
            Intent(context, NodeService::class.java).setAction(ACTION_RESTART_NETWORK)

        fun reloadDappAlerts(context: Context) {
            if (!NodeRepository.state.value.serviceActive) return
            val intent = Intent(context, NodeService::class.java)
                .setAction(ACTION_RELOAD_DAPP_ALERTS)
            runCatching { context.startService(intent) }
        }
    }
}
