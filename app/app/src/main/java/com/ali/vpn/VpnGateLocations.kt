package com.ali.vpn

import android.content.Context

/**
 * A bundled VPN Gate (OpenVPN) location.
 *
 * VPN Gate is a public volunteer relay project (University of Tsukuba).
 * The configs are openly distributed, use the same public shared
 * certificate/key for every user, and are NOT Ali's personal keys — so
 * they are safe to bundle in the app. Volunteer servers change often
 * and may be slow or offline; they are a bonus section, not the core.
 * Each country shows its first (best-scoring) server; the second
 * config per country is bundled as an asset for later use.
 */
data class VpnGateLocation(
    val code: String,
    val name: String,
    val flag: String,
    val server: String,
    val asset: String
)

object VpnGateLocations {
    val ALL = listOf(
        VpnGateLocation("vg_es", "Spain", "\uD83C\uDDEA\uD83C\uDDF8", "VPN Gate — volunteer", "vg_es1.ovpn"),
        VpnGateLocation("vg_fr", "France", "\uD83C\uDDEB\uD83C\uDDF7", "VPN Gate — volunteer", "vg_fr1.ovpn"),
        VpnGateLocation("vg_gb", "United Kingdom", "\uD83C\uDDEC\uD83C\uDDE7", "VPN Gate — volunteer", "vg_gb1.ovpn"),
        VpnGateLocation("vg_gd", "Grenada", "\uD83C\uDDEC\uD83C\uDDE9", "VPN Gate — volunteer", "vg_gd1.ovpn"),
        VpnGateLocation("vg_hr", "Croatia", "\uD83C\uDDED\uD83C\uDDF7", "VPN Gate — volunteer", "vg_hr1.ovpn"),
        VpnGateLocation("vg_id", "Indonesia", "\uD83C\uDDEE\uD83C\uDDE9", "VPN Gate — volunteer", "vg_id1.ovpn"),
        VpnGateLocation("vg_jp", "Japan", "\uD83C\uDDEF\uD83C\uDDF5", "VPN Gate — volunteer", "vg_jp1.ovpn"),
        VpnGateLocation("vg_kr", "South Korea", "\uD83C\uDDF0\uD83C\uDDF7", "VPN Gate — volunteer", "vg_kr1.ovpn"),
        VpnGateLocation("vg_my", "Malaysia", "\uD83C\uDDF2\uD83C\uDDFE", "VPN Gate — volunteer", "vg_my1.ovpn"),
        VpnGateLocation("vg_ro", "Romania", "\uD83C\uDDF7\uD83C\uDDF4", "VPN Gate — volunteer", "vg_ro1.ovpn"),
        VpnGateLocation("vg_ru", "Russia", "\uD83C\uDDF7\uD83C\uDDFA", "VPN Gate — volunteer", "vg_ru1.ovpn"),
        VpnGateLocation("vg_sa", "Saudi Arabia", "\uD83C\uDDF8\uD83C\uDDE6", "VPN Gate — volunteer", "vg_sa1.ovpn"),
        VpnGateLocation("vg_th", "Thailand", "\uD83C\uDDF9\uD83C\uDDED", "VPN Gate — volunteer", "vg_th1.ovpn"),
        VpnGateLocation("vg_us", "United States", "\uD83C\uDDFA\uD83C\uDDF8", "VPN Gate — volunteer", "vg_us1.ovpn"),
        VpnGateLocation("vg_vn", "Vietnam", "\uD83C\uDDFB\uD83C\uDDF3", "VPN Gate — volunteer", "vg_vn1.ovpn")
    )

    private const val PREFS = "ali_vpn_vpngate"
    private const val KEY_ACTIVE_SOURCE = "active_source"

    /** The VPN Gate location currently selected, or null. */
    fun getActiveLocation(context: Context): VpnGateLocation? {
        val source = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_SOURCE, "") ?: ""
        if (!source.startsWith("vg:")) return null
        val code = source.removePrefix("vg:")
        return ALL.firstOrNull { it.code == code }
    }

    /** Selects a VPN Gate location. False if its bundled config is missing. */
    fun select(context: Context, code: String): Boolean {
        val loc = ALL.firstOrNull { it.code == code } ?: return false
        try {
            context.assets.open(loc.asset).bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            return false
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_ACTIVE_SOURCE, "vg:$code").apply()
        return true
    }

    /** Clears the VPN Gate selection (e.g. when a Proton location is picked). */
    fun clearActive(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_ACTIVE_SOURCE, "").apply()
    }

    /** The remote server host (IP) of a location's bundled config, or null. */
    fun remoteIp(context: Context, code: String): String? {
        val loc = ALL.firstOrNull { it.code == code } ?: return null
        return try {
            context.assets.open(loc.asset).bufferedReader().useLines { lines ->
                lines.firstOrNull { it.trim().startsWith("remote ") }
                    ?.trim()?.split(Regex("\\s+"))?.getOrNull(1)
            }
        } catch (e: Exception) {
            null
        }
    }

    /** The remote server host (IP) of the currently selected location, or null. */
    fun activeRemoteIp(context: Context): String? {
        val loc = getActiveLocation(context) ?: return null
        return remoteIp(context, loc.code)
    }
}
