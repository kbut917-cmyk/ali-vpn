package com.ali.vpn

import android.content.Context
import com.wireguard.crypto.KeyPair

/**
 * Owns the client's WireGuard key pair.
 *
 * The private key is generated once, on first launch, and stored ONLY in the
 * app's private internal storage (MODE_PRIVATE, no backup). It never leaves
 * the phone and is never written into the app package, the repo, or any chat.
 * The public key is shown in the Server setup screen so it can be added to
 * the server's WireGuard config.
 */
object ClientKeys {
    private const val PREFS = "ali_vpn_keys"
    private const val KEY_PUBLIC = "client_public_key"
    private const val PRIVATE_FILE = "client_private.key"

    fun publicKey(context: Context): String {
        ensureGenerated(context)
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PUBLIC, "") ?: ""
    }

    fun privateKey(context: Context): String {
        ensureGenerated(context)
        return try {
            context.openFileInput(PRIVATE_FILE).bufferedReader().use { it.readText() }.trim()
        } catch (e: Exception) {
            ""
        }
    }

    private fun ensureGenerated(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val pub = prefs.getString(KEY_PUBLIC, null)
        val privExists = context.fileList().contains(PRIVATE_FILE)
        if (pub.isNullOrEmpty() || !privExists) {
            val kp = KeyPair()
            context.openFileOutput(PRIVATE_FILE, Context.MODE_PRIVATE).use {
                it.write(kp.privateKey.toBase64().toByteArray(Charsets.UTF_8))
            }
            prefs.edit().putString(KEY_PUBLIC, kp.publicKey.toBase64()).apply()
        }
    }
}
