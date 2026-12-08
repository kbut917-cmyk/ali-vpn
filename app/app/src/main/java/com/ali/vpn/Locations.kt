package com.ali.vpn

import android.content.Context

/** A pre-loaded free VPN location (bundled WireGuard config). */
data class VpnLocation(
    val code: String,
    val name: String,
    val flag: String,
    val server: String,
    val asset: String
)

object Locations {
    val ALL = listOf(
        VpnLocation("us", "United States", "\uD83C\uDDFA\uD83C\uDDF8", "US-FREE#95", "wg_us.conf"),
        VpnLocation("ca", "Canada", "\uD83C\uDDE8\uD83C\uDDE6", "CA-FREE#34", "wg_ca.conf"),
        VpnLocation("jp", "Japan", "\uD83C\uDDEF\uD83C\uDDF5", "JP-FREE#26", "wg_jp.conf"),
        VpnLocation("mx", "Mexico", "\uD83C\uDDF2\uD83C\uDDFD", "MX-FREE#16", "wg_mx.conf"),
        VpnLocation("nl", "Netherlands", "\uD83C\uDDF3\uD83C\uDDF1", "NL-FREE#162", "wg_nl.conf"),
        VpnLocation("no", "Norway", "\uD83C\uDDF3\uD83C\uDDF4", "NO-FREE#8", "wg_no.conf"),
        VpnLocation("pl", "Poland", "\uD83C\uDDF5\uD83C\uDDF1", "PL-FREE#2", "wg_pl.conf"),
        VpnLocation("ro", "Romania", "\uD83C\uDDF7\uD83C\uDDF4", "RO-FREE#21", "wg_ro.conf"),
        VpnLocation("sg", "Singapore", "\uD83C\uDDF8\uD83C\uDDEC", "SG-FREE#30", "wg_sg.conf"),
        VpnLocation("ch", "Switzerland", "\uD83C\uDDE8\uD83C\uDDED", "CH-FREE#11", "wg_ch.conf"),
        VpnLocation("us2", "United States 2", "\uD83C\uDDFA\uD83C\uDDF8", "US-FREE#4", "wg_us2.conf"),
        VpnLocation("ca2", "Canada 2", "\uD83C\uDDE8\uD83C\uDDE6", "CA-FREE#33", "wg_ca2.conf"),
        VpnLocation("jp2", "Japan 2", "\uD83C\uDDEF\uD83C\uDDF5", "JP-FREE#31", "wg_jp2.conf"),
        VpnLocation("mx2", "Mexico 2", "\uD83C\uDDF2\uD83C\uDDFD", "MX-FREE#12", "wg_mx2.conf"),
        VpnLocation("nl2", "Netherlands 2", "\uD83C\uDDF3\uD83C\uDDF1", "NL-FREE#148", "wg_nl2.conf"),
        VpnLocation("no2", "Norway 2", "\uD83C\uDDF3\uD83C\uDDF4", "NO-FREE#9", "wg_no2.conf"),
        VpnLocation("pl2", "Poland 2", "\uD83C\uDDF5\uD83C\uDDF1", "PL-FREE#17", "wg_pl2.conf"),
        VpnLocation("ro2", "Romania 2", "\uD83C\uDDF7\uD83C\uDDF4", "RO-FREE#28", "wg_ro2.conf"),
        VpnLocation("sg2", "Singapore 2", "\uD83C\uDDF8\uD83C\uDDEC", "SG-FREE#15", "wg_sg2.conf"),
        VpnLocation("ch2", "Switzerland 2", "\uD83C\uDDE8\uD83C\uDDED", "CH-FREE#4", "wg_ch2.conf")
    )

    private const val PREFS = "ali_vpn_locations"
    private const val KEY_ACTIVE_SOURCE = "active_source"
    private const val DEFAULT_CODE = "us"

    /** Loads bundled configs from the app assets into private storage (once per location). */
    fun ensureLoaded(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val edit = prefs.edit()
        var changed = false
        for (loc in ALL) {
            val key = "config_" + loc.code
            if (prefs.contains(key)) continue
            val text = try {
                context.assets.open(loc.asset).bufferedReader().use { it.readText() }
            } catch (e: Exception) {
                continue
            }
            if (ImportedConfig.parse(text).isSuccess) {
                edit.putString(key, text)
                changed = true
            }
        }
        if (changed) edit.apply()
    }

    /** Locations that have a stored config (i.e. available to pick). */
    fun available(context: Context): List<VpnLocation> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return ALL.filter { prefs.contains("config_" + it.code) }
    }

    fun hasAny(context: Context): Boolean = available(context).isNotEmpty()

    /** The location whose config is currently active, or null (manual config / none). */
    fun getActiveLocation(context: Context): VpnLocation? {
        val source = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_SOURCE, "") ?: ""
        if (!source.startsWith("loc:")) return null
        val code = source.removePrefix("loc:")
        return ALL.firstOrNull { it.code == code }
    }

    /** Selects a location and makes its config the active tunnel config. False if unavailable. */
    fun select(context: Context, code: String): Boolean {
        val loc = ALL.firstOrNull { it.code == code } ?: return false
        val text = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("config_" + code, null) ?: return false
        val config = ImportedConfig.parse(text).getOrNull() ?: return false
        ImportedConfig.save(context, config)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_ACTIVE_SOURCE, "loc:$code").apply()
        return true
    }

    /** The endpoint host (IP) of a location's stored config, or null. */
    fun endpointIp(context: Context, code: String): String? {
        val text = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("config_" + code, null) ?: return null
        val config = ImportedConfig.parse(text).getOrNull() ?: return null
        val ep = config.endpoint
        return if (ep.startsWith("[")) ep.substringBefore("]:").removePrefix("[")
        else ep.substringBefore(":")
    }

    /** The endpoint host (IP) of the currently active location, or null. */
    fun activeEndpointIp(context: Context): String? {
        val loc = getActiveLocation(context) ?: return null
        return endpointIp(context, loc.code)
    }

    /** Marks the active config as a manually pasted one (not a bundled location). */
    fun markManual(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_ACTIVE_SOURCE, "manual").apply()
    }

    /** Clears the active-location marker (no imported config). */
    fun clearActive(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_ACTIVE_SOURCE, "").apply()
    }
}
