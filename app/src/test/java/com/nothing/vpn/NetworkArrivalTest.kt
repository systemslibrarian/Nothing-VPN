package com.nothing.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import com.nothing.vpn.vpn.NetworkArrival
import com.nothing.vpn.vpn.needsSignIn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities

/**
 * While the VPN waits to connect, it is woken when the phone gets a network. It must hear every
 * arrival, and must not be woken by the changes that say nothing about whether a connection
 * attempt is worth making, or it would check over and over.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NetworkArrivalTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    private fun capabilities(validated: Boolean): NetworkCapabilities = ShadowNetworkCapabilities.newInstance().also {
        shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        if (validated) shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    @Test
    fun `a new network is an arrival, and so is one that Android finds to reach the internet`() {
        var arrivals = 0
        val listener = NetworkArrival(connectivity) { arrivals++ }
        listener.start()
        val callback = shadowOf(connectivity).networkCallbacks.single()
        val wifi = ShadowNetwork.newInstance(101)

        callback.onAvailable(wifi)
        assertEquals("the phone has a network", 1, arrivals)

        // Connected, but behind a sign-in page: not an arrival, however often it is reported.
        callback.onCapabilitiesChanged(wifi, capabilities(validated = false))
        callback.onCapabilitiesChanged(wifi, capabilities(validated = false))
        assertEquals(1, arrivals)

        // Signed in: now a connection attempt is worth making.
        callback.onCapabilitiesChanged(wifi, capabilities(validated = true))
        assertEquals(2, arrivals)

        // Signal strength and the like keep being reported. They are not arrivals.
        repeat(20) { callback.onCapabilitiesChanged(wifi, capabilities(validated = true)) }
        assertEquals(2, arrivals)

        // The network goes and comes back: that is an arrival again.
        callback.onLost(wifi)
        callback.onAvailable(wifi)
        callback.onCapabilitiesChanged(wifi, capabilities(validated = true))
        assertEquals(4, arrivals)

        // A second network beside the first.
        callback.onAvailable(ShadowNetwork.newInstance(102))
        assertEquals(5, arrivals)
    }

    @Test
    fun `it listens only between start and stop, and copes without a connectivity service`() {
        val listener = NetworkArrival(connectivity) { }
        assertTrue(shadowOf(connectivity).networkCallbacks.isEmpty())
        listener.start()
        listener.start()
        assertEquals(1, shadowOf(connectivity).networkCallbacks.size)
        listener.stop()
        listener.stop()
        assertTrue(shadowOf(connectivity).networkCallbacks.isEmpty())

        // Nothing to listen to: starting and stopping do nothing, and the caller's own timer does the work.
        NetworkArrival(null) { }.apply { start(); stop() }
    }

    @Suppress("DEPRECATION")
    private fun wifiInfo() = connectivity.getNetworkInfo(ConnectivityManager.TYPE_WIFI)

    @Test
    fun `a network that wants a sign-in is told apart from one that is simply there`() {
        val wifi = ShadowNetwork.newInstance(201)
        shadowOf(connectivity).addNetwork(wifi, wifiInfo())

        shadowOf(connectivity).setNetworkCapabilities(wifi, capabilities(validated = false))
        assertFalse("not yet found to reach the internet is not the same as wanting a sign-in", needsSignIn(context))

        val portal = capabilities(validated = false)
        shadowOf(portal).addCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
        shadowOf(connectivity).setNetworkCapabilities(wifi, portal)
        assertTrue(needsSignIn(context))

        // Signed in: Android takes the mark away.
        shadowOf(connectivity).setNetworkCapabilities(wifi, capabilities(validated = true))
        assertFalse(needsSignIn(context))

        // The VPN's own network never counts, whatever it is marked with.
        val vpn = ShadowNetwork.newInstance(202)
        val vpnPortal = capabilities(validated = false)
        shadowOf(vpnPortal).addCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
        shadowOf(vpnPortal).addTransportType(NetworkCapabilities.TRANSPORT_VPN)
        shadowOf(connectivity).addNetwork(vpn, wifiInfo())
        shadowOf(connectivity).setNetworkCapabilities(vpn, vpnPortal)
        assertFalse(needsSignIn(context))
    }
}
