package com.nothing.vpn

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import com.nothing.vpn.data.ServerEntity
import com.nothing.vpn.data.StorageCipher
import com.nothing.vpn.data.StorageState
import com.nothing.vpn.data.SubscriptionEntity
import com.nothing.vpn.data.VpnDatabase
import com.nothing.vpn.data.VpnPreferencesStore
import com.nothing.vpn.ui.AddServerRequest
import com.nothing.vpn.ui.VpnScreen
import com.nothing.vpn.ui.VpnViewModel
import com.nothing.vpn.vpn.V2RayParserAndFetcher
import java.io.File
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * What the app does when it is asked to add, change, refresh or clear servers while the key for
 * saved servers cannot be used. It says why, it stores nothing, and it removes nothing that is
 * waiting for that key. These tests press the same buttons the screens do.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SaveRefusalTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val keyFile = File(app.noBackupFilesDir, "save-refusal-test.key")
    private val note = File(app.noBackupFilesDir, "save-refusal-test.key" + StorageCipher.OUT_OF_REACH_SUFFIX)
    private val databaseName = "save-refusal-test.db"
    private val keystore = FakeKeystore()

    /** Milliseconds since the phone started. */
    private var now = 0L

    private var database: VpnDatabase? = null
    private var screens: VpnViewModel? = null

    private fun settingsFile() = app.getSharedPreferences("v2ray_vpn_prefs", Context.MODE_PRIVATE)

    /** The app is closed: its screens go, and so does its hold on the database. */
    private fun closeApp() {
        screens?.viewModelScope?.cancel()
        screens = null
        shadowOf(Looper.getMainLooper()).idle()
        database?.let { runCatching { it.close() } }
        database = null
    }

    /** A start of the app: a new cipher over the same key file, the same database, and the screens on top. */
    private fun startApp(): VpnViewModel {
        closeApp()
        val cipher = StorageCipher(keyFile, keystore, clock = { now }, pause = { }, bootCount = { 1 })
        StorageCipher.replaceForTest(cipher)
        val db = VpnDatabase.build(app, databaseName, cipher)
        database = db
        VpnDatabase.replaceForTest(db)
        return VpnViewModel(app).also { model ->
            screens = model
            // As the screens do: they watch the list and the selected server, which is what keeps both up to date.
            model.viewModelScope.launch { model.allServers.collect { } }
            model.viewModelScope.launch { model.selectedServer.collect { } }
            settle()
        }
    }

    /** Lets everything the screens have started come to rest. */
    private fun settle(millis: Long = 400) {
        val until = System.currentTimeMillis() + millis
        while (System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            assertTrue("timed out waiting until $what", System.currentTimeMillis() < deadline)
            Thread.sleep(10)
        }
    }

    /** The message on screen once there is one. */
    private fun VpnViewModel.message(): String {
        waitUntil("the app says something") { snackbarMessage.value != null }
        return snackbarMessage.value!!
    }

    private fun storedServers(): List<ServerEntity> = runBlocking { database!!.storedDao().getAllServersOnce() }

    private fun storedSubscriptions(): List<SubscriptionEntity> = runBlocking { database!!.storedDao().getSubscriptionsOnce() }

    private val parser = V2RayParserAndFetcher()
    private val trojan: ServerEntity =
        parser.parseImportPayload("trojan://$PASSWORD@nl.example.org:8443?security=tls&sni=nl.example.org#NL").single()
    private val vless: ServerEntity =
        parser.parseImportPayload("vless://$VLESS_ID@de.example.org:443?security=tls&sni=de.example.org&type=ws#DE").single()

    /** The app as someone has used it: two servers from a subscription and one added by hand. */
    private fun useTheAppFirst() {
        startApp()
        runBlocking {
            val dao = database!!.vpnDao()
            assertTrue(
                dao.insertServers(
                    listOf(
                        trojan.copy(subscriptionUrl = SUB_URL, isCustom = false),
                        vless.copy(subscriptionUrl = SUB_URL, isCustom = false),
                        trojan.copy(host = "by-hand.example.org", isCustom = true)
                    )
                )
            )
            assertTrue(dao.insertSubscription(SubscriptionEntity(url = SUB_URL, name = "Mine", lastFetchedAt = 1L)) > 0)
        }
        closeApp()
    }

    /** The next start of the app, with Android's keystore busy: the servers are there and cannot be opened. */
    private fun startWithTheKeyOutOfReach(): VpnViewModel {
        keystore.failuresLeft = 1_000_000
        return startApp().also {
            assertEquals(3, storedServers().size)
            assertTrue("none of them can be opened", it.allServers.value.isEmpty())
        }
    }

    @Before
    fun setUp() {
        app.deleteDatabase(databaseName)
        keyFile.delete()
        note.delete()
        settingsFile().edit().clear().commit()
    }

    @After
    fun tearDown() {
        closeApp()
        VpnDatabase.replaceForTest(null)
        StorageCipher.replaceForTest(null)
        app.deleteDatabase(databaseName)
        keyFile.delete()
        note.delete()
        settingsFile().edit().clear().commit()
    }

    // ------------------------------------------------------------ adding

    @Test
    fun `a server added by hand while the key is out of reach is turned away with the reason`() {
        useTheAppFirst()
        val app = startWithTheKeyOutOfReach()
        val before = storedServers()

        app.addManualCustomServer(
            countryName = "Added",
            host = "added.example.org",
            port = 443,
            protocol = "Trojan",
            transport = "tcp",
            uuidOrPassword = NEW_PASSWORD,
            sni = "added.example.org",
            rawJsonInput = ""
        )

        assertEquals(VpnViewModel.storageBlockedMessage(StorageState.KEY_UNREADABLE), app.message())
        settle()
        assertEquals("nothing was stored, and nothing was changed", before, storedServers())
    }

    @Test
    fun `a pasted server link is turned away the same way`() {
        useTheAppFirst()
        val app = startWithTheKeyOutOfReach()
        val before = storedServers()

        app.importFromTextOrClipboard("trojan://$NEW_PASSWORD@added.example.org:443?security=tls#Added")

        assertEquals(VpnViewModel.storageBlockedMessage(StorageState.KEY_UNREADABLE), app.message())
        settle()
        assertEquals(before, storedServers())
    }

    @Test
    fun `a subscription added while the key is out of reach is not fetched and not remembered`() {
        useTheAppFirst()
        val app = startWithTheKeyOutOfReach()
        val servers = storedServers()
        val subscriptions = storedSubscriptions()

        app.addAndFetchSubscriptionUrl(NEW_URL)

        assertEquals(VpnViewModel.storageBlockedMessage(StorageState.KEY_UNREADABLE), app.message())
        settle()
        assertEquals("the link is not kept in the settings", "", app.settings.value.activeSubscriptionUrl)
        assertFalse(settingsFile().all.toString().contains(NEW_TOKEN))
        assertEquals("no loading screen for a download that does not happen", VpnScreen.CONNECTED_HOME, app.currentScreen.value)
        assertEquals(servers, storedServers())
        assertEquals(subscriptions, storedSubscriptions())
    }

    @Test
    fun `with the key gone the app names the way out instead of asking to wait`() {
        useTheAppFirst()
        keystore.key = null // Android says it has no such key
        val app = startApp()
        val before = storedServers()

        app.importFromTextOrClipboard("trojan://$NEW_PASSWORD@added.example.org:443?security=tls#Added")

        assertEquals(VpnViewModel.storageBlockedMessage(StorageState.KEY_LOST), app.message())
        settle()
        assertEquals(before, storedServers())
    }

    // ------------------------------------------------------------ connecting, refreshing, clearing

    @Test
    fun `connect with every server out of reach says so, and does not ask for a server to be added`() {
        useTheAppFirst()
        val app = startWithTheKeyOutOfReach()

        app.toggleConnection()

        assertEquals(VpnViewModel.storageBlockedMessage(StorageState.KEY_UNREADABLE), app.message())
        settle()
        assertNull("the add-a-server sheet stays shut", app.addServerRequest.value)
        assertEquals(VpnScreen.CONNECTED_HOME, app.currentScreen.value)
    }

    @Test
    fun `connect with no server at all still asks for one`() {
        val app = startApp()
        assertTrue(app.allServers.value.isEmpty())

        app.toggleConnection()

        assertEquals("Add a server first", app.message())
        assertEquals(AddServerRequest.MENU, app.addServerRequest.value)
    }

    @Test
    fun `a refresh while the key is out of reach says why and leaves every server where it is`() {
        useTheAppFirst()
        val app = startWithTheKeyOutOfReach()
        val servers = storedServers()
        val subscriptions = storedSubscriptions()

        app.runFetcherAutoFetchAndPingSweep(returnScreen = VpnScreen.SERVER_LIST)

        assertEquals(VpnViewModel.storageBlockedMessage(StorageState.KEY_UNREADABLE), app.message())
        settle()
        assertEquals(servers, storedServers())
        assertEquals(subscriptions, storedSubscriptions())
    }

    @Test
    fun `the refresh the app does by itself says nothing when it cannot run`() {
        useTheAppFirst()
        val app = startWithTheKeyOutOfReach()
        val servers = storedServers()

        app.runFetcherAutoFetchAndPingSweep(returnScreen = VpnScreen.CONNECTED_HOME, askedFor = false)

        settle(1_000)
        assertNull("nobody asked, so nobody is told", app.snackbarMessage.value)
        assertEquals(servers, storedServers())
    }

    @Test
    fun `delete all servers leaves the ones that cannot be opened and says so`() {
        useTheAppFirst()
        val app = startWithTheKeyOutOfReach()
        val before = storedServers()
        // The connection to come back to is the user's to clear, so it is not what is looked at here.

        app.clearServerCacheAndReset()

        assertEquals(VpnViewModel.allClearedMessage(3), app.message())
        assertEquals("nothing that is waiting for its key was deleted", before, storedServers())

        // The keystore comes round, and everything is back in the list.
        keystore.failuresLeft = 0
        app.clearSnackbar()
        app.retrySavedServersKey()
        assertEquals(VpnViewModel.keyRetryMessage(StorageState.ENCRYPTED), app.message())
        waitUntil("the servers are back in the list") { app.allServers.value.size == 3 }

        // Now the list can be seen, and deleting it deletes it.
        app.clearSnackbar()
        app.clearServerCacheAndReset()
        assertEquals("All servers cleared", app.message())
        assertTrue(storedServers().isEmpty())
    }

    // ------------------------------------------------------------ changing

    /**
     * A server that an earlier version stored in the clear and that was not encrypted yet: the one
     * kind that is in the list while the key is out of reach.
     */
    private fun startWithOneServerStoredInTheClear(): Pair<VpnViewModel, ServerEntity> {
        useTheAppFirst()
        keystore.failuresLeft = 1_000_000
        val app = startApp()
        runBlocking { database!!.storedDao().insertServer(vless.copy(host = "old-version.example.org", isCustom = true)) }
        waitUntil("the server stored in the clear is in the list") { app.allServers.value.size == 1 }
        return app to app.allServers.value.single()
    }

    @Test
    fun `a changed server link is not stored while the key is out of reach`() {
        val (app, server) = startWithOneServerStoredInTheClear()
        val before = storedServers()

        val error = app.editServerLink(server, "trojan://$NEW_PASSWORD@changed.example.org:443?security=tls#Changed")

        assertNull("the link itself is fine", error)
        assertEquals(VpnViewModel.storageBlockedMessage(StorageState.KEY_UNREADABLE), app.message())
        settle()
        assertEquals(before, storedServers())
    }

    @Test
    fun `a changed configuration is not stored, and the editor stays open with it`() {
        val (app, server) = startWithOneServerStoredInTheClear()
        val before = storedServers()
        app.openJsonInspector(server)
        assertNotNull(app.inspectingJsonServer.value)

        app.saveEditedServerJson(server, """{"outbounds":[{"protocol":"trojan","settings":{"servers":[{"password":"$NEW_PASSWORD"}]}}]}""")

        assertEquals(VpnViewModel.storageBlockedMessage(StorageState.KEY_UNREADABLE), app.message())
        settle()
        assertNotNull("what was typed is not thrown away", app.inspectingJsonServer.value)
        assertEquals(before, storedServers())
    }

    private companion object {
        const val PASSWORD = "PASSWORD-2b2b2b"
        const val VLESS_ID = "1a2b3c4d-5e6f-4a1b-8c2d-3e4f5a6b7c8d"
        const val NEW_PASSWORD = "NEW-PASSWORD-7a7a7a"
        const val NEW_TOKEN = "NEW-TOKEN-515151"
        const val SUB_URL = "https://sub.example.net/api/v1/client/subscribe?token=SUB-TOKEN-909090"
        const val NEW_URL = "https://new.example.net/subscribe?token=$NEW_TOKEN"
    }
}
