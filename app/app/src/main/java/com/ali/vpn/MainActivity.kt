package com.ali.vpn

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import android.util.Log
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import de.blinkt.openvpn.core.ConnectionStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Ali VPN — single-screen private VPN client (English UI, Surfshark style).
 *
 * Big Connect button in the centre, live status, session data, and a server
 * list. The tunnel only comes up through the WireGuard Go backend via
 * VpnService; there is no proxy fallback and no third-party service.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var controller: VpnController
    private lateinit var ovpnController: OpenVpnController
    private val handler = Handler(Looper.getMainLooper())
    private var sessionStartMs: Long = 0L
    private var statsRunning = false
    private var wantsConnection = false
    private var reconnectAttempts = 0
    /** Live public (exit) IP as seen by websites — fetched through the tunnel. */
    private var publicIp: String? = null
    private var lastIpFetchMs: Long = 0L
    /** When the last OpenVPN connect attempt started (handshake grace period). */
    private var ovpnConnectStartedAt: Long = 0L

    /** Which backend the selected location uses: "openvpn" for a VPN Gate
     * location, "wireguard" for a Proton location or a manual config. */
    private fun activeBackend(): String =
        if (VpnGateLocations.getActiveLocation(this) != null) "openvpn" else "wireguard"

    /** True when either tunnel is up (OpenVPN needs a full CONNECTED state).
     * While OpenVPN is still handshaking, it counts as up for up to 30s so
     * the reconnect watcher does not restart it mid-handshake. */
    private fun isAnyUp(): Boolean {
        if (controller.isUp) return true
        if (ovpnController.isConnected) return true
        if (ovpnController.isActive &&
            SystemClock.elapsedRealtime() - ovpnConnectStartedAt < 30_000
        ) return true
        return false
    }

    /** True when a location (either backend) or a manual config is selected. */
    private fun isAnyBackendConfigured(): Boolean {
        if (VpnGateLocations.getActiveLocation(this) != null) return true
        return ServerStore.isConfigured(this)
    }

    /** Remote server IP of the selected location, either backend. */
    private fun currentRemoteIp(): String? =
        VpnGateLocations.activeRemoteIp(this) ?: Locations.activeEndpointIp(this)

    /** Watches the tunnel while the user wants to stay connected; if it drops
     * and the kill switch is on, reconnects to the same location/IP. */
    private val reconnectRunnable = object : Runnable {
        override fun run() {
            if (!wantsConnection) return
            if (!isAnyUp()) {
                if (isKillSwitchOn() && reconnectAttempts < 10) {
                    reconnectAttempts++
                    startTunnel(quiet = true)
                } else {
                    wantsConnection = false
                    updateConnectionUi(connected = false)
                    Toast.makeText(
                        this@MainActivity, R.string.reconnect_failed, Toast.LENGTH_LONG
                    ).show()
                    return
                }
            }
            handler.postDelayed(this, 5000)
        }
    }

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            startTunnel()
        } else {
            Toast.makeText(this, R.string.vpn_permission_denied, Toast.LENGTH_LONG).show()
        }
    }

    private val statsRunnable = object : Runnable {
        override fun run() {
            if (!isAnyUp()) {
                statsRunning = false
                return
            }
            updateStats()
            handler.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Last-resort crash log: if anything still crashes, the stack
        // trace is saved here so it can be read after the app closes.
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val log = File(getExternalFilesDir(null), "ali-vpn-crash.log")
                log.appendText("\n--- ${java.util.Date()} ---\n${Log.getStackTraceString(error)}\n")
            } catch (_: Throwable) {
            }
            defaultHandler?.uncaughtException(thread, error)
        }
        setContentView(R.layout.activity_main)

        // If the app closed last time, show WHY on screen right away,
        // so the reason can be screenshotted instead of guessed.
        showLastCrashIfAny()

        try {
            controller = VpnController(this)
        } catch (e: Throwable) {
            // Includes UnsatisfiedLinkError if the native WireGuard library is missing.
            Toast.makeText(
                this,
                getString(R.string.backend_error, e.message ?: "unknown"),
                Toast.LENGTH_LONG
            ).show()
            finish()
            return
        }

        // Generate the client key pair on first launch (private storage only).
        ClientKeys.publicKey(this)

        // OpenVPN (VPN Gate) controller. Its state callback runs on a binder
        // thread, so it is posted to the UI thread here. If OpenVPN init
        // fails for any reason, the app must still open (WireGuard keeps
        // working) — so this is guarded and the controller is nullable.
        try {
            ovpnController = OpenVpnController(this)
            ovpnController.onStateChanged = { level ->
                handler.post { onOpenVpnState(level) }
            }
        } catch (e: Throwable) {
            // OpenVPN unavailable; fall back to a no-op controller so the
            // rest of the app (WireGuard) keeps working.
            ovpnController = OpenVpnController.createDisabled(this)
        }

        // Pre-loaded free locations: load bundled configs, default to US.
        Locations.ensureLoaded(this)
        if (!ImportedConfig.hasImported(this) && Locations.hasAny(this)) {
            Locations.select(this, "us")
        }

        findViewById<MaterialButton>(R.id.connectButton).setOnClickListener { onConnectClicked() }
        findViewById<View>(R.id.usRow).setOnClickListener { showLocationPicker() }
        findViewById<Button>(R.id.setupButton).setOnClickListener { showSetupDialog() }
        findViewById<MaterialButton>(R.id.killSwitchButton).setOnClickListener {
            setKillSwitchOn(!isKillSwitchOn())
        }
        updateKillSwitchButton()
        findViewById<MaterialButton>(R.id.autoConnectButton).setOnClickListener {
            setAutoConnectOn(!isAutoConnectOn())
        }
        updateAutoConnectButton()

        findViewById<TextView>(R.id.versionLine).text =
            "Ali VPN v${appVersionCode()} • " +
                getString(R.string.version_line, controller.backendVersion())

        // Launch NEVER starts the tunnel by itself any more — no delayed
        // auto-connect at all. The user taps CONNECT; that is the only
        // way a tunnel starts. (Auto-connect still works when the user
        // turns it on with the button.)
        updateConnectionUi(connected = false)
        updateServerListUi()
    }

    override fun onResume() {
        super.onResume()
        updateServerListUi()
        if (isAnyUp()) {
            if (publicIp == null) fetchPublicIp()
            if (!statsRunning) {
                statsRunning = true
                handler.post(statsRunnable)
            }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(statsRunnable)
        handler.removeCallbacks(reconnectRunnable)
        if (::ovpnController.isInitialized) ovpnController.release()
        super.onDestroy()
    }

    private fun onConnectClicked() {
        if (isAnyUp()) {
            stopTunnel()
            return
        }
        if (!isAnyBackendConfigured()) {
            showSetupDialog()
            return
        }
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            startTunnel()
        }
    }

    private fun startTunnel(quiet: Boolean = false) {
        if (activeBackend() == "openvpn") {
            startOpenVpnTunnel(quiet)
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                controller.start()
                withContext(Dispatchers.Main) {
                    sessionStartMs = SystemClock.elapsedRealtime()
                    wantsConnection = true
                    reconnectAttempts = 0
                    markConnectedBefore()
                    handler.removeCallbacks(reconnectRunnable)
                    handler.post(reconnectRunnable)
                    updateConnectionUi(connected = true)
                    fetchPublicIp()
                    if (!statsRunning) {
                        statsRunning = true
                        handler.post(statsRunnable)
                    }
                }
            } catch (e: Throwable) {
                // Throwable, not just Exception: native tunnel errors are
                // Errors, and one must never kill the app — show the reason
                // on screen instead so it can be read and fixed.
                withContext(Dispatchers.Main) {
                    updateConnectionUi(connected = false)
                    findViewById<TextView>(R.id.ipLine).text =
                        getString(R.string.connect_failed, e.message ?: "unknown")
                    if (!quiet) {
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.connect_failed, e.message ?: "unknown"),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    /**
     * Starts the OpenVPN tunnel for the selected VPN Gate location. The
     * service connects asynchronously; onOpenVpnState flips the UI to
     * connected when the tunnel is fully established.
     */
    private fun startOpenVpnTunnel(quiet: Boolean = false) {
        val loc = VpnGateLocations.getActiveLocation(this) ?: run {
            updateConnectionUi(connected = false)
            if (!quiet) {
                Toast.makeText(this, R.string.location_unavailable, Toast.LENGTH_LONG).show()
            }
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                ovpnController.start(loc.asset, "Ali VPN — ${loc.name}")
                withContext(Dispatchers.Main) {
                    sessionStartMs = SystemClock.elapsedRealtime()
                    ovpnConnectStartedAt = SystemClock.elapsedRealtime()
                    wantsConnection = true
                    reconnectAttempts = 0
                    markConnectedBefore()
                    handler.removeCallbacks(reconnectRunnable)
                    handler.post(reconnectRunnable)
                    updateConnectionUi(connected = false, connecting = true)
                }
            } catch (e: Throwable) {
                // Throwable, not just Exception: native tunnel errors are
                // Errors, and one must never kill the app — show the reason
                // on screen instead so it can be read and fixed.
                withContext(Dispatchers.Main) {
                    updateConnectionUi(connected = false)
                    findViewById<TextView>(R.id.ipLine).text =
                        getString(R.string.connect_failed, e.message ?: "unknown")
                    if (!quiet) {
                        Toast.makeText(
                            this@MainActivity,
                            getString(R.string.connect_failed, e.message ?: "unknown"),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    /** OpenVPN state changes arrive here (on the UI thread). */
    private fun onOpenVpnState(level: ConnectionStatus) {
        if (activeBackend() != "openvpn") return
        when (level) {
            ConnectionStatus.LEVEL_CONNECTED -> {
                if (!wantsConnection) return
                markConnectedBefore()
                updateConnectionUi(connected = true)
                fetchPublicIp()
                if (!statsRunning) {
                    statsRunning = true
                    handler.post(statsRunnable)
                }
            }
            ConnectionStatus.LEVEL_NOTCONNECTED,
            ConnectionStatus.LEVEL_AUTH_FAILED -> {
                if (wantsConnection) {
                    // Dropped; the reconnect watcher retries if the kill
                    // switch is on, otherwise the UI goes back to idle.
                    updateConnectionUi(connected = false)
                }
            }
            else -> {
                // Connecting states: keep the "connecting" UI.
                if (wantsConnection) updateConnectionUi(connected = false, connecting = true)
            }
        }
    }

    private fun stopTunnel() {
        wantsConnection = false
        publicIp = null
        handler.removeCallbacks(reconnectRunnable)
        val stopOvpn = ovpnController.isActive || activeBackend() == "openvpn"
        lifecycleScope.launch(Dispatchers.IO) {
            controller.stop()
            if (stopOvpn) ovpnController.stop()
            withContext(Dispatchers.Main) {
                handler.removeCallbacks(statsRunnable)
                statsRunning = false
                updateConnectionUi(connected = false)
            }
        }
    }

    private fun updateConnectionUi(connected: Boolean, connecting: Boolean = false) {
        val button = findViewById<MaterialButton>(R.id.connectButton)
        val pill = findViewById<TextView>(R.id.statusPill)
        val statusLine = findViewById<TextView>(R.id.statusLine)
        val ipLine = findViewById<TextView>(R.id.ipLine)
        val teal = ContextCompat.getColor(this, R.color.teal)
        val red = ContextCompat.getColor(this, R.color.red)

        if (connected) {
            button.text = getString(R.string.disconnect)
            button.setBackgroundColor(red)
            pill.text = getString(R.string.protected_status)
            pill.setBackgroundColor(teal)
            pill.setTextColor(ContextCompat.getColor(this, R.color.navy_bg))
            statusLine.text = getString(R.string.protected_line)
            // Show the live public IP (the one Google/websites see). Falls back
            // to the server IP until the live check returns.
            ipLine.text = getString(
                R.string.ip_connected,
                publicIp ?: currentRemoteIp() ?: "10.8.0.2"
            )
        } else if (connecting) {
            button.text = getString(R.string.disconnect)
            button.setBackgroundColor(red)
            pill.text = getString(R.string.connecting_status)
            pill.setBackgroundColor(ContextCompat.getColor(this, R.color.amber))
            pill.setTextColor(ContextCompat.getColor(this, R.color.navy_bg))
            val locName = VpnGateLocations.getActiveLocation(this)?.name
                ?: Locations.getActiveLocation(this)?.name
                ?: ""
            statusLine.text = getString(R.string.connecting_line, locName)
            ipLine.text = getString(R.string.ip_visible)
        } else {
            button.text = getString(R.string.connect)
            button.setBackgroundColor(teal)
            pill.text = getString(R.string.unprotected_status)
            pill.setBackgroundColor(red)
            pill.setTextColor(ContextCompat.getColor(this, R.color.white))
            statusLine.text = getString(R.string.unprotected_line)
            ipLine.text = getString(R.string.ip_visible)
            findViewById<TextView>(R.id.statDown).text = "—"
            findViewById<TextView>(R.id.statUp).text = "—"
            findViewById<TextView>(R.id.statTime).text = "00:00"
        }
    }

    private fun updateServerListUi() {
        val active = Locations.getActiveLocation(this)
        val vgActive = VpnGateLocations.getActiveLocation(this)
        val flagView = findViewById<TextView>(R.id.usFlag)
        val nameView = findViewById<TextView>(R.id.usName)
        if (vgActive != null) {
            flagView.text = vgActive.flag
            nameView.text = "${vgActive.name} — ${vgActive.server}"
        } else if (active != null) {
            flagView.text = active.flag
            nameView.text = "${active.name} — ${active.server}"
        } else if (ImportedConfig.hasImported(this)) {
            flagView.text = "✦"
            nameView.text = getString(R.string.custom_config)
        } else {
            flagView.text = "US"
            nameView.text = getString(R.string.us_node)
        }
        val usStatus = findViewById<TextView>(R.id.usStatus)
        if (isAnyBackendConfigured()) {
            // When connected, show the live public IP (the one Google sees) so
            // the app and Google always show the same IP. Otherwise the server IP.
            val ip = if (isAnyUp()) publicIp ?: currentRemoteIp()
            else currentRemoteIp()
            usStatus.text = if (ip != null) getString(R.string.server_ready_ip, ip)
            else getString(R.string.server_ready)
            usStatus.setTextColor(ContextCompat.getColor(this, R.color.teal))
        } else {
            usStatus.text = getString(R.string.server_not_configured)
            usStatus.setTextColor(ContextCompat.getColor(this, R.color.amber))
        }
    }

    /** Kill switch: ON means the VPN reconnects to the same IP if it drops. */
    private fun isKillSwitchOn(): Boolean =
        getSharedPreferences("ali_vpn_killswitch", Context.MODE_PRIVATE)
            .getBoolean("enabled", true)

    private fun setKillSwitchOn(on: Boolean) {
        getSharedPreferences("ali_vpn_killswitch", Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", on).apply()
        updateKillSwitchButton()
        Toast.makeText(
            this,
            if (on) R.string.kill_switch_enabled else R.string.kill_switch_disabled,
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun updateKillSwitchButton() {
        findViewById<MaterialButton>(R.id.killSwitchButton).text =
            if (isKillSwitchOn()) getString(R.string.kill_switch_on)
            else getString(R.string.kill_switch_off)
    }

    /** Auto-connect: ON means the VPN connects to the same static IP by itself
     *  whenever the app opens (including after the phone was off and on again). */
    private fun isAutoConnectOn(): Boolean =
        getSharedPreferences("ali_vpn_autoconnect", Context.MODE_PRIVATE)
            .getBoolean("enabled", true)

    /** The APK's version code (v18, v19, …), shown on the main screen. */
    private fun appVersionCode(): Long = try {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P)
            packageManager.getPackageInfo(packageName, 0).longVersionCode
        else
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionCode.toLong()
    } catch (_: Throwable) {
        0L
    }

    /**
     * If a previous run crashed, its stack trace was saved to
     * ali-vpn-crash.log. Show the most recent one in a dialog so the
     * exact reason is visible on screen instead of guessed.
     */
    private fun showLastCrashIfAny() {
        try {
            val log = File(getExternalFilesDir(null), "ali-vpn-crash.log")
            if (!log.exists() || log.length() == 0L) return
            val text = log.readText().takeLast(1200)
            AlertDialog.Builder(this)
                .setTitle("Why the app closed last time")
                .setMessage(text)
                .setPositiveButton("OK") { d, _ -> d.dismiss() }
                .setNeutralButton("Clear log") { _, _ ->
                    try {
                        log.delete()
                    } catch (_: Throwable) {
                    }
                }
                .show()
        } catch (_: Throwable) {
            // Never let the diagnosis itself break the launch.
        }
    }

    /** True once a tunnel has come up successfully on this phone at least
     *  once. Auto-connect at launch is only allowed after that proof. */
    private fun hasConnectedBefore(): Boolean =
        getSharedPreferences("ali_vpn_autoconnect", Context.MODE_PRIVATE)
            .getBoolean("connected_before", false)

    private fun markConnectedBefore() {
        getSharedPreferences("ali_vpn_autoconnect", Context.MODE_PRIVATE).edit()
            .putBoolean("connected_before", true).apply()
    }

    private fun setAutoConnectOn(on: Boolean) {
        getSharedPreferences("ali_vpn_autoconnect", Context.MODE_PRIVATE).edit()
            .putBoolean("enabled", on).apply()
        updateAutoConnectButton()
        Toast.makeText(
            this,
            if (on) R.string.auto_connect_enabled else R.string.auto_connect_disabled,
            Toast.LENGTH_SHORT
        ).show()
        if (on) autoConnectIfEnabled()
    }

    private fun updateAutoConnectButton() {
        findViewById<MaterialButton>(R.id.autoConnectButton).text =
            if (isAutoConnectOn()) getString(R.string.auto_connect_on)
            else getString(R.string.auto_connect_off)
    }

    /** Connects to the last selected location (same static IP) if auto-connect
     *  is on. Reuses the normal connect flow, including the VPN permission. */
    private fun autoConnectIfEnabled() {
        try {
            if (!isAutoConnectOn() || isAnyUp()) return
            if (!isAnyBackendConfigured()) return
            val prepareIntent = VpnService.prepare(this)
            if (prepareIntent != null) {
                vpnPermissionLauncher.launch(prepareIntent)
            } else {
                startTunnel(quiet = true)
            }
        } catch (e: Throwable) {
            // Auto-connect must never crash the app; the user can always
            // tap CONNECT manually.
        }
    }

    /**
     * Location picker with two sections: Proton (WireGuard) locations first,
     * then the VPN Gate (OpenVPN — volunteer servers) countries. Picking a
     * location in one section clears the other section's selection, so the
     * active backend is always unambiguous.
     */
    private sealed interface PickerRow
    private data class PickerHeader(val text: String) : PickerRow
    private data class PickerProton(val loc: VpnLocation) : PickerRow
    private data class PickerVpnGate(val loc: VpnGateLocation) : PickerRow

    private fun showLocationPicker() {
        val proton = Locations.available(this)
        if (proton.isEmpty() && VpnGateLocations.ALL.isEmpty()) {
            showSetupDialog()
            return
        }
        val rows = ArrayList<PickerRow>()
        if (proton.isNotEmpty()) {
            rows += PickerHeader(getString(R.string.location_section_proton))
            proton.forEach { rows += PickerProton(it) }
        }
        rows += PickerHeader(getString(R.string.location_section_vpngate))
        VpnGateLocations.ALL.forEach { rows += PickerVpnGate(it) }

        val activeProton = Locations.getActiveLocation(this)?.code
        val activeVg = VpnGateLocations.getActiveLocation(this)?.code

        val listView = ListView(this)
        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = rows.size
            override fun getItem(position: Int): Any = rows[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getViewTypeCount(): Int = 2
            override fun getItemViewType(position: Int): Int =
                if (rows[position] is PickerHeader) 0 else 1

            override fun isEnabled(position: Int): Boolean =
                rows[position] !is PickerHeader

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = rows[position]
                if (row is PickerHeader) {
                    val tv = (convertView as? TextView) ?: TextView(this@MainActivity).apply {
                        setPadding(48, 36, 48, 8)
                        textSize = 13f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(ContextCompat.getColor(context, R.color.text_muted))
                    }
                    tv.text = row.text
                    return tv
                }
                val tv = (convertView as? TextView) ?: TextView(this@MainActivity).apply {
                    setPadding(48, 20, 48, 20)
                    textSize = 16f
                    setTextColor(ContextCompat.getColor(context, R.color.white))
                }
                tv.setTypeface(null, Typeface.NORMAL)
                when (row) {
                    is PickerProton -> {
                        val ip = Locations.endpointIp(this@MainActivity, row.loc.code)
                        tv.text = if (ip != null) "${row.loc.flag} ${row.loc.name} — ${row.loc.server} — $ip"
                        else "${row.loc.flag} ${row.loc.name} — ${row.loc.server}"
                        if (row.loc.code == activeProton && activeVg == null) {
                            tv.setTypeface(null, Typeface.BOLD)
                        }
                    }
                    is PickerVpnGate -> {
                        val ip = VpnGateLocations.remoteIp(this@MainActivity, row.loc.code)
                        val note = getString(R.string.vpngate_volunteer)
                        tv.text = if (ip != null) "${row.loc.flag} ${row.loc.name} — $note — $ip"
                        else "${row.loc.flag} ${row.loc.name} — $note"
                        if (row.loc.code == activeVg) tv.setTypeface(null, Typeface.BOLD)
                    }
                    else -> {}
                }
                return tv
            }
        }
        listView.adapter = adapter
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.location_picker_title)
            .setView(listView)
            .setNegativeButton(R.string.cancel, null)
            .create()
        listView.setOnItemClickListener { _, _, position, _ ->
            when (val row = rows[position]) {
                is PickerProton -> {
                    if (Locations.select(this, row.loc.code)) {
                        VpnGateLocations.clearActive(this)
                        updateServerListUi()
                        Toast.makeText(
                            this, getString(R.string.location_selected, row.loc.name),
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        Toast.makeText(this, R.string.location_unavailable, Toast.LENGTH_LONG).show()
                    }
                }
                is PickerVpnGate -> {
                    if (VpnGateLocations.select(this, row.loc.code)) {
                        Locations.clearActive(this)
                        updateServerListUi()
                        Toast.makeText(
                            this, getString(R.string.location_selected, row.loc.name),
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        Toast.makeText(this, R.string.location_unavailable, Toast.LENGTH_LONG).show()
                    }
                }
                else -> {}
            }
            dialog.dismiss()
        }
        dialog.show()
    }

    /**
     * Fetches the live public (exit) IP through the tunnel, i.e. the exact IP
     * Google and websites see. The server endpoint IP in the config is the IP
     * the app connects TO; the exit IP is what the server sends traffic out
     * FROM, and those two can differ (e.g. endpoint .110, exit .114). Showing
     * the live exit IP keeps the app and Google on the same number.
     */
    private fun fetchPublicIp() {
        lifecycleScope.launch(Dispatchers.IO) {
            val ip = try {
                val conn = URL("https://api.ipify.org").openConnection() as HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.requestMethod = "GET"
                val text = conn.inputStream.bufferedReader().use { it.readText() }.trim()
                conn.disconnect()
                if (text.isNotEmpty() && text.all { it.isDigit() || it == '.' || it == ':' }) text else null
            } catch (e: Exception) {
                null
            }
            if (ip != null && ip != publicIp) {
                publicIp = ip
                withContext(Dispatchers.Main) {
                    if (isAnyUp()) {
                        updateConnectionUi(connected = true)
                        updateServerListUi()
                    }
                }
            }
        }
    }

    private fun updateStats() {
        // Keep retrying the live exit-IP check until it succeeds. The
        // first fetch at connect time can fail while the tunnel is
        // still coming up; without a retry the "Your IP" line stays
        // stuck on the server IP instead of the IP websites see.
        if (publicIp == null &&
            SystemClock.elapsedRealtime() - lastIpFetchMs > 15000) {
            lastIpFetchMs = SystemClock.elapsedRealtime()
            fetchPublicIp()
        }
        if (activeBackend() == "openvpn") {
            findViewById<TextView>(R.id.statDown).text = formatBytes(ovpnController.bytesIn)
            findViewById<TextView>(R.id.statUp).text = formatBytes(ovpnController.bytesOut)
            val elapsed = SystemClock.elapsedRealtime() - sessionStartMs
            val minutes = (elapsed / 1000 / 60).toInt()
            val seconds = ((elapsed / 1000) % 60).toInt()
            findViewById<TextView>(R.id.statTime).text =
                String.format("%02d:%02d", minutes, seconds)
            return
        }
        val stats = controller.statistics() ?: return
        findViewById<TextView>(R.id.statDown).text = formatBytes(stats.totalRx())
        findViewById<TextView>(R.id.statUp).text = formatBytes(stats.totalTx())
        val elapsed = SystemClock.elapsedRealtime() - sessionStartMs
        val minutes = (elapsed / 1000 / 60).toInt()
        val seconds = ((elapsed / 1000) % 60).toInt()
        findViewById<TextView>(R.id.statTime).text =
            String.format("%02d:%02d", minutes, seconds)
    }

    private fun formatBytes(bytes: Long): String {
        return when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> String.format("%.1f KB", bytes / 1024.0)
            bytes < 1024 * 1024 * 1024 -> String.format("%.1f MB", bytes / 1024.0 / 1024.0)
            else -> String.format("%.2f GB", bytes / 1024.0 / 1024.0 / 1024.0)
        }
    }

    /**
     * Server setup: shows this phone's public key (copy it into the server
     * config) and the two fields the server needs — its IP:port and its
     * public key. Saved only in this app's private preferences.
     */
    private fun showSetupDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }

        val pubKeyLabel = TextView(this).apply {
            text = getString(R.string.my_public_key)
            setTextColor(ContextCompat.getColor(context, R.color.text_muted))
            textSize = 13f
        }
        val pubKeyView = TextView(this).apply {
            text = ClientKeys.publicKey(this@MainActivity)
            setTextColor(ContextCompat.getColor(context, R.color.white))
            textSize = 13f
            setTextIsSelectable(true)
        }
        val copyButton = Button(this).apply {
            text = getString(R.string.copy_public_key)
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(
                    ClipData.newPlainText(
                        "Ali VPN public key",
                        ClientKeys.publicKey(this@MainActivity)
                    )
                )
                Toast.makeText(context, R.string.copied, Toast.LENGTH_SHORT).show()
            }
        }
        val endpointInput = EditText(this).apply {
            hint = getString(R.string.server_ip_hint)
            inputType = InputType.TYPE_CLASS_TEXT
            setText(ServerStore.getEndpoint(this@MainActivity))
            setTextColor(ContextCompat.getColor(context, R.color.white))
            setHintTextColor(ContextCompat.getColor(context, R.color.text_muted))
        }
        val serverKeyInput = EditText(this).apply {
            hint = getString(R.string.server_key_hint)
            inputType = InputType.TYPE_CLASS_TEXT
            setText(ServerStore.getServerPublicKey(this@MainActivity))
            setTextColor(ContextCompat.getColor(context, R.color.white))
            setHintTextColor(ContextCompat.getColor(context, R.color.text_muted))
        }
        val note = TextView(this).apply {
            text = getString(R.string.setup_note)
            setTextColor(ContextCompat.getColor(context, R.color.text_muted))
            textSize = 13f
        }

        // Import a standard WireGuard config: multi-line paste field + Save.
        val importLabel = TextView(this).apply {
            text = getString(R.string.import_label)
            setTextColor(ContextCompat.getColor(context, R.color.text_muted))
            textSize = 13f
            setPadding(0, 32, 0, 0)
        }
        val configInput = EditText(this).apply {
            hint = getString(R.string.import_hint)
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setLines(8)
            minLines = 8
            gravity = android.view.Gravity.TOP
            typeface = android.graphics.Typeface.MONOSPACE
            setText(ImportedConfig.load(this@MainActivity)?.toConfigText() ?: "")
            setTextColor(ContextCompat.getColor(context, R.color.white))
            setHintTextColor(ContextCompat.getColor(context, R.color.text_muted))
        }
        val importNote = TextView(this).apply {
            text = getString(R.string.import_note)
            setTextColor(ContextCompat.getColor(context, R.color.text_muted))
            textSize = 13f
        }
        val saveConfigButton = Button(this).apply {
            text = getString(R.string.save_imported_config)
            setOnClickListener {
                val result = ImportedConfig.parse(configInput.text.toString())
                result.onSuccess { config ->
                    ImportedConfig.save(this@MainActivity, config)
                    Locations.markManual(this@MainActivity)
                    updateServerListUi()
                    Toast.makeText(
                        context, R.string.imported_config_saved, Toast.LENGTH_SHORT
                    ).show()
                }.onFailure { error ->
                    Toast.makeText(
                        context,
                        getString(R.string.imported_config_invalid, error.message ?: "unknown"),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
        val removeConfigButton = Button(this).apply {
            text = getString(R.string.remove_imported_config)
            visibility = if (ImportedConfig.hasImported(this@MainActivity)) {
                View.VISIBLE
            } else {
                View.GONE
            }
            setOnClickListener {
                ImportedConfig.clear(this@MainActivity)
                Locations.clearActive(this@MainActivity)
                configInput.setText("")
                it.visibility = View.GONE
                updateServerListUi()
                Toast.makeText(
                    context, R.string.imported_config_removed, Toast.LENGTH_SHORT
                ).show()
            }
        }

        container.addView(pubKeyLabel)
        container.addView(pubKeyView)
        container.addView(copyButton)
        container.addView(endpointInput)
        container.addView(serverKeyInput)
        container.addView(note)
        container.addView(importLabel)
        container.addView(configInput)
        container.addView(importNote)
        container.addView(saveConfigButton)
        container.addView(removeConfigButton)

        AlertDialog.Builder(this)
            .setTitle(R.string.server_setup_title)
            .setView(container)
            .setPositiveButton(R.string.save) { _, _ ->
                ServerStore.saveServer(
                    this,
                    endpointInput.text.toString(),
                    serverKeyInput.text.toString()
                )
                updateServerListUi()
                if (ServerStore.isConfigured(this)) {
                    Toast.makeText(this, R.string.server_saved, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, R.string.server_incomplete, Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
