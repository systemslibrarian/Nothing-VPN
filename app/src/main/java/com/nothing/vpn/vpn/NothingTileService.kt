package com.nothing.vpn.vpn

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.nothing.vpn.MainActivity
import com.nothing.vpn.R
import com.nothing.vpn.data.VpnPreferencesStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class NothingTileService : TileService() {

    private var scope: CoroutineScope? = null
    private var collectorJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        syncTile(XrayVpnService.isServiceRunning.value)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        collectorJob = scope?.launch {
            launch {
                XrayVpnService.isServiceRunning.collect { running ->
                    syncTile(running)
                }
            }
            // A start by Android that is still waiting to connect shows as on its way.
            XrayVpnService.startupWait.collect {
                syncTile(XrayVpnService.isServiceRunning.value)
            }
        }
    }

    override fun onStopListening() {
        collectorJob?.cancel()
        collectorJob = null
        scope?.cancel()
        scope = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val isRunning = XrayVpnService.isServiceRunning.value
        // While the VPN is still waiting to connect, a tap cancels that, as it would end a connection.
        if (isRunning || TunnelControl.isWaiting()) {
            TunnelControl.disconnect(this)
            syncTile(false, waiting = null)
            return
        }

        val snapshot = VpnPreferencesStore(applicationContext).loadActiveTunnelSnapshot()
        if (snapshot == null || TunnelControl.needsApp(this, snapshot)) {
            val launchIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pending = android.app.PendingIntent.getActivity(
                    this,
                    0,
                    launchIntent,
                    android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT
                )
                startActivityAndCollapse(pending)
            } else {
                @Suppress("DEPRECATION")
                @SuppressLint("StartActivityAndCollapseDeprecated")
                startActivityAndCollapse(launchIntent)
            }
            return
        }

        TunnelControl.connect(this, snapshot)
        syncTile(true)
    }

    private fun syncTile(isRunning: Boolean, waiting: StartupWait? = XrayVpnService.startupWait.value) {
        val tile = qsTile ?: return
        tile.icon = Icon.createWithResource(applicationContext, R.drawable.ic_vpn_shield)
        var subtitle: CharSequence? = null
        if (isRunning) {
            val snapshot = VpnPreferencesStore(applicationContext).loadActiveTunnelSnapshot()
            tile.state = Tile.STATE_ACTIVE
            tile.label = snapshot?.country?.takeIf { it.isNotBlank() } ?: getString(R.string.app_name)
        } else if (waiting != null) {
            // Switched on, but not connected yet: the label says so.
            tile.state = Tile.STATE_ACTIVE
            tile.label = getString(R.string.tile_connecting)
            subtitle = waiting.notice
        } else {
            tile.state = Tile.STATE_INACTIVE
            tile.label = getString(R.string.app_name)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) tile.subtitle = subtitle
        tile.updateTile()
    }

    companion object {
        fun requestTileUpdate(context: Context) {
            try {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, NothingTileService::class.java)
                )
            } catch (_: Exception) {
            }
            NothingWidget.refresh(context)
        }
    }
}
