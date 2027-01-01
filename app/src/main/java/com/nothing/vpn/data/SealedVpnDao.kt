package com.nothing.vpn.data

import android.content.Context
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import com.nothing.vpn.data.StorageCipher.Companion.Purpose
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** How the secrets of saved servers are protected right now. */
data class StorageReport(
    val state: StorageState,
    val protection: KeyProtection = KeyProtection.UNKNOWN,
    /** Saved servers that are encrypted and cannot be opened. The rest of the app does not see them. */
    val unreadableServers: Int = 0,
    val unreadableSubscriptions: Int = 0,
    /**
     * Only with [StorageState.KEY_UNREADABLE]: the key was already out of reach before the phone
     * was last restarted, so the restart did not bring it back. Only then can what it protects
     * be given up.
     */
    val restartDidNotHelp: Boolean = false
) {
    val unreadable: Int get() = unreadableServers + unreadableSubscriptions
}

/** What came of asking to remove what cannot be opened. */
sealed interface Removal {
    /** Nothing was deleted and the key was left alone: it may still come back, and everything with it. */
    data object Kept : Removal

    /**
     * [items] servers and subscriptions were deleted. [state] is how saved servers are protected
     * from here on.
     */
    data class Done(val items: Int, val state: StorageState) : Removal
}

/** What the app can ask about the protection of saved servers, and the two things the Privacy Center can do. */
interface SavedDataProtection {
    /** The current state. Emits again whenever it changes. */
    val report: Flow<StorageReport>

    /**
     * What stands in the way of saving something new, or null when nothing does. Asks Android's
     * keystore afresh when the key is not in hand.
     *
     * A server's password or key is never written unencrypted while a key exists, so nothing new
     * is saved while that key is out of reach ([StorageState.KEY_UNREADABLE]) or gone
     * ([StorageState.KEY_LOST]). Those are the two answers other than null. Once it answers null
     * it goes on doing so for as long as the app runs.
     */
    suspend fun whatStopsSaving(): StorageState?

    /** Asks Android's keystore for the key again now, instead of at the next minute. Changes nothing else. */
    suspend fun retryKey(): StorageState

    /**
     * Deletes the servers and subscriptions that can no longer be opened, and makes a new key if
     * the old one is gone. Only for the user to decide: what is deleted cannot be brought back.
     *
     * It deletes only what is beyond recovery. While the key is merely out of reach and a restart
     * of the phone has not been tried, it deletes nothing and answers [Removal.Kept].
     */
    suspend fun removeUnreadable(): Removal
}

/**
 * Saved servers and subscriptions as the app sees them (in the clear), stored with their secrets
 * encrypted by [StorageCipher]. Encrypted on disk: a server's password or key, its full
 * configuration, its share link and the subscription link it came from, and each subscription's
 * link. Not encrypted: addresses, ports, names and statistics, which the lists are sorted and
 * searched by.
 *
 * A row whose secrets cannot be opened is left out of every answer and counted in [report]. It is
 * never changed or deleted here except by [removeUnreadable], so that a keystore that fails for a
 * while costs nothing once it works again. That holds for the calls that delete everything or
 * replace a list too: they delete what the app can see.
 *
 * Nothing that carries a secret is written while a key exists and cannot be used: those calls
 * then store nothing and answer false ([whatStopsSaving] says so beforehand).
 */
internal class SealedVpnDao(
    context: Context,
    private val db: RoomDatabase,
    private val stored: StoredVpnDao,
    private val cipher: StorageCipher
) : VpnDao, SavedDataProtection {

    private val appContext = context.applicationContext
    private val unreadableServers = MutableStateFlow(0)
    private val unreadableSubscriptions = MutableStateFlow(0)

    /** Counts the times the keystore was asked on the user's say-so, so that the report is made again. */
    private val asked = MutableStateFlow(0)

    private val tidyLock = Mutex()
    @Volatile private var tidied = false

    /**
     * The state of the key. While the key is out of reach it is asked for again every minute, for
     * as long as someone is watching, so that a list on screen fills in by itself once the
     * keystore works again.
     */
    private val keyState: Flow<StorageState?> = flow {
        coroutineScope {
            launch {
                while (true) {
                    delay(KEY_RECHECK_MILLIS)
                    if (cipher.stateFlow.value == StorageState.KEY_UNREADABLE) {
                        // A change reaches stateFlow, and through it everyone who is watching.
                        cipher.state()
                        // Still out of reach: the report is made again all the same, because
                        // what can be done about it changes with time.
                        asked.value++
                    }
                }
            }
            emitAll(cipher.stateFlow)
        }
    }

    override val report: Flow<StorageReport> =
        combine(keyState.onEach { if (it != null) recount() }, unreadableServers, unreadableSubscriptions, asked) { _, servers, subscriptions, _ ->
            val state = cipher.state()
            StorageReport(
                state = state,
                protection = if (state == StorageState.ENCRYPTED) cipher.keyProtection() else KeyProtection.UNKNOWN,
                unreadableServers = servers,
                unreadableSubscriptions = subscriptions,
                restartDidNotHelp = state == StorageState.KEY_UNREADABLE && cipher.unreadableIsFinal()
            )
        }.distinctUntilChanged().flowOn(Dispatchers.IO)

    override suspend fun whatStopsSaving(): StorageState? = withContext(Dispatchers.IO) {
        if (cipher.canStore(askAgain = true)) return@withContext null
        // Read after the question: a key that arrived in between stands in nobody's way.
        cipher.state().takeIf { it == StorageState.KEY_UNREADABLE || it == StorageState.KEY_LOST }
    }

    override suspend fun retryKey(): StorageState = withContext(Dispatchers.IO) {
        val state = cipher.retryNow()
        recount()
        asked.value++
        state
    }

    /** Counts what cannot be opened, so the report is right whether or not a list is on screen. */
    private suspend fun recount() {
        try {
            openServers(stored.getAllServersOnce())
            openSubscriptions(stored.getSubscriptionsOnce())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The counts stay as the lists last left them.
        }
    }

    /** Encryption and the keystore stay off the caller's thread, which is often the main one. */
    private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        tidyOnce()
        block()
    }

    /**
     * For what carries a secret. The keystore is asked afresh first when the key is not in hand,
     * so that nothing is turned away, or stored unencrypted on a phone that has no key, on an
     * answer from a minute ago.
     *
     * @return false when nothing was stored, because a key exists and cannot be used
     */
    private suspend fun store(block: suspend () -> Boolean): Boolean = io {
        cipher.canStore(askAgain = true) && block()
    }

    // ------------------------------------------------------------------ sealing and opening

    /** The row as it is stored, or null when its secrets must not be stored now. */
    private fun seal(server: ServerEntity): ServerEntity? = server.copy(
        uuidOrPassword = cipher.seal(Purpose.CREDENTIAL, server.uuidOrPassword) ?: return null,
        rawConfigJson = cipher.seal(Purpose.CONFIG, server.rawConfigJson) ?: return null,
        shareUri = cipher.seal(Purpose.LINK, server.shareUri) ?: return null,
        subscriptionUrl = cipher.seal(Purpose.SERVER_SUBSCRIPTION, server.subscriptionUrl) ?: return null
    )

    private fun open(row: ServerEntity): ServerEntity? {
        val credential = cipher.open(Purpose.CREDENTIAL, row.uuidOrPassword) ?: return null
        val config = cipher.open(Purpose.CONFIG, row.rawConfigJson) ?: return null
        val link = cipher.open(Purpose.LINK, row.shareUri) ?: return null
        val subscription = cipher.open(Purpose.SERVER_SUBSCRIPTION, row.subscriptionUrl) ?: return null
        return row.copy(uuidOrPassword = credential, rawConfigJson = config, shareUri = link, subscriptionUrl = subscription)
    }

    private fun seal(subscription: SubscriptionEntity): SubscriptionEntity? =
        subscription.copy(url = cipher.seal(Purpose.SUBSCRIPTION_URL, subscription.url) ?: return null)

    private fun open(row: SubscriptionEntity): SubscriptionEntity? {
        val url = cipher.open(Purpose.SUBSCRIPTION_URL, row.url) ?: return null
        return row.copy(url = url)
    }

    private fun openServers(rows: List<ServerEntity>): List<ServerEntity> {
        val readable = ArrayList<ServerEntity>(rows.size)
        for (row in rows) open(row)?.let(readable::add)
        unreadableServers.value = rows.size - readable.size
        return readable
    }

    private fun openSubscriptions(rows: List<SubscriptionEntity>): List<SubscriptionEntity> {
        val readable = ArrayList<SubscriptionEntity>(rows.size)
        for (row in rows) open(row)?.let(readable::add)
        unreadableSubscriptions.value = rows.size - readable.size
        return readable
    }

    // ------------------------------------------------------------------ bringing old data up to date

    /**
     * Once per run, and only while encryption works: encrypts what an earlier version stored in
     * the clear, in the tables, in the settings file and in the download cache.
     */
    private suspend fun tidyOnce() {
        if (tidied || cipher.state() != StorageState.ENCRYPTED) return
        tidyLock.withLock {
            if (tidied) return
            try {
                sealLeftovers()
            } catch (e: CancellationException) {
                throw e // not finished: whoever asks next starts it again
            } catch (_: Exception) {
                // A failure leaves things as they were; the next start tries again.
            }
            tidied = true
        }
    }

    private suspend fun sealLeftovers() {
        var changed = 0
        val links = LinkedHashSet<String>()
        var complete = true
        db.withTransaction {
            for (row in stored.getAllServersOnce()) {
                val sealed = row.copy(
                    uuidOrPassword = cipher.sealStored(Purpose.CREDENTIAL, row.uuidOrPassword),
                    rawConfigJson = cipher.sealStored(Purpose.CONFIG, row.rawConfigJson),
                    shareUri = cipher.sealStored(Purpose.LINK, row.shareUri),
                    subscriptionUrl = cipher.sealStored(Purpose.SERVER_SUBSCRIPTION, row.subscriptionUrl)
                )
                if (sealed != row) {
                    stored.updateServer(sealed)
                    changed++
                }
                val link = cipher.open(Purpose.SERVER_SUBSCRIPTION, sealed.subscriptionUrl)
                if (link == null) complete = false else links += link
            }
            for (row in stored.getSubscriptionsOnce()) {
                val sealed = row.copy(url = cipher.sealStored(Purpose.SUBSCRIPTION_URL, row.url))
                if (sealed != row) {
                    stored.updateSubscription(sealed)
                    changed++
                }
                val link = cipher.open(Purpose.SUBSCRIPTION_URL, sealed.url)
                if (link == null) complete = false else links += link
            }
        }
        if (changed > 0) scrub()

        val settings = VpnPreferencesStore(appContext)
        settings.sealLeftovers()
        // Only with the full list of links in hand: a copy that belongs to a subscription that
        // cannot be read right now must not be mistaken for one nobody needs.
        if (complete) SubscriptionCache.sweep(appContext, links + settings.activeSubscriptionLink())
    }

    /**
     * After rows were rewritten, makes sure the old text is not left behind in the database's
     * free pages or its write-ahead log. Best effort: a failure here changes nothing for the user.
     */
    private fun scrub() {
        runCatching {
            val sqlite = db.openHelper.writableDatabase
            sqlite.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
            sqlite.execSQL("VACUUM")
            sqlite.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
        }
    }

    override suspend fun removeUnreadable(): Removal = withContext(Dispatchers.IO) {
        // "Cannot be opened" has two causes, and only one of them is final. With the key in hand,
        // what still does not open was encrypted with another key and is beyond recovery. With
        // the key gone, so is everything that was encrypted with it. But a key that is only out
        // of reach may be back in a minute or after a restart, and deleting then, or making a new
        // key, would destroy what is merely waiting. So the keystore is asked afresh first, and
        // what it said a minute ago does not decide what is deleted now.
        if (!cipher.unreadableIsFinal(askAgain = true)) {
            asked.value++
            return@withContext Removal.Kept
        }

        var removed = 0
        db.withTransaction {
            val servers = stored.getAllServersOnce().filter { open(it) == null }.map { it.id }
            servers.chunked(IDS_PER_STATEMENT).forEach { stored.deleteServersByIds(it) }
            val subscriptions = stored.getSubscriptionsOnce().filter { open(it) == null }.map { it.id }
            subscriptions.chunked(IDS_PER_STATEMENT).forEach { stored.deleteSubscriptionsByIds(it) }
            removed = servers.size + subscriptions.size
        }
        if (removed > 0) scrub()
        VpnPreferencesStore(appContext).dropUnreadable()
        SubscriptionCache.dropUnreadable(appContext)
        // With the old values gone there is nothing left that the old key could open, so a key
        // that cannot be had is given up for a new one. A key that is in hand is left alone.
        val state = cipher.reset()
        unreadableServers.value = 0
        unreadableSubscriptions.value = 0
        asked.value++
        tidied = false
        tidyOnce()
        Removal.Done(removed, state)
    }

    // ------------------------------------------------------------------ servers

    override fun observeAllServers(): Flow<List<ServerEntity>> =
        stored.observeAllServers()
            // Read again when the key becomes available, for example once the keystore recovers.
            .combine(keyState) { rows, _ -> rows }
            .onStart { tidyOnce() }
            .map(::openServers)
            .flowOn(Dispatchers.IO)

    override suspend fun getAllServersOnce(): List<ServerEntity> = io { openServers(stored.getAllServersOnce()) }

    override suspend fun insertServers(servers: List<ServerEntity>): Boolean = store {
        // All of them or none: a list is not stored by halves.
        val sealed = ArrayList<ServerEntity>(servers.size)
        for (server in servers) sealed += seal(server) ?: return@store false
        stored.insertServers(sealed)
        true
    }

    override suspend fun insertServer(server: ServerEntity): Long {
        var id = VpnDao.NOT_STORED
        store {
            val sealed = seal(server) ?: return@store false
            id = stored.insertServer(sealed)
            true
        }
        return id
    }

    override suspend fun replaceServers(servers: List<ServerEntity>, replaced: Replaced): Boolean = store {
        // Encrypted before anything is touched: what cannot be stored replaces nothing.
        val sealed = ArrayList<ServerEntity>(servers.size)
        for (server in servers) sealed += seal(server) ?: return@store false
        db.withTransaction {
            val old = when (replaced) {
                Replaced.None -> emptyList()
                Replaced.Fetched -> visibleServerIds(fetchedOnly = true)
                Replaced.All -> visibleServerIds(fetchedOnly = false)
                is Replaced.FetchedOf -> serverIdsOf(replaced.subscriptionUrl, fetchedOnly = true)
            }
            deleteServers(old)
            stored.clearSelection()
            stored.insertServers(sealed)
        }
        true
    }

    override suspend fun updateServer(server: ServerEntity): Boolean = store {
        val sealed = seal(server) ?: return@store false
        stored.updateServer(sealed)
        true
    }

    override suspend fun updateServerGeo(id: Long, name: String, code: String, ip: String, display: String) =
        io { stored.updateServerGeo(id, name, code, ip, display) }

    override suspend fun updateServerPing(id: Long, ping: Int, alive: Long) = io { stored.updateServerPing(id, ping, alive) }

    override suspend fun updateServerRank(id: Long, top: Boolean, rank: Int) = io { stored.updateServerRank(id, top, rank) }

    override suspend fun clearSelection() = io { stored.clearSelection() }

    override suspend fun markSelected(serverId: Long) = io { stored.markSelected(serverId) }

    override suspend fun deleteServerById(serverId: Long) = io { stored.deleteServerById(serverId) }

    override suspend fun deleteAllServers() = io {
        db.withTransaction { deleteServers(visibleServerIds(fetchedOnly = false)) }
    }

    override suspend fun deleteServersBySubscription(url: String) = io {
        db.withTransaction { deleteServers(serverIdsOf(url, fetchedOnly = false)) }
    }

    /**
     * The servers the app can see. One that cannot be opened is in no list, so nobody who clears
     * a list, and no refresh that replaces one, has asked for it to go. It may be waiting for a
     * key that comes back, and is removed only by [removeUnreadable].
     */
    private suspend fun visibleServerIds(fetchedOnly: Boolean): List<Long> =
        stored.getAllServersOnce()
            .filter { (!fetchedOnly || !it.isCustom) && open(it) != null }
            .map { it.id }

    /** The servers of the subscription with this link. Found by opening each one's link, so a hidden one is never among them. */
    private suspend fun serverIdsOf(url: String, fetchedOnly: Boolean): List<Long> =
        stored.getSubscriptionRefs()
            .filter { (!fetchedOnly || !it.isCustom) && cipher.open(Purpose.SERVER_SUBSCRIPTION, it.subscriptionUrl) == url }
            .map { it.id }

    private suspend fun deleteServers(ids: List<Long>) {
        ids.chunked(IDS_PER_STATEMENT).forEach { stored.deleteServersByIds(it) }
    }

    // ------------------------------------------------------------------ subscriptions

    override fun observeSubscriptions(): Flow<List<SubscriptionEntity>> =
        stored.observeSubscriptions()
            .combine(keyState) { rows, _ -> rows }
            .onStart { tidyOnce() }
            .map(::openSubscriptions)
            .flowOn(Dispatchers.IO)

    override suspend fun getSubscriptionsOnce(): List<SubscriptionEntity> = io { openSubscriptions(stored.getSubscriptionsOnce()) }

    override suspend fun getSubscriptionByUrl(url: String): SubscriptionEntity? = io {
        stored.getSubscriptionsOnce().firstNotNullOfOrNull { row -> open(row)?.takeIf { it.url == url } }
    }

    override suspend fun insertSubscription(subscription: SubscriptionEntity): Long {
        var id = VpnDao.NOT_STORED
        store {
            val sealed = seal(subscription) ?: return@store false
            id = stored.insertSubscription(sealed)
            true
        }
        return id
    }

    override suspend fun updateSubscription(subscription: SubscriptionEntity): Boolean = store {
        val sealed = seal(subscription) ?: return@store false
        stored.updateSubscription(sealed)
        true
    }

    override suspend fun deleteSubscriptionByUrl(url: String) = io {
        db.withTransaction {
            val ids = stored.getSubscriptionsOnce().filter { open(it)?.url == url }.map { it.id }
            ids.chunked(IDS_PER_STATEMENT).forEach { stored.deleteSubscriptionsByIds(it) }
        }
    }

    private companion object {
        /** SQLite limits the number of values in one statement; older versions to 999. */
        const val IDS_PER_STATEMENT = 500

        /** A little longer than the cipher waits before it asks the keystore again. */
        const val KEY_RECHECK_MILLIS = 61_000L
    }
}
