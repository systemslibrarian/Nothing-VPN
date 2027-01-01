package com.nothing.vpn

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import com.nothing.vpn.vpn.NetworkArrival
import org.junit.Assert.assertEquals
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
}
