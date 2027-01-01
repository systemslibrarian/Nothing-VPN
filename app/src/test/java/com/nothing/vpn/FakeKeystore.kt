package com.nothing.vpn

import com.nothing.vpn.data.KeyLostException
import com.nothing.vpn.data.KeyProtection
import com.nothing.vpn.data.KeyWrapper
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Stands in for the Android Keystore, which does not exist on the machine that runs unit tests.
 * It wraps the storage key the same way (AES-256-GCM under a key that stays inside), and lets a
 * test take that key away, stop it from being made, or make it fail for a while.
 */
internal class FakeKeystore : KeyWrapper {
    /** The key that never leaves the keystore. Null until one is made, or after it was lost. */
    var key: ByteArray? = null

    /** The keystore cannot make or use keys at all, as on a phone where it is broken. */
    var broken = false

    /** How many of the next unwraps fail the way a busy keystore does. A test may watch it from another thread. */
    @Volatile
    var failuresLeft = 0

    var wraps = 0
    var unwraps = 0

    /** The last storage key that was handed over to be wrapped. Only a test gets to see this. */
    var lastStorageKey: ByteArray? = null

    override fun wrap(key: ByteArray): ByteArray {
        if (broken) throw KeyStoreException("AndroidKeyStore not found")
        wraps++
        lastStorageKey = key.copyOf()
        val wrappingKey = this.key ?: ByteArray(32).also { SecureRandom().nextBytes(it); this.key = it }
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(wrappingKey, "AES"), GCMParameterSpec(128, nonce))
        return nonce + cipher.doFinal(key)
    }

    override fun unwrap(wrapped: ByteArray): ByteArray {
        if (broken) throw KeyStoreException("AndroidKeyStore not found")
        if (failuresLeft > 0) {
            failuresLeft--
            throw ProviderException("Keystore operation failed")
        }
        unwraps++
        // As the real wrapper does: too short to hold a nonce, a key and a tag.
        if (wrapped.size <= 12 + 16) throw KeyLostException("the stored key is damaged")
        val wrappingKey = key ?: throw KeyLostException("the keystore no longer holds the key")
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(wrappingKey, "AES"), GCMParameterSpec(128, wrapped, 0, 12))
            return cipher.doFinal(wrapped, 12, wrapped.size - 12)
        } catch (e: AEADBadTagException) {
            throw KeyLostException("the stored key does not belong to the keystore's key", e)
        }
    }

    override fun protection(): KeyProtection = KeyProtection.SECURE_HARDWARE

    override fun delete() {
        key = null
    }
}
