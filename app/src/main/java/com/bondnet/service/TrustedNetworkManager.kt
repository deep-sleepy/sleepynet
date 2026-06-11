package com.bondnet.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.os.Build
import android.util.Log
import com.bondnet.BondPrefs

/**
 * Monitors trusted network status entirely from the service — no UI dependency.
 *
 * SSID reading strategy:
 *   API 31+ (Android 12+): NetworkCapabilities.getTransportInfo() returns WifiInfo
 *   without requiring foreground context. This works from a background service.
 *
 *   API 26-30: Falls back to WifiManager.getConnectionInfo() which works reliably
 *   from a service on those versions.
 *
 *   The ConnectivityManager callback fires on WiFi connect/disconnect/change,
 *   giving us an SSID on every relevant network event.
 */
class TrustedNetworkManager(
    private val context: Context,
    private val prefs: BondPrefs,
    private val onTrusted: () -> Unit,
    private val onUntrusted: () -> Unit
) {
    companion object {
        private const val TAG = "TrustedNetworkMgr"
    }

    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private var registered = false
    private var currentlyTrusted = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            Log.d(TAG, "WiFi available")
            checkTrust()
        }
        override fun onLost(network: Network) {
            Log.d(TAG, "WiFi lost")
            // Clear trust immediately — no SSID means not on trusted network
            if (currentlyTrusted) {
                currentlyTrusted = false
                Log.i(TAG, "WiFi lost — resuming VPN")
                onUntrusted()
            }
        }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            checkTrustWithCaps(caps)
        }
    }

    fun start() {
        if (registered) return
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        cm.registerNetworkCallback(req, callback)
        registered = true
        Log.i(TAG, "Trusted network monitoring started")
        // Check immediately using active network
        checkTrust()
    }

    fun stop() {
        if (!registered) return
        runCatching { cm.unregisterNetworkCallback(callback) }
        registered = false
        currentlyTrusted = false
        Log.i(TAG, "Trusted network monitoring stopped")
    }

    /** Called by MainActivity as a hint — but service can now read SSID itself too */
    fun onSsidChanged(ssid: String?) {
        Log.d(TAG, "SSID hint from UI: $ssid")
        evaluateTrust(ssid)
    }

    fun recheckTrust() = checkTrust()

    // ── SSID reading ──────────────────────────────────────────────────────────

    /**
     * Reads SSID from ConnectivityManager — works from background service on API 31+.
     * Falls back to WifiManager on older versions.
     */
    private fun readSsid(): String? {
        // API 31+: use NetworkCapabilities.getTransportInfo() — no foreground required
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val network = cm.activeNetwork ?: return null
            val caps = cm.getNetworkCapabilities(network) ?: return null
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
            val wifiInfo = caps.transportInfo as? WifiInfo ?: return null
            return wifiInfo.ssid?.removePrefix("\"")?.removeSuffix("\"")
                ?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
        }

        // API 26-30: WifiManager works from service on these versions
        return try {
            @Suppress("DEPRECATION")
            val wm = context.applicationContext
                .getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
            @Suppress("DEPRECATION")
            val info = wm.connectionInfo ?: return null
            info.ssid?.removePrefix("\"")?.removeSuffix("\"")
                ?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
        } catch (e: Exception) {
            Log.w(TAG, "WifiManager fallback failed: ${e.message}")
            null
        }
    }

    private fun checkTrust() {
        val ssid = readSsid()
        Log.d(TAG, "checkTrust: ssid=$ssid")
        evaluateTrust(ssid)
    }

    private fun checkTrustWithCaps(caps: NetworkCapabilities) {
        val ssid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (caps.transportInfo as? WifiInfo)?.ssid
                ?.removePrefix("\"")?.removeSuffix("\"")
                ?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
        } else readSsid()
        Log.d(TAG, "checkTrustWithCaps: ssid=$ssid")
        evaluateTrust(ssid)
    }

    private fun evaluateTrust(ssid: String?) {
        val settings = prefs.current
        if (!settings.trustedNetworksEnabled) {
            if (currentlyTrusted) { currentlyTrusted = false; onUntrusted() }
            return
        }

        val trusted = ssid != null && ssid in settings.trustedNetworks

        if (trusted && !currentlyTrusted) {
            currentlyTrusted = true
            Log.i(TAG, "Trusted network: $ssid — pausing VPN")
            onTrusted()
        } else if (!trusted && currentlyTrusted) {
            currentlyTrusted = false
            Log.i(TAG, "Left trusted network — resuming VPN")
            onUntrusted()
        }
    }
}
