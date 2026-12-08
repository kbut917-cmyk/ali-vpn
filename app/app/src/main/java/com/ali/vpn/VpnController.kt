package com.ali.vpn

import android.content.Context
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Statistics
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import java.io.ByteArrayInputStream

/**
 * Drives the WireGuard tunnel through the Go backend (wireguard-go userspace).
 *
 * The client address is 10.8.0.2/32 inside the private VPN network; the
 * server is 10.8.0.1. AllowedIPs covers all traffic (0.0.0.0/0, ::/0), so
 * with a single peer the backend applies kill-switch behaviour: if the
 * tunnel drops, traffic is blocked instead of leaking outside the VPN.
 */
class VpnController(context: Context) {

    private val appContext = context.applicationContext
    private val backend = GoBackend(appContext)
    private var tunnel: Tunnel? = null

    val isUp: Boolean
        get() {
            val t = tunnel ?: return false
            return try {
                backend.getState(t) == Tunnel.State.UP
            } catch (e: Exception) {
                false
            }
        }

    fun buildConfigText(): String {
        // An imported WireGuard config (pasted by the user) takes priority:
        // its own private key, address, DNS, server key, endpoint and
        // AllowedIPs drive the tunnel.
        val imported = ImportedConfig.load(appContext)
        if (imported != null) {
            val mtuLine = imported.mtu?.let { "MTU = $it" } ?: "MTU = 1280"
            val keepaliveLine = imported.persistentKeepalive?.let {
                "PersistentKeepalive = $it"
            } ?: "PersistentKeepalive = 25"
            return """
                [Interface]
                PrivateKey = ${imported.privateKey}
                Address = ${imported.address}
                DNS = ${imported.dns}
                $mtuLine

                [Peer]
                PublicKey = ${imported.publicKey}
                Endpoint = ${imported.endpoint}
                AllowedIPs = ${imported.allowedIPs}
                $keepaliveLine
            """.trimIndent()
        }
        val privateKey = ClientKeys.privateKey(appContext)
        val endpoint = ServerStore.getEndpoint(appContext)
        val serverKey = ServerStore.getServerPublicKey(appContext)
        return """
            [Interface]
            PrivateKey = $privateKey
            Address = 10.8.0.2/32
            DNS = 1.1.1.1, 8.8.8.8
            MTU = 1280

            [Peer]
            PublicKey = $serverKey
            Endpoint = $endpoint
            AllowedIPs = 0.0.0.0/0, ::/0
            PersistentKeepalive = 25
        """.trimIndent()
    }

    @Throws(Exception::class)
    fun start() {
        val config = Config.parse(
            ByteArrayInputStream(buildConfigText().toByteArray(Charsets.UTF_8))
        )
        val t = object : Tunnel {
            override fun getName(): String = "ali-vpn"
            override fun onStateChange(newState: Tunnel.State) {
                // State is reflected in the UI by polling isUp.
            }
        }
        tunnel = t
        backend.setState(t, Tunnel.State.UP, config)
    }

    fun stop() {
        val t = tunnel ?: return
        try {
            backend.setState(t, Tunnel.State.DOWN, null)
        } catch (e: Exception) {
            // Already down; nothing to do.
        }
        tunnel = null
    }

    fun statistics(): Statistics? {
        val t = tunnel ?: return null
        return try {
            backend.getStatistics(t)
        } catch (e: Exception) {
            null
        }
    }

    fun backendVersion(): String =
        try {
            backend.version
        } catch (e: Throwable) {
            "unknown"
        }
}
