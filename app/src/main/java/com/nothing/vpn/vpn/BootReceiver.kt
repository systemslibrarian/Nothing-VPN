package com.nothing.vpn.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import com.nothing.vpn.data.StorageCipher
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
                // Saved servers are encrypted, and right after the phone starts Android's keystore
                // may not hand over the key yet. Without it the servers cannot be read, so ask
                // again for a few seconds before concluding that there is nothing to connect to.
                val cipher = StorageCipher.get(app)
                var asked = 0
                while (cipher.keyMayReturn() && asked < KEY_RETRIES) {
                    asked++
                    delay(KEY_RETRY_MILLIS * asked)
                    cipher.retryNow()
                }
                val server = VpnDatabase.getInstance(app).vpnDao().getAllServersOnce().firstOrNull { it.isSelected }
                if (server == null) {
                    XrayVpnService.appendLog("Boot auto-connect skipped: no server selected")
                    return@launch
                }
                val fetcher = V2RayParserAndFetcher()
                val json = fetcher.applyRuntimeSettingsToXrayJson(fetcher.resolveConfigJson(server), settings)
                if (json == null) {
                    XrayVpnService.appendLog("Boot auto-connect skipped: the selected server's configuration is not valid")
                    return@launch
                }
                XrayVpnService.appendLog("Auto-connecting after boot -> ${server.countryName}")
                // Nobody is watching this start, so it keeps trying until it connects.
                val start = XrayVpnService.connectIntent(app, server, settings, json)
                    .putExtra(XrayVpnService.EXTRA_UNATTENDED, true)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) app.startForegroundService(start)
                else app.startService(start)
            } catch (t: Throwable) {
                XrayVpnService.appendLog("Boot auto-connect failed: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        /** Five tries, a second longer each time: fifteen seconds in all, well inside a receiver's time. */
        const val KEY_RETRIES = 5
        const val KEY_RETRY_MILLIS = 1_000L
    }
}
