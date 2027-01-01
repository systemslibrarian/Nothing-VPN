package com.nothing.vpn.vpn

import com.nothing.vpn.data.SavedTunnel
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Why a start that nobody is watching has not connected yet. One of these is set for as long as
 * such a start is under way, from the moment it is accepted until it has connected or ended.
 *
 * @property notice the short form, for the notification
 * @property explanation the sentence shown in the app
 */
enum class StartupWait(val notice: String, val explanation: String) {
    /** The tunnel is being set up and checked for the first time. Nothing has gone wrong. */
    STARTING(
        notice = "Checking the connection",
        explanation = "The VPN started by itself and is checking that the server answers."
    ),

    /** The saved connection is encrypted and Android's keystore is not handing over the key yet. */
    KEYSTORE(
        notice = "Waiting for Android's keystore",
        explanation = "Waiting for Android's keystore to unlock the saved connection."
    ),

    /** The phone has no network to reach the server through. */
    NETWORK(
        notice = "Waiting for a network",
        explanation = "No network yet. The VPN connects by itself as soon as there is one."
    ),

    /** There is a network, but the check through the server got no answer. */
    SERVER(
        notice = "No answer from the server yet. Trying again.",
        explanation = "The server is not answering yet. The VPN keeps trying until it does."
    ),

    /**
     * The check got no answer, and Android says the network wants a sign-in first (a hotel or
     * café Wi-Fi). Then the server is not the one to blame.
     */
    SIGN_IN(
        notice = "This network needs a sign-in",
        explanation = "This network wants you to sign in before it goes online. The VPN connects by itself after that."
    )
}

/** What [LiveCheck] waits on. The service uses a [WakeSignal]; tests use a script. */
internal interface Waiter {
    /** A note of how things stand now, to hand to [await]. */
    fun mark(): Long

    /**
     * Waits until something changed since [mark] or [millis] have passed.
     *
     * @return true when something changed
     */
    fun await(mark: Long, millis: Long): Boolean
}

/**
 * Lets a waiting thread be told that something changed: a network arrived, or the start it is
 * working on was replaced or cancelled. A change between taking a [mark] and waiting on it is not
 * missed, which is the case that matters at boot, when the network arrives while a check is running.
 *
 * @param now a clock that keeps counting while the phone sleeps, so a wait that was slept through
 * ends soon after the phone wakes: at once if its time was up when the phone went to sleep, and
 * otherwise after at most one more pause, because the thread's own timer stands still in sleep
 */
internal class WakeSignal(private val now: () -> Long = { System.nanoTime() / 1_000_000L }) : Waiter {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var changes = 0L

    override fun mark(): Long = lock.withLock { changes }

    fun wake() {
        lock.withLock {
            changes++
            changed.signalAll()
        }
    }

    override fun await(mark: Long, millis: Long): Boolean = lock.withLock {
        val deadline = now() + millis
        while (changes == mark) {
            val left = deadline - now()
            if (left <= 0L) return@withLock false
            try {
                changed.await(left, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return@withLock true
            }
        }
        true
    }
}

/**
 * Waits for a saved connection that is encrypted with a key Android's keystore is not handing
 * over yet. Right after the phone starts the keystore can be busy, and without the saved
 * connection a VPN that Android started has nothing to connect with.
 *
 * It asks again at growing intervals, for about five minutes in all. A keystore that stays silent
 * that long is not coming back by itself, and the user is told to open the app.
 *
 * @param read reads the saved connection; with true, asks the keystore for the key again first
 * @param replaced true once this start was cancelled or another one took its place
 */
internal class SavedTunnelWait(
    private val read: (askAgain: Boolean) -> SavedTunnel,
    private val replaced: () -> Boolean,
    private val waiter: Waiter
) {
    /**
     * @return [SavedTunnel.Ready] once it opens; [SavedTunnel.Unreadable] or [SavedTunnel.None]
     * when waiting cannot help; null when the start was replaced
     */
    fun untilReadable(): SavedTunnel? {
        var asked = 0
        while (true) {
            // The note is taken before looking whether this start was replaced. The other way
            // round, a cancel that arrives between the two would be counted in the note already
            // and looked for no more, and the wait would run its full length before noticing.
            val mark = waiter.mark()
            if (replaced()) return null
            val saved = read(true)
            if (saved !is SavedTunnel.Locked) return saved
            asked++
            if (asked >= ATTEMPTS) return SavedTunnel.Unreadable
            waiter.await(mark, LiveCheck.pauseAfter(asked))
        }
    }

    companion object {
        /** With the pauses of [LiveCheck.pauseAfter] between them, ten attempts take about five minutes. */
        const val ATTEMPTS = 10
    }
}

/**
 * Checks a tunnel that was started with nobody watching, until it answers.
 *
 * A start from the app gets one check and an error message, because a person is there to read it
 * and choose another server. A start by Android (Always-on VPN, or the service being restarted) or
 * at boot has nobody to tell. Giving up there leaves the phone without its VPN until the app is
 * next opened, and Android often starts the VPN before the phone has a network at all.
 *
 * So this keeps going: it waits while there is no network, and while the server does not answer it
 * tries again at growing intervals. The tunnel stays up the whole time, so the apps that use the
 * VPN are held back while it waits, instead of going online without it.
 *
 * @param hasNetwork whether the phone has a network other than the VPN
 * @param probe one check through the tunnel; more than zero means it answered, in milliseconds
 * @param coreRunning false once the VPN engine has stopped, which no amount of waiting repairs
 * @param replaced true once this start was cancelled or another one took its place
 * @param onWait called each time it starts to wait, with the reason, how many checks have failed
 * in a row, and how long it will wait at most
 * @param needsSignIn whether Android says the network wants a sign-in before it goes online; asked
 * after a check got no answer, to say why
 */
internal class LiveCheck(
    private val hasNetwork: () -> Boolean,
    private val probe: () -> Long,
    private val coreRunning: () -> Boolean,
    private val replaced: () -> Boolean,
    private val waiter: Waiter,
    private val onWait: (wait: StartupWait, failures: Int, millis: Long) -> Unit = { _, _, _ -> },
    private val needsSignIn: () -> Boolean = { false }
) {
    /**
     * @return how long the check that succeeded took, or 0 when the start was replaced or the
     * engine stopped
     */
    fun untilLive(): Long {
        var failures = 0
        while (true) {
            // Taken before looking at anything, so that whatever changes from here on ends the
            // wait: a network arriving, or this start being cancelled or replaced.
            val mark = waiter.mark()
            if (replaced() || !coreRunning()) return 0L
            if (!hasNetwork()) {
                failures = 0
                onWait(StartupWait.NETWORK, 0, NO_NETWORK_RECHECK_MILLIS)
                waiter.await(mark, NO_NETWORK_RECHECK_MILLIS)
                continue
            }
            val delay = probe()
            if (delay > 0L) return delay
            if (replaced() || !coreRunning()) return 0L
            failures++
            val pause = pauseAfter(failures)
            onWait(if (needsSignIn()) StartupWait.SIGN_IN else StartupWait.SERVER, failures, pause)
            // Woken early means something changed, such as a network arriving: start the intervals again.
            if (waiter.await(mark, pause)) failures = 0
        }
    }

    companion object {
        /** A network arriving ends the wait at once. This is for the case that nobody said so. */
        const val NO_NETWORK_RECHECK_MILLIS = 30_000L

        private val PAUSES_MILLIS = longArrayOf(2_000L, 4_000L, 8_000L, 15_000L, 30_000L, 60_000L)

        /** How long to wait after [failures] checks in a row got no answer. Once a minute at most. */
        fun pauseAfter(failures: Int): Long = PAUSES_MILLIS[(failures - 1).coerceIn(0, PAUSES_MILLIS.lastIndex)]
    }
}
