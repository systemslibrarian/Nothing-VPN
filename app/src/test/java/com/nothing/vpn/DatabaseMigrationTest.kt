package com.nothing.vpn

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.nothing.vpn.data.VpnDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Builds databases exactly as older versions of the app created them (schemas were not exported
 * back then, so the statements below are what Room generated for the entity classes of that
 * version) and opens them with the current code. A user's servers and subscriptions must survive.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DatabaseMigrationTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val opened = mutableListOf<VpnDatabase>()

    @After
    fun closeDatabases() {
        opened.forEach { runCatching { it.close() } }
        opened.clear()
    }

    private fun open(name: String): VpnDatabase = VpnDatabase.build(context, name).also { opened += it }

    private fun createLegacyDatabase(name: String, version: Int, populate: Boolean = true) {
        context.deleteDatabase(name)
        val file = context.getDatabasePath(name)
        file.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL(SERVERS_TABLE_V7_TO_V9)
            db.execSQL(
                when (version) {
                    7 -> SUBSCRIPTIONS_TABLE_V7
                    8 -> SUBSCRIPTIONS_TABLE_V8
                    else -> SUBSCRIPTIONS_TABLE_V7
                }
            )
            db.execSQL("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
            db.execSQL("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, 'legacy-hash-of-version-$version')")
            if (populate) {
                db.insertOrThrow("vpn_servers", null, legacyServerRow())
                db.insertOrThrow("vpn_subscriptions", null, legacySubscriptionRow(version))
            }
            db.version = version
        }
    }

    private fun legacyServerRow() = ContentValues().apply {
        put("id", 41L)
        put("countryName", "Germany")
        put("countryCode", "DE")
        put("protocolDisplay", "VLESS · Reality · 203.0.113.7")
        put("protocolCore", "VLESS (V2Ray)")
        put("transport", "Reality")
        put("host", "example.org")
        put("resolvedIp", "203.0.113.7")
        put("port", 443)
        put("uuidOrPassword", "11111111-2222-3333-4444-555555555555")
        put("sni", "example.org")
        put("publicKey", "pbk")
        put("rawConfigJson", "{\"outbounds\":[]}")
        put("shareUri", "vless://11111111-2222-3333-4444-555555555555@example.org:443#Mine")
        put("pingMs", 87)
        put("isRecommendedTop15", 1)
        put("rankOrder", 3)
        put("isSelected", 1)
        put("isCustom", 1)
        put("subscriptionUrl", "https://sub.example.org/list")
        put("createdAt", 1_764_000_000_000L)
        put("lastSpeedMbps", 42.5)
        put("lastAliveAt", 1_764_000_100_000L)
        put("protocolTier", 1)
        put("failCount", 2)
    }

    private fun legacySubscriptionRow(version: Int) = ContentValues().apply {
        put("id", 7L)
        put("url", "https://sub.example.org/list")
        put("name", "My subscription")
        put("autoUpdate", 0)
        put("updateIntervalHours", 6)
        put("replaceExisting", 1)
        put("lastFetchedAt", 1_764_000_200_000L)
        put("serverCount", 12)
        put("isEnabled", 1)
        put("successPulls", 9)
        put("failedPulls", 1)
        if (version >= 8) {
            put("title", "Provider title")
            put("uploadBytes", 1_000L)
            put("downloadBytes", 2_000L)
            put("totalBytes", 50_000L)
            put("expireAt", 1_800_000_000L)
        }
    }

    private fun assertLegacyDataSurvived(db: VpnDatabase, fromVersion: Int) = runBlocking {
        val dao = db.vpnDao()

        val servers = dao.getAllServersOnce()
        assertEquals(1, servers.size)
        val server = servers.single()
        assertEquals(41L, server.id)
        assertEquals("Germany", server.countryName)
        assertEquals("DE", server.countryCode)
        assertEquals("example.org", server.host)
        assertEquals(443, server.port)
        assertEquals("11111111-2222-3333-4444-555555555555", server.uuidOrPassword)
        assertEquals("vless://11111111-2222-3333-4444-555555555555@example.org:443#Mine", server.shareUri)
        assertEquals(87, server.pingMs)
        assertTrue(server.isSelected)
        assertTrue(server.isCustom)
        assertEquals(42.5, server.lastSpeedMbps, 0.0)
        assertEquals(2, server.failCount)

        val subscriptions = dao.getSubscriptionsOnce()
        assertEquals(1, subscriptions.size)
        val subscription = subscriptions.single()
        assertEquals(7L, subscription.id)
        assertEquals("https://sub.example.org/list", subscription.url)
        assertEquals("My subscription", subscription.name)
        assertFalse(subscription.autoUpdate)
        assertTrue(subscription.replaceExisting)
        assertEquals(1_764_000_200_000L, subscription.lastFetchedAt)
        assertEquals(12, subscription.serverCount)
        assertEquals(9, subscription.successPulls)
        assertEquals(1, subscription.failedPulls)
        if (fromVersion >= 8) {
            assertEquals("Provider title", subscription.title)
            assertEquals(1_000L, subscription.uploadBytes)
            assertEquals(2_000L, subscription.downloadBytes)
            assertEquals(50_000L, subscription.totalBytes)
            assertEquals(1_800_000_000L, subscription.expireAt)
        } else {
            assertEquals("", subscription.title)
            assertEquals(0L, subscription.uploadBytes)
            assertEquals(0L, subscription.downloadBytes)
            assertEquals(0L, subscription.totalBytes)
            assertEquals(0L, subscription.expireAt)
        }
    }

    /** Table definitions as SQLite stores them, normalised for comparison. */
    private fun schemaOf(db: VpnDatabase): Map<String, String> {
        val result = sortedMapOf<String, String>()
        db.openHelper.readableDatabase.query(
            "SELECT name, sql FROM sqlite_master WHERE type = 'table' AND name LIKE 'vpn_%'"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result[cursor.getString(0)] = cursor.getString(1)
                    .replace("IF NOT EXISTS ", "")
                    .replace("\"", "`")
                    .replace(Regex("\\s+"), " ")
                    .trim()
            }
        }
        return result
    }

    private fun currentVersion(): Int {
        val name = "version-probe.db"
        context.deleteDatabase(name)
        return open(name).openHelper.readableDatabase.version
    }

    @Test
    fun `upgrade from version 8 keeps servers and subscriptions`() {
        createLegacyDatabase("from-v8.db", version = 8)
        assertLegacyDataSurvived(open("from-v8.db"), fromVersion = 8)
    }

    @Test
    fun `upgrade from version 7 keeps servers and subscriptions`() {
        createLegacyDatabase("from-v7.db", version = 7)
        assertLegacyDataSurvived(open("from-v7.db"), fromVersion = 7)
    }

    @Test
    fun `upgraded database has exactly the schema of a fresh install`() {
        context.deleteDatabase("fresh.db")
        val fresh = open("fresh.db")
        val freshSchema = schemaOf(fresh)
        assertEquals(setOf("vpn_servers", "vpn_subscriptions"), freshSchema.keys)

        for (version in VpnDatabase.OLDEST_MIGRATABLE_VERSION until fresh.openHelper.readableDatabase.version) {
            val name = "schema-from-v$version.db"
            createLegacyDatabase(name, version)
            val upgraded = open(name)
            assertEquals("schema after upgrading from version $version", freshSchema, schemaOf(upgraded))
            assertEquals(fresh.openHelper.readableDatabase.version, upgraded.openHelper.readableDatabase.version)
        }
    }

    @Test
    fun `upgraded database accepts new rows`() = runBlocking {
        createLegacyDatabase("writable-after-upgrade.db", version = 8)
        val dao = open("writable-after-upgrade.db").vpnDao()
        val existing = dao.getSubscriptionsOnce().single()
        val newId = dao.insertSubscription(existing.copy(id = 0, url = "https://other.example.org/sub", name = "Second"))
        assertTrue("auto-increment continues after the rebuilt table's highest id", newId > existing.id)
        assertEquals(2, dao.getSubscriptionsOnce().size)
    }

    @Test
    fun `migrations cover every version from the oldest supported one`() {
        val current = currentVersion()
        val steps = VpnDatabase.ALL_MIGRATIONS.associate { it.startVersion to it.endVersion }
        var version = VpnDatabase.OLDEST_MIGRATABLE_VERSION
        while (version < current) {
            val next = steps[version]
            assertTrue(
                "No migration starts at schema version $version. Add one to VpnDatabase.ALL_MIGRATIONS " +
                    "(and a test here) whenever the schema version is raised.",
                next != null
            )
            assertEquals("Migrations must move one version at a time", version + 1, next)
            version = next!!
        }
        assertEquals(current, version)
        assertEquals(current - VpnDatabase.OLDEST_MIGRATABLE_VERSION, VpnDatabase.ALL_MIGRATIONS.size)
    }

    @Test
    fun `pre-release schema versions start fresh instead of crashing`() = runBlocking {
        val name = "from-v3.db"
        context.deleteDatabase(name)
        val file = context.getDatabasePath(name)
        file.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("CREATE TABLE vpn_servers (id INTEGER PRIMARY KEY, something TEXT)")
            db.execSQL("INSERT INTO vpn_servers (id, something) VALUES (1, 'old')")
            db.version = 3
        }
        val dao = open(name).vpnDao()
        assertTrue(dao.getAllServersOnce().isEmpty())
        assertTrue(dao.getSubscriptionsOnce().isEmpty())
    }

    @Test
    fun `database written by a newer build resets instead of crashing`() = runBlocking {
        val name = "from-the-future.db"
        createLegacyDatabase(name, version = 8)
        SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.version = currentVersion() + 5
        }
        val dao = open(name).vpnDao()
        assertTrue(dao.getAllServersOnce().isEmpty())
        assertTrue(dao.getSubscriptionsOnce().isEmpty())
    }

    private companion object {
        const val SERVERS_TABLE_V7_TO_V9 =
            "CREATE TABLE IF NOT EXISTS `vpn_servers` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`countryName` TEXT NOT NULL, `countryCode` TEXT NOT NULL, `protocolDisplay` TEXT NOT NULL, " +
                "`protocolCore` TEXT NOT NULL, `transport` TEXT NOT NULL, `host` TEXT NOT NULL, " +
                "`resolvedIp` TEXT NOT NULL, `port` INTEGER NOT NULL, `uuidOrPassword` TEXT NOT NULL, " +
                "`sni` TEXT NOT NULL, `publicKey` TEXT NOT NULL, `rawConfigJson` TEXT NOT NULL, " +
                "`shareUri` TEXT NOT NULL, `pingMs` INTEGER NOT NULL, `isRecommendedTop15` INTEGER NOT NULL, " +
                "`rankOrder` INTEGER NOT NULL, `isSelected` INTEGER NOT NULL, `isCustom` INTEGER NOT NULL, " +
                "`subscriptionUrl` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `lastSpeedMbps` REAL NOT NULL, " +
                "`lastAliveAt` INTEGER NOT NULL, `protocolTier` INTEGER NOT NULL, `failCount` INTEGER NOT NULL)"

        const val SUBSCRIPTIONS_TABLE_V7 =
            "CREATE TABLE IF NOT EXISTS `vpn_subscriptions` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`url` TEXT NOT NULL, `name` TEXT NOT NULL, `autoUpdate` INTEGER NOT NULL, " +
                "`updateIntervalHours` INTEGER NOT NULL, `replaceExisting` INTEGER NOT NULL, " +
                "`lastFetchedAt` INTEGER NOT NULL, `serverCount` INTEGER NOT NULL, `isEnabled` INTEGER NOT NULL, " +
                "`successPulls` INTEGER NOT NULL, `failedPulls` INTEGER NOT NULL)"

        const val SUBSCRIPTIONS_TABLE_V8 =
            "CREATE TABLE IF NOT EXISTS `vpn_subscriptions` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`url` TEXT NOT NULL, `name` TEXT NOT NULL, `autoUpdate` INTEGER NOT NULL, " +
                "`updateIntervalHours` INTEGER NOT NULL, `replaceExisting` INTEGER NOT NULL, " +
                "`lastFetchedAt` INTEGER NOT NULL, `serverCount` INTEGER NOT NULL, `isEnabled` INTEGER NOT NULL, " +
                "`successPulls` INTEGER NOT NULL, `failedPulls` INTEGER NOT NULL, " +
                "`title` TEXT NOT NULL DEFAULT '', `uploadBytes` INTEGER NOT NULL DEFAULT 0, " +
                "`downloadBytes` INTEGER NOT NULL DEFAULT 0, `totalBytes` INTEGER NOT NULL DEFAULT 0, " +
                "`expireAt` INTEGER NOT NULL DEFAULT 0)"
    }
}
