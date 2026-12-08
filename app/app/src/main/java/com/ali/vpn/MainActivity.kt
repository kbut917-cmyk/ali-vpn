package com.ali.vpn

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
    private val handler = Handler(Looper.getMainLooper())
    private var sessionStartMs: Long = 0L
    private var statsRunning = false
    private var wantsConnection = false
    private var reconnectAttempts = 0
    /** Live public (exit) IP as seen by websites — fetched through the tunnel. */
    private var publicIp: String? = null

    /** Watches the tunnel while the user wants to stay connected; if it drops
     * and the kill switch is on, reconnects to the same location/IP. */
    private val reconnectRunnable = object : Runnable {
        override fun run() {
            if (!wantsConnection) return
            if (!controller.isUp) {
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
            if (!controller.isUp) {
                statsRunning = false
                return
            }
            updateStats()
            handler.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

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
            getString(R.string.version_line, controller.backendVersion())

        updateConnectionUi(connected = false)
        updateServerListUi()

        // Auto-connect: if enabled and a location is set, connect to the same
        // static IP as soon as the app opens (also after a phone restart).
        if (isAutoConnectOn() && ServerStore.isConfigured(this) && !controller.isUp) {
            handler.postDelayed({ autoConnectIfEnabled() }, 600)
        }
    }

    override fun onResume() {
        super.onResume()
        updateServerListUi()
        if (controller.isUp) {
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
        super.onDestroy()
    }

    private fun onConnectClicked() {
        if (controller.isUp) {
            stopTunnel()
            return
        }
        if (!ServerStore.isConfigured(this)) {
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
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                controller.start()
                withContext(Dispatchers.Main) {
                    sessionStartMs = SystemClock.elapsedRealtime()
                    wantsConnection = true
                    reconnectAttempts = 0
                    handler.removeCallbacks(reconnectRunnable)
                    handler.post(reconnectRunnable)
                    updateConnectionUi(connected = true)
                    fetchPublicIp()
                    if (!statsRunning) {
                        statsRunning = true
                        handler.post(statsRunnable)
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    updateConnectionUi(connected = false)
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

    private fun stopTunnel() {
        wantsConnection = false
        publicIp = null
        handler.removeCallbacks(reconnectRunnable)
        lifecycleScope.launch(Dispatchers.IO) {
            controller.stop()
            withContext(Dispatchers.Main) {
                handler.removeCallbacks(statsRunnable)
                statsRunning = false
                updateConnectionUi(connected = false)
            }
        }
    }

    private fun updateConnectionUi(connected: Boolean) {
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
            // to the server endpoint IP until the live check returns.
            ipLine.text = getString(
                R.string.ip_connected,
                publicIp ?: Locations.activeEndpointIp(this) ?: tunnelAddress()
            )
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
        val flagView = findViewById<TextView>(R.id.usFlag)
        val nameView = findViewById<TextView>(R.id.usName)
        if (active != null) {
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
        if (ServerStore.isConfigured(this)) {
            // When connected, show the live public IP (the one Google sees) so
            // the app and Google always show the same IP. Otherwise the server IP.
            val ip = if (controller.isUp) publicIp ?: Locations.activeEndpointIp(this)
            else Locations.activeEndpointIp(this)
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
        if (!isAutoConnectOn() || controller.isUp) return
        if (!ServerStore.isConfigured(this)) return
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            startTunnel(quiet = true)
        }
    }

    /** Location picker: one row per pre-loaded free location, flag + name + server. */
    private fun showLocationPicker() {
        val available = Locations.available(this)
        if (available.isEmpty()) {
            showSetupDialog()
            return
        }
        val items = available.map {
            val ip = Locations.endpointIp(this, it.code)
            if (ip != null) "${it.flag} ${it.name} — ${it.server} — $ip"
            else "${it.flag} ${it.name} — ${it.server}"
        }.toTypedArray()
        val activeCode = Locations.getActiveLocation(this)?.code
        val checked = available.indexOfFirst { it.code == activeCode }.coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(R.string.location_picker_title)
            .setSingleChoiceItems(items, checked) { dialog, which ->
                val loc = available[which]
                if (Locations.select(this, loc.code)) {
                    updateServerListUi()
                    Toast.makeText(
                        this, getString(R.string.location_selected, loc.name), Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(this, R.string.location_unavailable, Toast.LENGTH_LONG).show()
                }
                dialog.dismiss()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Tunnel address shown while connected: the imported config's address, or the default. */
    private fun tunnelAddress(): String {
        return ImportedConfig.load(this)?.address
            ?.substringBefore(",")?.trim()?.substringBefore("/") ?: "10.8.0.2"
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
                    if (controller.isUp) {
                        updateConnectionUi(connected = true)
                        updateServerListUi()
                    }
                }
            }
        }
    }

    private fun updateStats() {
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
