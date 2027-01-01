package com.nothing.vpn

import com.nothing.vpn.data.ActiveTunnelSnapshot
import com.nothing.vpn.data.SavedTunnel
import com.nothing.vpn.vpn.LiveCheck
import com.nothing.vpn.vpn.SavedTunnelWait
import com.nothing.vpn.vpn.StartupWait
import com.nothing.vpn.vpn.WakeSignal
import com.nothing.vpn.vpn.Waiter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A VPN that Android starts by itself (Always-on VPN, a restart of the service, the start at
 * boot) has nobody watching. It must not give up after one failed check, because Android often
 * starts it before the phone has a network, and nobody would be there to start it again.
 */
class UnattendedStartTest {

    /** Stands in for waiting: notes how long each wait would have been, and can end one early. */
    private class ScriptedWaiter(private val wokenAt: (wait: Int) -> Boolean = { false }) : Waiter {
        val pauses = mutableListOf<Long>()
        override fun mark(): Long = 0L
        override fun await(mark: Long, millis: Long): Boolean {
            pauses += millis
            return wokenAt(pauses.size)
        }
    }

    private class Waits {
        val seen = mutableListOf<Pair<StartupWait, Int>>()
        val note: (StartupWait, Int, Long) -> Unit = { wait, failures, _ -> seen += wait to failures }
    }

    /**
     * A cancel at the worst moment: it has happened by the time the note for the next wait is
     * taken, so it is counted in that note, and nothing changes afterwards to end the wait early.
     */
    private class CancelledAsTheNoteIsTaken : Waiter {
        var cancelled = false
        val pauses = mutableListOf<Long>()
        override fun mark(): Long {
            cancelled = true
            return 1L
        }

        override fun await(mark: Long, millis: Long): Boolean {
            pauses += millis
            return false
        }
    }

    // ------------------------------------------------------------ checking the tunnel

    @Test
    fun `a tunnel that answers at once is live without any waiting`() {
        val waiter = ScriptedWaiter()
        var probes = 0
        val delay = LiveCheck(
            hasNetwork = { true },
            probe = { probes++; 87L },
            coreRunning = { true },
            replaced = { false },
            waiter = waiter
        ).untilLive()

        assertEquals(87L, delay)
        assertEquals(1, probes)
        assertTrue(waiter.pauses.isEmpty())
    }

    @Test
    fun `with no network it waits instead of checking, and checks as soon as one arrives`() {
        var network = false
        var probes = 0
        val probedWithoutNetwork = mutableListOf<Boolean>()
        // The third wait ends because a network arrived.
        val waiter = ScriptedWaiter { wait -> (wait == 3).also { if (it) network = true } }
        val waits = Waits()
        val delay = LiveCheck(
            hasNetwork = { network },
            probe = { probes++; probedWithoutNetwork += !network; 40L },
            coreRunning = { true },
            replaced = { false },
            waiter = waiter,
            onWait = waits.note
        ).untilLive()

        assertEquals(40L, delay)
        assertEquals("one check, made once there was a network", 1, probes)
        assertEquals(listOf(false), probedWithoutNetwork)
        assertEquals(3, waiter.pauses.size)
        assertTrue(waits.seen.all { it.first == StartupWait.NETWORK })
    }

    @Test
    fun `a server that does not answer is tried again at growing intervals, once a minute at most`() {
        val waiter = ScriptedWaiter()
        var probes = 0
        val waits = Waits()
        val delay = LiveCheck(
            hasNetwork = { true },
            probe = { probes++; if (probes <= 9) -1L else 55L },
            coreRunning = { true },
            replaced = { false },
            waiter = waiter,
            onWait = waits.note
        ).untilLive()

        assertEquals("it never gave up", 55L, delay)
        assertEquals(10, probes)
        assertEquals(
            listOf(2_000L, 4_000L, 8_000L, 15_000L, 30_000L, 60_000L, 60_000L, 60_000L, 60_000L),
            waiter.pauses
        )
        assertEquals((1..9).map { StartupWait.SERVER to it }, waits.seen)
    }

    @Test
    fun `a network arriving during a pause starts the intervals again`() {
        var probes = 0
        // The fourth pause (15 seconds) is cut short by a network arriving.
        val waiter = ScriptedWaiter { wait -> wait == 4 }
        LiveCheck(
            hasNetwork = { true },
            probe = { probes++; if (probes <= 6) -1L else 30L },
            coreRunning = { true },
            replaced = { false },
            waiter = waiter
        ).untilLive()

        assertEquals(listOf(2_000L, 4_000L, 8_000L, 15_000L, 2_000L, 4_000L), waiter.pauses)
    }

    @Test
    fun `it stops when the start is cancelled or replaced, also in the middle of a wait`() {
        var replaced = false
        var probes = 0
        val waiter = ScriptedWaiter { wait -> (wait == 2).also { if (it) replaced = true } }
        val delay = LiveCheck(
            hasNetwork = { true },
            probe = { probes++; -1L },
            coreRunning = { true },
            replaced = { replaced },
            waiter = waiter
        ).untilLive()

        assertEquals(0L, delay)
        assertEquals("no check after it was cancelled", 2, probes)

        // Cancelled while a check was running: it does not start another wait.
        var cancelDuringProbe = false
        val second = ScriptedWaiter()
        assertEquals(
            0L,
            LiveCheck(
                hasNetwork = { true },
                probe = { cancelDuringProbe = true; -1L },
                coreRunning = { true },
                replaced = { cancelDuringProbe },
                waiter = second
            ).untilLive()
        )
        assertTrue(second.pauses.isEmpty())
    }

    @Test
    fun `a cancel that lands just as a wait is about to begin is not slept through`() {
        val waiter = CancelledAsTheNoteIsTaken()
        val delay = LiveCheck(
            hasNetwork = { false },
            probe = { error("there is no network to check through") },
            coreRunning = { true },
            replaced = { waiter.cancelled },
            waiter = waiter
        ).untilLive()

        assertEquals(0L, delay)
        assertTrue("it waited ${waiter.pauses} ms although the start had been cancelled", waiter.pauses.isEmpty())
    }

    @Test
    fun `a network that wants a sign-in is named as the reason, not the server`() {
        var signIn = true
        var probes = 0
        val waits = Waits()
        val delay = LiveCheck(
            hasNetwork = { true },
            // After the second check the user signs in. The server is down all the same, then answers.
            probe = { probes++; if (probes == 2) signIn = false; if (probes <= 3) -1L else 61L },
            coreRunning = { true },
            replaced = { false },
            waiter = ScriptedWaiter(),
            onWait = waits.note,
            needsSignIn = { signIn }
        ).untilLive()

        assertEquals(61L, delay)
        assertEquals(
            listOf(StartupWait.SIGN_IN to 1, StartupWait.SERVER to 2, StartupWait.SERVER to 3),
            waits.seen
        )
    }

    @Test
    fun `it stops when the engine has stopped, which waiting does not repair`() {
        var running = true
        var probes = 0
        val delay = LiveCheck(
            hasNetwork = { true },
            probe = { probes++; running = false; -1L },
            coreRunning = { running },
            replaced = { false },
            waiter = ScriptedWaiter()
        ).untilLive()

        assertEquals(0L, delay)
        assertEquals(1, probes)
    }

    // ------------------------------------------------------------ being woken

    @Test
    fun `a network that arrives while a check is running is not missed`() {
        val signal = WakeSignal()
        val mark = signal.mark()
        // The check runs here, and the network arrives before it has failed.
        signal.wake()

        val started = System.nanoTime()
        assertTrue(signal.await(mark, 30_000L))
        assertTrue("it did not sit out the pause", System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5))
    }

    @Test
    fun `a wait ends when its time is up, and early when something changes`() {
        val signal = WakeSignal()
        assertFalse("nothing changed", signal.await(signal.mark(), 30L))

        val mark = signal.mark()
        val waiting = CountDownLatch(1)
        var woken = false
        val waiter = thread {
            waiting.countDown()
            woken = signal.await(mark, 30_000L)
        }
        waiting.await(5, TimeUnit.SECONDS)
        signal.wake()
        waiter.join(5_000L)

        assertFalse("the waiting thread was released", waiter.isAlive)
        assertTrue(woken)
    }

    @Test
    fun `a wait the phone slept through ends as soon as the clock is read again`() {
        var now = 1_000L
        val signal = WakeSignal { now.also { now += 120_000L } }

        val started = System.nanoTime()
        assertFalse(signal.await(signal.mark(), 60_000L))
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5))
    }

    // ------------------------------------------------------------ waiting for the keystore

    private val snapshot = ActiveTunnelSnapshot(
        country = "Netherlands",
        host = "nl.example.org",
        port = 8443,
        protocol = "Trojan",
        xrayJson = "{}",
        tunMode = true,
        enableIpv6 = false,
        dnsMode = "Auto (DoH)",
        routingMode = "Global",
        perAppProxyEnabled = false,
        bypassSelectedApps = false,
        selectedAppPackages = emptySet()
    )

    @Test
    fun `the saved connection is used as soon as the keystore hands over the key`() {
        val waiter = ScriptedWaiter()
        var reads = 0
        val askedAgain = mutableListOf<Boolean>()
        val result = SavedTunnelWait(
            read = { again ->
                askedAgain += again
                if (++reads <= 2) SavedTunnel.Locked("Netherlands") else SavedTunnel.Ready(snapshot)
            },
            replaced = { false },
            waiter = waiter
        ).untilReadable()

        assertEquals(SavedTunnel.Ready(snapshot), result)
        assertEquals(listOf(2_000L, 4_000L), waiter.pauses)
        assertTrue("each read asks the keystore again instead of trusting the last answer", askedAgain.all { it })
    }

    @Test
    fun `a keystore that stays silent is given about five minutes, then the user is told`() {
        val waiter = ScriptedWaiter()
        var reads = 0
        val result = SavedTunnelWait(
            read = { reads++; SavedTunnel.Locked("Netherlands") },
            replaced = { false },
            waiter = waiter
        ).untilReadable()

        assertSame(SavedTunnel.Unreadable, result)
        assertEquals("the keystore is asked ten times", 10, reads)
        assertEquals(
            "with these pauses in between, and none after the last answer",
            listOf(2_000L, 4_000L, 8_000L, 15_000L, 30_000L, 60_000L, 60_000L, 60_000L, 60_000L),
            waiter.pauses
        )
        assertEquals("a second short of five minutes in all", 299_000L, waiter.pauses.sum())
    }

    @Test
    fun `a saved connection that is gone for good, or was never there, is not waited for`() {
        for (hopeless in listOf(SavedTunnel.Unreadable, SavedTunnel.None)) {
            val waiter = ScriptedWaiter()
            val result = SavedTunnelWait(read = { hopeless }, replaced = { false }, waiter = waiter).untilReadable()
            assertSame(hopeless, result)
            assertTrue(waiter.pauses.isEmpty())
        }
    }

    @Test
    fun `a cancel that lands just as the wait for the keystore is about to begin is not slept through`() {
        val waiter = CancelledAsTheNoteIsTaken()
        var reads = 0
        val saved = SavedTunnelWait(
            read = { reads++; SavedTunnel.Locked("Netherlands") },
            replaced = { waiter.cancelled },
            waiter = waiter
        ).untilReadable()

        assertNull(saved)
        assertEquals("the keystore is not asked for a start that was cancelled", 0, reads)
        assertTrue("it waited ${waiter.pauses} ms although the start had been cancelled", waiter.pauses.isEmpty())
    }

    @Test
    fun `waiting for the keystore stops when the start is cancelled`() {
        var replaced = false
        var reads = 0
        val waiter = ScriptedWaiter { wait -> (wait == 1).also { if (it) replaced = true } }
        val result = SavedTunnelWait(
            read = { reads++; SavedTunnel.Locked("Netherlands") },
            replaced = { replaced },
            waiter = waiter
        ).untilReadable()

        assertNull(result)
        assertEquals(1, reads)
    }
}
