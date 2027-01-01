package com.nothing.vpn

import com.nothing.vpn.ui.ConnectionTelemetryState
import com.nothing.vpn.ui.withStartupWait
import com.nothing.vpn.vpn.StartupWait
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the home screen shows while a start by Android, or at boot, is under way. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class HomeStateTest {

    private val off = ConnectionTelemetryState()

    @Test
    fun `a start by Android shows as connecting for exactly as long as the service says it is under way`() {
        assertSame("nothing under way, nothing changed", off, off.withStartupWait(null))

        for (wait in StartupWait.values()) {
            val shown = off.withStartupWait(wait)
            assertTrue("$wait shows as connecting, so that the slider cancels it", shown.isConnecting)
            assertFalse(shown.isConnected)
            assertEquals(3, shown.connectingStage)
        }
    }

    @Test
    fun `it is neither lost when the app fails at something else, nor left behind when the start is cancelled`() {
        // While Android's start waits for a network, the user picks a server in the app and that
        // attempt fails: the app's own state says "not connecting".
        val afterOwnFailure = off.copy(isConnecting = false, connectingStage = 1)
        assertTrue(afterOwnFailure.withStartupWait(StartupWait.NETWORK).isConnecting)

        // The waiting start is cancelled from the notification: the service no longer reports it.
        assertFalse(afterOwnFailure.withStartupWait(null).isConnecting)
    }

    @Test
    fun `a connection, or one the app is making itself, is shown as it is`() {
        val connected = off.copy(isConnected = true)
        assertSame(connected, connected.withStartupWait(StartupWait.SERVER))

        val ownConnect = off.copy(isConnecting = true, connectingStage = 2)
        assertSame(ownConnect, ownConnect.withStartupWait(StartupWait.KEYSTORE))
    }
}
