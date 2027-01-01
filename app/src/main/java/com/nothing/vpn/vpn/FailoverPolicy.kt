package com.nothing.vpn.vpn

import com.nothing.vpn.data.ServerEntity

/**
 * What the app may choose on the user's behalf.
 *
 * Whenever the app picks a server by itself (automatic failover, "fastest server") it must not
 * trade away encryption: moving someone from an encrypted tunnel to an unencrypted one is their
 * decision to make, never a side effect of a server going down.
 */
internal object FailoverPolicy {

    private fun encryptionOf(server: ServerEntity, resolve: (ServerEntity) -> String): TunnelEncryption =
        ServerCryptoProfiles.of(server, resolve(server)).encryption

    private fun encrypted(servers: List<ServerEntity>, resolve: (ServerEntity) -> String): List<ServerEntity> =
        servers.filter { encryptionOf(it, resolve) == TunnelEncryption.ENCRYPTED }

    /**
     * The servers automatic failover may switch to after [failed] stopped working.
     *
     * Encrypted servers, whenever there are any. Unencrypted ones only when there is no encrypted
     * candidate at all and the server that failed was itself unencrypted, so nothing is lost. A
     * server whose encryption cannot be determined is treated as unencrypted.
     */
    fun eligible(
        failed: ServerEntity?,
        candidates: List<ServerEntity>,
        resolve: (ServerEntity) -> String = { it.rawConfigJson }
    ): List<ServerEntity> {
        val safe = encrypted(candidates, resolve)
        if (safe.isNotEmpty()) return safe
        val nothingToLose = failed != null && encryptionOf(failed, resolve) == TunnelEncryption.NOT_ENCRYPTED
        return if (nothingToLose) candidates else emptyList()
    }

    /**
     * The fastest of [tested] that answered. [latency] is in milliseconds, zero or less when a
     * server did not answer.
     *
     * While the list holds any encrypted server, only an encrypted one can win, even if none of
     * them answered: an unencrypted server is chosen for someone only when it is all they have.
     */
    fun fastest(
        tested: List<ServerEntity>,
        latency: (ServerEntity) -> Int = { it.pingMs },
        resolve: (ServerEntity) -> String = { it.rawConfigJson }
    ): ServerEntity? {
        val safe = encrypted(tested, resolve)
        return safe.ifEmpty { tested }.filter { latency(it) > 0 }.minByOrNull(latency)
    }

    /** True when [fastest] found nothing although an unencrypted server did answer. */
    fun onlyUnencryptedAnswered(
        tested: List<ServerEntity>,
        latency: (ServerEntity) -> Int = { it.pingMs },
        resolve: (ServerEntity) -> String = { it.rawConfigJson }
    ): Boolean = fastest(tested, latency, resolve) == null && tested.any { latency(it) > 0 }
}
