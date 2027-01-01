package com.nothing.vpn.vpn

import android.content.Context
import android.util.Base64
import go.Seq
import java.security.SecureRandom
import libv2ray.Libv2ray

/**
 * One place that prepares the Xray core for this app process.
 *
 * The core derives the identifiers it sends to a server for UDP flows (XUDP) from a 32-byte key.
 * Earlier versions of the app derived that key from the device's Android ID, which tied those
 * identifiers to the device for as long as the app stayed installed. The key is now random and
 * lives only in memory: UDP sessions stay stable across reconnects while the app is running, and
 * nothing links one run of the app to the next. No device identifier is read at all.
 */
internal object XrayCoreEnv {

    private const val KEY_BYTES = 32

    @Volatile
    private var initialized = false

    fun ensureInitialized(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val app = context.applicationContext
            Seq.setContext(app)
            Libv2ray.initCoreEnv(assetDirectory(app), newSessionKey())
            initialized = true
        }
    }

    fun assetDirectory(context: Context): String =
        (context.getExternalFilesDir("assets") ?: context.getDir("assets", Context.MODE_PRIVATE)).absolutePath

    /** 32 random bytes, base64url without padding: the format the core expects. */
    internal fun newSessionKey(): String {
        val bytes = ByteArray(KEY_BYTES)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.NO_PADDING or Base64.URL_SAFE or Base64.NO_WRAP)
    }
}
