package com.nothing.vpn

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.nothing.vpn.data.ActiveTunnelSnapshot
import com.nothing.vpn.data.AppSettingsState
import com.nothing.vpn.data.KeyProtection
import com.nothing.vpn.data.Removal
import com.nothing.vpn.data.Replaced
import com.nothing.vpn.data.SavedTunnel
import com.nothing.vpn.data.ServerEntity
import com.nothing.vpn.data.StorageCipher
import com.nothing.vpn.data.StorageState
import com.nothing.vpn.data.SubscriptionCache
import com.nothing.vpn.data.SubscriptionEntity
import com.nothing.vpn.data.VpnDao
import com.nothing.vpn.data.VpnDatabase
import com.nothing.vpn.data.VpnPreferencesStore
import com.nothing.vpn.vpn.StartupWait
import com.nothing.vpn.vpn.V2RayParserAndFetcher
import com.nothing.vpn.vpn.XrayVpnService
import java.io.File
import java.time.Duration
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/**
 * Saved servers, subscriptions, the running tunnel's configuration and downloaded server lists:
 * the app sees them in the clear, and what reaches storage is encrypted. The tests look at the
 * files themselves, because that is what someone with a copy of them would have.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SealedStorageTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val keyFile = File(context.noBackupFilesDir, "sealed-storage-test.key")
    private val databaseName = "sealed-storage-test.db"
    private val keystore = FakeKeystore()

    /** Milliseconds since the phone started. */
    private var now = 0L

    /** How often the phone has been started, as Android counts it. */
    private var boots = 1
    private val opened = mutableListOf<VpnDatabase>()

    /** Where the cipher notes during which start of the phone the key was first out of reach. */
    private val note = File(context.noBackupFilesDir, "sealed-storage-test.key" + StorageCipher.OUT_OF_REACH_SUFFIX)

    /** A start of the app: a new cipher over the same key file, used by every store. */
    private fun start(keystore: FakeKeystore = this.keystore): StorageCipher =
        StorageCipher(keyFile, keystore, clock = { now }, pause = { }, bootCount = { boots })
            .also { StorageCipher.replaceForTest(it) }

    private fun open(cipher: StorageCipher): VpnDatabase = VpnDatabase.build(context, databaseName, cipher).also { opened += it }

    private fun closeAll() {
        opened.forEach { runCatching { it.close() } }
        opened.clear()
    }

    private fun settingsFile() = context.getSharedPreferences("v2ray_vpn_prefs", Context.MODE_PRIVATE)

    /** Waits until everything the settings store wrote is in its file. */
    private fun flushSettings() {
        settingsFile().edit().putBoolean("test_flush", true).commit()
    }

    private fun cacheFiles(): List<File> = File(context.filesDir, "nothing_cache").listFiles()?.toList().orEmpty()

    @Before
    fun setUp() {
        closeAll()
        context.deleteDatabase(databaseName)
        keyFile.delete()
        note.delete()
        settingsFile().edit().clear().commit()
        cacheFiles().forEach { it.delete() }
    }

    @After
    fun tearDown() {
        closeAll()
        context.deleteDatabase(databaseName)
        keyFile.delete()
        note.delete()
        settingsFile().edit().clear().commit()
        cacheFiles().forEach { it.delete() }
        StorageCipher.replaceForTest(null)
    }

    // ------------------------------------------------------------ what is stored

    private val parser = V2RayParserAndFetcher()
    private val trojan: ServerEntity =
        parser.parseImportPayload("trojan://$TROJAN_PASSWORD@nl.example.org:8443?security=tls&sni=nl.example.org#NL").single()
    private val vless: ServerEntity =
        parser.parseImportPayload("vless://$VLESS_ID@de.example.org:443?security=tls&sni=de.example.org&type=ws#DE").single()
    private val socks: ServerEntity =
        parser.parseImportPayload("socks5://someone:$SOCKS_PASSWORD@203.0.113.13:1080#Socks").single()

    private val snapshot = ActiveTunnelSnapshot(
        country = "Netherlands",
        host = "nl.example.org",
        port = 8443,
        protocol = "Trojan",
        xrayJson = """{"outbounds":[{"protocol":"trojan","settings":{"servers":[{"address":"nl.example.org","password":"$TROJAN_PASSWORD"}]}}]}""",
        tunMode = true,
        enableIpv6 = false,
        dnsMode = "Auto (DoH)",
        routingMode = "Global",
        perAppProxyEnabled = false,
        bypassSelectedApps = false,
        selectedAppPackages = emptySet()
    )

    private val downloadedList = "trojan://$TROJAN_PASSWORD@nl.example.org:8443#NL\nvless://$VLESS_ID@de.example.org:443#DE\n"

    private val secrets = listOf(TROJAN_PASSWORD, VLESS_ID, SOCKS_PASSWORD, SUBSCRIPTION_TOKEN)

    /** Everything the app's stores do with a secret, as it happens when servers are added and used. */
    private suspend fun useTheApp(db: VpnDatabase) {
        val dao = db.vpnDao()
        dao.insertServers(listOf(trojan.copy(subscriptionUrl = SUB_URL), vless.copy(subscriptionUrl = SUB_URL), socks))
        dao.insertSubscription(SubscriptionEntity(url = SUB_URL, name = "Mine"))
        val settings = VpnPreferencesStore(context)
        settings.saveSettings(AppSettingsState(activeSubscriptionUrl = SUB_URL))
        settings.saveActiveTunnelSnapshot(snapshot)
        SubscriptionCache.save(context, SUB_URL, downloadedList)
        flushSettings()
    }

    /** The names of the app's files that contain [text], wherever it keeps them. */
    private fun filesContaining(text: String): List<String> {
        val needle = text.toByteArray()
        val roots = listOfNotNull(
            context.dataDir, context.filesDir, context.noBackupFilesDir, context.cacheDir,
            context.getDatabasePath(databaseName).parentFile, File(context.dataDir, "shared_prefs")
        )
        return roots.flatMap { root -> root.walkTopDown().filter { it.isFile }.toList() }
            .distinctBy { it.canonicalPath }
            .filter { file -> contains(file.readBytes(), needle) }
            .map { it.name }
    }

    private fun contains(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) return false
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return true
        }
        return false
    }

    @Test
    fun `the test servers carry the secrets the tests look for`() {
        assertTrue(trojan.toString().contains(TROJAN_PASSWORD))
        assertTrue(vless.toString().contains(VLESS_ID))
        assertTrue(socks.toString().contains(SOCKS_PASSWORD))
    }

    // ------------------------------------------------------------ nothing secret on disk

    @Test
    fun `no password, key or link is in any file the app writes`() = runBlocking {
        // First without encryption, to show that this test can see a secret when one is there.
        keystore.broken = true
        useTheApp(open(start()))
        closeAll()
        for (secret in secrets) assertTrue("$secret should be visible without encryption", filesContaining(secret).isNotEmpty())
        setUp()

        keystore.broken = false
        val db = open(start())
        useTheApp(db)
        closeAll()
        for (secret in secrets) assertEquals("$secret on disk", emptyList<String>(), filesContaining(secret))
    }

    // ------------------------------------------------------------ servers

    @Test
    fun `a saved server comes back unchanged and its secrets are encrypted in the table`() = runBlocking {
        val db = open(start())
        val dao = db.vpnDao()
        val id = dao.insertServer(trojan.copy(subscriptionUrl = SUB_URL))
        assertEquals(trojan.copy(id = id, subscriptionUrl = SUB_URL), dao.getAllServersOnce().single())
        assertEquals(trojan.copy(id = id, subscriptionUrl = SUB_URL), dao.observeAllServers().first().single())

        val row = db.storedDao().getAllServersOnce().single()
        assertTrue(row.uuidOrPassword.startsWith("nvpn:sealed:v1:"))
        assertTrue(row.shareUri.startsWith("nvpn:sealed:v1:"))
        assertTrue(row.subscriptionUrl.startsWith("nvpn:sealed:v1:"))
        assertTrue(row.rawConfigJson.isEmpty() || row.rawConfigJson.startsWith("nvpn:sealed:v1:"))
        assertFalse(row.toString().contains(TROJAN_PASSWORD))
        assertFalse(row.toString().contains(SUBSCRIPTION_TOKEN))

        // What the lists are sorted and searched by stays as it is.
        assertEquals(trojan.host, row.host)
        assertEquals(trojan.port, row.port)
        assertEquals(trojan.countryName, row.countryName)
        assertEquals(trojan.protocolDisplay, row.protocolDisplay)
    }

    @Test
    fun `changing a server keeps its secrets encrypted and everything else works on the row`() = runBlocking {
        val db = open(start())
        val dao = db.vpnDao()
        val id = dao.insertServer(trojan)
        val saved = dao.getAllServersOnce().single()

        dao.updateServer(saved.copy(pingMs = 42, uuidOrPassword = "a-new-password"))
        dao.updateServerPing(id, 43, 1_000L)
        dao.updateServerGeo(id, "Netherlands", "NL", "198.51.100.7", "Trojan")
        dao.updateServerRank(id, true, 1)
        dao.clearSelection()
        dao.markSelected(id)

        val after = dao.getAllServersOnce().single()
        assertEquals("a-new-password", after.uuidOrPassword)
        assertEquals(43, after.pingMs)
        assertEquals("198.51.100.7", after.resolvedIp)
        assertTrue(after.isSelected)
        assertEquals(saved.shareUri, after.shareUri)
        assertFalse(db.storedDao().getAllServersOnce().single().toString().contains("a-new-password"))

        dao.deleteServerById(id)
        assertTrue(dao.getAllServersOnce().isEmpty())
    }

    @Test
    fun `servers are found by their subscription's link although the link is encrypted`() = runBlocking {
        val dao = open(start()).vpnDao()
        dao.insertServers(
            listOf(
                trojan.copy(subscriptionUrl = SUB_URL, isCustom = false),
                vless.copy(subscriptionUrl = SUB_URL, isCustom = true),
                socks.copy(subscriptionUrl = OTHER_URL, isCustom = false),
                trojan.copy(host = "manual.example.org", subscriptionUrl = "", isCustom = true)
            )
        )
        fun hosts() = runBlocking { dao.getAllServersOnce().map { it.host }.toSet() }

        // A refresh of one subscription replaces what was fetched from it, and nothing else.
        assertTrue(dao.replaceServers(emptyList(), Replaced.FetchedOf(SUB_URL)))
        assertEquals(setOf(vless.host, socks.host, "manual.example.org"), hosts())

        dao.deleteServersBySubscription("https://sub.example.net/somebody-else")
        assertEquals(3, hosts().size)

        dao.deleteServersBySubscription(SUB_URL)
        assertEquals(setOf(socks.host, "manual.example.org"), hosts())

        assertTrue(dao.replaceServers(emptyList(), Replaced.Fetched))
        assertEquals(setOf("manual.example.org"), hosts())
    }

    @Test
    fun `a refreshed list takes the place of the old one in one step, with its first server selected`() = runBlocking {
        val db = open(start())
        val dao = db.vpnDao()
        assertTrue(
            dao.insertServers(
                listOf(
                    trojan.copy(subscriptionUrl = SUB_URL, isCustom = false, isSelected = true),
                    vless.copy(subscriptionUrl = OTHER_URL, isCustom = false),
                    socks.copy(isCustom = true)
                )
            )
        )
        fun hosts() = runBlocking { dao.getAllServersOnce().map { it.host }.toSet() }
        fun selected() = runBlocking { dao.getAllServersOnce().filter { it.isSelected }.map { it.host } }
        val fresh = listOf(
            trojan.copy(host = "new-1.example.org", subscriptionUrl = SUB_URL, isCustom = false, isSelected = true),
            trojan.copy(host = "new-2.example.org", subscriptionUrl = SUB_URL, isCustom = false)
        )

        // Added to what is there: nothing goes, and the selection moves to the new list's first.
        assertTrue(dao.replaceServers(fresh, Replaced.None))
        assertEquals(setOf(trojan.host, vless.host, socks.host, "new-1.example.org", "new-2.example.org"), hosts())
        assertEquals(listOf("new-1.example.org"), selected())
        assertTrue(db.storedDao().getAllServersOnce().all { it.uuidOrPassword.startsWith("nvpn:sealed:v1:") })

        // In place of what came from one subscription: its old servers go, the others stay.
        val fresher = listOf(trojan.copy(host = "new-3.example.org", subscriptionUrl = SUB_URL, isCustom = false, isSelected = true))
        assertTrue(dao.replaceServers(fresher, Replaced.FetchedOf(SUB_URL)))
        assertEquals(setOf(vless.host, socks.host, "new-3.example.org"), hosts())
        assertEquals(listOf("new-3.example.org"), selected())

        // In place of everything fetched: the server added by hand stays.
        assertTrue(dao.replaceServers(fresh, Replaced.Fetched))
        assertEquals(setOf(socks.host, "new-1.example.org", "new-2.example.org"), hosts())
        assertEquals(listOf("new-1.example.org"), selected())

        // In place of everything.
        assertTrue(dao.replaceServers(fresher, Replaced.All))
        assertEquals(setOf("new-3.example.org"), hosts())
        assertEquals(listOf("new-3.example.org"), selected())
    }

    @Test
    fun `a list that cannot be stored replaces nothing`() = runBlocking {
        // An earlier version stored these in the clear, and they were not encrypted yet when the
        // keystore stopped answering: the one way for servers to be in the list while it does not.
        val seeded = open(start())
        assertTrue(seeded.vpnDao().insertServers(listOf(trojan.copy(subscriptionUrl = SUB_URL, isCustom = false)))) // makes the key
        closeAll()
        keystore.failuresLeft = 1_000_000
        val db = open(start())
        val dao = db.vpnDao()
        db.storedDao().insertServers(
            listOf(
                vless.copy(host = "old-fetched.example.org", subscriptionUrl = SUB_URL, isCustom = false, isSelected = true),
                socks.copy(host = "old-by-hand.example.org", isCustom = true)
            )
        )
        assertEquals(setOf("old-fetched.example.org", "old-by-hand.example.org"), dao.getAllServersOnce().map { it.host }.toSet())
        val before = db.storedDao().getAllServersOnce()
        assertEquals(3, before.size)

        val fresh = listOf(trojan.copy(host = "new.example.org", uuidOrPassword = NEW_PASSWORD, subscriptionUrl = SUB_URL, isCustom = false, isSelected = true))
        for (replaced in listOf(Replaced.None, Replaced.Fetched, Replaced.FetchedOf(SUB_URL), Replaced.All)) {
            assertFalse("$replaced", dao.replaceServers(fresh, replaced))
            assertEquals("$replaced: nothing went, and the selection is where it was", before, db.storedDao().getAllServersOnce())
        }
        assertEquals(emptyList<String>(), filesContaining(NEW_PASSWORD))

        // With the key back the same refresh goes through, and the server that was hidden is
        // replaced along with the one that was seen: both came from this subscription.
        keystore.failuresLeft = 0
        now += StorageCipher.ASK_AGAIN_GAP_MILLIS
        assertTrue(dao.replaceServers(fresh, Replaced.FetchedOf(SUB_URL)))
        assertEquals(setOf("old-by-hand.example.org", "new.example.org"), dao.getAllServersOnce().map { it.host }.toSet())
        assertEquals(listOf("new.example.org"), dao.getAllServersOnce().filter { it.isSelected }.map { it.host })
    }

    @Test
    fun `a long server list is stored, read and removed in one go`() = runBlocking {
        val dao = open(start()).vpnDao()
        val many = (1..1_300).map { trojan.copy(host = "s$it.example.org", subscriptionUrl = SUB_URL, isCustom = false) }
        dao.insertServers(many)
        val read = dao.getAllServersOnce()
        assertEquals(1_300, read.size)
        assertTrue(read.all { it.uuidOrPassword == TROJAN_PASSWORD && it.subscriptionUrl == SUB_URL })

        dao.deleteServersBySubscription(SUB_URL)
        assertTrue(dao.getAllServersOnce().isEmpty())

        assertTrue(dao.insertServers(many))
        val next = (1..1_100).map { trojan.copy(host = "n$it.example.org", subscriptionUrl = SUB_URL, isCustom = false) }
        assertTrue(dao.replaceServers(next, Replaced.Fetched))
        assertEquals("a refresh replaces the whole list", (1..1_100).map { "n$it.example.org" }.toSet(), dao.getAllServersOnce().map { it.host }.toSet())

        assertTrue(dao.replaceServers(many.map { it.copy(isCustom = true) }, Replaced.All))
        assertTrue(dao.replaceServers(emptyList(), Replaced.Fetched))
        assertEquals("servers added by hand are not part of a fetched list", 1_300, dao.getAllServersOnce().size)
        dao.deleteAllServers()
        assertTrue(dao.getAllServersOnce().isEmpty())
    }

    // ------------------------------------------------------------ subscriptions

    @Test
    fun `a subscription is found, changed and removed by its link`() = runBlocking {
        val db = open(start())
        val dao = db.vpnDao()
        dao.insertSubscription(SubscriptionEntity(url = SUB_URL, name = "Mine"))
        dao.insertSubscription(SubscriptionEntity(url = OTHER_URL, name = "Other"))

        val rows = db.storedDao().getSubscriptionsOnce()
        assertTrue(rows.all { it.url.startsWith("nvpn:sealed:v1:") })
        assertEquals(setOf("Mine", "Other"), rows.map { it.name }.toSet())

        val mine = dao.getSubscriptionByUrl(SUB_URL)!!
        assertEquals("Mine", mine.name)
        assertEquals(SUB_URL, mine.url)
        assertNull(dao.getSubscriptionByUrl("https://nobody.example.org/sub"))

        dao.updateSubscription(mine.copy(serverCount = 12))
        assertEquals(12, dao.getSubscriptionByUrl(SUB_URL)!!.serverCount)
        assertEquals(setOf(SUB_URL, OTHER_URL), dao.getSubscriptionsOnce().map { it.url }.toSet())
        assertEquals(setOf(SUB_URL, OTHER_URL), dao.observeSubscriptions().first().map { it.url }.toSet())

        dao.deleteSubscriptionByUrl(SUB_URL)
        assertEquals(listOf(OTHER_URL), dao.getSubscriptionsOnce().map { it.url })
    }

    // ------------------------------------------------------------ updating from an earlier version

    @Test
    fun `what an earlier version stored in the clear is encrypted at the first start and nothing is lost`() = runBlocking {
        // An earlier version: the same tables and files, everything in the clear.
        keystore.broken = true
        useTheApp(open(start()))
        closeAll()
        assertTrue(filesContaining(TROJAN_PASSWORD).isNotEmpty())

        // The update, on a phone whose keystore works.
        keystore.broken = false
        val cipher = start()
        val db = open(cipher)
        val dao = db.vpnDao()

        val servers = dao.getAllServersOnce()
        assertEquals(setOf(trojan.host, vless.host, socks.host), servers.map { it.host }.toSet())
        assertEquals(TROJAN_PASSWORD, servers.first { it.host == trojan.host }.uuidOrPassword)
        assertEquals(trojan.shareUri, servers.first { it.host == trojan.host }.shareUri)
        assertEquals(SUB_URL, servers.first { it.host == vless.host }.subscriptionUrl)
        assertEquals(SUB_URL, dao.getSubscriptionsOnce().single().url)
        assertEquals(StorageState.ENCRYPTED, cipher.state())

        val settings = VpnPreferencesStore(context)
        assertEquals(snapshot, settings.loadActiveTunnelSnapshot())
        assertEquals(SUB_URL, settings.loadSettings().activeSubscriptionUrl)
        assertEquals("the downloaded list is kept, encrypted", downloadedList, SubscriptionCache.read(context, SUB_URL))
        assertTrue(cipher.isSealedFile(cacheFiles().single()))

        // While the app is still running, which is when the old text would linger in the database's log.
        flushSettings()
        for (secret in secrets) assertEquals("$secret left behind while running", emptyList<String>(), filesContaining(secret))
        closeAll()
        for (secret in secrets) assertEquals("$secret left behind on disk", emptyList<String>(), filesContaining(secret))

        // The next start reads everything back.
        val again = open(start()).vpnDao()
        assertEquals(3, again.getAllServersOnce().size)
        assertEquals(snapshot, VpnPreferencesStore(context).loadActiveTunnelSnapshot())
    }

    // ------------------------------------------------------------ trouble with the key

    @Test
    fun `servers whose key is gone are hidden, counted and kept until the user removes them`() = runBlocking {
        useTheApp(open(start()))
        closeAll()

        keystore.key = null // for example, the app's files were copied to another phone
        val cipher = start()
        val db = open(cipher)
        val dao = db.vpnDao()
        assertTrue(dao.getAllServersOnce().isEmpty())
        assertTrue(dao.getSubscriptionsOnce().isEmpty())
        assertNull(VpnPreferencesStore(context).loadActiveTunnelSnapshot())
        assertNull(SubscriptionCache.read(context, SUB_URL))

        val report = withTimeout(10_000) { db.protection().report.first { it.unreadableServers == 3 && it.unreadableSubscriptions == 1 } }
        assertEquals(StorageState.KEY_LOST, report.state)
        assertEquals(4, report.unreadable)
        assertEquals("nothing was deleted", 3, db.storedDao().getAllServersOnce().size)
        assertEquals(1, cacheFiles().size)

        // Nothing new is stored under a key that is gone, and nothing is stored without one.
        assertEquals(StorageState.KEY_LOST, db.protection().whatStopsSaving())
        assertEquals(VpnDao.NOT_STORED, dao.insertServer(trojan.copy(host = "added-later.example.org")))
        assertTrue(dao.getAllServersOnce().isEmpty())
        assertEquals(3, db.storedDao().getAllServersOnce().size)

        // The user gives the old ones up, which makes a new key.
        assertEquals(Removal.Done(4, StorageState.ENCRYPTED), db.protection().removeUnreadable())
        assertEquals(StorageState.ENCRYPTED, cipher.state())
        assertTrue(db.storedDao().getAllServersOnce().isEmpty())
        assertTrue(cacheFiles().isEmpty())
        assertFalse(settingsFile().contains("snap_xray_json"))
        val after = withTimeout(10_000) { db.protection().report.first { it.unreadable == 0 && it.state == StorageState.ENCRYPTED } }
        assertEquals(0, after.unreadableServers)

        // From here on servers can be added again, and they are encrypted with the new key.
        assertNull(db.protection().whatStopsSaving())
        assertTrue(dao.insertServer(trojan.copy(host = "added-later.example.org")) > 0)
        assertEquals(listOf("added-later.example.org"), dao.getAllServersOnce().map { it.host })
        assertTrue(db.storedDao().getAllServersOnce().single().uuidOrPassword.startsWith("nvpn:sealed:v1:"))
    }

    @Test
    fun `a server with one damaged secret is hidden whole, never shown with a blank password`() = runBlocking {
        val first = open(start())
        first.vpnDao().insertServers(listOf(trojan, vless))
        val row = first.storedDao().getAllServersOnce().first { it.host == trojan.host }
        first.storedDao().updateServer(row.copy(uuidOrPassword = row.uuidOrPassword.dropLast(6) + "AAAAAA"))
        closeAll()

        val db = open(start())
        assertEquals(listOf(vless.host), db.vpnDao().getAllServersOnce().map { it.host })
        assertEquals(listOf(vless.host), db.vpnDao().observeAllServers().first().map { it.host })
        val report = withTimeout(10_000) { db.protection().report.first { it.unreadableServers == 1 } }
        assertEquals("the key itself is fine", StorageState.ENCRYPTED, report.state)
        assertEquals(KeyProtection.SECURE_HARDWARE, report.protection)
        assertEquals(2, db.storedDao().getAllServersOnce().size)

        assertEquals(Removal.Done(1, StorageState.ENCRYPTED), db.protection().removeUnreadable())
        assertEquals(listOf(vless.host), db.storedDao().getAllServersOnce().map { it.host })
    }

    @Test
    fun `the report counts what cannot be opened without anyone looking at a list`() = runBlocking {
        useTheApp(open(start()))
        closeAll()

        keystore.key = null
        val db = open(start())
        // Nothing has read the servers or the subscriptions in this run.
        val report = withTimeout(10_000) { db.protection().report.first { it.unreadableServers == 3 && it.unreadableSubscriptions == 1 } }
        assertEquals(StorageState.KEY_LOST, report.state)
        assertEquals(4, report.unreadable)
    }

    @Test
    fun `while the key may still come back nothing is removed, and once it is back nothing is missing`() = runBlocking {
        useTheApp(open(start()))
        closeAll()
        val keyBefore = keyFile.readBytes()
        val keystoreKey = keystore.key!!.copyOf()

        // The keystore is busy, as it can be for a while after the phone starts.
        keystore.failuresLeft = 1_000_000
        val cipher = start()
        val db = open(cipher)
        val dao = db.vpnDao()
        val report = withTimeout(10_000) { db.protection().report.first { it.unreadable == 4 } }
        assertEquals(StorageState.KEY_UNREADABLE, report.state)
        assertFalse("nothing says a restart was tried", report.restartDidNotHelp)

        // A server added meanwhile is turned away: it is not stored unencrypted beside the others.
        assertEquals(VpnDao.NOT_STORED, dao.insertServer(trojan.copy(host = "added-meanwhile.example.org")))

        // Whatever a screen offered: asking to remove what cannot be opened is refused...
        assertEquals(Removal.Kept, db.protection().removeUnreadable())
        // ...and the two stores beside the database refuse by themselves as well.
        VpnPreferencesStore(context).dropUnreadable()
        assertEquals(0, SubscriptionCache.dropUnreadable(context))

        assertEquals("every server is still stored", 3, db.storedDao().getAllServersOnce().size)
        assertEquals(1, db.storedDao().getSubscriptionsOnce().size)
        assertEquals("the downloaded list is still there", 1, cacheFiles().size)
        flushSettings()
        assertTrue("so is the saved connection", settingsFile().contains("snap_xray_json"))
        assertTrue(settingsFile().contains("active_sub_url"))
        assertArrayEquals("the key file is untouched", keyBefore, keyFile.readBytes())
        assertArrayEquals("and the keystore's key was not deleted", keystoreKey, keystore.key)
        assertEquals(StorageState.KEY_UNREADABLE, cipher.state())

        // The keystore comes round, and everything is where it was.
        keystore.failuresLeft = 0
        assertEquals(StorageState.ENCRYPTED, db.protection().retryKey())
        assertEquals(setOf(trojan.host, vless.host, socks.host), dao.getAllServersOnce().map { it.host }.toSet())
        assertNotNull(dao.getSubscriptionByUrl(SUB_URL))
        assertEquals(snapshot, VpnPreferencesStore(context).loadActiveTunnelSnapshot())
        assertEquals(downloadedList, SubscriptionCache.read(context, SUB_URL))
        assertTrue(dao.insertServer(trojan.copy(host = "added-afterwards.example.org")) > 0)
        assertTrue(
            "what is added once the key is back is encrypted",
            db.storedDao().getAllServersOnce().first { it.host == "added-afterwards.example.org" }
                .uuidOrPassword.startsWith("nvpn:sealed:v1:")
        )
        val after = withTimeout(10_000) { db.protection().report.first { it.state == StorageState.ENCRYPTED } }
        assertEquals(0, after.unreadable)
    }

    @Test
    fun `when a restart of the phone did not bring the key back, the user can give up what it protects`() = runBlocking {
        useTheApp(open(start()))
        closeAll()

        boots = 3
        keystore.failuresLeft = 1_000_000
        val first = open(start())
        assertFalse(withTimeout(10_000) { first.protection().report.first { it.unreadable == 4 } }.restartDidNotHelp)
        closeAll()

        // The phone is restarted. Ten minutes later the keystore still does not answer.
        boots = 4
        now = 10 * 60_000L
        val cipher = start()
        val db = open(cipher)
        val dao = db.vpnDao()
        val report = withTimeout(10_000) { db.protection().report.first { it.unreadable == 4 } }
        assertEquals(StorageState.KEY_UNREADABLE, report.state)
        assertTrue(report.restartDidNotHelp)
        assertEquals(
            "the key still exists, so nothing is stored without it",
            VpnDao.NOT_STORED,
            dao.insertServer(trojan.copy(host = "added-later.example.org"))
        )

        // The keystore still fails, so no new key can be made either, and the answer says so.
        assertEquals(Removal.Done(4, StorageState.KEYSTORE_UNAVAILABLE), db.protection().removeUnreadable())
        assertTrue(db.storedDao().getAllServersOnce().isEmpty())
        assertTrue(db.storedDao().getSubscriptionsOnce().isEmpty())
        assertTrue(cacheFiles().isEmpty())
        assertFalse(settingsFile().contains("snap_xray_json"))
        assertFalse("the key that did not come back is given up", keyFile.exists())
        val after = withTimeout(10_000) { db.protection().report.first { it.unreadable == 0 } }
        assertEquals(StorageState.KEYSTORE_UNAVAILABLE, after.state)

        // With the key given up and none to be had, this is a phone without a key: what is added
        // is stored as it was before encryption existed, and the Privacy Center says so.
        assertNull(db.protection().whatStopsSaving())
        assertTrue(dao.insertServer(trojan.copy(host = "added-later.example.org")) > 0)
        assertEquals(listOf("added-later.example.org"), dao.getAllServersOnce().map { it.host })
        assertEquals(TROJAN_PASSWORD, db.storedDao().getAllServersOnce().single().uuidOrPassword)
    }

    @Test
    fun `a key that is back when the user goes to remove everything saves all of it`() = runBlocking {
        useTheApp(open(start()))
        closeAll()

        boots = 3
        keystore.failuresLeft = 1_000_000
        assertEquals(StorageState.KEY_UNREADABLE, start().state())
        boots = 4
        now = 10 * 60_000L
        val db = open(start())
        assertTrue(withTimeout(10_000) { db.protection().report.first { it.unreadable == 4 } }.restartDidNotHelp)

        // The screen offers to remove them. Before the user has confirmed, the keystore answers
        // again. The keystore is asked afresh before anything is deleted, so nothing is.
        keystore.failuresLeft = 0
        assertEquals(Removal.Done(0, StorageState.ENCRYPTED), db.protection().removeUnreadable())
        assertEquals(3, db.vpnDao().getAllServersOnce().size)
        assertNotNull(db.vpnDao().getSubscriptionByUrl(SUB_URL))
        assertEquals(snapshot, VpnPreferencesStore(context).loadActiveTunnelSnapshot())
        assertEquals(downloadedList, SubscriptionCache.read(context, SUB_URL))
    }

    @Test
    fun `while the key is out of reach nothing new reaches storage, encrypted or not`() = runBlocking {
        useTheApp(open(start()))
        closeAll()

        keystore.failuresLeft = 1_000_000
        val db = open(start())
        val dao = db.vpnDao()
        val serversBefore = db.storedDao().getAllServersOnce()
        val subscriptionsBefore = db.storedDao().getSubscriptionsOnce()
        fun savedConnection() = settingsFile().all.filterKeys { it.startsWith("snap_") }.mapValues { it.value.toString() }
        fun downloadedLists() = cacheFiles().associate { it.name to it.readBytes().toList() }
        val connectionBefore = savedConnection()
        val linkBefore = settingsFile().getString("active_sub_url", "")
        val listsBefore = downloadedLists()
        assertEquals(3, serversBefore.size)
        assertTrue(connectionBefore.isNotEmpty() && listsBefore.isNotEmpty() && !linkBefore.isNullOrEmpty())

        assertEquals(StorageState.KEY_UNREADABLE, db.protection().whatStopsSaving())

        // Everything the app does with a secret when a server or a subscription is added or changed.
        val added = trojan.copy(
            host = "added.example.org",
            uuidOrPassword = NEW_PASSWORD,
            shareUri = "trojan://$NEW_PASSWORD@added.example.org:443#New",
            subscriptionUrl = NEW_URL
        )
        val addedList = "trojan://$NEW_PASSWORD@added.example.org:443#New\n"
        val addedConnection = snapshot.copy(host = "added.example.org", xrayJson = "{\"password\":\"$NEW_PASSWORD\"}")
        assertEquals(VpnDao.NOT_STORED, dao.insertServer(added))
        assertFalse(dao.insertServers(listOf(added, added.copy(host = "added-2.example.org"))))
        assertEquals(VpnDao.NOT_STORED, dao.insertSubscription(SubscriptionEntity(url = NEW_URL, name = "New")))
        assertFalse(dao.updateServer(added.copy(id = serversBefore.first().id)))
        assertFalse(dao.updateSubscription(SubscriptionEntity(id = subscriptionsBefore.single().id, url = NEW_URL, name = "Changed")))
        val settings = VpnPreferencesStore(context)
        assertFalse(settings.saveActiveTunnelSnapshot(addedConnection))
        settings.saveSettings(AppSettingsState(activeSubscriptionUrl = NEW_URL))
        SubscriptionCache.save(context, NEW_URL, addedList)
        SubscriptionCache.save(context, SUB_URL, addedList)
        flushSettings()

        assertEquals("the tables are as they were", serversBefore, db.storedDao().getAllServersOnce())
        assertEquals(subscriptionsBefore, db.storedDao().getSubscriptionsOnce())
        assertEquals("so is the saved connection, whole", connectionBefore, savedConnection())
        assertEquals("and the stored link", linkBefore, settingsFile().getString("active_sub_url", ""))
        assertEquals("and the downloaded lists", listsBefore, downloadedLists())
        for (secret in listOf(NEW_PASSWORD, NEW_TOKEN)) assertEquals("$secret on disk", emptyList<String>(), filesContaining(secret))

        // The keystore comes round. Whoever asks whether saving is possible finds the key by asking for it.
        keystore.failuresLeft = 0
        assertEquals("asked a moment ago, and that answer stands", StorageState.KEY_UNREADABLE, db.protection().whatStopsSaving())
        now += StorageCipher.ASK_AGAIN_GAP_MILLIS
        assertNull(db.protection().whatStopsSaving())
        assertTrue(dao.insertServer(added) > 0)
        assertTrue(dao.insertSubscription(SubscriptionEntity(url = NEW_URL, name = "New")) > 0)
        assertTrue(settings.saveActiveTunnelSnapshot(addedConnection))
        settings.saveSettings(AppSettingsState(activeSubscriptionUrl = NEW_URL))
        SubscriptionCache.save(context, NEW_URL, addedList)
        flushSettings()

        assertEquals(setOf(trojan.host, vless.host, socks.host, "added.example.org"), dao.getAllServersOnce().map { it.host }.toSet())
        assertEquals(NEW_PASSWORD, dao.getAllServersOnce().first { it.host == "added.example.org" }.uuidOrPassword)
        assertEquals(setOf(SUB_URL, NEW_URL), dao.getSubscriptionsOnce().map { it.url }.toSet())
        assertEquals(addedConnection, VpnPreferencesStore(context).loadActiveTunnelSnapshot())
        assertEquals(NEW_URL, VpnPreferencesStore(context).loadSettings().activeSubscriptionUrl)
        assertEquals(addedList, SubscriptionCache.read(context, NEW_URL))
        assertEquals("the list saved before is still the one saved before", downloadedList, SubscriptionCache.read(context, SUB_URL))
        closeAll()
        for (secret in listOf(NEW_PASSWORD, NEW_TOKEN)) assertEquals("$secret on disk", emptyList<String>(), filesContaining(secret))
    }

    @Test
    fun `the connection to come back to and a downloaded list are saved as soon as the keystore answers again`() {
        start()
        val other = snapshot.copy(country = "Germany", host = "de.example.org", xrayJson = "{\"password\":\"$NEW_PASSWORD\"}")
        assertTrue(VpnPreferencesStore(context).saveActiveTunnelSnapshot(snapshot))

        keystore.failuresLeft = 1_000_000
        start()
        val settings = VpnPreferencesStore(context)
        assertFalse(settings.saveActiveTunnelSnapshot(other))
        SubscriptionCache.save(context, NEW_URL, downloadedList)
        assertTrue(cacheFiles().isEmpty())

        // The keystore is back. Nothing has asked it since, and a minute has not passed.
        keystore.failuresLeft = 0
        assertFalse("it was asked a moment ago, and that answer stands", settings.saveActiveTunnelSnapshot(other))
        SubscriptionCache.save(context, NEW_URL, downloadedList)
        assertTrue(cacheFiles().isEmpty())

        // A moment later each of them asks for itself before it gives up.
        now += StorageCipher.ASK_AGAIN_GAP_MILLIS
        assertTrue(settings.saveActiveTunnelSnapshot(other))
        assertEquals(other, VpnPreferencesStore(context).loadActiveTunnelSnapshot())
        assertTrue(settingsFile().getString("snap_xray_json", "")!!.startsWith("nvpn:sealed:v1:"))

        keystore.failuresLeft = 1_000_000
        val cipher = start()
        assertEquals(StorageState.KEY_UNREADABLE, cipher.state())
        keystore.failuresLeft = 0
        now += StorageCipher.ASK_AGAIN_GAP_MILLIS
        SubscriptionCache.save(context, NEW_URL, downloadedList)
        assertTrue(cipher.isSealedFile(cacheFiles().single()))
        assertEquals(downloadedList, SubscriptionCache.read(context, NEW_URL))
    }

    @Test
    fun `clearing the list, or replacing it at a refresh, deletes only what the app can see`() = runBlocking {
        val first = open(start())
        assertTrue(
            first.vpnDao().insertServers(
                listOf(
                    trojan.copy(subscriptionUrl = SUB_URL, isCustom = false),
                    vless.copy(subscriptionUrl = SUB_URL, isCustom = false),
                    socks.copy(isCustom = true)
                )
            )
        )
        closeAll()

        // The keystore is busy: every server is there, and none of them can be opened.
        keystore.failuresLeft = 1_000_000
        val db = open(start())
        val dao = db.vpnDao()
        assertTrue(dao.getAllServersOnce().isEmpty())
        dao.deleteAllServers() // what "delete all servers" does
        dao.deleteServersBySubscription(SUB_URL) // what removing the subscription does
        assertEquals("nothing that is waiting for its key was deleted", 3, db.storedDao().getAllServersOnce().size)

        // The key is back, and so is every server.
        keystore.failuresLeft = 0
        assertEquals(StorageState.ENCRYPTED, db.protection().retryKey())
        assertEquals(setOf(trojan.host, vless.host, socks.host), dao.getAllServersOnce().map { it.host }.toSet())

        // One of them is damaged on disk and will never open. It is in no list, so it is not
        // among what a refresh or the user deletes there: it goes from the Privacy Center.
        val row = db.storedDao().getAllServersOnce().first { it.host == vless.host }
        db.storedDao().updateServer(row.copy(uuidOrPassword = row.uuidOrPassword.dropLast(6) + "AAAAAA"))
        assertTrue(dao.replaceServers(emptyList(), Replaced.Fetched)) // a refresh that brought nothing
        assertEquals("the fetched server that can be seen is gone", listOf(socks.host), dao.getAllServersOnce().map { it.host })
        assertEquals(setOf(vless.host, socks.host), db.storedDao().getAllServersOnce().map { it.host }.toSet())
        dao.deleteAllServers()
        assertTrue(dao.getAllServersOnce().isEmpty())
        assertEquals(listOf(vless.host), db.storedDao().getAllServersOnce().map { it.host })
        assertEquals(Removal.Done(1, StorageState.ENCRYPTED), db.protection().removeUnreadable())
        assertTrue(db.storedDao().getAllServersOnce().isEmpty())
    }

    @Test
    fun `a keystore that fails for a while hides nothing for good`() = runBlocking {
        useTheApp(open(start()))
        closeAll()

        keystore.failuresLeft = 1_000
        val cipher = start()
        val db = open(cipher)
        val dao = db.vpnDao()
        assertTrue(dao.getAllServersOnce().isEmpty())
        assertEquals(StorageState.KEY_UNREADABLE, cipher.state())
        assertEquals(3, db.storedDao().getAllServersOnce().size)
        assertEquals("the saved list is not swept away while its key is out of reach", 1, cacheFiles().size)

        // A list that is already on screen...
        val onScreen = async { withTimeout(10_000) { dao.observeAllServers().first { it.size == 3 } } }

        keystore.failuresLeft = 0
        now += 61_000
        // ...fills in by itself once something touches storage and finds the key is back.
        assertEquals(3, dao.getAllServersOnce().size)
        assertEquals(setOf(trojan.host, vless.host, socks.host), onScreen.await().map { it.host }.toSet())
        assertEquals(snapshot, VpnPreferencesStore(context).loadActiveTunnelSnapshot())
        assertEquals(downloadedList, SubscriptionCache.read(context, SUB_URL))
    }

    @Test
    fun `on a phone without a working keystore everything works as it did before`() = runBlocking {
        keystore.broken = true
        val db = open(start())
        val dao = db.vpnDao()
        useTheApp(db)

        assertEquals(TROJAN_PASSWORD, db.storedDao().getAllServersOnce().first { it.host == trojan.host }.uuidOrPassword)
        assertEquals(3, dao.getAllServersOnce().size)
        assertNotNull(dao.getSubscriptionByUrl(SUB_URL))
        assertEquals(snapshot, VpnPreferencesStore(context).loadActiveTunnelSnapshot())
        assertEquals(downloadedList, SubscriptionCache.read(context, SUB_URL))

        dao.deleteServersBySubscription(SUB_URL)
        assertEquals(listOf(socks.host), dao.getAllServersOnce().map { it.host })

        val report = withTimeout(10_000) { db.protection().report.first() }
        assertEquals(StorageState.KEYSTORE_UNAVAILABLE, report.state)
        assertEquals(0, report.unreadable)
    }

    // ------------------------------------------------------------ settings file

    @Test
    fun `the running tunnel's configuration is encrypted in the settings file`() {
        start()
        val settings = VpnPreferencesStore(context)
        settings.saveActiveTunnelSnapshot(snapshot)
        settings.saveSettings(AppSettingsState(activeSubscriptionUrl = SUB_URL))

        assertTrue(settingsFile().getString("snap_xray_json", "")!!.startsWith("nvpn:sealed:v1:"))
        assertTrue(settingsFile().getString("active_sub_url", "")!!.startsWith("nvpn:sealed:v1:"))
        assertFalse(settingsFile().all.toString().contains(TROJAN_PASSWORD))
        assertFalse(settingsFile().all.toString().contains(SUBSCRIPTION_TOKEN))

        assertEquals(snapshot, VpnPreferencesStore(context).loadActiveTunnelSnapshot())
        assertEquals(SUB_URL, VpnPreferencesStore(context).loadSettings().activeSubscriptionUrl)
    }

    @Test
    fun `a configuration that cannot be opened counts as no configuration`() {
        start()
        VpnPreferencesStore(context).saveActiveTunnelSnapshot(snapshot)

        keystore.key = null
        start()
        val settings = VpnPreferencesStore(context)
        assertNull("nothing to reconnect with", settings.loadActiveTunnelSnapshot())
        assertTrue("it is not deleted by looking at it", settingsFile().contains("snap_xray_json"))

        settings.dropUnreadable()
        assertFalse(settingsFile().contains("snap_xray_json"))
        assertFalse(settingsFile().contains("snap_host"))
    }

    @Test
    fun `a saved connection that is locked for the moment is told apart from one that is gone`() {
        start()
        assertEquals("nothing has connected yet", SavedTunnel.None, VpnPreferencesStore(context).savedTunnel())

        VpnPreferencesStore(context).saveActiveTunnelSnapshot(snapshot)
        assertEquals(SavedTunnel.Ready(snapshot), VpnPreferencesStore(context).savedTunnel())

        // The phone starts again and the keystore is busy.
        keystore.failuresLeft = 1_000
        start()
        val settings = VpnPreferencesStore(context)
        assertEquals(
            "the server's name is not encrypted, so the wait can be shown with it",
            SavedTunnel.Locked("Netherlands"),
            settings.savedTunnel()
        )
        assertEquals("asking again does not help while it is busy", SavedTunnel.Locked("Netherlands"), settings.savedTunnel(askAgain = true))

        // The keystore is back. Without being asked again it is left alone for a minute...
        keystore.failuresLeft = 0
        assertEquals(SavedTunnel.Locked("Netherlands"), settings.savedTunnel())
        // ...but a VPN that Android started cannot wait that long, and asks at once.
        assertEquals(SavedTunnel.Ready(snapshot), settings.savedTunnel(askAgain = true))

        // The key is gone for good: waiting would never end.
        keystore.key = null
        start()
        assertEquals(SavedTunnel.Unreadable, VpnPreferencesStore(context).savedTunnel())
        assertEquals(SavedTunnel.Unreadable, VpnPreferencesStore(context).savedTunnel(askAgain = true))
        assertTrue("looking does not delete it", settingsFile().contains("snap_xray_json"))
    }

    /** A start by Android itself: no action, nothing but the service's name. */
    private fun startedByAndroid() = Intent(context, XrayVpnService::class.java)

    private fun disconnect() = Intent(context, XrayVpnService::class.java).setAction(XrayVpnService.ACTION_DISCONNECT)

    /**
     * Waits until [condition] holds. The service measures its pauses on Android's clock, which
     * stands still in these tests unless it is moved, so it is moved along with the real one.
     */
    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000
        while (!condition()) {
            assertTrue("timed out waiting until $what", System.currentTimeMillis() < deadline)
            Thread.sleep(20)
            ShadowSystemClock.advanceBy(Duration.ofMillis(20))
        }
    }

    @Test
    fun `a VPN that Android starts while the keystore is busy waits for it instead of giving up`() {
        start()
        VpnPreferencesStore(context).saveActiveTunnelSnapshot(snapshot.copy(tunMode = false))
        XrayVpnService.clearLastError()
        XrayVpnService.clearLogs()

        // The phone has just started: Android starts the VPN, and the keystore is not ready.
        keystore.failuresLeft = 1_000
        start()
        val service = Robolectric.buildService(XrayVpnService::class.java, startedByAndroid()).create()
        try {
            service.startCommand(0, 1)

            assertNull("no error, and so no stopped VPN", XrayVpnService.lastError.value)
            assertEquals(StartupWait.KEYSTORE, XrayVpnService.startupWait.value)
            assertTrue("it shows as connecting", XrayVpnService.connectStage.value > 0)

            // It asks again by itself. Each time the keystore is asked it is tried three times, so
            // six refusals are the look at the start and the first one after it.
            waitUntil("the keystore was asked again") { 1_000 - keystore.failuresLeft >= 6 }

            // The keystore comes round. The service notices at its next try and goes on to connect.
            keystore.failuresLeft = 0
            waitUntil("the service has the saved connection") {
                XrayVpnService.logs.value.any { it.contains("Android's keystore is ready") }
            }
            waitUntil("it has stopped waiting for the keystore") { XrayVpnService.startupWait.value != StartupWait.KEYSTORE }
        } finally {
            service.get().onStartCommand(disconnect(), 0, 2)
            service.destroy()
            XrayVpnService.clearLastError()
        }
    }

    @Test
    fun `waiting for the keystore can be cancelled`() {
        start()
        VpnPreferencesStore(context).saveActiveTunnelSnapshot(snapshot.copy(tunMode = false))
        XrayVpnService.clearLastError()

        keystore.failuresLeft = 1_000_000
        start()
        val service = Robolectric.buildService(XrayVpnService::class.java, startedByAndroid()).create()
        try {
            service.startCommand(0, 1)
            assertEquals(StartupWait.KEYSTORE, XrayVpnService.startupWait.value)

            // Each time the keystore is asked it is tried three times. The third time it is asked,
            // two seconds in, is followed by a pause of four seconds.
            waitUntil("the keystore was asked a third time") { 1_000_000 - keystore.failuresLeft >= 9 }
            val cancelledAt = System.nanoTime()
            service.get().onStartCommand(disconnect(), 0, 2)

            assertNull(XrayVpnService.startupWait.value)
            assertEquals(0, XrayVpnService.connectStage.value)
            assertNull("cancelling is not an error", XrayVpnService.lastError.value)

            // The waiting start is told, instead of sleeping its pause out before the service stops.
            waitUntil("the service has stopped") { shadowOf(service.get()).isStoppedBySelf }
            val took = (System.nanoTime() - cancelledAt) / 1_000_000
            assertTrue("stopping took $took ms: the pause was slept out", took < 2_000)
        } finally {
            service.destroy()
            XrayVpnService.clearLastError()
        }
    }

    @Test
    fun `a VPN that Android starts says so when the saved connection is gone for good`() {
        start()
        VpnPreferencesStore(context).saveActiveTunnelSnapshot(snapshot)
        XrayVpnService.clearLastError()

        keystore.key = null
        start()
        val service = Robolectric.buildService(
            XrayVpnService::class.java,
            startedByAndroid().putExtra(XrayVpnService.EXTRA_TUN_MODE, false)
        ).create()
        try {
            service.startCommand(0, 1)
            assertEquals(
                "The saved connection could not be opened. Open the app and connect again.",
                XrayVpnService.lastError.value
            )
            assertNull("there is nothing to wait for", XrayVpnService.startupWait.value)
        } finally {
            service.destroy()
            XrayVpnService.clearLastError()
        }
    }

    @Test
    fun `a connection saved by a version without encryption is ready whatever the keystore does`() {
        settingsFile().edit()
            .putString("snap_host", snapshot.host)
            .putString("snap_country", snapshot.country)
            .putInt("snap_port", snapshot.port)
            .putString("snap_protocol", snapshot.protocol)
            .putString("snap_xray_json", snapshot.xrayJson)
            .commit()
        keystore.broken = true
        start()

        val saved = VpnPreferencesStore(context).savedTunnel()
        assertTrue(saved is SavedTunnel.Ready)
        assertEquals(snapshot.xrayJson, (saved as SavedTunnel.Ready).snapshot.xrayJson)
    }

    @Test
    fun `saving settings while the key is out of reach does not destroy the subscription link`() {
        start()
        VpnPreferencesStore(context).saveSettings(AppSettingsState(activeSubscriptionUrl = SUB_URL))
        val stored = settingsFile().getString("active_sub_url", "")!!

        keystore.failuresLeft = 1_000
        start()
        val settings = VpnPreferencesStore(context)
        val loaded = settings.loadSettings()
        assertEquals("it cannot be opened, so it reads as none", "", loaded.activeSubscriptionUrl)
        settings.saveSettings(loaded.copy(ipv6Enabled = true)) // the user changes something else
        assertEquals("the stored link is untouched", stored, settingsFile().getString("active_sub_url", ""))
        // A link set now cannot be encrypted. It is not stored as it is, and the one there stays.
        settings.saveSettings(loaded.copy(ipv6Enabled = true, activeSubscriptionUrl = OTHER_URL))
        assertEquals(stored, settingsFile().getString("active_sub_url", ""))

        keystore.failuresLeft = 0
        now += 61_000
        assertEquals(SUB_URL, VpnPreferencesStore(context).loadSettings().activeSubscriptionUrl)
        assertTrue(VpnPreferencesStore(context).loadSettings().ipv6Enabled)

        // A link the user sets, or removes, is stored as always.
        settings.saveSettings(loaded.copy(activeSubscriptionUrl = OTHER_URL))
        assertEquals(OTHER_URL, VpnPreferencesStore(context).loadSettings().activeSubscriptionUrl)
        settings.saveSettings(loaded.copy(activeSubscriptionUrl = ""))
        assertEquals("", settingsFile().getString("active_sub_url", "x"))
    }

    // ------------------------------------------------------------ downloaded lists

    @Test
    fun `a downloaded server list is encrypted on disk and goes when its subscription goes`() {
        val cipher = start()
        SubscriptionCache.save(context, SUB_URL, downloadedList)
        val file = cacheFiles().single()
        assertTrue(cipher.isSealedFile(file))
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains(TROJAN_PASSWORD))
        assertFalse("the link is not in the file's name", file.name.contains("SUBSCRIPTION"))
        assertEquals(downloadedList, SubscriptionCache.read(context, SUB_URL))
        assertEquals("the link is trimmed the same way on both sides", downloadedList, SubscriptionCache.read(context, "  $SUB_URL "))
        assertNull(SubscriptionCache.read(context, OTHER_URL))

        SubscriptionCache.delete(context, SUB_URL)
        assertTrue(cacheFiles().isEmpty())
        assertNull(SubscriptionCache.read(context, SUB_URL))
    }

    @Test
    fun `the sweep encrypts lists stored in the clear and removes the ones nobody needs`() {
        // Left by an earlier version: two lists in the clear, one of them for a subscription that is gone.
        keystore.broken = true
        start()
        SubscriptionCache.save(context, SUB_URL, downloadedList)
        SubscriptionCache.save(context, "https://gone.example.org/sub", downloadedList)
        val later = System.currentTimeMillis() + 10 * 60_000
        assertEquals("nothing is touched while encryption is not working", 0, SubscriptionCache.sweep(context, listOf(SUB_URL), later))
        assertEquals(2, cacheFiles().size)

        keystore.broken = false
        val cipher = start()
        SubscriptionCache.save(context, OTHER_URL, downloadedList) // written encrypted by this version
        File(File(context.filesDir, "nothing_cache"), "sub_half-written.txt.tmp").writeText("vless://x")
        assertEquals(4, cacheFiles().size)

        // Straight away, only the list that is still needed is dealt with: a file written a moment
        // ago may belong to a subscription that is being added.
        assertEquals(1, SubscriptionCache.sweep(context, listOf(SUB_URL, OTHER_URL)))
        assertEquals(4, cacheFiles().size)
        assertTrue(cipher.isSealedFile(SubscriptionCache.fileFor(context, SUB_URL)))

        assertEquals(2, SubscriptionCache.sweep(context, listOf(SUB_URL, OTHER_URL), later))
        assertEquals(
            setOf(SubscriptionCache.fileFor(context, SUB_URL).name, SubscriptionCache.fileFor(context, OTHER_URL).name),
            cacheFiles().map { it.name }.toSet()
        )
        assertTrue(cacheFiles().all { cipher.isSealedFile(it) })
        assertEquals("the list from the earlier version is still there", downloadedList, SubscriptionCache.read(context, SUB_URL))
        assertEquals(downloadedList, SubscriptionCache.read(context, OTHER_URL))
        assertEquals("nothing left to do", 0, SubscriptionCache.sweep(context, listOf(SUB_URL, OTHER_URL), later))
    }

    private companion object {
        const val TROJAN_PASSWORD = "TROJAN-PASSWORD-9f31c2"
        const val VLESS_ID = "0f6a7e1c-5b1d-4c9e-9f0a-3d2b1c0e9a8b"
        const val SOCKS_PASSWORD = "SOCKS-PASSWORD-1c2d3e"
        const val SUBSCRIPTION_TOKEN = "SUBSCRIPTION-TOKEN-424242"
        const val SUB_URL = "https://sub.example.net/api/v1/client/subscribe?token=$SUBSCRIPTION_TOKEN"
        const val OTHER_URL = "https://other.example.net/list.txt"
        const val NEW_PASSWORD = "NEW-PASSWORD-7a7a7a"
        const val NEW_TOKEN = "NEW-TOKEN-515151"
        const val NEW_URL = "https://new.example.net/subscribe?token=$NEW_TOKEN"
    }
}
