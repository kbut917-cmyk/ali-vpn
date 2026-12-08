package com.ali.vpn

import android.content.Context

/**
 * Parses and stores a standard WireGuard config pasted by the user at
 * runtime (Server setup screen). The config is entered by the user and
 * stored only in this app's private preferences — nothing is hard-coded
 * in the app or the repo.
 *
 * Accepted format:
 *   [Interface]
 *   PrivateKey = <44-char base64 key>
 *   Address = 10.8.0.2/32
 *   DNS = 1.1.1.1, 8.8.8.8
 *
 *   [Peer]
 *   PublicKey = <44-char base64 key>
 *   Endpoint = host:port
 *   AllowedIPs = 0.0.0.0/0, ::/0
 *
 * Only PrivateKey, PublicKey and Endpoint are required; the rest fall back
 * to the app's defaults (10.8.0.2/32, 1.1.1.1 + 8.8.8.8, all traffic,
 * keepalive 25, MTU 1280).
 */
data class ImportedConfig(
    val privateKey: String,
    val address: String,
    val dns: String,
    val publicKey: String,
    val endpoint: String,
    val allowedIPs: String,
    val persistentKeepalive: Int?,
    val mtu: Int?
) {
    /** Rebuilds the config text so the setup screen can show it for editing. */
    fun toConfigText(): String {
        val sb = StringBuilder()
        sb.append("[Interface]\n")
        sb.append("PrivateKey = ").append(privateKey).append('\n')
        sb.append("Address = ").append(address).append('\n')
        sb.append("DNS = ").append(dns).append('\n')
        mtu?.let { sb.append("MTU = ").append(it).append('\n') }
        sb.append('\n')
        sb.append("[Peer]\n")
        sb.append("PublicKey = ").append(publicKey).append('\n')
        sb.append("Endpoint = ").append(endpoint).append('\n')
        sb.append("AllowedIPs = ").append(allowedIPs).append('\n')
        persistentKeepalive?.let { sb.append("PersistentKeepalive = ").append(it).append('\n') }
        return sb.toString()
    }

    companion object {
        private const val PREFS = "ali_vpn_imported"
        private const val DEFAULT_ADDRESS = "10.8.0.2/32"
        private const val DEFAULT_DNS = "1.1.1.1, 8.8.8.8"
        private const val DEFAULT_ALLOWED_IPS = "0.0.0.0/0, ::/0"

        fun hasImported(context: Context): Boolean =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean("has_imported", false)

        fun load(context: Context): ImportedConfig? {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (!prefs.getBoolean("has_imported", false)) return null
            val privateKey = prefs.getString("private_key", "") ?: ""
            val publicKey = prefs.getString("public_key", "") ?: ""
            val endpoint = prefs.getString("endpoint", "") ?: ""
            if (privateKey.isEmpty() || publicKey.isEmpty() || endpoint.isEmpty()) return null
            return ImportedConfig(
                privateKey = privateKey,
                address = prefs.getString("address", DEFAULT_ADDRESS) ?: DEFAULT_ADDRESS,
                dns = prefs.getString("dns", DEFAULT_DNS) ?: DEFAULT_DNS,
                publicKey = publicKey,
                endpoint = endpoint,
                allowedIPs = prefs.getString("allowed_ips", DEFAULT_ALLOWED_IPS)
                    ?: DEFAULT_ALLOWED_IPS,
                persistentKeepalive = prefs.getInt("keepalive", -1).takeIf { it >= 0 },
                mtu = prefs.getInt("mtu", -1).takeIf { it > 0 }
            )
        }

        fun save(context: Context, config: ImportedConfig) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean("has_imported", true)
                .putString("private_key", config.privateKey)
                .putString("address", config.address)
                .putString("dns", config.dns)
                .putString("public_key", config.publicKey)
                .putString("endpoint", config.endpoint)
                .putString("allowed_ips", config.allowedIPs)
                .putInt("keepalive", config.persistentKeepalive ?: -1)
                .putInt("mtu", config.mtu ?: -1)
                .apply()
        }

        fun clear(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        }

        /** Parses standard WireGuard config text. Failure carries a human-readable reason. */
        fun parse(text: String): Result<ImportedConfig> {
            var section = ""
            val iface = mutableMapOf<String, String>()
            val peer = mutableMapOf<String, String>()
            for (raw in text.lines()) {
                // Strip inline comments (# or ;) — base64 keys never contain those.
                val line = raw.substringBefore("#").substringBefore(";").trim()
                if (line.isEmpty()) continue
                if (line.startsWith("[") && line.endsWith("]")) {
                    section = line.substring(1, line.length - 1).trim().lowercase()
                    continue
                }
                val eq = line.indexOf('=')
                if (eq < 0) {
                    return Result.failure(IllegalArgumentException("bad line: $line"))
                }
                val key = line.substring(0, eq).trim().lowercase()
                val value = line.substring(eq + 1).trim()
                when (section) {
                    "interface" -> iface[key] = value
                    "peer" -> peer[key] = value
                }
            }
            val privateKey = iface["privatekey"] ?: ""
            val publicKey = peer["publickey"] ?: ""
            val endpoint = peer["endpoint"] ?: ""
            if (privateKey.length != 44 || !privateKey.endsWith("=")) {
                return Result.failure(
                    IllegalArgumentException("Interface PrivateKey is missing or not a valid WireGuard key")
                )
            }
            if (publicKey.length != 44 || !publicKey.endsWith("=")) {
                return Result.failure(
                    IllegalArgumentException("Peer PublicKey is missing or not a valid WireGuard key")
                )
            }
            // Accept host:port and bracketed IPv6 [::1]:port endpoints.
            val portPart = if (endpoint.startsWith("[")) {
                endpoint.substringAfter("]:", "")
            } else {
                endpoint.substringAfter(":")
            }
            if (!endpoint.contains(":") || portPart.toIntOrNull() == null) {
                return Result.failure(
                    IllegalArgumentException("Peer Endpoint is missing or not host:port")
                )
            }
            val address = iface["address"]?.takeIf { it.isNotBlank() } ?: DEFAULT_ADDRESS
            val dns = iface["dns"]?.takeIf { it.isNotBlank() } ?: DEFAULT_DNS
            val allowedIPs = peer["allowedips"]?.takeIf { it.isNotBlank() } ?: DEFAULT_ALLOWED_IPS
            return Result.success(
                ImportedConfig(
                    privateKey = privateKey,
                    address = address,
                    dns = dns,
                    publicKey = publicKey,
                    endpoint = endpoint,
                    allowedIPs = allowedIPs,
                    persistentKeepalive = peer["persistentkeepalive"]?.toIntOrNull(),
                    mtu = iface["mtu"]?.toIntOrNull()
                )
            )
        }
    }
}
