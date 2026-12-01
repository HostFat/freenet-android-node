package org.freenet.androidnode

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat

/**
 * Quick Settings tile for toggling the Freenet node directly from Android's
 * notification shade without opening the app.
 */
class FreenetQuickSettingsTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val state = NodeRepository.state.value
        val active = isTileActive(state)
        if (active) {
            NodeRepository.stop(this)
            refreshTile()
            return
        }
        if (!AlphaDisclaimerAcceptance.isAccepted(this) || !hasNotificationPermission()) {
            openApp()
            return
        }
        NodeRepository.startNetwork(this)
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val state = NodeRepository.state.value
        tile.label = getString(R.string.qs_tile_label)
        tile.state = when {
            !NodeBackend.isAvailable() -> Tile.STATE_UNAVAILABLE
            isTileActive(state) -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = tileSubtitle(state)
        }
        tile.updateTile()
    }

    private fun hasNotificationPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openApp() {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pending = PendingIntent.getActivity(
                this,
                REQUEST_OPEN_APP,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            startActivityAndCollapse(pending)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(launchIntent)
        }
    }

    companion object {
        private const val REQUEST_OPEN_APP = 7511

        internal fun isTileActive(state: NodeUiState): Boolean =
            state.serviceActive &&
                state.state != NodePhase.Stopped &&
                state.state != NodePhase.Failed &&
                state.state != NodePhase.Paused

        internal fun tileSubtitle(state: NodeUiState): String {
            val label = networkStatusLabel(
                state = state.state,
                mode = state.mode,
                peers = state.peers,
                serviceActive = state.serviceActive,
                natHint = state.natHint,
            )
            return if (label == "Connected" && state.peers > 0) {
                val peerWord = if (state.peers == 1) "peer" else "peers"
                "Connected · ${state.peers} $peerWord"
            } else {
                label
            }
        }

        fun requestUpdate(context: Context) {
            runCatching {
                val app = context.applicationContext
                requestListeningState(
                    app,
                    ComponentName(app, FreenetQuickSettingsTileService::class.java),
                )
            }
        }
    }
}
