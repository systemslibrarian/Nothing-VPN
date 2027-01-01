package com.nothing.vpn

import android.content.ClipboardManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nothing.vpn.data.AppSettingsState
import com.nothing.vpn.data.PrivacySwitches
import com.nothing.vpn.data.UsageSession
import com.nothing.vpn.data.UsageStore
import com.nothing.vpn.data.VpnPreferencesStore
import com.nothing.vpn.ui.copySecret
import com.nothing.vpn.vpn.PublicIpInfo
import com.nothing.vpn.vpn.V2RayParserAndFetcher
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What a new install does before the user has chosen anything, and what "off" leaves behind. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PrivacyDefaultsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun usagePrefs() = context.getSharedPreferences("nothing_usage", Context.MODE_PRIVATE)
    private fun settingsPrefs() = context.getSharedPreferences("v2ray_vpn_prefs", Context.MODE_PRIVATE)

    @Before
    fun setUp() {
        usagePrefs().edit().clear().commit()
        settingsPrefs().edit().clear().commit()
        PrivacySwitches.apply(AppSettingsState())
    }

    @After
    fun tearDown() {
        usagePrefs().edit().clear().commit()
        settingsPrefs().edit().clear().commit()
        PrivacySwitches.apply(AppSettingsState())
    }

    private val session = UsageSession(start = 1_000, end = 61_000, server = "Netherlands", up = 10, down = 20)

    // ------------------------------------------------------------ defaults

    @Test
    fun `a new install keeps no history and allows no plain http`() {
        val settings = VpnPreferencesStore(context).loadSettings()
        assertFalse(settings.usageHistoryEnabled)
        assertFalse(settings.allowPlainHttpSubscriptions)
        assertFalse(settings.rootMode)
        assertTrue(settings.tunMode)
        assertFalse(settings.perAppProxyEnabled)
        // The one convenience that is on by default, and is disclosed in Privacy Center.
        assertTrue(settings.onlineLookups)

        assertFalse(PrivacySwitches.usageHistory)
        assertFalse(PrivacySwitches.plainHttpSubscriptions)
        assertTrue(PrivacySwitches.onlineLookups)
    }

    @Test
    fun `loading settings is what sets the process-wide switches`() {
        settingsPrefs().edit()
            .putBoolean("online_lookups", false)
            .putBoolean("usage_history_enabled", true)
            .putBoolean("allow_plain_http_subscriptions", true)
            .commit()
        VpnPreferencesStore(context).loadSettings()
        assertFalse(PrivacySwitches.onlineLookups)
        assertTrue(PrivacySwitches.usageHistory)
        assertTrue(PrivacySwitches.plainHttpSubscriptions)
    }

    @Test
    fun `the three privacy settings survive a save and reload`() {
        val store = VpnPreferencesStore(context)
        store.saveSettings(AppSettingsState(onlineLookups = false, usageHistoryEnabled = true, allowPlainHttpSubscriptions = true))
        val loaded = VpnPreferencesStore(context).loadSettings()
        assertFalse(loaded.onlineLookups)
        assertTrue(loaded.usageHistoryEnabled)
        assertTrue(loaded.allowPlainHttpSubscriptions)

        store.saveSettings(loaded.copy(onlineLookups = true, usageHistoryEnabled = false, allowPlainHttpSubscriptions = false))
        val again = VpnPreferencesStore(context).loadSettings()
        assertTrue(again.onlineLookups)
        assertFalse(again.usageHistoryEnabled)
        assertFalse(again.allowPlainHttpSubscriptions)
    }

    // ------------------------------------------------------------ history

    @Test
    fun `nothing is written while history is off`() {
        UsageStore.addToday(context, up = 100, down = 200)
        UsageStore.saveSession(context, session)
        assertFalse(UsageStore.hasStoredData(context))
        assertTrue(UsageStore.sessions(context).isEmpty())
        assertEquals(0L to 0L, UsageStore.total(context, 7))
        assertTrue("the file itself stays empty", usagePrefs().all.isEmpty())
    }

    @Test
    fun `history is written once the user turns it on`() {
        VpnPreferencesStore(context).saveSettings(AppSettingsState(usageHistoryEnabled = true))
        UsageStore.addToday(context, up = 100, down = 200)
        UsageStore.saveSession(context, session)
        assertTrue(UsageStore.hasStoredData(context))
        assertEquals(listOf(session), UsageStore.sessions(context))
        assertEquals(100L to 200L, UsageStore.total(context, 7))
    }

    @Test
    fun `someone upgrading with history keeps it until they switch it off`() {
        // What an earlier version left behind: data, and no stored choice.
        usagePrefs().edit().putString("sessions", """[{"s":1000,"e":61000,"n":"Netherlands","u":10,"d":20}]""").commit()
        val store = VpnPreferencesStore(context)
        assertTrue(store.loadSettings().usageHistoryEnabled)
        assertTrue(PrivacySwitches.usageHistory)

        store.saveSettings(store.loadSettings().copy(usageHistoryEnabled = false))
        assertFalse("an explicit choice wins over leftover data", VpnPreferencesStore(context).loadSettings().usageHistoryEnabled)
    }

    @Test
    fun `empty leftovers do not count as history`() {
        usagePrefs().edit().putString("sessions", "[]").putString("days", "{}").commit()
        assertFalse(UsageStore.hasStoredData(context))
        assertFalse(VpnPreferencesStore(context).loadSettings().usageHistoryEnabled)
    }

    @Test
    fun `clearing history removes everything`() {
        VpnPreferencesStore(context).saveSettings(AppSettingsState(usageHistoryEnabled = true))
        UsageStore.addToday(context, up = 100, down = 200)
        UsageStore.saveSession(context, session)
        UsageStore.clear(context)
        assertFalse(UsageStore.hasStoredData(context))
        assertTrue(usagePrefs().all.isEmpty())
    }

    // ------------------------------------------------------------ lookups

    @Test
    fun `with lookups off the app reports that instead of asking anyone`() = runBlocking {
        VpnPreferencesStore(context).saveSettings(AppSettingsState(onlineLookups = false))
        // No network is available to unit tests, so a real request would fail rather than return this marker.
        assertEquals(PublicIpInfo.LOOKUPS_OFF, V2RayParserAndFetcher().fetchDevicePublicIpInfo())
    }

    // ------------------------------------------------------------ clipboard

    @Test
    fun `copied links are marked sensitive`() {
        copySecret(context, "Subscription link", "https://example.org/sub?token=abc")
        val clip = (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip!!
        assertEquals("https://example.org/sub?token=abc", clip.getItemAt(0).text.toString())
        assertTrue(clip.description.extras.getBoolean("android.content.extra.IS_SENSITIVE"))
        assertEquals(android.content.ClipDescription.EXTRA_IS_SENSITIVE, "android.content.extra.IS_SENSITIVE")
    }
}
