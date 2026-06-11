package com.bondnet.ui

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bondnet.BondPrefs
import com.bondnet.BondSettings
import com.bondnet.R
import com.bondnet.RouteExclusion
import com.bondnet.TunnelMode
import com.bondnet.databinding.ActivityMainBinding
import com.bondnet.service.BondVpnService
import com.bondnet.service.WarpStatus
import com.bondnet.warp.WarpManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    companion object { private const val VPN_REQ = 100 }

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: BondPrefs
    private var allApps: List<AppListItem> = emptyList()
    private var appsLoaded = false

    // Refreshes the "Current WiFi" display whenever connection state changes
    private val wifiReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val ssid = currentSsid()
            refreshCurrentSsid()
            // Push to service — it can't read SSID reliably in background on Android 13+
            BondVpnService.notifySsidChanged(ssid)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = BondPrefs.get(this)

        setupToggle()
        setupModeSelector()
        setupAppButton()
        setupRouteExclusions()
        setupTrustedNetworks()
        setupSettings()
        observePrefs()
        observeStatus()
        requestNotificationPermission()
        requestLocationPermission()

        if (intent.getBooleanExtra("request_vpn_permission", false)) requestVpnPermission()

        lifecycleScope.launch {
            allApps = loadApps(this@MainActivity)
            appsLoaded = true
        }
    }

    override fun onResume() {
        super.onResume()
        BondVpnService.onStatusChange = { runOnUiThread { updateStatusUI(it) } }
        updateStatusUI(BondVpnService.status)
        @Suppress("DEPRECATION")
        registerReceiver(wifiReceiver, IntentFilter(WifiManager.NETWORK_STATE_CHANGED_ACTION))
        // Push current SSID immediately so service has it on resume
        val ssid = currentSsid()
        refreshCurrentSsid()
        BondVpnService.notifySsidChanged(ssid)
    }

    override fun onPause() {
        super.onPause()
        BondVpnService.onStatusChange = null
        runCatching { unregisterReceiver(wifiReceiver) }
    }

    // ── Notification permission ───────────────────────────────────────────────

    private fun requestLocationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION), 201)
            }
        }
    }

    // ── Route exclusions ──────────────────────────────────────────────────────

    private fun setupRouteExclusions() {
        val container = binding.llRouteExclusions
        container.removeAllViews()
        RouteExclusion.entries.forEach { route ->
            val row = layoutInflater.inflate(R.layout.item_route_exclusion, container, false)
            row.findViewById<TextView>(R.id.tv_route_label).text = route.label
            row.findViewById<TextView>(R.id.tv_route_desc).text = route.description
            row.findViewById<TextView>(R.id.tv_route_cidrs).text =
                route.cidrs.joinToString(" · ")
            val sw = row.findViewById<androidx.appcompat.widget.SwitchCompat>(R.id.sw_route)
            sw.isChecked = route in prefs.current.enabledRouteExclusions
            sw.setOnCheckedChangeListener { _, on ->
                prefs.setRouteExclusion(route, on)
                if (BondVpnService.isRunning) restartVpn()
            }
            container.addView(row)
        }
    }

    // ── Trusted networks ──────────────────────────────────────────────────────

    private fun setupTrustedNetworks() {
        binding.switchTrustedEnabled.setOnCheckedChangeListener { _, on ->
            prefs.setTrustedNetworksEnabled(on)
        }

        binding.btnAddCurrentNetwork.setOnClickListener {
            val ssid = currentSsid()
            if (ssid != null) {
                prefs.addTrustedNetwork(ssid)
                refreshTrustedList()
                BondVpnService.notifySsidChanged(ssid)  // push so service evaluates with updated list
                BondVpnService.recheckTrust()
                Toast.makeText(this, "Added: $ssid", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Not connected to WiFi or permission needed", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnAddManualNetwork.setOnClickListener {
            val ssid = binding.etSsidEntry.text.toString().trim()
            if (ssid.isNotBlank()) {
                prefs.addTrustedNetwork(ssid)
                binding.etSsidEntry.text?.clear()
                refreshTrustedList()
                BondVpnService.notifySsidChanged(currentSsid())
                BondVpnService.recheckTrust()
            }
        }

        refreshCurrentSsid()
        refreshTrustedList()
    }

    private fun refreshCurrentSsid() {
        val ssid = currentSsid()
        binding.tvCurrentSsid.text = if (ssid != null) "Current: $ssid" else "Not connected to WiFi"
    }

    private fun refreshTrustedList() {
        val container = binding.llTrustedNetworks
        container.removeAllViews()
        prefs.current.trustedNetworks.sorted().forEach { ssid ->
            val row = layoutInflater.inflate(R.layout.item_trusted_network, container, false)
            row.findViewById<TextView>(R.id.tv_ssid).text = ssid
            row.findViewById<android.widget.ImageButton>(R.id.btn_remove_network).setOnClickListener {
                prefs.removeTrustedNetwork(ssid)
                refreshTrustedList()
                BondVpnService.recheckTrust()  // resume if we just removed the current network
            }
            container.addView(row)
        }
    }

    private fun currentSsid(): String? {
        return try {
            val wm = applicationContext.getSystemService(android.net.wifi.WifiManager::class.java)
            val info = wm.connectionInfo ?: return null
            info.ssid?.removePrefix("\"")?.removeSuffix("\"")
                ?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }
        } catch (e: Exception) { null }
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 200)
            }
        }
    }

    // ── VPN toggle ────────────────────────────────────────────────────────────

    private fun setupToggle() {
        binding.btnToggle.setOnClickListener {
            if (BondVpnService.isRunning) stopVpn() else requestVpnPermission()
        }
    }

    private fun requestVpnPermission() {
        val i = VpnService.prepare(this)
        if (i != null) startActivityForResult(i, VPN_REQ) else startVpn()
    }

    @Deprecated("Required for VPN permission")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == VPN_REQ && resultCode == Activity.RESULT_OK) startVpn()
    }

    private fun startVpn() {
        startForegroundService(Intent(this, BondVpnService::class.java))
        updateStatusUI(WarpStatus.CONNECTING)
    }

    private fun stopVpn() {
        startService(Intent(this, BondVpnService::class.java).apply { action = BondVpnService.ACTION_STOP })
        updateStatusUI(WarpStatus.STOPPED)
    }

    // ── Status ────────────────────────────────────────────────────────────────

    private fun updateStatusUI(s: WarpStatus) {
        val (icon, label, color) = when (s) {
            WarpStatus.CONNECTED  -> Triple("⚡", "WARP Connected",   getColor(R.color.status_green))
            WarpStatus.CONNECTING -> Triple("⏳", "Connecting…",      getColor(R.color.status_yellow))
            WarpStatus.DEGRADED   -> Triple("⚠", "WARP Unreachable", getColor(R.color.status_red))
            WarpStatus.STOPPED    -> Triple("○", "Stopped",           getColor(R.color.text_muted))
        }
        binding.tvStatusIcon.text  = icon
        binding.tvStatusLabel.text = label
        binding.tvStatusIcon.setTextColor(color)
        binding.tvStatusLabel.setTextColor(color)
        val running = BondVpnService.isRunning
        binding.btnToggle.text = if (running) "Stop" else "Start"
        binding.btnToggle.backgroundTintList = android.content.res.ColorStateList.valueOf(
            if (running) getColor(R.color.status_red) else getColor(R.color.accent_orange)
        )
    }

    // ── Mode ──────────────────────────────────────────────────────────────────

    private fun setupModeSelector() {
        binding.btnWhitelist.setOnClickListener { setMode(TunnelMode.WHITELIST) }
        binding.btnBlacklist.setOnClickListener { setMode(TunnelMode.BLACKLIST) }
    }

    private fun setMode(mode: TunnelMode) {
        prefs.setTunnelMode(mode)
        if (BondVpnService.isRunning) restartVpn()
    }

    private fun highlightMode(mode: TunnelMode) {
        val orange = getColor(R.color.accent_orange)
        val muted  = getColor(R.color.text_muted)
        binding.btnWhitelist.setTextColor(if (mode == TunnelMode.WHITELIST) orange else muted)
        binding.btnBlacklist.setTextColor(if (mode == TunnelMode.BLACKLIST) orange else muted)
        binding.tvModeDesc.text = when (mode) {
            TunnelMode.WHITELIST -> "Only checked apps go through WARP"
            TunnelMode.BLACKLIST -> "All apps go through WARP except checked"
        }
    }

    // ── App picker ────────────────────────────────────────────────────────────

    private fun setupAppButton() {
        binding.btnPickApps.setOnClickListener { showAppPicker() }
    }

    private fun showAppPicker() {
        val sheet = BottomSheetDialog(this, R.style.BottomSheetStyle)
        val view  = LayoutInflater.from(this).inflate(R.layout.bottom_sheet_apps, null)
        sheet.setContentView(view)
        sheet.behavior.peekHeight = (resources.displayMetrics.heightPixels * 0.9).toInt()
        sheet.behavior.skipCollapsed = true

        val tvTitle  = view.findViewById<TextView>(R.id.tv_sheet_title)
        val tvCount  = view.findViewById<TextView>(R.id.tv_sheet_count)
        val etSearch = view.findViewById<EditText>(R.id.et_sheet_search)
        val recycler = view.findViewById<RecyclerView>(R.id.recycler_sheet_apps)

        val mode = prefs.current.tunnelMode
        tvTitle.text = if (mode == TunnelMode.WHITELIST) "Whitelist — Apps to Tunnel"
                       else "Blacklist — Apps to Bypass WARP"

        fun currentSelected() = when (mode) {
            TunnelMode.WHITELIST -> prefs.current.whitelistApps
            TunnelMode.BLACKLIST -> prefs.current.blacklistApps
        }

        // Declare adapter first with no-op toggle, wire real toggle after filter is defined
        var adapter = AppAdapter(emptyList(), emptySet()) { _, _ -> }
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter
        tvCount.text = "${currentSelected().size} selected"

        // filter is the single place that sorts + updates the adapter
        fun filter(query: String) {
            val base = if (appsLoaded) allApps else emptyList()
            val selected = currentSelected()
            val filtered = if (query.isBlank()) base
                else base.filter {
                    it.label.contains(query, ignoreCase = true) ||
                    it.packageName.contains(query, ignoreCase = true)
                }
            adapter.update(
                filtered.sortedWith(compareBy(
                    { if (it.packageName in selected) 0 else 1 },
                    { it.label.lowercase() }
                )),
                selected
            )
        }

        // Now wire the real toggle — filter is in scope
        adapter = AppAdapter(emptyList(), emptySet()) { pkg, checked ->
            when (mode) {
                TunnelMode.WHITELIST -> if (checked) prefs.addWhitelistApp(pkg) else prefs.removeWhitelistApp(pkg)
                TunnelMode.BLACKLIST -> if (checked) prefs.addBlacklistApp(pkg) else prefs.removeBlacklistApp(pkg)
            }
            tvCount.text = "${currentSelected().size} selected"
            filter(etSearch.text?.toString() ?: "")
            if (BondVpnService.isRunning) restartVpn()
        }
        recycler.adapter = adapter

        if (!appsLoaded) {
            lifecycleScope.launch {
                allApps = loadApps(this@MainActivity)
                appsLoaded = true
                filter(etSearch.text?.toString() ?: "")
            }
        } else {
            filter("")
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = filter(s?.toString() ?: "")
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
        })

        sheet.show()
    }

    // ── Settings ──────────────────────────────────────────────────────────────

    private fun setupSettings() {
        binding.switchBootStart.setOnCheckedChangeListener { _, on -> prefs.setBootStart(on) }
        binding.switchShowStop.setOnCheckedChangeListener  { _, on -> prefs.setShowStopButton(on) }
        binding.btnResetWarp.setOnClickListener {
            WarpManager(this).clearCreds()
            prefs.setWarpRegistered(false)
            Toast.makeText(this, "WARP credentials cleared — will re-register on next start",
                Toast.LENGTH_LONG).show()
        }
    }

    // ── Observe ───────────────────────────────────────────────────────────────

    private fun observePrefs() {
        lifecycleScope.launch {
            prefs.state.collectLatest { s ->
                runOnUiThread {
                    highlightMode(s.tunnelMode)
                    binding.switchBootStart.isChecked      = s.bootStart
                    binding.switchShowStop.isChecked       = s.showStopButton
                    binding.switchTrustedEnabled.isChecked = s.trustedNetworksEnabled
                    binding.tvSelectedCount.text           = selectedCountText(s)
                    refreshCurrentSsid()
                }
            }
        }
    }

    private fun observeStatus() {
        lifecycleScope.launch {
            while (true) {
                updateStatusUI(BondVpnService.status)
                kotlinx.coroutines.delay(1000)
            }
        }
    }

    private fun selectedCountText(s: BondSettings): String {
        val wl = s.whitelistApps.size
        val bl = s.blacklistApps.size
        return when (s.tunnelMode) {
            TunnelMode.WHITELIST -> if (wl == 0) "Whitelist: no apps selected"
                else "Whitelist: $wl app${if (wl != 1) "s" else ""} tunneled"
            TunnelMode.BLACKLIST -> if (bl == 0) "Blacklist: all apps tunneled"
                else "Blacklist: $bl app${if (bl != 1) "s" else ""} bypassing WARP"
        }
    }

    private fun restartVpn() {
        stopVpn()
        android.os.Handler(mainLooper).postDelayed({ startVpn() }, 1200)
    }
}

// ── Adapter ───────────────────────────────────────────────────────────────────

class AppAdapter(
    private var apps: List<AppListItem>,
    private var selected: Set<String>,
    private val onToggle: (String, Boolean) -> Unit
) : RecyclerView.Adapter<AppAdapter.VH>() {

    inner class VH(v: View) : RecyclerView.ViewHolder(v) {
        val icon:  android.widget.ImageView = v.findViewById(R.id.iv_icon)
        val label: TextView  = v.findViewById(R.id.tv_label)
        val pkg:   TextView  = v.findViewById(R.id.tv_pkg)
        val check: android.widget.CheckBox  = v.findViewById(R.id.cb_app)
    }

    fun update(newApps: List<AppListItem>, newSelected: Set<String>) {
        apps = newApps; selected = newSelected; notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = VH(
        LayoutInflater.from(parent.context).inflate(R.layout.item_app, parent, false)
    )

    override fun getItemCount() = apps.size

    override fun onBindViewHolder(holder: VH, pos: Int) {
        val app = apps[pos]
        holder.icon.setImageDrawable(app.icon)
        holder.label.text = app.label
        holder.pkg.text   = app.packageName

        // Highlight selected apps slightly so the grouping is visually obvious
        val isSelected = app.packageName in selected
        holder.itemView.alpha = 1f
        holder.label.setTextColor(
            if (isSelected)
                holder.itemView.context.getColor(R.color.accent_orange)
            else
                holder.itemView.context.getColor(R.color.text_primary)
        )

        holder.check.setOnCheckedChangeListener(null)
        holder.check.isChecked = isSelected
        holder.check.setOnCheckedChangeListener { _, checked ->
            onToggle(app.packageName, checked)
            // Re-sort happens via prefs flow → sheet filter re-runs
        }
        holder.itemView.setOnClickListener { holder.check.toggle() }
    }
}
