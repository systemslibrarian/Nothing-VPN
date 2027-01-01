package com.nothing.vpn

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.nothing.vpn.data.ActiveTunnelSnapshot
import com.nothing.vpn.data.AppSettingsState
import com.nothing.vpn.data.ServerEntity
import com.nothing.vpn.data.StorageCipher
import com.nothing.vpn.data.StorageState
import com.nothing.vpn.data.VpnDatabase
import com.nothing.vpn.data.VpnPreferencesStore
import com.nothing.vpn.vpn.BootStart
import com.nothing.vpn.vpn.V2RayParserAndFetcher
import com.nothing.vpn.vpn.XrayVpnService
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * "Auto-connect on boot". Saved servers are encrypted, and right after the phone starts Android's
 * keystore may not hand over the key yet. The receiver that runs then has only seconds, so when
 * the key stays out of reach it hands over to the VPN service, which has minutes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BootStartTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val keyFile = File(context.noBackupFilesDir, "boot-start-test.key")
    private val note = File(context.noBackupFilesDir, "boot-start-test.key" + StorageCipher.OUT_OF_REACH_SUFFIX)
    private val databaseName = "boot-start-test.db"
    private val keystore = FakeKeystore()
    private val opened = mutableListOf<VpnDatabase>()
    private val pauses = mutableListOf<Long>()

    private val settings = AppSettingsState(autoConnectBoot = true, tunMode = false)

    private val selected: ServerEntity = V2RayParserAndFetcher()
        .parseImportPayload("trojan://a-password@nl.example.org:8443?security=tls&sni=nl.example.org#NL")
        .single()
        .copy(isSelected = true)

    private val lastConnection = ActiveTunnelSnapshot(
        country = "Germany",
        host = "de.example.org",
        port = 443,
        protocol = "Trojan",
        xrayJson = """{"outbounds":[{"protocol":"trojan","settings":{"servers":[{"address":"de.example.org","password":"another"}]}}]}""",
        tunMode = false,
        enableIpv6 = false,
        dnsMode = "Auto (DoH)",
        routingMode = "Global",
        perAppProxyEnabled = false,
        bypassSelectedApps = false,
        selectedAppPackages = emptySet()
    )

    /** A start of the app: a new cipher over the same key file, used by every store. */
    private fun start(): StorageCipher =
        StorageCipher(keyFile, keystore, clock = { 0L }, pause = { }, bootCount = { 1 }).also { StorageCipher.replaceForTest(it) }

    private fun open(cipher: StorageCipher): VpnDatabase = VpnDatabase.build(context, databaseName, cipher).also { opened += it }

    private fun settingsFile() = context.getSharedPreferences("v2ray_vpn_prefs", Context.MODE_PRIVATE)

    /** What the boot receiver would start, with this cipher and these saved servers. */
    private fun atBoot(cipher: StorageCipher, db: VpnDatabase) = runBlocking {
        BootStart.intent(context, settings, cipher, servers = { db.vpnDao() }, pause = { pauses += it })
    }

    private fun cleanUp() {
        opened.forEach { runCatching { it.close() } }
        opened.clear()
        context.deleteDatabase(databaseName)
        keyFile.delete()
        note.delete()
        settingsFile().edit().clear().commit()
    }

    @Before
    fun setUp() = cleanUp()

    @After
    fun tearDown() {
        cleanUp()
        StorageCipher.replaceForTest(null)
    }

    /** The app as the user left it: a selected server, and the connection it last made. */
    private fun useTheApp(selectAServer: Boolean = true, connectOnce: Boolean = true) = runBlocking {
        val db = open(start())
        db.vpnDao().insertServer(if (selectAServer) selected else selected.copy(isSelected = false))
        if (connectOnce) VpnPreferencesStore(context).saveActiveTunnelSnapshot(lastConnection)
        opened.forEach { it.close() }
        opened.clear()
    }

    @Test
    fun `with the key in hand it connects to the selected server and says that nobody is watching`() {
        useTheApp()
        val cipher = start()
        val intent = atBoot(cipher, open(cipher))

        assertNotNull(intent)
        assertEquals(XrayVpnService.ACTION_CONNECT, intent!!.action)
        assertEquals("nl.example.org", intent.getStringExtra(XrayVpnService.EXTRA_SERVER_HOST))
        assertTrue("it keeps trying until it connects", intent.getBooleanExtra(XrayVpnService.EXTRA_UNATTENDED, false))
        assertTrue("the keystore answered, so nothing was waited for", pauses.isEmpty())
    }

    @Test
    fun `a keystore that needs a moment is given it`() {
        useTheApp()
        // The first look fails three times over, and so does the first try of the second look.
        keystore.failuresLeft = 4
        val cipher = start()
        val intent = atBoot(cipher, open(cipher))

        assertEquals(XrayVpnService.ACTION_CONNECT, intent?.action)
        assertEquals("the selected server, as always", "nl.example.org", intent?.getStringExtra(XrayVpnService.EXTRA_SERVER_HOST))
        assertEquals(listOf(BootStart.KEY_RETRY_MILLIS), pauses)
        assertEquals(StorageState.ENCRYPTED, cipher.state())
    }

    @Test
    fun `a keystore that stays silent is left to the service, which has minutes for it`() {
        useTheApp()
        keystore.failuresLeft = 1_000_000
        val cipher = start()
        val intent = atBoot(cipher, open(cipher))

        assertNotNull("it does not give up", intent)
        assertEquals(XrayVpnService::class.java.name, intent!!.component?.className)
        // Started the way Android's always-on VPN starts it: the service then waits for the key
        // and brings back the last connection.
        assertNull(intent.action)
        assertNull("it carries no server: none could be read", intent.extras)
        assertEquals(
            "the receiver itself waits only a few seconds",
            List(BootStart.KEY_RETRIES) { BootStart.KEY_RETRY_MILLIS },
            pauses
        )
        assertTrue(pauses.sum() <= 5_000)
    }

    @Test
    fun `with a silent keystore and no earlier connection there is nothing to hand over`() {
        useTheApp(connectOnce = false)
        keystore.failuresLeft = 1_000_000
        val cipher = start()

        assertNull(atBoot(cipher, open(cipher)))
        assertEquals(BootStart.KEY_RETRIES, pauses.size)
    }

    @Test
    fun `with no server selected nothing is started`() {
        useTheApp(selectAServer = false)
        val cipher = start()

        assertNull(atBoot(cipher, open(cipher)))
        assertTrue(pauses.isEmpty())
    }

    @Test
    fun `a key that is gone for good is not waited for`() {
        useTheApp()
        keystore.key = null
        val cipher = start()

        assertNull("the servers cannot be read, and waiting would not change that", atBoot(cipher, open(cipher)))
        assertTrue(pauses.isEmpty())
        assertEquals(StorageState.KEY_LOST, cipher.state())
    }
}
