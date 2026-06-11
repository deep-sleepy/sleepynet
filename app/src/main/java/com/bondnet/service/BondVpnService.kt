package com.bondnet.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.net.VpnService
import android.util.Log
import androidx.core.app.NotificationCompat
import com.bondnet.BondPrefs
import com.bondnet.BondSettings
import com.bondnet.R
import com.bondnet.TunnelMode
import com.bondnet.ui.MainActivity
import com.bondnet.warp.WarpCredentials
import com.bondnet.warp.WarpManager
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import kotlinx.coroutines.*
import java.io.BufferedReader
import java.io.StringReader

class BondVpnService : VpnService() {

    companion object {
        private const val TAG = "BondVpnService"
        private const val NOTIF_CHANNEL = "bondnet"
        private const val NOTIF_ID = 1
        const val ACTION_STOP = "com.bondnet.STOP"

        // Industry-standard VPN probe intervals
        private const val PROBE_CONNECTED_MS  = 30_000L   // 30s when healthy
        private const val PROBE_DEGRADED_MS   = 10_000L   // 10s when unreachable

        @Volatile private var instanceRef: BondVpnService? = null
        @Volatile var status: WarpStatus = WarpStatus.STOPPED; private set
        @Volatile var isRunning = false; private set
        var onStatusChange: ((WarpStatus) -> Unit)? = null

        fun recheckTrust() { instanceRef?.trustedNetworkMgr?.recheckTrust() }
        fun notifySsidChanged(ssid: String?) { instanceRef?.trustedNetworkMgr?.onSsidChanged(ssid) }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var warpManager: WarpManager? = null
    private var goBackend: GoBackend? = null
    private var activeTunnel: Tunnel? = null
    private var statusJob: Job? = null
    private var trustedNetworkMgr: TrustedNetworkManager? = null
    @Volatile private var pausedForTrustedNetwork = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        instanceRef = this
        if (intent?.action == ACTION_STOP) { stopVpn(); return START_NOT_STICKY }
        if (!isRunning) scope.launch { startVpn() }
        return START_STICKY
    }

    override fun onRevoke() { stopVpn() }
    override fun onDestroy() { instanceRef = null; stopVpn(); scope.cancel(); super.onDestroy() }

    // ── Start ─────────────────────────────────────────────────────────────────

    private suspend fun startVpn() {
        Log.i(TAG, "Starting SleepyNet")
        val prefs = BondPrefs.get(this)
        val settings = prefs.current
        warpManager = WarpManager(this)

        createNotificationChannel()
        setStatus(WarpStatus.CONNECTING)
        startForeground(NOTIF_ID, buildNotification(settings))

        val creds = warpManager!!.getOrRegister().getOrElse {
            Log.e(TAG, "WARP registration failed: ${it.message}")
            fail(); return
        }
        prefs.setWarpRegistered(true)

        if (!startWireGuard(creds, settings)) { fail(); return }

        isRunning = true

        val tnm = TrustedNetworkManager(
            context     = this,
            prefs       = BondPrefs.get(this),
            onTrusted   = { handleTrustedNetwork(true) },
            onUntrusted = { handleTrustedNetwork(false) }
        )
        trustedNetworkMgr = tnm
        tnm.start()

        statusJob = scope.launch { statusLoop() }
        Log.i(TAG, "SleepyNet running")
    }

    private suspend fun startWireGuard(creds: WarpCredentials, settings: BondSettings): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val backend = GoBackend(this@BondVpnService)
                goBackend = backend
                val tunnel = object : Tunnel {
                    override fun getName() = "SleepyNet"
                    override fun onStateChange(s: Tunnel.State) { Log.i(TAG, "WG → $s") }
                }
                activeTunnel = tunnel
                val configStr = warpManager!!.buildWgConfig(
                    creds           = creds,
                    tunnelMode      = settings.tunnelMode,
                    selectedApps    = settings.selectedApps,
                    ownPackageName  = packageName,
                    routeExclusions = settings.enabledRouteExclusions
                )
                Log.d(TAG, "WG config built (${configStr.lines().size} lines, mode=${settings.tunnelMode})")
                val config = Config.parse(BufferedReader(StringReader(configStr)))
                backend.setState(tunnel, Tunnel.State.UP, config)
                Log.i(TAG, "WireGuard UP")
                true
            } catch (e: Exception) {
                Log.e(TAG, "WireGuard failed: ${e.message}", e)
                false
            }
        }

    private fun applySplitTunnel(builder: Builder, settings: BondSettings) {
        runCatching { builder.addDisallowedApplication(packageName) }
        when (settings.tunnelMode) {
            TunnelMode.WHITELIST -> settings.selectedApps.forEach { pkg ->
                runCatching { builder.addAllowedApplication(pkg) }
            }
            TunnelMode.BLACKLIST -> settings.selectedApps.forEach { pkg ->
                runCatching { builder.addDisallowedApplication(pkg) }
            }
        }
    }

    // ── Stop ──────────────────────────────────────────────────────────────────

    private fun handleTrustedNetwork(trusted: Boolean) {
        pausedForTrustedNetwork = trusted
        if (trusted) {
            Log.i(TAG, "Trusted network — pausing WireGuard")
            runCatching { activeTunnel?.let { goBackend?.setState(it, Tunnel.State.DOWN, null) } }
            setStatus(WarpStatus.STOPPED)
            updateNotif("⏸ Paused — trusted network")
        } else {
            Log.i(TAG, "Left trusted network — resuming WireGuard")
            // Reuse the existing GoBackend instance — don't rebuild it.
            // Rebuilding creates a new tun fd which orphans existing app connections.
            // setState(UP) on the same backend brings the tunnel back up cleanly.
            val tunnel = activeTunnel
            val backend = goBackend
            if (tunnel != null && backend != null) {
                scope.launch(Dispatchers.IO) {
                    try {
                        val creds = warpManager?.getOrRegister()?.getOrNull() ?: return@launch
                        val settings = BondPrefs.get(this@BondVpnService).current
                        val configStr = warpManager!!.buildWgConfig(
                            creds           = creds,
                            tunnelMode      = settings.tunnelMode,
                            selectedApps    = settings.selectedApps,
                            ownPackageName  = packageName,
                            routeExclusions = settings.enabledRouteExclusions
                        )
                        val config = Config.parse(BufferedReader(StringReader(configStr)))
                        backend.setState(tunnel, Tunnel.State.UP, config)
                        setStatus(WarpStatus.CONNECTING)
                        Log.i(TAG, "WireGuard resumed on existing backend")
                    } catch (e: Exception) {
                        Log.e(TAG, "Resume failed: ${e.message} — doing full restart")
                        // Full restart as fallback
                        val creds = warpManager?.getOrRegister()?.getOrNull() ?: return@launch
                        val settings = BondPrefs.get(this@BondVpnService).current
                        startWireGuard(creds, settings)
                        setStatus(WarpStatus.CONNECTING)
                    }
                }
            } else {
                // No existing backend — full start
                scope.launch {
                    val creds = warpManager?.getOrRegister()?.getOrNull() ?: return@launch
                    val settings = BondPrefs.get(this@BondVpnService).current
                    if (startWireGuard(creds, settings)) setStatus(WarpStatus.CONNECTING)
                }
            }
        }
    }

    fun stopVpn() {
        Log.i(TAG, "Stopping SleepyNet")
        statusJob?.cancel()
        trustedNetworkMgr?.stop(); trustedNetworkMgr = null
        runCatching { activeTunnel?.let { goBackend?.setState(it, Tunnel.State.DOWN, null) } }
        goBackend = null; activeTunnel = null; warpManager = null
        pausedForTrustedNetwork = false
        isRunning = false
        setStatus(WarpStatus.STOPPED)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun fail() {
        setStatus(WarpStatus.STOPPED)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    // ── Status loop ───────────────────────────────────────────────────────────

    private suspend fun statusLoop() {
        while (currentCoroutineContext().isActive && isRunning) {
            if (pausedForTrustedNetwork) { delay(PROBE_CONNECTED_MS); continue }
            val ok = warpManager?.isEndpointReachable() ?: false
            val new = if (ok) WarpStatus.CONNECTED else WarpStatus.DEGRADED
            if (new != status) {
                setStatus(new)
                updateNotification(BondPrefs.get(this@BondVpnService).current)
                Log.i(TAG, "WARP → $new")
            }
            delay(if (ok) PROBE_CONNECTED_MS else PROBE_DEGRADED_MS)
        }
    }

    // ── Notification ──────────────────────────────────────────────────────────

    private fun buildNotification(settings: BondSettings): Notification {
        val (icon, title) = when (status) {
            WarpStatus.CONNECTED  -> "⚡" to "WARP Connected"
            WarpStatus.CONNECTING -> "⏳" to "Connecting to WARP…"
            WarpStatus.DEGRADED   -> "⚠" to "WARP Unreachable"
            WarpStatus.STOPPED    -> "○" to "SleepyNet Stopped"
        }
        val appCount = settings.selectedApps.size
        val modeText = when (settings.tunnelMode) {
            TunnelMode.WHITELIST -> if (appCount == 0) "No apps tunneled"
                else "$appCount app${if (appCount != 1) "s" else ""} tunneled"
            TunnelMode.BLACKLIST -> if (appCount == 0) "All apps tunneled"
                else "All apps except $appCount tunneled"
        }

        val nb = NotificationCompat.Builder(this, NOTIF_CHANNEL)
            .setContentTitle("$icon SleepyNet")
            .setContentText("$title · $modeText")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(PendingIntent.getActivity(this, 0,
                Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .setOngoing(true)
            .setOnlyAlertOnce(true)

        if (settings.showStopButton && isRunning) {
            val pi = PendingIntent.getService(this, 0,
                Intent(this, BondVpnService::class.java).apply { action = ACTION_STOP },
                PendingIntent.FLAG_IMMUTABLE)
            nb.addAction(0, "Disconnect", pi)
        }
        return nb.build()
    }

    private fun updateNotification(settings: BondSettings) {
        if (!isRunning) return
        getSystemService(NotificationManager::class.java)
            .notify(NOTIF_ID, buildNotification(settings))
    }

    private fun updateNotif(text: String) {
        NotificationCompat.Builder(this, NOTIF_CHANNEL)
            .setContentTitle("SleepyNet")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(PendingIntent.getActivity(this, 0,
                Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .setOngoing(true).setOnlyAlertOnce(true).build()
            .also { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, it) }
    }

    private fun setStatus(s: WarpStatus) { status = s; onStatusChange?.invoke(s) }

    private fun createNotificationChannel() {
        val ch = NotificationChannel(NOTIF_CHANNEL, "SleepyNet VPN", NotificationManager.IMPORTANCE_LOW)
            .apply { setShowBadge(false) }
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }
}

enum class WarpStatus { CONNECTING, CONNECTED, DEGRADED, STOPPED }
