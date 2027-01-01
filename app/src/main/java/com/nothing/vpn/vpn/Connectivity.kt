package com.nothing.vpn.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.util.concurrent.ConcurrentHashMap

/** True when the device has any non-VPN network with internet capability. */
fun hasInternet(context: Context): Boolean {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
    return try {
        cm.allNetworks.any { n ->
            val c = cm.getNetworkCapabilities(n) ?: return@any false
            c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
    } catch (_: Exception) {
        true
    }
}

/**
 * True when a network the phone is on wants a sign-in before it lets anything through, as the
 * Wi-Fi of a hotel or a café does. Android finds that out itself and says so; this only asks it.
 */
fun needsSignIn(context: Context): Boolean {
    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
    return try {
        cm.allNetworks.any { n ->
            val c = cm.getNetworkCapabilities(n) ?: return@any false
            c.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) &&
                !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
    } catch (_: Exception) {
        false
    }
}

/**
 * Says when the phone gets a network it did not have, or when Android finds that one it had now
 * reaches the internet (after a sign-in page, for example). Used while the VPN waits to connect.
 *
 * It reports arrivals only. Signal strength and the like change all the time and say nothing
 * about whether a connection attempt is worth making.
 */
internal class NetworkArrival(
    private val connectivity: ConnectivityManager?,
    private val onArrival: () -> Unit
) {
    /** The networks seen so far, and whether Android had found each to reach the internet. */
    private val validated = ConcurrentHashMap<Network, Boolean>()

    @Volatile
    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            validated.putIfAbsent(network, false)
            onArrival()
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            val now = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val before = validated.put(network, now)
            if (now && before != true) onArrival()
        }

        override fun onLost(network: Network) {
            validated.remove(network)
        }
    }

    fun start() {
        if (registered || connectivity == null) return
        try {
            connectivity.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build(),
                callback
            )
            registered = true
        } catch (_: Exception) {
            // Without it the wait still ends: the caller looks again at intervals.
        }
    }

    fun stop() {
        if (!registered || connectivity == null) return
        registered = false
        try {
            connectivity.unregisterNetworkCallback(callback)
        } catch (_: Exception) {
        }
        validated.clear()
    }
}

const val MSG_NO_INTERNET = "No internet connection"
const val MSG_NO_SERVERS_REACHABLE = "No servers reachable"
