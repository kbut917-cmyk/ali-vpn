package com.ali.vpn

import android.content.Context

/**
 * Stores the VPN server settings entered by Ali in the Server setup screen.
 * Nothing is hard-coded: until a real server IP and server public key are
 * saved here, the app reports the server as "Not configured" and Connect
 * opens the setup screen instead of trying to connect.
 */
object ServerStore {
    private const val PREFS = "ali_vpn_server"

    fun getEndpoint(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("endpoint", "") ?: ""

    fun getServerPublicKey(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("server_public_key", "") ?: ""

    fun saveServer(context: Context, endpoint: String, publicKey: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("endpoint", endpoint.trim())
            .putString("server_public_key", publicKey.trim())
            .apply()
    }

    /** A server counts as configured when an imported WireGuard config exists,
     * or when it has a host:port endpoint and a full key. */
    fun isConfigured(context: Context): Boolean {
        if (ImportedConfig.hasImported(context)) return true
        val ep = getEndpoint(context)
        val key = getServerPublicKey(context)
        return ep.contains(":") &&
            ep.substringBefore(":").isNotBlank() &&
            ep.substringAfter(":").toIntOrNull() != null &&
            key.length == 44 && key.endsWith("=")
    }
}
