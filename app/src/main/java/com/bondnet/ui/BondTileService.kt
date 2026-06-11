package com.bondnet.ui

import android.content.Intent
import android.net.VpnService
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import com.bondnet.service.BondVpnService
import com.bondnet.service.WarpStatus

class BondTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
        // React to status changes while tile is visible
        BondVpnService.onStatusChange = { updateTile() }
    }

    override fun onStopListening() {
        super.onStopListening()
        BondVpnService.onStatusChange = null
    }

    override fun onClick() {
        super.onClick()
        if (BondVpnService.isRunning) {
            // Stop
            startService(Intent(this, BondVpnService::class.java).apply {
                action = "com.bondnet.STOP"
            })
        } else {
            // Need VPN permission before starting
            val permIntent = VpnService.prepare(this)
            if (permIntent != null) {
                // Can't show permission dialog from tile — open the app instead
                startActivityAndCollapse(
                    Intent(this, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        putExtra("request_vpn_permission", true)
                    }
                )
            } else {
                startForegroundService(Intent(this, BondVpnService::class.java))
            }
        }
        updateTile()
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        when (BondVpnService.status) {
            WarpStatus.CONNECTED -> {
                tile.state = Tile.STATE_ACTIVE
                tile.label = "SleepyNet"
                tile.contentDescription = "WARP Connected"
            }
            WarpStatus.CONNECTING -> {
                tile.state = Tile.STATE_ACTIVE
                tile.label = "SleepyNet"
                tile.contentDescription = "Connecting…"
            }
            WarpStatus.DEGRADED -> {
                tile.state = Tile.STATE_ACTIVE
                tile.label = "SleepyNet"
                tile.contentDescription = "WARP Unreachable"
            }
            WarpStatus.STOPPED -> {
                tile.state = Tile.STATE_INACTIVE
                tile.label = "SleepyNet"
                tile.contentDescription = "Tap to connect"
            }
        }
        tile.updateTile()
    }
}
