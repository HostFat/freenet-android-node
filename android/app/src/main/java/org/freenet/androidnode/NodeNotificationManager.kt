package org.freenet.androidnode

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build

class NodeNotificationManager(private val context: Context) {
    private val notificationManager = context.getSystemService(NotificationManager::class.java)

    fun ensureChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.node_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.node_notification_channel_description)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
        val events = NotificationChannel(
            EVENT_CHANNEL_ID,
            context.getString(R.string.event_notification_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.event_notification_channel_description)
            setShowBadge(true)
        }
        notificationManager.createNotificationChannel(events)
        val dappAlerts = NotificationChannel(
            DAPP_ALERT_CHANNEL_ID,
            context.getString(R.string.dapp_alert_notification_channel_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.dapp_alert_notification_channel_description)
            enableVibration(true)
            setShowBadge(true)
        }
        notificationManager.createNotificationChannel(dappAlerts)
    }

    fun build(state: NodeUiState): Notification {
        val openApp = PendingIntent.getActivity(
            context,
            REQUEST_OPEN_APP,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            context,
            REQUEST_STOP,
            NodeService.stopIntent(context),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val showChronometer = state.startedAtElapsedRealtimeMs != null &&
            (state.state == NodePhase.Starting || state.state.isRunning)

        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_node_notification)
            .setContentTitle(notificationTitle(state))
            .setContentText(notificationText(state))
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(showChronometer)
            .setUsesChronometer(showChronometer)
        if (showChronometer) {
            builder.setWhen(System.currentTimeMillis() - state.uptimeMs)
        }
        builder.addAction(
            Notification.Action.Builder(
                Icon.createWithResource(context, R.drawable.ic_node_notification),
                context.getString(R.string.stop_node),
                stop,
            ).build(),
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    private fun notificationTitle(state: NodeUiState): String = when (state.state) {
        NodePhase.Starting -> context.getString(R.string.node_notification_starting)
        NodePhase.Waiting -> context.getString(R.string.node_notification_waiting)
        NodePhase.Paused -> context.getString(R.string.node_notification_paused)
        else -> context.getString(R.string.node_notification_running)
    }

    private fun notificationText(state: NodeUiState): String =
        if (state.state == NodePhase.Waiting || state.state == NodePhase.Paused) {
            state.detail
        } else if (isGatewayOnlyHint(state.natHint)) {
            context.getString(R.string.node_notification_gateway_only)
        } else {
            context.getString(
                R.string.node_notification_status,
                state.peers,
            )
        }

    fun update(state: NodeUiState) {
        notificationManager.notify(NOTIFICATION_ID, build(state))
    }

    fun cancel() {
        notificationManager.cancel(NOTIFICATION_ID)
    }

    fun notifyConnected(peers: Int) {
        notifyEvent(
            EVENT_CONNECTED_ID,
            context.getString(R.string.event_connected_title),
            context.getString(R.string.event_connected_text, peers),
        )
    }

    fun notifyStopped(detail: String) {
        notifyEvent(
            EVENT_STOPPED_ID,
            context.getString(R.string.event_stopped_title),
            detail,
        )
    }

    fun notifyUdpBusy(detail: String) {
        notifyEvent(
            EVENT_UDP_BUSY_ID,
            context.getString(R.string.event_udp_busy_title),
            detail,
        )
    }

    fun notifyDappAlert(
        alertId: Int,
        title: String,
        text: String,
        openUrl: String?,
        urgent: Boolean,
    ) {
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val tapIntent = if (
            !openUrl.isNullOrBlank() &&
            (openUrl.startsWith("http://") || openUrl.startsWith("https://"))
        ) {
            Intent(Intent.ACTION_VIEW, Uri.parse(openUrl)).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
        } else {
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        }
        val contentPending = PendingIntent.getActivity(
            context,
            REQUEST_DAPP_ALERT_BASE + (alertId and 0xFF),
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(context, DAPP_ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_node_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(if (urgent) Notification.CATEGORY_ALARM else Notification.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(contentPending)
            .build()
        notificationManager.notify(alertId, notification)
    }

    private fun notifyEvent(id: Int, title: String, text: String) {
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val openApp = PendingIntent.getActivity(
            context,
            REQUEST_OPEN_APP,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(context, EVENT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_node_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setCategory(Notification.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(openApp)
            .build()
        notificationManager.notify(id, notification)
    }

    companion object {
        const val CHANNEL_ID = "freenet_node_status"
        const val NOTIFICATION_ID = 7509
        const val EVENT_CHANNEL_ID = "freenet_node_events"
        const val DAPP_ALERT_CHANNEL_ID = "freenet_dapp_alerts"
        const val EVENT_CONNECTED_ID = 7511
        const val EVENT_STOPPED_ID = 7512
        const val EVENT_UDP_BUSY_ID = 7513
        const val DAPP_ALERT_TEST_ID = 7600
        const val DAPP_ALERT_BASE_ID = 7601

        private const val REQUEST_OPEN_APP = 1
        private const val REQUEST_STOP = 3
        private const val REQUEST_DAPP_ALERT_BASE = 200
    }
}
