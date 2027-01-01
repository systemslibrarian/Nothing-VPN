package com.nothing.vpn

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.nothing.vpn.data.AndroidKeystoreWrapper
import com.nothing.vpn.data.KeyLostException
import com.nothing.vpn.data.KeyProtection
import com.nothing.vpn.data.StorageCipher
import com.nothing.vpn.data.StorageCipher.Companion.Purpose
import com.nothing.vpn.data.StorageState
import com.nothing.vpn.data.missingKeystoreKey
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

    /** Where the cipher notes during which start of the phone the key was first out of reach. */
    private val note = File(context.noBackupFilesDir, "cipher-test.key" + StorageCipher.OUT_OF_REACH_SUFFIX)
    private val keystore = FakeKeystore()

    /** Milliseconds since the phone started. */
    private var now = 0L
    private var paused = 0L

    /** How often the phone has been started, as Android counts it. Null when it does not say. */
    private var boots: Int? = 7

    /** A start of the app: a new cipher over the same key file. */
    private fun cipher(keystore: FakeKeystore = this.keystore) =
        StorageCipher(keyFile, keystore, clock = { now }, pause = { paused += it }, bootCount = { boots })

    private val secret = "trojan://correct-horse-battery@nl.example.org:8443?security=tls#NL"

    /** The stored form of [text], for the tests in which it must be possible to store it. */
    private fun StorageCipher.sealed(purpose: String, text: String): String =
        seal(purpose, text) ?: error("not stored: the cipher is ${state()}")

    @Before
    fun setUp() {
        keyFile.delete()
        note.delete()
    }

    @After
    fun tearDown() {
        keyFile.delete()
        note.delete()
    }

    // ------------------------------------------------------------ the encryption itself

    @Test
    fun `a value comes back as it went in and cannot be read in between`() {
        val cipher = cipher()
        val stored = cipher.sealed(Purpose.LINK, secret)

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
        val stored = (1..50).map { cipher.sealed(Purpose.CREDENTIAL, "the-same-password") }
        assertEquals(50, stored.toSet().size)
        stored.forEach { assertEquals("the-same-password", cipher.open(Purpose.CREDENTIAL, it)) }
    }

    @Test
    fun `it is AES-256-GCM with a 96-bit nonce, a 128-bit tag and the purpose authenticated`() {
        val cipher = cipher()
        val stored = cipher.sealed(Purpose.CONFIG, secret)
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
        val stored = cipher.sealed(Purpose.LINK, secret)
        assertNull(cipher.open(Purpose.SUBSCRIPTION_URL, stored))
        assertNull(cipher.open(Purpose.CREDENTIAL, stored))
        assertEquals(secret, cipher.open(Purpose.LINK, stored))
    }

    @Test
    fun `a value that was changed on disk does not open`() {
        val first = cipher()
        val stored = first.sealed(Purpose.LINK, secret)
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
        assertEquals("", cipher.sealed(Purpose.LINK, ""))
        assertEquals("", cipher.open(Purpose.LINK, ""))
        assertEquals("", cipher.sealStored(Purpose.LINK, ""))
        assertEquals("an empty value never wakes the keystore", 0, keystore.wraps)
    }

    @Test
    fun `long values and every kind of character survive`() {
        val cipher = cipher()
        val big = buildString { repeat(40_000) { append("{\"password\":\"päss-Ω-密码-🔑-$it\"}") } }
        assertEquals(big, cipher.open(Purpose.CONFIG, cipher.sealed(Purpose.CONFIG, big)))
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
        val stored = cipher().sealed(Purpose.LINK, secret)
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
        val stored = cipher().sealed(Purpose.LINK, secret)
        val storageKey = keystore.lastStorageKey!!
        val file = keyFile.readBytes()
        assertFalse("the storage key is not in the file", file.toList().windowed(storageKey.size).any { it == storageKey.toList() })

        // The app's files copied to another phone: the same key file, a keystore without the key.
        val elsewhere = cipher(FakeKeystore())
        assertNull(elsewhere.open(Purpose.LINK, stored))
        assertEquals(StorageState.KEY_LOST, elsewhere.state())
        assertArrayEquals("the key file is left alone", file, keyFile.readBytes())
    }

    @Test
    fun `a keystore that fails for a moment costs nothing`() {
        val stored = cipher().sealed(Purpose.LINK, secret)

        keystore.failuresLeft = 2
        val cipher = cipher()
        assertEquals(secret, cipher.open(Purpose.LINK, stored))
        assertEquals(StorageState.ENCRYPTED, cipher.state())
        assertTrue("it waited between attempts", paused > 0)
    }

    @Test
    fun `a keystore that keeps failing hides values until it works again and deletes nothing`() {
        val stored = cipher().sealed(Purpose.LINK, secret)
        val file = keyFile.readBytes()

        keystore.failuresLeft = 100
        val cipher = cipher()
        assertNull(cipher.open(Purpose.LINK, stored))
        assertEquals(StorageState.KEY_UNREADABLE, cipher.state())
        assertEquals(StorageState.KEY_UNREADABLE, cipher.stateFlow.value)
        assertArrayEquals(file, keyFile.readBytes())

        // It does not ask the keystore again at once...
        val unwrapsBefore = keystore.failuresLeft
        assertNull(cipher.open(Purpose.LINK, stored))
        assertEquals(unwrapsBefore, keystore.failuresLeft)

        // ...but a minute later it does, and then everything is back.
        keystore.failuresLeft = 0
        now += 61_000
        assertEquals(secret, cipher.open(Purpose.LINK, stored))
        assertEquals(StorageState.ENCRYPTED, cipher.stateFlow.value)
    }

    // ------------------------------------------------------------ nothing is stored without a key that exists

    @Test
    fun `while the key is out of reach nothing new is stored, in any form`() {
        val stored = cipher().sealed(Purpose.LINK, secret)
        val added = "vless://added-meanwhile@example.org:443"

        keystore.failuresLeft = 1_000_000
        val cipher = cipher()
        assertEquals(StorageState.KEY_UNREADABLE, cipher.state())
        assertFalse(cipher.canStore())
        assertFalse("this is not a phone without a key", cipher.storesUnencrypted())
        assertNull("not encrypted, and not as it is either", cipher.seal(Purpose.LINK, added))
        assertNull(cipher.seal(Purpose.CREDENTIAL, "a-password"))
        assertNull(cipher.sealBytes(Purpose.SUBSCRIPTION_CACHE, added.toByteArray()))
        assertEquals("nothing to store is still nothing", "", cipher.seal(Purpose.LINK, ""))
        assertEquals("what is stored in the clear is left as it is", added, cipher.sealStored(Purpose.LINK, added))

        // However long it lasts.
        now += 24 * 60 * 60_000L
        assertNull(cipher.seal(Purpose.LINK, added))
        assertFalse(cipher.canStore(askAgain = true))

        // Once the keystore answers, what is added is encrypted like everything before it.
        keystore.failuresLeft = 0
        now += 61_000
        val later = cipher.sealed(Purpose.LINK, added)
        assertTrue(cipher.isSealed(later))
        assertFalse(later.contains("added-meanwhile"))
        assertTrue(cipher.canStore())
        assertEquals(added, cipher.open(Purpose.LINK, later))
        assertEquals(secret, cipher.open(Purpose.LINK, stored))
    }

    @Test
    fun `with the key gone nothing new is stored until a new key is made`() {
        cipher().sealed(Purpose.LINK, secret)

        keystore.key = null // Android says it has no such key
        val lost = cipher()
        assertEquals(StorageState.KEY_LOST, lost.state())
        assertFalse(lost.canStore())
        assertFalse(lost.storesUnencrypted())
        assertNull(lost.seal(Purpose.LINK, secret))
        assertNull(lost.sealBytes(Purpose.SUBSCRIPTION_CACHE, secret.toByteArray()))
        val asked = keystore.unwraps
        assertFalse(lost.canStore(askAgain = true))
        assertEquals("a key that is gone is not asked for again", asked, keystore.unwraps)

        // The user has a new key made.
        assertEquals(StorageState.ENCRYPTED, lost.reset())
        assertTrue(lost.canStore())
        assertTrue(lost.isSealed(lost.sealed(Purpose.LINK, secret)))
    }

    @Test
    fun `before anything is turned away the keystore is asked once more`() {
        cipher().sealed(Purpose.LINK, secret)

        keystore.failuresLeft = 100
        val cipher = cipher()
        assertEquals(StorageState.KEY_UNREADABLE, cipher.state())

        // The keystore is back, and the minute until it is asked by itself is far from over.
        keystore.failuresLeft = 0
        now += 10_000
        assertFalse("nobody has asked it yet", cipher.canStore())
        assertNull(cipher.seal(Purpose.LINK, secret))

        // Whoever is about to store something asks now.
        assertTrue(cipher.canStore(askAgain = true))
        assertEquals(StorageState.ENCRYPTED, cipher.state())
        assertTrue(cipher.isSealed(cipher.sealed(Purpose.LINK, secret)))
    }

    @Test
    fun `the keystore is not asked again for every single thing that is to be stored`() {
        cipher().sealed(Purpose.LINK, secret)

        keystore.failuresLeft = 1_000_000
        val cipher = cipher()
        assertEquals(StorageState.KEY_UNREADABLE, cipher.state())

        // A list of servers is stored one after the other, within the same moment.
        val left = keystore.failuresLeft
        repeat(200) { assertFalse(cipher.canStore(askAgain = true)) }
        assertEquals("asked once a moment ago, and that answer stands", left, keystore.failuresLeft)

        // A moment later it is asked again, once.
        now += StorageCipher.ASK_AGAIN_GAP_MILLIS
        assertFalse(cipher.canStore(askAgain = true))
        val afterOneMore = keystore.failuresLeft
        assertTrue("it was asked", afterOneMore < left)
        repeat(200) { assertFalse(cipher.canStore(askAgain = true)) }
        assertEquals(afterOneMore, keystore.failuresLeft)
    }

    @Test
    fun `a caller that cannot wait a minute can ask the keystore again at once`() {
        val stored = cipher().sealed(Purpose.TUNNEL_CONFIG, secret)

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
        val stored = cipher().sealed(Purpose.TUNNEL_CONFIG, secret)

        // Android says the key no longer exists.
        keystore.key = null
        val lost = cipher()
        assertNull(lost.open(Purpose.TUNNEL_CONFIG, stored))
        assertFalse(lost.keyMayReturn())
        val unwraps = keystore.unwraps
        assertEquals(StorageState.KEY_LOST, lost.retryNow())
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
        val old = cipher().sealed(Purpose.LINK, secret)
        keystore.key = null // the keystore no longer has it

        val cipher = cipher()
        assertNull(cipher.open(Purpose.LINK, old))
        assertEquals(StorageState.KEY_LOST, cipher.state())
        now += 10 * 60_000
        assertNull("waiting does not bring a lost key back", cipher.open(Purpose.LINK, old))

        assertEquals(StorageState.ENCRYPTED, cipher.reset())
        assertNull("the old value stays unreadable", cipher.open(Purpose.LINK, old))
        val fresh = cipher.sealed(Purpose.LINK, secret)
        assertTrue(cipher.isSealed(fresh))
        assertEquals(secret, cipher.open(Purpose.LINK, fresh))
        assertEquals(secret, cipher().open(Purpose.LINK, fresh))
    }

    @Test
    fun `a damaged key file is treated as a key that cannot be read, not replaced`() {
        val stored = cipher().sealed(Purpose.LINK, secret)
        keyFile.writeBytes(byteArrayOf(1, 2, 3))

        val cipher = cipher()
        assertEquals(StorageState.KEY_LOST, cipher.state())
        assertNull(cipher.open(Purpose.LINK, stored))
        assertArrayEquals(byteArrayOf(1, 2, 3), keyFile.readBytes())
        assertEquals("no new key behind the user's back", 1, keystore.wraps)
        assertFalse("the key that was in the file is gone, so there is nothing to wait for", cipher.keyMayReturn())
    }

    @Test
    fun `a key file that cannot be read right now is asked for again and not given up`() {
        val stored = cipher().sealed(Purpose.TUNNEL_CONFIG, secret)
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
            assertNull("nothing is stored without the key while it may come back", cipher.seal(Purpose.LINK, secret))
            assertFalse(cipher.canStore(askAgain = true))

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

    // ------------------------------------------------------------ what may be given up, and when

    @Test
    fun `a key that is only out of reach is never given up`() {
        val stored = cipher().sealed(Purpose.LINK, secret)
        val file = keyFile.readBytes()
        val keystoreKey = keystore.key!!.copyOf()

        keystore.failuresLeft = 1_000_000
        val cipher = cipher()
        assertEquals(StorageState.KEY_UNREADABLE, cipher.state())
        assertFalse(cipher.unreadableIsFinal())
        assertFalse("nor when the keystore is asked afresh", cipher.unreadableIsFinal(askAgain = true))

        // However long it lasts: without a restart of the phone nothing says it will not come back.
        now += 24 * 60 * 60_000L
        assertFalse(cipher.unreadableIsFinal(askAgain = true))
        assertEquals("starting over is refused", StorageState.KEY_UNREADABLE, cipher.reset())
        assertArrayEquals("the key file is left alone", file, keyFile.readBytes())
        assertArrayEquals("and so is the keystore's key", keystoreKey, keystore.key)
        assertEquals("no new key was made", 1, keystore.wraps)

        // So once the keystore answers, everything is back.
        keystore.failuresLeft = 0
        assertEquals(StorageState.ENCRYPTED, cipher.retryNow())
        assertEquals(secret, cipher.open(Purpose.LINK, stored))
    }

    @Test
    fun `asking afresh before anything is deleted finds a key that has come back`() {
        val stored = cipher().sealed(Purpose.LINK, secret)

        keystore.failuresLeft = 100
        val cipher = cipher()
        assertNull(cipher.open(Purpose.LINK, stored))

        // The keystore is back, and the minute until it is asked again is not over.
        keystore.failuresLeft = 0
        assertNull("it is not asked again by itself yet", cipher.open(Purpose.LINK, stored))

        // Whoever is about to delete asks now. With the key in hand, only what still does not
        // open is beyond recovery, and this value opens.
        assertTrue(cipher.unreadableIsFinal(askAgain = true))
        assertEquals(StorageState.ENCRYPTED, cipher.state())
        assertEquals(secret, cipher.open(Purpose.LINK, stored))

        val file = keyFile.readBytes()
        assertEquals("a key in hand is not given up", StorageState.ENCRYPTED, cipher.reset())
        assertEquals(secret, cipher.open(Purpose.LINK, stored))
        assertEquals("no second key was made", 1, keystore.wraps)
        assertArrayEquals("the key file is untouched", file, keyFile.readBytes())
        assertEquals("and the next start of the app still opens it", secret, cipher().open(Purpose.LINK, stored))
    }

    @Test
    fun `a key still out of reach after the phone was restarted can be given up, once its keystore had time to come up`() {
        val stored = cipher().sealed(Purpose.LINK, secret)

        boots = 7
        keystore.failuresLeft = 1_000_000
        now = 40 * 60_000L
        val before = cipher()
        assertEquals(StorageState.KEY_UNREADABLE, before.state())
        assertFalse("the phone has been on for long, but no restart was tried", before.unreadableIsFinal())
        assertEquals("when it was first out of reach is noted", "7", note.readText())

        // The phone is restarted, and the keystore still does not answer.
        boots = 8
        now = 0L
        val after = cipher()
        assertEquals(StorageState.KEY_UNREADABLE, after.state())
        assertTrue("it is still asked for", after.keyMayReturn())
        assertFalse("just after a start the keystore may only be slow", after.unreadableIsFinal())
        now = StorageCipher.KEYSTORE_SETTLE_MILLIS - 1
        assertFalse(after.unreadableIsFinal(askAgain = true))
        now = StorageCipher.KEYSTORE_SETTLE_MILLIS
        assertTrue("the restart did not help", after.unreadableIsFinal())
        assertTrue("and asked afresh it still does not answer", after.unreadableIsFinal(askAgain = true))
        assertEquals("the note still says when it began", "7", note.readText())

        // The user gives it up. The keystore still fails, so nothing new can be encrypted either.
        assertEquals(StorageState.KEYSTORE_UNAVAILABLE, after.reset())
        assertFalse(keyFile.exists())
        assertFalse(note.exists())
        assertNull("the old value stays unreadable", after.open(Purpose.LINK, stored))
        assertTrue("with the key given up and none to be had, this is a phone without a key", after.storesUnencrypted())
        assertEquals("a new value is stored as it is", secret, after.seal(Purpose.LINK, secret))

        // Once the keystore works again a new key is made by itself.
        keystore.failuresLeft = 0
        now += 61_000
        assertTrue(after.isSealed(after.sealed(Purpose.LINK, secret)))
        assertEquals(StorageState.ENCRYPTED, after.state())
    }

    @Test
    fun `a restart that brings the key back forgets that it was out of reach`() {
        val stored = cipher().sealed(Purpose.LINK, secret)

        boots = 7
        keystore.failuresLeft = 1_000_000
        assertEquals(StorageState.KEY_UNREADABLE, cipher().state())
        assertTrue(note.exists())

        // The usual case: the phone is restarted and the keystore answers again.
        boots = 8
        keystore.failuresLeft = 0
        assertEquals(secret, cipher().open(Purpose.LINK, stored))
        assertFalse("the note goes with the trouble", note.exists())

        // Trouble later during the same start is new trouble, with no restart behind it.
        keystore.failuresLeft = 1_000_000
        now = 60 * 60_000L
        val again = cipher()
        assertEquals(StorageState.KEY_UNREADABLE, again.state())
        assertFalse(again.unreadableIsFinal(askAgain = true))
        assertEquals("8", note.readText())
    }

    @Test
    fun `when Android does not count the phone's starts, a key out of reach is not given up`() {
        cipher().sealed(Purpose.LINK, secret)

        boots = null
        keystore.failuresLeft = 1_000_000
        now = 60 * 60_000L
        val cipher = cipher()
        assertEquals(StorageState.KEY_UNREADABLE, cipher.state())
        assertFalse("there is nothing to note", note.exists())
        assertFalse(cipher.unreadableIsFinal(askAgain = true))
        assertEquals(StorageState.KEY_UNREADABLE, cipher.reset())
        assertTrue(keyFile.exists())
    }

    @Test
    fun `a lost key can be given up at once, and the keystore is asked once more first`() {
        cipher().sealed(Purpose.LINK, secret)

        keystore.key = null // Android says it has no such key
        val lost = cipher()
        assertEquals(StorageState.KEY_LOST, lost.state())
        assertTrue(lost.unreadableIsFinal())

        val asked = keystore.unwraps
        assertTrue(lost.unreadableIsFinal(askAgain = true))
        assertEquals("asked again before anything is deleted", asked + 1, keystore.unwraps)

        // The second answer is the one that counts. A keystore that is busy this time has not
        // said the key is gone, so nothing is given up on the strength of the first answer.
        keystore.failuresLeft = 50
        assertFalse(lost.unreadableIsFinal(askAgain = true))
        assertEquals(StorageState.KEY_UNREADABLE, lost.state())
        assertTrue(lost.keyMayReturn())
        assertEquals("starting over is refused", StorageState.KEY_UNREADABLE, lost.reset())
        assertTrue(keyFile.exists())
    }

    @Test
    fun `what the keystore's no such key means depends on the Android version`() {
        assertTrue(missingKeystoreKey(31) is KeyLostException)
        assertTrue(missingKeystoreKey(36) is KeyLostException)
        // Up to Android 11 the keystore gives the same answer when it could not be reached at
        // all, so there it is no proof that the key is gone.
        assertFalse(missingKeystoreKey(30) is KeyLostException)
        assertFalse(missingKeystoreKey(24) is KeyLostException)
    }

    // ------------------------------------------------------------ no keystore

    @Test
    fun `without a working keystore values are stored as before and read back`() {
        keystore.broken = true
        val cipher = cipher()
        assertEquals(StorageState.KEYSTORE_UNAVAILABLE, cipher.state())
        assertFalse(keyFile.exists())
        assertEquals(KeyProtection.UNKNOWN, cipher.keyProtection())

        assertTrue(cipher.canStore())
        assertTrue("there is no key here to wait for", cipher.storesUnencrypted())
        assertEquals(secret, cipher.seal(Purpose.LINK, secret))
        assertEquals(secret, cipher.open(Purpose.LINK, secret))
        assertEquals(secret, cipher.sealStored(Purpose.LINK, secret))
        assertNull(cipher.sealBytes(Purpose.SUBSCRIPTION_CACHE, secret.toByteArray()))

        // Text that happens to look like an encrypted value must not be mistaken for one later.
        for (odd in listOf("nvpn:sealed:v1:abc", "nvpn:clear:v1:abc")) {
            val stored = cipher.sealed(Purpose.CREDENTIAL, odd)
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
        val stored = cipher.sealed(Purpose.LINK, secret)
        assertTrue(cipher.isSealed(stored))
        assertEquals(StorageState.ENCRYPTED, cipher.state())
        assertFalse(cipher.storesUnencrypted())
        assertEquals(secret, cipher.open(Purpose.LINK, stored))
    }

    @Test
    fun `before anything is stored unencrypted the keystore is asked once more to make a key`() {
        keystore.broken = true
        val cipher = cipher()
        assertEquals(StorageState.KEYSTORE_UNAVAILABLE, cipher.state())
        assertEquals("no key has been made yet", 0, keystore.wraps)

        // The keystore comes up a few seconds later, long before it would be asked by itself.
        keystore.broken = false
        now += 5_000
        assertEquals("nobody has asked it yet", secret, cipher.seal(Purpose.LINK, secret))

        // Whoever is about to store something asks now, and so it is stored encrypted after all.
        assertTrue(cipher.canStore(askAgain = true))
        assertEquals(1, keystore.wraps)
        assertEquals(StorageState.ENCRYPTED, cipher.state())
        assertTrue(cipher.isSealed(cipher.sealed(Purpose.LINK, secret)))
    }

    @Test
    fun `the unit test machine has no Android Keystore, and the real wrapper copes`() {
        val cipher = StorageCipher(keyFile, AndroidKeystoreWrapper(), clock = { now }, pause = { })
        val stored = cipher.sealed(Purpose.LINK, secret)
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
