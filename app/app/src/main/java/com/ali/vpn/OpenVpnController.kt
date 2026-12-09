package com.ali.vpn

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import de.blinkt.openvpn.VpnProfile
import de.blinkt.openvpn.core.ConfigParser
import de.blinkt.openvpn.core.ConnectionStatus
import de.blinkt.openvpn.core.IOpenVPNServiceInternal
import de.blinkt.openvpn.core.OpenVPNService
import de.blinkt.openvpn.core.ProfileManager
import de.blinkt.openvpn.core.VPNLaunchHelper
import de.blinkt.openvpn.core.VpnStatus
import java.io.StringReader

/**
 * Drives an OpenVPN tunnel (VPN Gate locations) through the vendored
 * ics-openvpn core (OpenVPN 2.x binary, no OpenVPN3).
 *
 * Flow: parse the bundled .ovpn asset with ConfigParser (inline
 * <ca>/<cert>/<key> blocks are the public shared VPN Gate credentials),
 * check the profile, save it as a temporary profile, and start
 * OpenVPNService via VPNLaunchHelper. Connection state arrives through
 * VpnStatus listeners (the service runs in its own :openvpn process and
 * forwards state over AIDL). Disconnect binds to the service and calls
 * stopVPN(false), the same pattern as ics-openvpn's DisconnectVPN.
 *
 * The WireGuard path (VpnController) is untouched; only one backend runs
 * at a time and MainActivity picks between them.
 */
open class OpenVpnController(context: Context) :
    VpnStatus.StateListener, VpnStatus.ByteCountListener {

    private val appContext = context.applicationContext

    @Volatile
    var lastLevel: ConnectionStatus = ConnectionStatus.LEVEL_NOTCONNECTED
        private set

    @Volatile
    var bytesIn: Long = 0L
        private set

    @Volatile
    var bytesOut: Long = 0L
        private set

    @Volatile
    private var lastProfileUuid: String? = null

    private var startedUuid: String? = null

    /**
     * Called on the binder thread whenever the OpenVPN state changes.
     * MainActivity posts it to the UI thread.
     */
    var onStateChanged: ((ConnectionStatus) -> Unit)? = null

    /** True only once the tunnel is fully established. */
    open val isConnected: Boolean
        get() = lastLevel == ConnectionStatus.LEVEL_CONNECTED &&
            (startedUuid == null || lastProfileUuid == startedUuid)

    /** True while connecting or connected (any state except not-connected). */
    open val isActive: Boolean
        get() = try {
            VpnStatus.isVPNActive()
        } catch (e: Throwable) {
            false
        }

    init {
        // Listener registration touches VpnStatus (whose static init loads
        // native code). If that fails, the app must still open — WireGuard
        // keeps working — so a failure here must never throw.
        try {
            VpnStatus.addStateListener(this)
            VpnStatus.addByteCountListener(this)
        } catch (e: Throwable) {
            // OpenVPN state tracking unavailable; WireGuard path unaffected.
        }
    }

    companion object {
        /**
         * A controller that never touches VpnStatus (used when OpenVPN init
         * fails at startup so the app still opens and WireGuard keeps
         * working). All state reads report "not connected".
         */
        fun createDisabled(context: Context): OpenVpnController {
            val c = object : OpenVpnController(context) {
                override val isConnected: Boolean get() = false
                override val isActive: Boolean get() = false
            }
            // Undo the listener registration the base init just did.
            c.release()
            return c
        }
    }

    fun release() {
        try {
            VpnStatus.removeStateListener(this)
            VpnStatus.removeByteCountListener(this)
        } catch (e: Throwable) {
            // Listeners were never registered or VpnStatus is unavailable.
        }
    }

    override fun updateState(
        state: String?,
        logmessage: String?,
        localizedResId: Int,
        level: ConnectionStatus?,
        intent: Intent?
    ) {
        // The Java core passes nulls here: the initial callback carries
        // mLastIntent == null, and setConnectedVPNProfile passes null
        // when no VPN has ever connected. Both params must be nullable
        // or Kotlin's null-check throws on the binder thread and kills
        // the whole app ~1s after launch.
        if (level != null) {
            lastLevel = level
            onStateChanged?.invoke(level)
        }
    }

    override fun setConnectedVPN(uuid: String?) {
        lastProfileUuid = uuid
    }

    override fun updateByteCount(inBytes: Long, outBytes: Long, diffIn: Long, diffOut: Long) {
        bytesIn = inBytes
        bytesOut = outBytes
    }

    /**
     * Parses a bundled .ovpn asset and starts the OpenVPN service with it.
     * Returns immediately; the tunnel comes up asynchronously and the
     * state listener reports LEVEL_CONNECTED when traffic can flow.
     */
    @Throws(Exception::class)
    fun start(assetName: String, displayName: String) {
        val text = appContext.assets.open(assetName).bufferedReader().use { it.readText() }
        val cp = ConfigParser()
        cp.parseConfig(StringReader(text))
        val profile: VpnProfile = cp.convertProfile()
        profile.mName = displayName
        val check = profile.checkProfile(appContext)
        if (check != de.blinkt.openvpn.R.string.no_error_found) {
            throw IllegalStateException(appContext.getString(check))
        }
        // Temporary profile: saved to a fixed file, not added to the
        // user's profile list, so repeated connects do not accumulate.
        ProfileManager.setTemporaryProfile(appContext, profile)
        startedUuid = profile.getUUIDString()
        lastLevel = ConnectionStatus.LEVEL_START
        VPNLaunchHelper.startOpenVpn(profile, appContext, "Ali VPN", true)
    }

    /** Stops the OpenVPN tunnel, if one is running. Safe to call when down. */
    fun stop() {
        if (!isActive) {
            startedUuid = null
            return
        }
        val intent = Intent(appContext, OpenVPNService::class.java)
        intent.action = OpenVPNService.START_SERVICE
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                try {
                    val svc = IOpenVPNServiceInternal.Stub.asInterface(service)
                    svc.stopVPN(false)
                } catch (e: RemoteException) {
                    // Service already gone; nothing to do.
                }
                try {
                    appContext.unbindService(this)
                } catch (_: Exception) {
                }
            }

            override fun onServiceDisconnected(name: ComponentName) {}
        }
        try {
            if (!appContext.bindService(intent, conn, Context.BIND_AUTO_CREATE)) {
                try {
                    appContext.unbindService(conn)
                } catch (_: Exception) {
                }
            }
        } catch (e: Exception) {
            // Service not running; nothing to stop.
        }
        try {
            ProfileManager.setConnectedVpnProfileDisconnected(appContext)
        } catch (_: Exception) {
        }
        startedUuid = null
    }
}
