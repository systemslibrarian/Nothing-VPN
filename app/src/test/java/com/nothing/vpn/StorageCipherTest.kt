package com.nothing.vpn

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.nothing.vpn.data.AndroidKeystoreWrapper
import com.nothing.vpn.data.KeyProtection
import com.nothing.vpn.data.StorageCipher
import com.nothing.vpn.data.StorageCipher.Companion.Purpose
import com.nothing.vpn.data.StorageState
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The encryption of what the app stores, and what happens when the keystore lets it down. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StorageCipherTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val keyFile = File(context.noBackupFilesDir, "cipher-test.key")
    private val keystore = FakeKeystore()
    private var now = 0L
    private var paused = 0L

    private fun cipher(keystore: FakeKeystore = this.keystore) =
        StorageCipher(keyFile, keystore, clock = { now }, pause = { paused += it })

    private val secret = "trojan://correct-horse-battery@nl.example.org:8443?security=tls#NL"

    @Before
    fun setUp() {
        keyFile.delete()
    }

    @After
    fun tearDown() {
        keyFile.delete()
    }

    // ------------------------------------------------------------ the encryption itself

    @Test
    fun `a value comes back as it went in and cannot be read in between`() {
        val cipher = cipher()
        val stored = cipher.seal(Purpose.LINK, secret)

        assertEquals(StorageState.ENCRYPTED, cipher.state())
        assertTrue(cipher.isSealed(stored))
        assertFalse(stored.contains("correct-horse-battery"))
        assertFalse(stored.contains("nl.example.org"))
        assertEquals(secret, cipher.open(Purpose.LINK, stored))
        assertEquals("a second read gives the same answer", secret, cipher.open(Purpose.LINK, stored))
    }

    @Test
    fun `the same value never looks the same twice`() {
        val cipher = cipher()
        val stored = (1..50).map { cipher.seal(Purpose.CREDENTIAL, "the-same-password") }
        assertEquals(50, stored.toSet().size)
        stored.forEach { assertEquals("the-same-password", cipher.open(Purpose.CREDENTIAL, it)) }
    }

    @Test
    fun `it is AES-256-GCM with a 96-bit nonce, a 128-bit tag and the purpose authenticated`() {
        val cipher = cipher()
        val stored = cipher.seal(Purpose.CONFIG, secret)
        val storageKey = keystore.lastStorageKey!!
        assertEquals("a 256-bit key", 32, storageKey.size)

        // Decrypt it here, without the class under test, exactly as the format is documented.
        val raw = Base64.decode(stored.removePrefix("nvpn:sealed:v1:"), Base64.NO_WRAP or Base64.NO_PADDING or Base64.URL_SAFE)
        assertEquals(12 + secret.toByteArray().size + 16, raw.size)
        val aes = Cipher.getInstance("AES/GCM/NoPadding")
        aes.init(Cipher.DECRYPT_MODE, SecretKeySpec(storageKey, "AES"), GCMParameterSpec(128, raw, 0, 12))
        aes.updateAAD(Purpose.CONFIG.toByteArray())
        assertEquals(secret, String(aes.doFinal(raw, 12, raw.size - 12)))
    }

    @Test
    fun `a value opens only for the purpose it was stored for`() {
        val cipher = cipher()
        val stored = cipher.seal(Purpose.LINK, secret)
        assertNull(cipher.open(Purpose.SUBSCRIPTION_URL, stored))
        assertNull(cipher.open(Purpose.CREDENTIAL, stored))
        assertEquals(secret, cipher.open(Purpose.LINK, stored))
    }

    @Test
    fun `a value that was changed on disk does not open`() {
        val first = cipher()
        val stored = first.seal(Purpose.LINK, secret)
        // The last character is left alone: it can carry spare bits that are not part of the value.
        val places = listOf(15, 20, 31, stored.length / 2, stored.length - 23, stored.length - 2)
        fun changedAt(index: Int) = stored.substring(0, index) + (if (stored[index] == 'A') 'B' else 'A') + stored.substring(index + 1)

        // A new start, so that nothing remembered from before can answer.
        val cipher = cipher()
        for (index in places) assertNull("changed at $index", cipher.open(Purpose.LINK, changedAt(index)))
        assertNull(cipher.open(Purpose.LINK, stored.dropLast(4)))
        assertNull(cipher.open(Purpose.LINK, "nvpn:sealed:v1:"))
        assertNull(cipher.open(Purpose.LINK, "nvpn:sealed:v1:not base64 at all!"))
        assertEquals(secret, cipher.open(Purpose.LINK, stored))

        // And again now that the real value has just been opened and is remembered.
        for (index in places) assertNull("changed at $index after opening the original", cipher.open(Purpose.LINK, changedAt(index)))
        assertNull(cipher.open(Purpose.CREDENTIAL, stored))
        assertEquals(secret, cipher.open(Purpose.LINK, stored))
    }

    @Test
    fun `nothing is stored for nothing`() {
        val cipher = cipher()
        assertEquals("", cipher.seal(Purpose.LINK, ""))
        assertEquals("", cipher.open(Purpose.LINK, ""))
        assertEquals("", cipher.sealStored(Purpose.LINK, ""))
        assertEquals("an empty value never wakes the keystore", 0, keystore.wraps)
    }

    @Test
    fun `long values and every kind of character survive`() {
        val cipher = cipher()
        val big = buildString { repeat(40_000) { append("{\"password\":\"päss-Ω-密码-🔑-$it\"}") } }
        assertEquals(big, cipher.open(Purpose.CONFIG, cipher.seal(Purpose.CONFIG, big)))
    }

    // ------------------------------------------------------------ values from before encryption

    @Test
    fun `what an earlier version stored in the clear still reads and is encrypted when asked`() {
        val cipher = cipher()
        assertFalse(cipher.isSealed(secret))
        assertEquals(secret, cipher.open(Purpose.LINK, secret))

        val sealed = cipher.sealStored(Purpose.LINK, secret)
        assertTrue(cipher.isSealed(sealed))
        assertEquals(secret, cipher.open(Purpose.LINK, sealed))
        assertEquals("already encrypted: left exactly as it is", sealed, cipher.sealStored(Purpose.LINK, sealed))
    }

    // ------------------------------------------------------------ the key

    @Test
    fun `the key is made once and found again at the next start`() {
        val stored = cipher().seal(Purpose.LINK, secret)
        assertTrue(keyFile.exists())
        val keyFileBefore = keyFile.readBytes()

        val nextStart = cipher()
        assertEquals(secret, nextStart.open(Purpose.LINK, stored))
        assertEquals(StorageState.ENCRYPTED, nextStart.state())
        assertEquals("no second key was made", 1, keystore.wraps)
        assertArrayEquals(keyFileBefore, keyFile.readBytes())
        assertEquals(KeyProtection.SECURE_HARDWARE, nextStart.keyProtection())
    }

    @Test
    fun `the key file alone opens nothing`() {
        val stored = cipher().seal(Purpose.LINK, secret)
        val storageKey = keystore.lastStorageKey!!
        val file = keyFile.readBytes()
        assertFalse("the storage key is not in the file", file.toList().windowed(storageKey.size).any { it == storageKey.toList() })

        // The app's files copied to another phone: the same key file, a keystore without the key.
        val elsewhere = cipher(FakeKeystore())
        assertNull(elsewhere.open(Purpose.LINK, stored))
        assertEquals(StorageState.KEY_UNREADABLE, elsewhere.state())
        assertArrayEquals("the key file is left alone", file, keyFile.readBytes())
    }

    @Test
    fun `a keystore that fails for a moment costs nothing`() {
        val stored = cipher().seal(Purpose.LINK, secret)

        keystore.failuresLeft = 2
        val cipher = cipher()
        assertEquals(secret, cipher.open(Purpose.LINK, stored))
        assertEquals(StorageState.ENCRYPTED, cipher.state())
        assertTrue("it waited between attempts", paused > 0)
    }

    @Test
    fun `a keystore that keeps failing hides values until it works again and deletes nothing`() {
        val stored = cipher().seal(Purpose.LINK, secret)
        val file = keyFile.readBytes()

        keystore.failuresLeft = 100
        val cipher = cipher()
        assertNull(cipher.open(Purpose.LINK, stored))
        assertEquals(StorageState.KEY_UNREADABLE, cipher.state())
        assertEquals(StorageState.KEY_UNREADABLE, cipher.stateFlow.value)
        assertArrayEquals(file, keyFile.readBytes())

        // New values are not refused: they are stored the old way until the key is back.
        val meanwhile = cipher.seal(Purpose.LINK, "vless://added-meanwhile@example.org:443")
        assertEquals("vless://added-meanwhile@example.org:443", meanwhile)

        // It does not ask the keystore again at once...
        val unwrapsBefore = keystore.failuresLeft
        assertNull(cipher.open(Purpose.LINK, stored))
        assertEquals(unwrapsBefore, keystore.failuresLeft)

        // ...but a minute later it does, and then everything is back.
        keystore.failuresLeft = 0
        now += 61_000
        assertEquals(secret, cipher.open(Purpose.LINK, stored))
        assertEquals(StorageState.ENCRYPTED, cipher.stateFlow.value)
        assertEquals(meanwhile, cipher.open(Purpose.LINK, meanwhile))
        assertTrue(cipher.isSealed(cipher.sealStored(Purpose.LINK, meanwhile)))
    }

    @Test
    fun `a caller that cannot wait a minute can ask the keystore again at once`() {
        val stored = cipher().seal(Purpose.TUNNEL_CONFIG, secret)

        val working = cipher()
        assertEquals(secret, working.open(Purpose.TUNNEL_CONFIG, stored))
        assertFalse("the key is in hand", working.keyMayReturn())

        keystore.failuresLeft = 100
        val cipher = cipher()
        assertNull(cipher.open(Purpose.TUNNEL_CONFIG, stored))
        assertTrue("the key exists, the keystore is only not handing it over", cipher.keyMayReturn())

        // Asking again while it is still busy changes nothing, and is allowed.
        val before = keystore.failuresLeft
        assertEquals(StorageState.KEY_UNREADABLE, cipher.retryNow())
        assertTrue("the keystore was really asked", keystore.failuresLeft < before)
        assertTrue(cipher.keyMayReturn())

        // Once it works, asking again brings everything back without the minute's pause.
        keystore.failuresLeft = 0
        assertEquals(StorageState.ENCRYPTED, cipher.retryNow())
        assertFalse(cipher.keyMayReturn())
        assertEquals(secret, cipher.open(Purpose.TUNNEL_CONFIG, stored))
    }

    @Test
    fun `a key that is gone for good is not said to be on its way back`() {
        val stored = cipher().seal(Purpose.TUNNEL_CONFIG, secret)

        // Android says the key no longer exists.
        keystore.key = null
        val lost = cipher()
        assertNull(lost.open(Purpose.TUNNEL_CONFIG, stored))
        assertFalse(lost.keyMayReturn())
        val unwraps = keystore.unwraps
        assertEquals(StorageState.KEY_UNREADABLE, lost.retryNow())
        assertEquals("a lost key is not asked for again", unwraps, keystore.unwraps)
        assertFalse(lost.keyMayReturn())

        // No keystore at all, and no key was ever made: there is nothing to wait for either.
        keyFile.delete()
        val none = cipher(FakeKeystore().apply { broken = true })
        assertEquals(StorageState.KEYSTORE_UNAVAILABLE, none.state())
        assertFalse(none.keyMayReturn())
    }

    @Test
    fun `a lost key is not asked for again, and starting over makes a new one`() {
        val old = cipher().seal(Purpose.LINK, secret)
        keystore.key = null // the keystore no longer has it

        val cipher = cipher()
        assertNull(cipher.open(Purpose.LINK, old))
        assertEquals(StorageState.KEY_UNREADABLE, cipher.state())
        now += 10 * 60_000
        assertNull("waiting does not bring a lost key back", cipher.open(Purpose.LINK, old))

        assertEquals(StorageState.ENCRYPTED, cipher.reset())
        assertNull("the old value stays unreadable", cipher.open(Purpose.LINK, old))
        val fresh = cipher.seal(Purpose.LINK, secret)
        assertTrue(cipher.isSealed(fresh))
        assertEquals(secret, cipher.open(Purpose.LINK, fresh))
        assertEquals(secret, cipher().open(Purpose.LINK, fresh))
    }

    @Test
    fun `a damaged key file is treated as a key that cannot be read, not replaced`() {
        val stored = cipher().seal(Purpose.LINK, secret)
        keyFile.writeBytes(byteArrayOf(1, 2, 3))

        val cipher = cipher()
        assertEquals(StorageState.KEY_UNREADABLE, cipher.state())
        assertNull(cipher.open(Purpose.LINK, stored))
        assertArrayEquals(byteArrayOf(1, 2, 3), keyFile.readBytes())
        assertEquals("no new key behind the user's back", 1, keystore.wraps)
        assertFalse("the key that was in the file is gone, so there is nothing to wait for", cipher.keyMayReturn())
    }

    @Test
    fun `a key file that cannot be read right now is asked for again and not given up`() {
        val stored = cipher().seal(Purpose.TUNNEL_CONFIG, secret)
        val aside = File(keyFile.parentFile, "cipher-test.key.aside")
        assertTrue(keyFile.renameTo(aside))
        try {
            // Something is at the key's place and reading it fails, as a storage error would.
            assertTrue(keyFile.mkdir())
            val cipher = cipher()
            assertEquals(StorageState.KEY_UNREADABLE, cipher.state())
            assertNull(cipher.open(Purpose.TUNNEL_CONFIG, stored))
            assertTrue("nothing says the key is gone", cipher.keyMayReturn())
            assertEquals("the keystore was not asked to open nothing", 1, keystore.unwraps)
            assertEquals("no new key behind the user's back", 1, keystore.wraps)
            assertEquals("a value written meanwhile is not lost", secret, cipher.open(Purpose.LINK, cipher.seal(Purpose.LINK, secret)))

            // It stays that way while reading keeps failing, and the next try waits a minute.
            assertEquals(StorageState.KEY_UNREADABLE, cipher.retryNow())
            assertTrue(cipher.keyMayReturn())

            // Once the file can be read again, everything is back.
            assertTrue(keyFile.delete())
            assertTrue(aside.renameTo(keyFile))
            assertNull("not before the minute is over", cipher.open(Purpose.TUNNEL_CONFIG, stored))
            assertEquals(StorageState.ENCRYPTED, cipher.retryNow())
            assertFalse(cipher.keyMayReturn())
            assertEquals(secret, cipher.open(Purpose.TUNNEL_CONFIG, stored))
        } finally {
            if (keyFile.isDirectory) keyFile.delete()
            aside.delete()
        }
    }

    // ------------------------------------------------------------ no keystore

    @Test
    fun `without a working keystore values are stored as before and read back`() {
        keystore.broken = true
        val cipher = cipher()
        assertEquals(StorageState.KEYSTORE_UNAVAILABLE, cipher.state())
        assertFalse(keyFile.exists())
        assertEquals(KeyProtection.UNKNOWN, cipher.keyProtection())

        assertEquals(secret, cipher.seal(Purpose.LINK, secret))
        assertEquals(secret, cipher.open(Purpose.LINK, secret))
        assertEquals(secret, cipher.sealStored(Purpose.LINK, secret))
        assertNull(cipher.sealBytes(Purpose.SUBSCRIPTION_CACHE, secret.toByteArray()))

        // Text that happens to look like an encrypted value must not be mistaken for one later.
        for (odd in listOf("nvpn:sealed:v1:abc", "nvpn:clear:v1:abc")) {
            val stored = cipher.seal(Purpose.CREDENTIAL, odd)
            assertNotEquals(odd, stored)
            assertEquals(odd, cipher.open(Purpose.CREDENTIAL, stored))
        }
    }

    @Test
    fun `encryption starts by itself once the keystore works`() {
        keystore.broken = true
        val cipher = cipher()
        assertEquals(secret, cipher.seal(Purpose.LINK, secret))

        keystore.broken = false
        now += 61_000
        val stored = cipher.seal(Purpose.LINK, secret)
        assertTrue(cipher.isSealed(stored))
        assertEquals(StorageState.ENCRYPTED, cipher.state())
        assertEquals(secret, cipher.open(Purpose.LINK, stored))
    }

    @Test
    fun `the unit test machine has no Android Keystore, and the real wrapper copes`() {
        val cipher = StorageCipher(keyFile, AndroidKeystoreWrapper(), clock = { now }, pause = { })
        val stored = cipher.seal(Purpose.LINK, secret)
        assertEquals(secret, cipher.open(Purpose.LINK, stored))
        if (cipher.state() != StorageState.ENCRYPTED) {
            assertEquals(StorageState.KEYSTORE_UNAVAILABLE, cipher.state())
            assertEquals(secret, stored)
        }
    }

    // ------------------------------------------------------------ files

    @Test
    fun `a file is encrypted whole and an old one still reads`() {
        val cipher = cipher()
        val content = ("vless://uuid-1@a.example.org:443\n".repeat(2_000)).toByteArray()
        val sealed = cipher.sealBytes(Purpose.SUBSCRIPTION_CACHE, content)!!
        assertTrue(cipher.isSealed(sealed))
        assertFalse(String(sealed, Charsets.ISO_8859_1).contains("uuid-1"))
        assertArrayEquals(content, cipher.openBytes(Purpose.SUBSCRIPTION_CACHE, sealed))
        assertNull(cipher.openBytes(Purpose.LINK, sealed))
        assertNull(cipher.openBytes(Purpose.SUBSCRIPTION_CACHE, sealed.copyOf(sealed.size - 1)))

        assertFalse(cipher.isSealed(content))
        assertArrayEquals("stored before encryption existed", content, cipher.openBytes(Purpose.SUBSCRIPTION_CACHE, content))

        val file = File(context.cacheDir, "cipher-test.bin")
        try {
            file.writeBytes(sealed)
            assertTrue(cipher.isSealedFile(file))
            file.writeBytes(content)
            assertFalse(cipher.isSealedFile(file))
            file.writeBytes(ByteArray(0))
            assertFalse(cipher.isSealedFile(file))
        } finally {
            file.delete()
        }
    }
}
