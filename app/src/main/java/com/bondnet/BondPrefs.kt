package com.bondnet

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class BondPrefs(context: Context) {

    companion object {
        private const val PREFS = "bondnet_v2"
        private const val KEY_SETTINGS = "settings_v3"

        @Volatile private var instance: BondPrefs? = null
        fun get(context: Context): BondPrefs =
            instance ?: synchronized(this) {
                instance ?: BondPrefs(context.applicationContext).also { instance = it }
            }
    }

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val gson = Gson()

    private val _state = MutableStateFlow(load())
    val state: StateFlow<BondSettings> = _state
    val current get() = _state.value

    fun setTunnelMode(mode: TunnelMode)          = update { copy(tunnelMode = mode) }
    fun setBootStart(on: Boolean)                = update { copy(bootStart = on) }
    fun setShowStopButton(on: Boolean)           = update { copy(showStopButton = on) }
    fun setWarpRegistered(on: Boolean)           = update { copy(warpRegistered = on) }
    fun addWhitelistApp(pkg: String)             = update { copy(whitelistApps = whitelistApps + pkg) }
    fun removeWhitelistApp(pkg: String)          = update { copy(whitelistApps = whitelistApps - pkg) }
    fun addBlacklistApp(pkg: String)             = update { copy(blacklistApps = blacklistApps + pkg) }
    fun removeBlacklistApp(pkg: String)          = update { copy(blacklistApps = blacklistApps - pkg) }

    // Route exclusions
    fun setRouteExclusion(route: RouteExclusion, enabled: Boolean) =
        update {
            val next = if (enabled) enabledRouteExclusions + route
                       else enabledRouteExclusions - route
            copy(enabledRouteExclusions = next)
        }

    // Trusted networks
    fun addTrustedNetwork(ssid: String)          = update { copy(trustedNetworks = trustedNetworks + ssid.trim()) }
    fun removeTrustedNetwork(ssid: String)       = update { copy(trustedNetworks = trustedNetworks - ssid.trim()) }
    fun setTrustedNetworksEnabled(on: Boolean)   = update { copy(trustedNetworksEnabled = on) }

    val activeApps get() = when (current.tunnelMode) {
        TunnelMode.WHITELIST -> current.whitelistApps
        TunnelMode.BLACKLIST -> current.blacklistApps
    }

    private fun update(block: BondSettings.() -> BondSettings) {
        val next = _state.value.block()
        _state.value = next
        prefs.edit().putString(KEY_SETTINGS, gson.toJson(next)).apply()
    }

    private fun load(): BondSettings {
        val json = prefs.getString(KEY_SETTINGS, null) ?: return BondSettings()
        return try { gson.fromJson(json, BondSettings::class.java) ?: BondSettings() }
        catch (e: Exception) { BondSettings() }
    }
}

data class BondSettings(
    val tunnelMode: TunnelMode                  = TunnelMode.WHITELIST,
    val whitelistApps: Set<String>              = emptySet(),
    val blacklistApps: Set<String>              = emptySet(),
    val bootStart: Boolean                      = true,
    val showStopButton: Boolean                 = false,
    val warpRegistered: Boolean                 = false,
    val enabledRouteExclusions: Set<RouteExclusion> = setOf(RouteExclusion.ANDROID_AUTO),
    val trustedNetworks: Set<String>            = emptySet(),
    val trustedNetworksEnabled: Boolean         = true
) {
    val selectedApps get() = when (tunnelMode) {
        TunnelMode.WHITELIST -> whitelistApps
        TunnelMode.BLACKLIST -> blacklistApps
    }
}

/**
 * Named route exclusions — each maps to one or more CIDRs that are
 * subtracted from AllowedIPs so that traffic to those ranges bypasses WARP.
 */
enum class RouteExclusion(
    val label: String,
    val description: String,
    val cidrs: List<String>
) {
    ANDROID_AUTO(
        label       = "Android Auto / CarPlay",
        description = "Required for wireless Android Auto. Excludes the AA hotspot subnet and multicast.",
        cidrs       = listOf("192.168.5.0/24", "224.0.0.0/4")
    ),
    LOCAL_LAN(
        label       = "Local LAN",
        description = "Home/work network access. Lets you reach local devices like printers and NAS.",
        cidrs       = listOf("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")
    ),
    LINK_LOCAL(
        label       = "Link-local",
        description = "Used by mDNS, Bonjour, and auto-configuration. Required for Chromecast discovery.",
        cidrs       = listOf("169.254.0.0/16")
    ),
    LOOPBACK(
        label       = "Loopback",
        description = "Local device traffic (127.x.x.x). Safe to exclude — never leaves the device.",
        cidrs       = listOf("127.0.0.0/8")
    )
}

enum class TunnelMode { WHITELIST, BLACKLIST }
