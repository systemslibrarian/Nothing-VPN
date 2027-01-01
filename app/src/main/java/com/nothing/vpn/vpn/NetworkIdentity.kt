package com.nothing.vpn.vpn

import android.content.Context
import android.net.ConnectivityManager
import java.net.Inet6Address

/** Tells one network connection from the next, so a test result is not reused on another network. */
internal object NetworkIdentity {

    /**
     * A value that changes whenever the phone moves to a different network connection.
     *
     * The app is kept out of its own tunnel, so this is the underlying network (Wi-Fi, mobile)
     * whether or not the VPN is connected.
     */
    fun current(context: Context): String {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return "unknown"
        return runCatching { manager.activeNetwork?.networkHandle?.toString() }.getOrNull() ?: "offline"
    }

    /**
     * Whether the phone's own network gives it a public IPv6 address, as Android reports it.
     * Null when Android does not say.
     */
    fun hasPublicIpv6(context: Context): Boolean? {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        return runCatching {
            val links = manager.getLinkProperties(manager.activeNetwork ?: return null) ?: return null
            links.linkAddresses.any { isPublicIpv6(it.address) }
        }.getOrNull()
    }

    internal fun isPublicIpv6(address: java.net.InetAddress): Boolean {
        if (address !is Inet6Address) return false
        if (address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress) return false
        if (address.isMulticastAddress || address.isAnyLocalAddress) return false
        // fc00::/7, addresses that only work inside a private network.
        return (address.address[0].toInt() and 0xfe) != 0xfc
    }
}
