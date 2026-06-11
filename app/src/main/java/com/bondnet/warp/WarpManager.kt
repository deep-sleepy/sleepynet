package com.bondnet.warp

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.google.gson.Gson
import com.wireguard.crypto.KeyPair
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * WarpManager handles:
 *  1. One-time device registration with Cloudflare's WARP API
 *  2. Building the WireGuard config string from stored credentials
 *  3. Checking whether the WARP endpoint is actually reachable (real handshake indicator)
 */
class WarpManager(context: Context) {

    companion object {
        private const val TAG = "WarpManager"
        private const val PREFS = "bondnet_warp"
        private const val KEY_CREDS = "warp_creds_v1"
        // Try newer endpoint first, fall back to one older version only
        private val API_ENDPOINTS = listOf(
            "https://api.cloudflareclient.com/v0a4005",
            "https://api.cloudflareclient.com/v0a2158"
        )
        const val ENDPOINT_HOST = "engage.cloudflareclient.com"
        const val ENDPOINT_PORT = 2408
        private const val DNS1 = "1.1.1.1"
        private const val DNS2 = "1.0.0.1"
    }

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val gson = Gson()

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    // ── Registration ──────────────────────────────────────────────────────────

    /**
     * Returns cached credentials or registers a new device.
     * Safe to call on every VPN start — only hits the API once.
     */
    suspend fun getOrRegister(): Result<WarpCredentials> = withContext(Dispatchers.IO) {
        loadCreds()?.let { return@withContext Result.success(it) }

        // Generate keypair first — same key used across all attempts
        val keyPair = KeyPair()
        val privateKey = keyPair.privateKey.toBase64()
        val publicKey  = keyPair.publicKey.toBase64()

        // Try each API endpoint version until one works
        var lastError: Exception = Exception("No endpoints available")
        for (api in API_ENDPOINTS) {
            Log.i(TAG, "Trying WARP registration at $api")
            val result = tryRegister(api, privateKey, publicKey)
            if (result.isSuccess) return@withContext result
            lastError = result.exceptionOrNull() as? Exception ?: Exception("Unknown error")
            Log.w(TAG, "Failed with $api: ${lastError.message}")
            // Stop immediately on rate limit — no point hitting more endpoints
            if (lastError.message?.contains("429") == true) break
        }
        Result.failure(lastError)
    }

    private suspend fun tryRegister(
        api: String,
        privateKey: String,
        publicKey: String
    ): Result<WarpCredentials> = withContext(Dispatchers.IO) {
        try {
            // Single-step registration: key + tos in the same request
            // This matches the working format observed in warp-go and similar projects
            val installId = java.util.UUID.randomUUID().toString().replace("-", "")
            val tos = java.time.Instant.now().toString() // current timestamp

            val body = JSONObject().apply {
                put("key", publicKey)
                put("install_id", installId)
                put("warp_enabled", true)
                put("tos", tos)
                put("type", "Android")
                put("locale", "en_US")
                put("model", android.os.Build.MODEL)
            }.toString()

            Log.d(TAG, "Registration body: {key=${publicKey.take(8)}…, install_id=$installId}")

            val resp = http.newCall(
                Request.Builder()
                    .url("$api/reg")
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .addHeader("CF-Client-Version", "a-6.30-3596")
                    .addHeader("User-Agent", "1.1.1.1/6.30 CFNetwork/1492.0.1 Darwin/23.3.0")
                    .addHeader("Accept", "application/json; charset=utf-8")
                    .build()
            ).execute()

            val respStr = resp.body?.string() ?: throw Exception("Empty response")
            // Log response code only — body contains bearer token and assigned IPs
            Log.d(TAG, "Registration response ${resp.code} from $api")

            if (!resp.isSuccessful) throw Exception("HTTP ${resp.code}: $respStr")

            val json = JSONObject(respStr)
            val config = json.getJSONObject("config")
            val peers  = config.getJSONArray("peers")
            val peer   = peers.getJSONObject(0)

            // Peer public key — new API has it flat, old API may nest it
            val peerKey = peer.optString("public_key").ifBlank {
                throw Exception("No peer public key in response")
            }

            val iface = config.getJSONObject("interface")
            val addrsObj = iface.get("addresses") // could be JSONObject or JSONArray

            var ipv4 = "172.16.0.2/32"
            var ipv6 = "fd01:5ca1:ab1e::2/128"

            when (addrsObj) {
                is org.json.JSONObject -> {
                    // New API format: {"v4":"172.16.0.2","v6":"2606:..."}
                    val v4 = addrsObj.optString("v4")
                    val v6 = addrsObj.optString("v6")
                    if (v4.isNotBlank()) ipv4 = if (v4.contains("/")) v4 else "$v4/32"
                    if (v6.isNotBlank()) ipv6 = if (v6.contains("/")) v6 else "$v6/128"
                }
                is org.json.JSONArray -> {
                    // Old API format: ["172.16.0.2/32","2606:.../128"]
                    for (i in 0 until addrsObj.length()) {
                        val a = addrsObj.getString(i)
                        if (a.contains(".")) ipv4 = a else if (a.contains(":")) ipv6 = a
                    }
                }
            }

            val creds = WarpCredentials(
                deviceId   = json.optString("id", installId),
                token      = json.optString("token", ""),
                privateKey = privateKey,
                publicKey  = publicKey,
                peerKey    = peerKey,
                ipv4       = ipv4,
                ipv6       = ipv6
            )
            saveCreds(creds)
            Log.i(TAG, "WARP registered via $api. IP: $ipv4")
            Result.success(creds)

        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Builds a wg-quick style config string from credentials + split tunnel settings.
     *
     * ExcludedApplications and IncludedApplications are Android-specific wg-quick
     * extensions in the [Interface] block. GoBackend reads these and calls
     * addDisallowedApplication / addAllowedApplication on its VpnService.Builder,
     * which is the correct way to apply split tunneling with the WG library.
     *
     * Only one of ExcludedApplications or IncludedApplications may be set.
     * BondNet's own package is always excluded to prevent the WG socket looping.
     */
    fun buildWgConfig(
        creds: WarpCredentials,
        tunnelMode: com.bondnet.TunnelMode = com.bondnet.TunnelMode.WHITELIST,
        selectedApps: Set<String> = emptySet(),
        ownPackageName: String = "",
        routeExclusions: Set<com.bondnet.RouteExclusion> = emptySet()
    ): String {
        val sb = StringBuilder()
        sb.appendLine("[Interface]")
        sb.appendLine("PrivateKey = ${creds.privateKey}")
        sb.appendLine("Address = ${creds.ipv4}, ${creds.ipv6}")
        sb.appendLine("DNS = $DNS1, $DNS2")
        sb.appendLine("MTU = 1280")

        val excluded = (selectedApps + setOfNotNull(ownPackageName.ifBlank { null }))
            .filter { it.isNotBlank() }

        when (tunnelMode) {
            com.bondnet.TunnelMode.BLACKLIST -> {
                if (excluded.isNotEmpty())
                    sb.appendLine("ExcludedApplications = ${excluded.joinToString(", ")}")
            }
            com.bondnet.TunnelMode.WHITELIST -> {
                if (selectedApps.isNotEmpty())
                    sb.appendLine("IncludedApplications = ${selectedApps.filter { it.isNotBlank() }.joinToString(", ")}")
                else
                    sb.appendLine("IncludedApplications = com.bondnet.nothing.selected.placeholder")
            }
        }

        sb.appendLine()
        sb.appendLine("[Peer]")
        sb.appendLine("PublicKey = ${creds.peerKey}")
        sb.appendLine("Endpoint = $ENDPOINT_HOST:$ENDPOINT_PORT")

        // Build AllowedIPs by subtracting excluded CIDRs from 0.0.0.0/0
        val excludedCidrs = routeExclusions.flatMap { it.cidrs }.toSet()
        val allowedIPs = if (excludedCidrs.isEmpty()) {
            "0.0.0.0/0, ::/0"
        } else {
            val ipv4Allowed = subtractCidrs("0.0.0.0/0", excludedCidrs.filter { it.contains(".") })
            val ipv6Part = "::/0"
            (ipv4Allowed + ipv6Part).joinToString(", ")
        }
        sb.appendLine("AllowedIPs = $allowedIPs")
        sb.appendLine("PersistentKeepalive = 25")

        return sb.toString()
    }

    /**
     * Subtracts a list of CIDRs from a base CIDR, returning the remaining CIDRs.
     * This is how WireGuard implements route exclusions — instead of 0.0.0.0/0,
     * you list all the ranges you DO want to tunnel.
     */
    private fun subtractCidrs(base: String, toRemove: List<String>): List<String> {
        if (toRemove.isEmpty()) return listOf(base)
        var current = mutableListOf(base)
        for (remove in toRemove) {
            val next = mutableListOf<String>()
            for (cidr in current) {
                next.addAll(subtractOne(cidr, remove))
            }
            current = next
        }
        return current
    }

    /**
     * Subtracts [remove] from [base], returning the remaining CIDRs.
     * If remove doesn't overlap base, returns base unchanged.
     */
    private fun subtractOne(base: String, remove: String): List<String> {
        val (baseIp, basePrefix) = parseCidr(base) ?: return listOf(base)
        val (removeIp, removePrefix) = parseCidr(remove) ?: return listOf(base)

        // If remove doesn't overlap base, base is unchanged
        if (!overlaps(baseIp, basePrefix, removeIp, removePrefix)) return listOf(base)
        // If remove contains base entirely, nothing left
        if (removePrefix <= basePrefix && contains(removeIp, removePrefix, baseIp)) return emptyList()

        // Split base into halves until we can exclude remove
        val result = mutableListOf<String>()
        var prefix = basePrefix
        var ip = baseIp
        while (prefix < 32) {
            prefix++
            val sibling = ip xor (1 shl (32 - prefix))
            if (contains(removeIp, removePrefix, ip)) {
                ip = ip // keep going down the remove branch
            } else {
                result.add(intToCidr(sibling, prefix))
                // ip stays on the branch containing remove
            }
            if (prefix == removePrefix) {
                // We've reached the exact remove block — don't add it
                break
            }
        }
        return result
    }

    private fun parseCidr(cidr: String): Pair<Int, Int>? {
        return try {
            val parts = cidr.split("/")
            val prefix = parts[1].toInt()
            val octets = parts[0].split(".").map { it.toInt() }
            val ip = (octets[0] shl 24) or (octets[1] shl 16) or (octets[2] shl 8) or octets[3]
            Pair(ip, prefix)
        } catch (e: Exception) { null }
    }

    private fun contains(networkIp: Int, prefix: Int, ip: Int): Boolean {
        if (prefix == 0) return true
        val mask = (-1 shl (32 - prefix))
        return (networkIp and mask) == (ip and mask)
    }

    private fun overlaps(ip1: Int, prefix1: Int, ip2: Int, prefix2: Int): Boolean {
        val minPrefix = minOf(prefix1, prefix2)
        return contains(ip1, minPrefix, ip2)
    }

    private fun intToCidr(ip: Int, prefix: Int): String {
        val a = (ip ushr 24) and 0xFF
        val b = (ip ushr 16) and 0xFF
        val c = (ip ushr 8) and 0xFF
        val d = ip and 0xFF
        return "$a.$b.$c.$d/$prefix"
    }

    // ── Handshake / reachability check ────────────────────────────────────────

    /**
     * Checks whether the WARP endpoint is reachable via a TCP connect probe.
     *
     * This is the "real WARP indicator" — not just "is the tun up" but
     * "can we actually reach Cloudflare's endpoint right now."
     *
     * UDP (which WireGuard actually uses) can't be probed without a full
     * WG handshake, so we use TCP port 443 on the resolved endpoint as a
     * proxy. If Cloudflare's infrastructure is reachable, the WG endpoint is too.
     */
    suspend fun isEndpointReachable(): Boolean = withContext(Dispatchers.IO) {
        try {
            val addr = InetSocketAddress(InetAddress.getByName(ENDPOINT_HOST), 443)
            Socket().use { s ->
                s.connect(addr, 3000)
                true
            }
        } catch (e: Exception) {
            false
        }
    }

    fun clearCreds() {
        prefs.edit().remove(KEY_CREDS).apply()
        Log.i(TAG, "WARP credentials cleared")
    }

    fun hasCreds() = loadCreds() != null

    // ── Persistence ───────────────────────────────────────────────────────────

    private fun saveCreds(creds: WarpCredentials) =
        prefs.edit().putString(KEY_CREDS, gson.toJson(creds)).apply()

    private fun loadCreds(): WarpCredentials? {
        val json = prefs.getString(KEY_CREDS, null) ?: return null
        return try { gson.fromJson(json, WarpCredentials::class.java) }
        catch (e: Exception) { null }
    }
}

data class WarpCredentials(
    val deviceId:   String,
    val token:      String,
    val privateKey: String,
    val publicKey:  String,
    val peerKey:    String,
    val ipv4:       String,
    val ipv6:       String
)
