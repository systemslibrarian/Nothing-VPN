package com.nothing.vpn.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import com.nothing.vpn.data.AppSettingsState
import com.nothing.vpn.data.SavedTunnel
import com.nothing.vpn.data.StorageCipher
import com.nothing.vpn.data.VpnDao
import com.nothing.vpn.data.VpnDatabase
import com.nothing.vpn.data.VpnPreferencesStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = context.applicationContext
        val settings = VpnPreferencesStore(app).loadSettings()
        if (!settings.autoConnectBoot) return

        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (settings.tunMode && !settings.rootMode && VpnService.prepare(app) != null) {
                    XrayVpnService.appendLog("Boot auto-connect skipped: VPN permission not granted yet (connect once from the app)")
                    return@launch
                }
                val start = BootStart.intent(app, settings, StorageCipher.get(app)) ?: return@launch
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) app.startForegroundService(start)
                else app.startService(start)
            } catch (t: Throwable) {
                XrayVpnService.appendLog("Boot auto-connect failed: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                pending.finish()
            }
        }
    }
}

/** What the phone's start begins with, when "Auto-connect on boot" is on. */
internal object BootStart {
    /**
     * Three tries, a second apart. A receiver has to be done quickly, and Android allows a
     * start from the background only for a short time after the phone has started.
     */
    const val KEY_RETRIES = 3
    const val KEY_RETRY_MILLIS = 1_000L

    /**
     * The start to hand to the VPN service, or null when there is nothing to start.
     *
     * Saved servers are encrypted, and right after the phone starts Android's keystore may not
     * hand over the key yet. This asks again for a few seconds, which is usually enough, and
     * then connects to the selected server. If the key is still out of reach after that, it does
     * not give up and does not keep the receiver waiting: it hands over to the service, which
     * waits for the keystore for minutes, says so in its notification, and then brings back the
     * last connection, the way it does when Android's always-on VPN starts it.
     *
     * @param servers where the saved servers are read from, once the key is there
     * @param pause waits that many milliseconds; a test does not wait
     */
    suspend fun intent(
        app: Context,
        settings: AppSettingsState,
        cipher: StorageCipher,
        servers: () -> VpnDao = { VpnDatabase.getInstance(app).vpnDao() },
        pause: suspend (Long) -> Unit = { delay(it) }
    ): Intent? {
        var asked = 0
        while (cipher.keyMayReturn() && asked < KEY_RETRIES) {
            asked++
            pause(KEY_RETRY_MILLIS)
            cipher.retryNow()
        }
        if (cipher.keyMayReturn()) {
            if (VpnPreferencesStore(app).savedTunnel() is SavedTunnel.None) {
                XrayVpnService.appendLog("Boot auto-connect skipped: Android's keystore is not ready and there is no earlier connection to bring back")
                return null
            }
            XrayVpnService.appendLog("Android's keystore is not ready yet. The VPN service waits for it and brings back the last connection.")
            // No action: the service then uses the saved connection, and waits for its key.
            return Intent(app, XrayVpnService::class.java)
        }

        val server = servers().getAllServersOnce().firstOrNull { it.isSelected }
        if (server == null) {
            XrayVpnService.appendLog("Boot auto-connect skipped: no server selected")
            return null
        }
        val fetcher = V2RayParserAndFetcher()
        val json = fetcher.applyRuntimeSettingsToXrayJson(fetcher.resolveConfigJson(server), settings)
        if (json == null) {
            XrayVpnService.appendLog("Boot auto-connect skipped: the selected server's configuration is not valid")
            return null
        }
        XrayVpnService.appendLog("Auto-connecting after boot -> ${server.countryName}")
        // Nobody is watching this start, so it keeps trying until it connects.
        return XrayVpnService.connectIntent(app, server, settings, json)
            .putExtra(XrayVpnService.EXTRA_UNATTENDED, true)
    }
}
