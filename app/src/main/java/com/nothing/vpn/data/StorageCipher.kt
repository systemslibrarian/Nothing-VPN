package com.nothing.vpn.data

import android.content.Context
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.LruCache
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Whether the secrets the app keeps on the phone are encrypted. */
enum class StorageState {
    /** Secrets are written encrypted and the key to read them is available. */
    ENCRYPTED,

    /**
     * There is no key, and this phone's keystore could not make one, so secrets are stored as
     * they always were. The keystore is asked again before each of them is.
     */
    KEYSTORE_UNAVAILABLE,

    /**
     * Secrets were encrypted earlier, and the key they were encrypted with is out of reach right
     * now: the keystore did not hand it over, or the file it is kept in could not be read. That
     * can pass by itself or with a restart of the phone, so the secrets stay where they are, and
     * they can be removed only once a restart has not helped. Nothing new is stored until the
     * key is back: with a key in existence, no secret is written without it.
     */
    KEY_UNREADABLE,

    /**
     * Secrets were encrypted earlier, and the key they were encrypted with is gone: the keystore
     * no longer holds it, or what the app stored of it is damaged. Waiting does not bring it
     * back. The secrets stay where they are until the user removes them, and nothing new is
     * stored until the user has had a new key made.
     */
    KEY_LOST
}

/** Where Android says the key that guards the storage key is kept. */
enum class KeyProtection(val label: String) {
    STRONGBOX("a separate security chip in this phone"),
    SECURE_HARDWARE("a protected area of this phone's processor"),
    SOFTWARE("Android's keystore, in software"),
    UNKNOWN("Android's keystore")
}

/** The wrapping key is gone, or is not the one that wrapped this storage key. Waiting will not help. */
internal class KeyLostException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * What it means when the keystore says it has no such key. From Android 12 it says so only after
 * it has looked and found none. Before that the same answer also comes back when the keystore
 * could not be reached at all, so there it settles nothing and the key is asked for again.
 */
internal fun missingKeystoreKey(sdkInt: Int): Exception =
    if (sdkInt >= Build.VERSION_CODES.S) {
        KeyLostException("the keystore no longer holds the key")
    } else {
        IllegalStateException("the keystore did not return the key")
    }

/** Keeps a key the app can use but never see, and encrypts the storage key with it. */
internal interface KeyWrapper {
    /** Encrypts [key]. Creates the wrapping key first if there is none. */
    fun wrap(key: ByteArray): ByteArray

    /**
     * @throws KeyLostException when the wrapping key no longer exists or does not match [wrapped].
     *   Any other exception may be temporary.
     */
    fun unwrap(wrapped: ByteArray): ByteArray

    fun protection(): KeyProtection

    /** Removes the wrapping key. Only used when the user starts over. */
    fun delete()
}

/** A 256-bit AES-GCM key generated inside the Android Keystore. It cannot be exported. */
internal class AndroidKeystoreWrapper(private val alias: String = ALIAS) : KeyWrapper {

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    private fun existingKey(): SecretKey? = keyStore().getKey(alias, null) as? SecretKey

    private fun createKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        generator.init(
            // No user authentication: the VPN has to read its configuration when it restarts by
            // itself, after a reboot or when Android's always-on VPN starts it.
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return generator.generateKey()
    }

    override fun wrap(key: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        // The keystore chooses the nonce itself.
        cipher.init(Cipher.ENCRYPT_MODE, existingKey() ?: createKey())
        val sealed = cipher.doFinal(key)
        val nonce = cipher.iv
        check(nonce.size == NONCE_BYTES) { "unexpected nonce size" }
        return nonce + sealed
    }

    override fun unwrap(wrapped: ByteArray): ByteArray {
        if (wrapped.size <= NONCE_BYTES + TAG_BYTES) throw KeyLostException("the stored key is damaged")
        // Asked outside the try below on purpose. When asking fails, because the keystore is busy
        // or not running yet, that says nothing about the key: the error goes up as it is, and
        // the caller asks again later.
        val key = existingKey() ?: throw missingKeystoreKey(Build.VERSION.SDK_INT)
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, wrapped, 0, NONCE_BYTES))
            return cipher.doFinal(wrapped, NONCE_BYTES, wrapped.size - NONCE_BYTES)
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw KeyLostException("the keystore's key is no longer valid", e)
        } catch (e: AEADBadTagException) {
            throw KeyLostException("the stored key does not belong to the keystore's key", e)
        }
    }

    override fun protection(): KeyProtection = try {
        val key = existingKey()
        if (key == null) {
            KeyProtection.UNKNOWN
        } else {
            val info = SecretKeyFactory.getInstance(key.algorithm, PROVIDER).getKeySpec(key, KeyInfo::class.java) as KeyInfo
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                when (info.securityLevel) {
                    KeyProperties.SECURITY_LEVEL_STRONGBOX -> KeyProtection.STRONGBOX
                    KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT,
                    KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE -> KeyProtection.SECURE_HARDWARE
                    KeyProperties.SECURITY_LEVEL_SOFTWARE -> KeyProtection.SOFTWARE
                    else -> KeyProtection.UNKNOWN
                }
            } else {
                @Suppress("DEPRECATION")
                if (info.isInsideSecureHardware) KeyProtection.SECURE_HARDWARE else KeyProtection.SOFTWARE
            }
        }
    } catch (_: Exception) {
        KeyProtection.UNKNOWN
    }

    override fun delete() {
        keyStore().deleteEntry(alias)
    }

    private companion object {
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "nothingvpn.saved-data.v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val NONCE_BYTES = 12
        const val TAG_BYTES = 16
    }
}

/**
 * Encrypts the secrets the app keeps on the phone: server passwords and keys, share links,
 * subscription links, the configuration of the running tunnel and downloaded server lists.
 *
 * How: AES-256-GCM with a fresh random 96-bit nonce for every value, under one random 256-bit
 * storage key. Each value is bound to what it is for (its purpose), so one cannot be swapped for
 * another. The storage key is itself encrypted by a key that is generated inside the Android
 * Keystore and cannot be exported, and is kept in a small file that is never backed up. A copy of
 * the app's files is therefore not enough to read a secret: the phone's keystore is needed too.
 *
 * What it does not do: hide anything from someone who controls this phone while it is unlocked
 * (they can ask the keystore, as the app does), and it is not applied to server addresses or names.
 *
 * It never throws and never deletes. When a stored value cannot be opened, [open] returns null
 * and the value stays where it is, in case the keystore recovers. The one exception is [reset],
 * which gives up a key, and only one that is beyond recovery ([unreadableIsFinal]).
 *
 * It stores nothing unencrypted while a key exists. When the key is out of reach or gone, [seal]
 * answers null and the caller stores nothing ([canStore] says so beforehand). Only on a phone
 * whose keystore cannot make a key at all are values stored the way they were before this class
 * existed, and [state] says so.
 */
class StorageCipher internal constructor(
    private val keyFile: File,
    private val wrapper: KeyWrapper,
    private val random: SecureRandom = SecureRandom(),
    /** Milliseconds since the phone started. */
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val pause: (Long) -> Unit = ::pauseOffTheMainThread,
    /** How many times the phone has been started, or null when Android does not say. */
    private val bootCount: () -> Int? = { null }
) {
    private val lock = Any()

    @Volatile private var key: SecretKeySpec? = null
    private var loaded = false
    private var lostForGood = false
    private var retryAt = 0L

    /** When the keystore was last asked, on the same clock. */
    private var askedAt = 0L
    private var protection: KeyProtection? = null

    /**
     * The start of the phone during which the key was first found out of reach: a number in a
     * small file next to the key. It is there only while the key is out of reach.
     */
    private val outOfReachSince = File(keyFile.parentFile, keyFile.name + OUT_OF_REACH_SUFFIX)

    /** The key was already out of reach before the phone was last started. */
    private var outOfReachBeforeThisStart = false

    private val _state = MutableStateFlow<StorageState?>(null)

    /** The state once it is known; null until the key has been asked for the first time. */
    val stateFlow: StateFlow<StorageState?> = _state

    /** A stored value and the text it stands for. */
    private class Opened(val stored: String, val text: String)

    /** What was opened recently, so that a list read again and again is decrypted once. */
    private val opened = object : LruCache<String, Opened>(OPENED_CACHE_CHARS) {
        override fun sizeOf(key: String, value: Opened): Int = key.length + value.stored.length + value.text.length
    }

    /** The current state. Asks the keystore the first time, so keep it off the main thread where possible. */
    fun state(): StorageState {
        currentKey()
        return _state.value ?: StorageState.KEYSTORE_UNAVAILABLE
    }

    /**
     * True while the key exists but the keystore is not handing it over, which can pass: the
     * keystore can be busy or not ready, for example just after the phone starts. False when the
     * key is in hand, when there is none, and when Android said it is gone for good.
     */
    fun keyMayReturn(): Boolean {
        if (currentKey() != null) return false
        synchronized(lock) {
            return key == null && loaded && !lostForGood && _state.value == StorageState.KEY_UNREADABLE
        }
    }

    /**
     * Asks the keystore for the key again now, instead of after the usual pause. For a caller that
     * cannot go on without it, such as a VPN that Android started by itself.
     */
    fun retryNow(): StorageState {
        synchronized(lock) {
            if (key == null && !lostForGood) retryAt = 0L
        }
        return state()
    }

    /**
     * Whether a secret can be stored now: encrypted, or, on a phone whose keystore cannot make a
     * key at all, the way it always was ([storesUnencrypted]).
     *
     * It cannot while a key exists that is out of reach or gone. Storing it unencrypted then
     * would undo, for that secret, what the key is there for, and the wait is usually short: the
     * keystore answers again, or the user has a new key made.
     *
     * @param askAgain ask the keystore now if the key is not in hand, unless it was asked a
     *   moment ago: for the moment before something is stored or turned away, so that neither
     *   rests on an answer from a minute ago
     */
    fun canStore(askAgain: Boolean = false): Boolean {
        if (key != null) return true
        if (askAgain) {
            synchronized(lock) {
                if (key == null && !lostForGood && loaded && clock() - askedAt >= ASK_AGAIN_GAP_MILLIS) retryAt = 0L
            }
        }
        val state = state()
        return state == StorageState.ENCRYPTED || state == StorageState.KEYSTORE_UNAVAILABLE
    }

    /**
     * True on a phone where there is no key and the keystore could not make one. Only there are
     * secrets stored unencrypted, as they were before this class existed.
     */
    fun storesUnencrypted(): Boolean = state() == StorageState.KEYSTORE_UNAVAILABLE

    /**
     * Whether what cannot be opened is beyond recovery. Only then may it be deleted, or its key
     * given up.
     *
     * It is while the key is in hand: what does not open then was encrypted with another key, or
     * is damaged. It is when the key is gone ([StorageState.KEY_LOST]) and when there is no stored
     * key at all ([StorageState.KEYSTORE_UNAVAILABLE]), because then nothing could ever open it.
     *
     * While the key is only out of reach ([StorageState.KEY_UNREADABLE]) it is not, because a
     * keystore that does not answer usually answers again later, and a restart of the phone is
     * what brings it back. Only when the key was already out of reach before the phone was last
     * started, and the phone has since been running long enough for its keystore to be up, is
     * waiting given up on.
     *
     * @param askAgain ask the keystore now, whatever it said before: for the moment just before
     *   something is deleted, so that an answer from a minute ago does not decide it
     */
    fun unreadableIsFinal(askAgain: Boolean = false): Boolean {
        synchronized(lock) {
            if (key == null && (askAgain || !loaded)) load()
            return key != null || unreadableIsFinalLocked()
        }
    }

    private fun unreadableIsFinalLocked(): Boolean = when (_state.value) {
        StorageState.KEY_LOST, StorageState.KEYSTORE_UNAVAILABLE -> true
        StorageState.KEY_UNREADABLE -> outOfReachBeforeThisStart && clock() >= KEYSTORE_SETTLE_MILLIS
        StorageState.ENCRYPTED, null -> false
    }

    /** Where Android keeps the wrapping key. Only meaningful while [state] is [StorageState.ENCRYPTED]. */
    fun keyProtection(): KeyProtection {
        if (currentKey() == null) return KeyProtection.UNKNOWN
        synchronized(lock) {
            return protection ?: wrapper.protection().also { protection = it }
        }
    }

    private fun currentKey(): SecretKeySpec? {
        key?.let { return it }
        synchronized(lock) {
            key?.let { return it }
            if (loaded && (lostForGood || clock() < retryAt)) return null
            load()
            return key
        }
    }

    private fun load() {
        loaded = true
        askedAt = clock()
        val wrapped = try {
            readKeyFile()
        } catch (_: IOException) {
            // The file is there and cannot be read right now. Nothing says the key is gone, so it
            // is asked for again later, and no new key is made over it.
            outOfReach()
            return
        }
        if (wrapped == null) {
            createKey()
            return
        }
        for (attempt in 1..UNWRAP_ATTEMPTS) {
            try {
                use(wrapper.unwrap(wrapped))
                return
            } catch (_: KeyLostException) {
                lostForGood = true
                _state.value = StorageState.KEY_LOST
                return
            } catch (_: Exception) {
                // The keystore can fail for a moment, for example just after the phone starts.
                if (attempt < UNWRAP_ATTEMPTS) pause(RETRY_PAUSE_MILLIS * attempt)
            }
        }
        outOfReach()
    }

    /** The key is there as far as anyone can tell, and cannot be had right now. */
    private fun outOfReach() {
        lostForGood = false
        retryAt = clock() + RETRY_AFTER_MILLIS
        outOfReachBeforeThisStart = wasOutOfReachBeforeThisStart()
        _state.value = StorageState.KEY_UNREADABLE
    }

    /**
     * Notes during which start of the phone the key was first out of reach, and answers whether
     * that was an earlier one than this. Without a count from Android it cannot tell, and says no.
     */
    private fun wasOutOfReachBeforeThisStart(): Boolean {
        val thisStart = bootCount() ?: return false
        val firstSeen = try {
            if (outOfReachSince.exists()) outOfReachSince.readText().trim().toIntOrNull() else null
        } catch (_: IOException) {
            null
        }
        if (firstSeen != null) return firstSeen != thisStart
        try {
            outOfReachSince.writeText(thisStart.toString())
        } catch (_: IOException) {
            // Then it is noted the next time.
        }
        return false
    }

    private fun createKey() {
        val fresh = ByteArray(KEY_BYTES).also(random::nextBytes)
        try {
            val wrapped = wrapper.wrap(fresh)
            // Rely on the keystore only once it has given the key back.
            if (!wrapper.unwrap(wrapped).contentEquals(fresh)) throw IOException("the keystore returned a different key")
            writeKeyFile(wrapped)
            use(fresh)
        } catch (_: Exception) {
            fresh.fill(0)
            retryAt = clock() + RETRY_AFTER_MILLIS
            _state.value = StorageState.KEYSTORE_UNAVAILABLE
        }
    }

    private fun use(raw: ByteArray) {
        key = SecretKeySpec(raw, "AES")
        raw.fill(0)
        lostForGood = false
        outOfReachBeforeThisStart = false
        outOfReachSince.delete()
        _state.value = StorageState.ENCRYPTED
    }

    /**
     * The wrapped storage key: null when no key has been stored yet, empty when the file holds
     * something that is not a key (it was damaged, and the key in it is gone).
     *
     * @throws IOException when the file is there and cannot be read, which says nothing about the key
     */
    private fun readKeyFile(): ByteArray? {
        if (!keyFile.exists()) return null
        val bytes = keyFile.readBytes()
        if (bytes.size <= KEY_FILE_MAGIC.size || !bytes.startsWith(KEY_FILE_MAGIC)) return ByteArray(0)
        return bytes.copyOfRange(KEY_FILE_MAGIC.size, bytes.size)
    }

    private fun writeKeyFile(wrapped: ByteArray) {
        keyFile.parentFile?.mkdirs()
        val temp = File(keyFile.parentFile, keyFile.name + ".tmp")
        FileOutputStream(temp).use { out ->
            out.write(KEY_FILE_MAGIC)
            out.write(wrapped)
            out.fd.sync()
        }
        if (!temp.renameTo(keyFile)) {
            temp.delete()
            throw IOException("could not store the key")
        }
    }

    // ------------------------------------------------------------------ text values

    /** True when [stored] is an encrypted value, as opposed to text stored in the clear. */
    fun isSealed(stored: String): Boolean = stored.startsWith(SEALED_PREFIX)

    /**
     * The form of [plaintext] to store, or null when it must not be stored now.
     *
     * Encrypted when the key is in hand. Null when a key exists and cannot be used, whether it is
     * out of reach or gone: the caller then stores nothing, and what is already stored stays as it
     * is. Only where there is no key and the keystore cannot make one ([storesUnencrypted]) is it
     * the text itself, marked only if it could be mistaken for an encrypted value.
     */
    fun seal(purpose: String, plaintext: String): String? {
        if (plaintext.isEmpty()) return ""
        val k = currentKey() ?: run {
            if (storesUnencrypted()) return clearForm(plaintext)
            // Not a phone without a key. Null, unless the key arrived in this very moment.
            key ?: return null
        }
        return try {
            SEALED_PREFIX + Base64.encodeToString(encrypt(k, purpose, plaintext.toByteArray(Charsets.UTF_8)), BASE64_FLAGS)
        } catch (_: Exception) {
            // With the key in hand there is no reason to store this any other way.
            null
        }
    }

    /** The text a stored value stands for, or null when it is encrypted and cannot be opened. */
    fun open(purpose: String, stored: String): String? {
        if (stored.isEmpty()) return ""
        if (stored.startsWith(CLEAR_PREFIX)) return stored.substring(CLEAR_PREFIX.length)
        if (!stored.startsWith(SEALED_PREFIX)) return stored // written before encryption existed
        val cacheKey = cacheKey(purpose, stored)
        // Only the very same stored value is answered from memory; anything else is checked again.
        opened.get(cacheKey)?.let { if (it.stored == stored) return it.text }
        val k = currentKey() ?: return null
        return try {
            val raw = Base64.decode(stored.substring(SEALED_PREFIX.length), BASE64_FLAGS)
            String(decrypt(k, purpose, raw, 0), Charsets.UTF_8).also { opened.put(cacheKey, Opened(stored, it)) }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * [stored] in its encrypted form: unchanged when it already is, encrypted when it was stored in
     * the clear and the key is available. Used to bring old values up to date.
     */
    fun sealStored(purpose: String, stored: String): String {
        if (stored.isEmpty() || isSealed(stored)) return stored
        val plaintext = open(purpose, stored) ?: return stored
        return seal(purpose, plaintext) ?: stored
    }

    private fun clearForm(plaintext: String): String =
        if (plaintext.startsWith(SEALED_PREFIX) || plaintext.startsWith(CLEAR_PREFIX)) CLEAR_PREFIX + plaintext else plaintext

    /** A short name for a stored value, made of its purpose, length, nonce and tag, to look it up by. */
    private fun cacheKey(purpose: String, stored: String): String {
        val body = SEALED_PREFIX.length
        if (stored.length < body + CACHE_KEY_HEAD + CACHE_KEY_TAIL) return "$purpose|$stored"
        return purpose + '|' + stored.length + '|' + stored.substring(body, body + CACHE_KEY_HEAD) + '|' +
            stored.substring(stored.length - CACHE_KEY_TAIL)
    }

    // ------------------------------------------------------------------ files

    /** True when [stored] is a file this class encrypted. */
    fun isSealed(stored: ByteArray): Boolean = stored.startsWith(FILE_MAGIC)

    /** True when [file] holds content this class encrypted. Reads only its first bytes. */
    fun isSealedFile(file: File): Boolean = try {
        file.inputStream().use { input ->
            val head = ByteArray(FILE_MAGIC.size)
            var read = 0
            while (read < head.size) {
                val n = input.read(head, read, head.size - read)
                if (n < 0) break
                read += n
            }
            read == head.size && head.startsWith(FILE_MAGIC)
        }
    } catch (_: IOException) {
        false
    }

    /**
     * The encrypted form of [plaintext] for a file, or null when it cannot be encrypted right
     * now. Whether it may then be stored as it is depends on [storesUnencrypted].
     */
    fun sealBytes(purpose: String, plaintext: ByteArray): ByteArray? {
        val k = currentKey() ?: return null
        return try {
            FILE_MAGIC + encrypt(k, purpose, plaintext)
        } catch (_: Exception) {
            null
        }
    }

    /** The content of a file, or null when it is encrypted and cannot be opened. */
    fun openBytes(purpose: String, stored: ByteArray): ByteArray? {
        if (!isSealed(stored)) return stored // written before encryption existed
        val k = currentKey() ?: return null
        return try {
            decrypt(k, purpose, stored, FILE_MAGIC.size)
        } catch (_: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------ AES-GCM

    private fun encrypt(k: SecretKeySpec, purpose: String, plaintext: ByteArray): ByteArray {
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, k, GCMParameterSpec(TAG_BYTES * 8, nonce))
        cipher.updateAAD(purpose.toByteArray(Charsets.UTF_8))
        return nonce + cipher.doFinal(plaintext)
    }

    private fun decrypt(k: SecretKeySpec, purpose: String, sealed: ByteArray, offset: Int): ByteArray {
        require(sealed.size - offset >= NONCE_BYTES + TAG_BYTES) { "too short to be an encrypted value" }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(TAG_BYTES * 8, sealed, offset, NONCE_BYTES))
        cipher.updateAAD(purpose.toByteArray(Charsets.UTF_8))
        return cipher.doFinal(sealed, offset + NONCE_BYTES, sealed.size - offset - NONCE_BYTES)
    }

    // ------------------------------------------------------------------ starting over

    /**
     * Gives up the key and makes a new one. Everything encrypted with the old key can never be
     * opened again, so this is only for the user to decide, once those values are given up.
     *
     * It gives up only a key that is beyond recovery ([unreadableIsFinal]). A key that is in hand
     * still opens what was stored with it, and one that is only out of reach may come back, so
     * both are left alone and the state is returned as it is.
     */
    fun reset(): StorageState {
        synchronized(lock) {
            if (key == null && loaded && unreadableIsFinalLocked()) {
                protection = null
                opened.evictAll()
                keyFile.delete()
                outOfReachSince.delete()
                runCatching { wrapper.delete() }
                loaded = false
                lostForGood = false
                outOfReachBeforeThisStart = false
                retryAt = 0L
                _state.value = null
            }
        }
        return state()
    }

    companion object {
        /** What a value is for. Part of what is authenticated, so values cannot be moved between uses. */
        object Purpose {
            const val CREDENTIAL = "server.credential"
            const val CONFIG = "server.config"
            const val LINK = "server.link"
            const val SERVER_SUBSCRIPTION = "server.subscription"
            const val SUBSCRIPTION_URL = "subscription.url"
            const val ACTIVE_SUBSCRIPTION = "settings.subscription"
            const val TUNNEL_CONFIG = "tunnel.config"
            const val SUBSCRIPTION_CACHE = "subscription.cache"
        }

        internal const val SEALED_PREFIX = "nvpn:sealed:v1:"
        internal const val CLEAR_PREFIX = "nvpn:clear:v1:"
        internal const val KEY_FILE_NAME = "saved-data.key"

        private val FILE_MAGIC = "NVPN-SEALED-1\n".toByteArray(Charsets.US_ASCII)
        private val KEY_FILE_MAGIC = "NVPN-KEY-1\n".toByteArray(Charsets.US_ASCII)
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_BYTES = 32
        private const val NONCE_BYTES = 12
        private const val TAG_BYTES = 16
        private const val BASE64_FLAGS = Base64.NO_WRAP or Base64.NO_PADDING or Base64.URL_SAFE
        private const val UNWRAP_ATTEMPTS = 3
        private const val RETRY_PAUSE_MILLIS = 150L
        private const val RETRY_AFTER_MILLIS = 60_000L

        /** How soon after an answer the keystore is asked again because something is to be stored. */
        internal const val ASK_AGAIN_GAP_MILLIS = 2_000L

        /** The name of the key file, followed by this: where the first failure to reach the key is noted. */
        internal const val OUT_OF_REACH_SUFFIX = ".out-of-reach"

        /**
         * How long after the phone starts its keystore is given to come up, before a key that a
         * restart did not bring back is taken to be one that will not come back.
         */
        internal const val KEYSTORE_SETTLE_MILLIS = 5 * 60_000L
        private const val OPENED_CACHE_CHARS = 16 * 1024 * 1024
        private const val CACHE_KEY_HEAD = 16
        private const val CACHE_KEY_TAIL = 22

        @Volatile
        private var instance: StorageCipher? = null

        /** The one cipher of this process. */
        fun get(context: Context): StorageCipher = instance ?: synchronized(this) {
            val appContext = context.applicationContext
            instance ?: StorageCipher(
                keyFile = File(appContext.noBackupFilesDir, KEY_FILE_NAME),
                wrapper = AndroidKeystoreWrapper(),
                bootCount = { startsOfThePhone(appContext) }
            ).also { instance = it }
        }

        /** Android counts how often the phone has been started. Null when it does not say. */
        private fun startsOfThePhone(context: Context): Int? = try {
            Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT)
        } catch (_: Exception) {
            null
        }

        /** Tests only: use [cipher] everywhere, or go back to the real one with null. */
        internal fun replaceForTest(cipher: StorageCipher?) {
            instance = cipher
        }

        /** Waiting between attempts is for background work; the screen is never held up for it. */
        private fun pauseOffTheMainThread(millis: Long) {
            if (Looper.myLooper() != Looper.getMainLooper()) Thread.sleep(millis)
        }

        private fun ByteArray.startsWith(prefix: ByteArray): Boolean {
            if (size < prefix.size) return false
            for (i in prefix.indices) if (this[i] != prefix[i]) return false
            return true
        }
    }
}
