package com.nothing.vpn.data

import android.content.Context
import com.nothing.vpn.data.StorageCipher.Companion.Purpose
import java.io.File
import java.security.MessageDigest

/**
 * The last copy of each subscription's server list, kept so that a refresh can fall back to it
 * when the download fails. A list holds every server's password, so the copy is encrypted like the
 * servers themselves and removed together with its subscription.
 */
object SubscriptionCache {
    private const val DIRECTORY = "nothing_cache"
    private const val FRESH_MILLIS = 60_000L

    private fun directory(context: Context): File = File(context.applicationContext.filesDir, DIRECTORY)

    /** The file for [url]. Its name is a hash, so the link itself is not in the file system. */
    internal fun fileFor(context: Context, url: String): File {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(url.trim().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(24)
        return File(directory(context), "sub_$hash.txt")
    }

    fun save(context: Context, url: String, content: String) {
        if (content.isBlank()) return
        try {
            val plain = content.toByteArray(Charsets.UTF_8)
            val cipher = StorageCipher.get(context)
            // The keystore is asked afresh when the key is not in hand. While a key exists and
            // cannot be used, no copy is kept: the list holds every server's password, and the
            // next refresh downloads it again. Only on a phone whose keystore cannot make a key
            // is the copy stored as earlier versions stored it.
            if (!cipher.canStore(askAgain = true)) return
            val bytes = cipher.sealBytes(Purpose.SUBSCRIPTION_CACHE, plain)
                ?: if (cipher.storesUnencrypted()) plain else return
            write(fileFor(context, url), bytes)
        } catch (_: Exception) {
        }
    }

    private fun write(target: File, bytes: ByteArray) {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "${target.name}.tmp")
        temp.writeBytes(bytes)
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
    }

    /** The saved list for [url], or null when there is none or it cannot be opened. */
    fun read(context: Context, url: String): String? = try {
        val file = fileFor(context, url)
        if (file.exists() && file.length() > 0L) {
            StorageCipher.get(context).openBytes(Purpose.SUBSCRIPTION_CACHE, file.readBytes())?.toString(Charsets.UTF_8)
        } else {
            null
        }
    } catch (_: Exception) {
        null
    }

    fun delete(context: Context, url: String) {
        runCatching { fileFor(context, url).delete() }
    }

    /**
     * Puts the copies in order: encrypts the lists an earlier version stored in the clear, and
     * removes what should not be there, which is lists of subscriptions that no longer exist and
     * half-written files. Does nothing unless encryption is working, so that nothing is touched on
     * a phone that is having trouble.
     *
     * @param keepUrls the links of the subscriptions that exist now
     * @return how many files were encrypted or removed
     */
    fun sweep(context: Context, keepUrls: Collection<String>, now: Long = System.currentTimeMillis()): Int {
        val cipher = StorageCipher.get(context)
        if (cipher.state() != StorageState.ENCRYPTED) return 0
        val files = directory(context).listFiles() ?: return 0
        val keep = keepUrls.filter { it.isNotBlank() }.map { fileFor(context, it).name }.toSet()
        var changed = 0
        for (file in files) {
            if (!file.isFile) continue
            if (file.name in keep) {
                if (!cipher.isSealedFile(file) && encryptInPlace(cipher, file)) changed++
                continue
            }
            // Written a moment ago: it may belong to a subscription that is being added right now.
            if (now - file.lastModified() < FRESH_MILLIS) continue
            if (file.delete()) changed++
        }
        return changed
    }

    private fun encryptInPlace(cipher: StorageCipher, file: File): Boolean = try {
        val sealed = cipher.sealBytes(Purpose.SUBSCRIPTION_CACHE, file.readBytes())
        if (sealed == null) {
            false
        } else {
            write(file, sealed)
            true
        }
    } catch (_: Exception) {
        false
    }

    /**
     * Removes the copies that can never be opened again: those encrypted with a key that no
     * longer exists. Removes nothing while the key is only out of reach and may come back.
     */
    fun dropUnreadable(context: Context): Int {
        val cipher = StorageCipher.get(context)
        if (!cipher.unreadableIsFinal()) return 0
        val files = directory(context).listFiles() ?: return 0
        var removed = 0
        for (file in files) {
            if (!file.isFile || !cipher.isSealedFile(file)) continue
            val readable = runCatching { cipher.openBytes(Purpose.SUBSCRIPTION_CACHE, file.readBytes()) }.getOrNull() != null
            if (!readable && file.delete()) removed++
        }
        return removed
    }
}
