package com.nothing.vpn.data

import android.content.Context
import android.os.Build
import android.os.Looper
import android.os.SystemClock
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

    /** This phone's keystore could not make a key, so secrets are stored as they always were. */
    KEYSTORE_UNAVAILABLE,

    /**
     * Secrets were encrypted earlier, and the key they were encrypted with cannot be read now.
     * They stay where they are; new secrets are stored unencrypted until this is resolved.
     */
    KEY_UNREADABLE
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
        val key = existingKey() ?: throw KeyLostException("the keystore no longer holds the key")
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
 * It never throws and never deletes. When the keystore cannot be used, values are stored the way
 * they were before this class existed and [state] says so. When a stored value cannot be opened,
 * [open] returns null and the value stays where it is, in case the keystore recovers.
 */
class StorageCipher internal constructor(
    private val keyFile: File,
    private val wrapper: KeyWrapper,
    private val random: SecureRandom = SecureRandom(),
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val pause: (Long) -> Unit = ::pauseOffTheMainThread
) {
    private val lock = Any()

    @Volatile private var key: SecretKeySpec? = null
    private var loaded = false
    private var lostForGood = false
    private var retryAt = 0L
    private var protection: KeyProtection? = null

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
        val wrapped = try {
            readKeyFile()
        } catch (_: IOException) {
            // The file is there and cannot be read right now. Nothing says the key is gone, so it
            // is asked for again later, and no new key is made over it.
            retryAt = clock() + RETRY_AFTER_MILLIS
            _state.value = StorageState.KEY_UNREADABLE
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
                break
            } catch (_: Exception) {
                // The keystore can fail for a moment, for example just after the phone starts.
                if (attempt < UNWRAP_ATTEMPTS) pause(RETRY_PAUSE_MILLIS * attempt)
            }
        }
        retryAt = clock() + RETRY_AFTER_MILLIS
        _state.value = StorageState.KEY_UNREADABLE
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
     * The form of [plaintext] to store. Encrypted when the key is available; otherwise the text
     * itself, marked only if it could be mistaken for an encrypted value.
     */
    fun seal(purpose: String, plaintext: String): String {
        if (plaintext.isEmpty()) return ""
        val k = currentKey() ?: return clearForm(plaintext)
        return try {
            SEALED_PREFIX + Base64.encodeToString(encrypt(k, purpose, plaintext.toByteArray(Charsets.UTF_8)), BASE64_FLAGS)
        } catch (_: Exception) {
            clearForm(plaintext)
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
        return seal(purpose, plaintext)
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

    /** The encrypted form of [plaintext] for a file, or null when it cannot be encrypted right now. */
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
     * Forgets the key and makes a new one. Everything encrypted with the old key can never be
     * opened again, so this is only for the user to decide, once those values are given up.
     */
    fun reset(): StorageState {
        synchronized(lock) {
            key = null
            protection = null
            opened.evictAll()
            keyFile.delete()
            runCatching { wrapper.delete() }
            loaded = false
            lostForGood = false
            retryAt = 0L
            _state.value = null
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
        private const val OPENED_CACHE_CHARS = 16 * 1024 * 1024
        private const val CACHE_KEY_HEAD = 16
        private const val CACHE_KEY_TAIL = 22

        @Volatile
        private var instance: StorageCipher? = null

        /** The one cipher of this process. */
        fun get(context: Context): StorageCipher = instance ?: synchronized(this) {
            instance ?: StorageCipher(
                keyFile = File(context.applicationContext.noBackupFilesDir, KEY_FILE_NAME),
                wrapper = AndroidKeystoreWrapper()
            ).also { instance = it }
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
