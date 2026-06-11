package com.bondnet.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.Log
import com.bondnet.BondPrefs

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = BondPrefs.get(context)
        if (!prefs.current.bootStart) {
            Log.i("BootReceiver", "Boot start disabled — skipping")
            return
        }
        // VPN needs user permission — can only auto-start if permission was previously granted
        if (VpnService.prepare(context) != null) {
            Log.w("BootReceiver", "VPN permission not granted — cannot auto-start")
            return
        }
        Log.i("BootReceiver", "Auto-starting BondNet on boot")
        context.startForegroundService(
            Intent(context, BondVpnService::class.java)
        )
    }
}
