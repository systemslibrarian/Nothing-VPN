package com.nothing.vpn

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.nothing.vpn.data.ActiveTunnelSnapshot
import com.nothing.vpn.data.StorageCipher
import com.nothing.vpn.data.VpnPreferencesStore
import com.nothing.vpn.vpn.StartupWait
import com.nothing.vpn.vpn.TunnelControl
import com.nothing.vpn.vpn.XrayVpnService
import java.io.File
import java.time.Duration
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/**
 * The VPN service is told what to do by commands that can arrive at any moment: connect,
 * disconnect, a start by Android itself. It does its work on one worker thread, and a check of
 * the tunnel keeps that thread busy for many seconds and cannot be interrupted. These tests keep
 * the worker busy the same way and look at what the commands that queued up behind it do: the
 * last thing asked for is what has to happen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ServiceCommandsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val keyFile = File(context.noBackupFilesDir, "service-commands-test.key")
    private val note = File(context.noBackupFilesDir, "service-commands-test.key" + StorageCipher.OUT_OF_REACH_SUFFIX)
    private val keystore = FakeKeystore()

    /** A start of the app: a new cipher over the same key file, used by every store. */
    private fun start(): StorageCipher =
        StorageCipher(keyFile, keystore, clock = { 0L }, pause = { }, bootCount = { 1 }).also { StorageCipher.replaceForTest(it) }

    private fun settingsFile() = context.getSharedPreferences("v2ray_vpn_prefs", Context.MODE_PRIVATE)

    private fun cleanUp() {
        keyFile.delete()
        note.delete()
        settingsFile().edit().clear().commit()
    }

    @Before
    fun setUp() = cleanUp()

    @After
    fun tearDown() {
        cleanUp()
        StorageCipher.replaceForTest(null)
        XrayVpnService.clearLastError()
    }

    /** The connection the app made last. It runs as a local proxy, which needs no consent from Android. */
    private val snapshot = ActiveTunnelSnapshot(
        country = "Netherlands",
        host = "nl.example.org",
        port = 8443,
        protocol = "Trojan",
        xrayJson = """{"outbounds":[{"protocol":"trojan","settings":{"servers":[{"address":"nl.example.org","password":"a-password"}]}}]}""",
        tunMode = false,
        enableIpv6 = false,
        dnsMode = "Auto (DoH)",
        routingMode = "Global",
        perAppProxyEnabled = false,
        bypassSelectedApps = false,
        selectedAppPackages = emptySet()
    )

    /** A start by Android itself: no action, nothing but the service's name. */
    private fun startedByAndroid() = Intent(context, XrayVpnService::class.java)

    private fun disconnect() = Intent(context, XrayVpnService::class.java).setAction(XrayVpnService.ACTION_DISCONNECT)

    /** A connection a person asks for, from the app, the tile or the widget. It carries its configuration. */
    private fun connect(to: ActiveTunnelSnapshot) = Intent(context, XrayVpnService::class.java)
        .setAction(XrayVpnService.ACTION_CONNECT)
        .putExtra(XrayVpnService.EXTRA_SERVER_COUNTRY, to.country)
        .putExtra(XrayVpnService.EXTRA_SERVER_HOST, to.host)
        .putExtra(XrayVpnService.EXTRA_SERVER_PORT, to.port)
        .putExtra(XrayVpnService.EXTRA_SERVER_PROTOCOL, to.protocol)
        .putExtra(XrayVpnService.EXTRA_XRAY_JSON, to.xrayJson)
        .putExtra(XrayVpnService.EXTRA_TUN_MODE, to.tunMode)

    /**
     * Waits until [condition] holds. The service measures its pauses on Android's clock, which
     * stands still in these tests unless it is moved, so it is moved along with the real one.
     */
    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000
        while (!condition()) {
            assertTrue("timed out waiting until $what", System.currentTimeMillis() < deadline)
            Thread.sleep(20)
            ShadowSystemClock.advanceBy(Duration.ofMillis(20))
        }
    }

    @Test
    fun `a cleanup that a new connection has overtaken does not end that connection`() {
        start()
        val server = snapshot
        XrayVpnService.clearLastError()
        val service = Robolectric.buildService(XrayVpnService::class.java, startedByAndroid()).create()
        val busy = CountDownLatch(1)
        val looked = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        var stoppedByThen = true
        var notificationGoneByThen = true
        try {
            service.get().runOnWorkerForTest { busy.await(10, TimeUnit.SECONDS) }

            // The user disconnects, and connects again before the worker has got round to the
            // first command's cleanup.
            service.get().onStartCommand(disconnect(), 0, 1)
            service.get().runOnWorkerForTest {
                // Runs after that cleanup and before the new connection is made.
                stoppedByThen = shadowOf(service.get()).isStoppedBySelf
                notificationGoneByThen = shadowOf(service.get()).isForegroundStopped
                looked.countDown()
                goOn.await(10, TimeUnit.SECONDS)
            }
            service.get().onStartCommand(connect(server), 0, 2)
            assertTrue("the new connection shows as being made", XrayVpnService.connectStage.value > 0)

            busy.countDown()
            assertTrue(looked.await(10, TimeUnit.SECONDS))
            assertFalse("the overtaken cleanup stopped the service under the new connection", stoppedByThen)
            assertFalse("the overtaken cleanup took the new connection's notification away", notificationGoneByThen)
        } finally {
            busy.countDown()
            goOn.countDown()
            service.destroy()
            XrayVpnService.clearLastError()
        }
    }

    @Test
    fun `a disconnect that arrives while the worker is busy still ends the service`() {
        start()
        val server = snapshot
        XrayVpnService.clearLastError()
        val service = Robolectric.buildService(XrayVpnService::class.java, startedByAndroid()).create()
        val busy = CountDownLatch(1)
        try {
            service.get().runOnWorkerForTest { busy.await(10, TimeUnit.SECONDS) }
            service.get().onStartCommand(connect(server), 0, 1)
            service.get().onStartCommand(disconnect(), 0, 2)

            assertEquals("it shows as off at once", 0, XrayVpnService.connectStage.value)
            assertFalse("the worker has not got to it yet", shadowOf(service.get()).isStoppedBySelf)

            busy.countDown()
            waitUntil("the service has stopped") { shadowOf(service.get()).isStoppedBySelf }
            assertTrue(shadowOf(service.get()).isForegroundStopped)
            assertEquals(
                "Android is told which start the service stops for, so that a newer one on its way is not ended with it",
                2,
                shadowOf(service.get()).stopSelfResultId
            )
            assertNull("the connection that was cancelled was never made, and that is not an error", XrayVpnService.lastError.value)
        } finally {
            busy.countDown()
            service.destroy()
            XrayVpnService.clearLastError()
        }
    }

    @Test
    fun `a stop is sent for the start of the command that asks for it, and not at all once that command is overtaken`() {
        start()
        val server = snapshot
        XrayVpnService.clearLastError()
        val service = Robolectric.buildService(XrayVpnService::class.java, startedByAndroid()).create()
        val busy = CountDownLatch(1)
        try {
            service.get().runOnWorkerForTest { busy.await(10, TimeUnit.SECONDS) }

            // A disconnect. Its cleanup waits behind the busy worker.
            service.get().onStartCommand(disconnect(), 0, 1)
            val disconnected = service.get().commandInChargeForTest()

            // A start that is turned away before it takes charge, because it names no server. It
            // stops the service for its own start.
            service.get().onStartCommand(connect(server.copy(host = "")), 0, 2)
            assertEquals(2, shadowOf(service.get()).stopSelfResultId)
            assertEquals("it did not take charge", disconnected, service.get().commandInChargeForTest())

            // The disconnect's cleanup comes round. Its stop names the disconnect's start, which
            // Android refuses when a newer start is on its way. Naming the newest start instead
            // would stop the service under that start.
            busy.countDown()
            waitUntil("the disconnect's stop was sent for its own start") { shadowOf(service.get()).stopSelfResultId == 1 }
        } finally {
            busy.countDown()
            service.destroy()
            XrayVpnService.clearLastError()
        }

        // And a command that a newer one has replaced sends no stop at all.
        val second = Robolectric.buildService(XrayVpnService::class.java, startedByAndroid()).create()
        val held = CountDownLatch(1)
        try {
            second.get().runOnWorkerForTest { held.await(10, TimeUnit.SECONDS) }
            second.get().onStartCommand(disconnect(), 0, 1)
            val overtaken = second.get().commandInChargeForTest()
            second.get().onStartCommand(connect(server), 0, 2)

            second.get().stopUnlessStartedAgain(overtaken)
            assertFalse("a command that was replaced stopped the service", shadowOf(second.get()).isStoppedBySelf)

            second.get().stopUnlessStartedAgain(second.get().commandInChargeForTest())
            assertTrue(shadowOf(second.get()).isStoppedBySelf)
            assertEquals(2, shadowOf(second.get()).stopSelfResultId)
        } finally {
            held.countDown()
            second.get().onStartCommand(disconnect(), 0, 3)
            second.destroy()
            XrayVpnService.clearLastError()
        }
    }

    @Test
    fun `a start that is turned away shows the service's notification before it stops, as Android demands`() {
        start()
        XrayVpnService.clearLastError()
        // It names no server. The tile, the widget and the boot receiver ask for a start in a way
        // that makes Android crash the app when the service stops without having shown its
        // notification.
        val service = Robolectric.buildService(XrayVpnService::class.java, startedByAndroid()).create()
        try {
            service.get().onStartCommand(connect(snapshot.copy(host = "")), 0, 1)

            assertEquals("Server has no usable config", XrayVpnService.lastError.value)
            assertTrue("the notification was never put up", shadowOf(service.get()).lastForegroundNotificationId != 0)
            assertTrue("and it is taken away again", shadowOf(service.get()).isForegroundStopped)
            assertNull(shadowOf(service.get()).lastForegroundNotification)
            assertTrue(shadowOf(service.get()).isStoppedBySelf)
            assertEquals(1, shadowOf(service.get()).stopSelfResultId)
        } finally {
            service.destroy()
            XrayVpnService.clearLastError()
        }
    }

    @Test
    fun `a start by Android shows as on its way from its first moment, and a cancel ends it`() {
        start()
        VpnPreferencesStore(context).saveActiveTunnelSnapshot(snapshot)
        XrayVpnService.clearLastError()
        val service = Robolectric.buildService(XrayVpnService::class.java, startedByAndroid()).create()
        val busy = CountDownLatch(1)
        try {
            // The worker has not come back from its first check of the tunnel.
            service.get().runOnWorkerForTest { busy.await(10, TimeUnit.SECONDS) }
            service.startCommand(0, 1)

            assertEquals(StartupWait.STARTING, XrayVpnService.startupWait.value)
            assertTrue("the tile and the widget take a tap as a cancel", TunnelControl.isWaiting())
            assertNull(XrayVpnService.lastError.value)

            service.get().onStartCommand(disconnect(), 0, 2)
            assertNull(XrayVpnService.startupWait.value)
            assertFalse(TunnelControl.isWaiting())

            busy.countDown()
            waitUntil("the service has stopped") { shadowOf(service.get()).isStoppedBySelf }
            assertNull("cancelling is not an error", XrayVpnService.lastError.value)
        } finally {
            busy.countDown()
            service.destroy()
            XrayVpnService.clearLastError()
        }
    }

    @Test
    fun `a connection a person makes is not shown as one that keeps trying by itself`() {
        start()
        XrayVpnService.clearLastError()
        val service = Robolectric.buildService(XrayVpnService::class.java, startedByAndroid()).create()
        val busy = CountDownLatch(1)
        try {
            service.get().runOnWorkerForTest { busy.await(10, TimeUnit.SECONDS) }
            service.get().onStartCommand(connect(snapshot), 0, 1)

            assertTrue(XrayVpnService.connectStage.value > 0)
            assertNull(XrayVpnService.startupWait.value)
            assertFalse(TunnelControl.isWaiting())
        } finally {
            busy.countDown()
            service.get().onStartCommand(disconnect(), 0, 2)
            service.destroy()
            XrayVpnService.clearLastError()
        }
    }

    @Test
    fun `a connection a person makes takes the place of a start that is waiting for the keystore`() {
        start()
        val server = snapshot
        VpnPreferencesStore(context).saveActiveTunnelSnapshot(server)
        XrayVpnService.clearLastError()
        XrayVpnService.clearLogs()

        keystore.failuresLeft = 1_000_000
        start()
        val service = Robolectric.buildService(XrayVpnService::class.java, startedByAndroid()).create()
        try {
            service.startCommand(0, 1)
            assertEquals(StartupWait.KEYSTORE, XrayVpnService.startupWait.value)
            waitUntil("the keystore was asked again") { 1_000_000 - keystore.failuresLeft >= 6 }

            // The user opens the app and connects. That start brings its own configuration and
            // needs nothing from the keystore.
            service.get().onStartCommand(connect(server), 0, 2)
            assertNull("it is the person's connection now, which does not wait", XrayVpnService.startupWait.value)

            // The machine these tests run on has no VPN engine, so the new connection ends in an
            // error of its own. That it got that far is what is being looked at.
            waitUntil("the new connection was attempted") { XrayVpnService.lastError.value != null }
            assertTrue(
                "expected the new connection's own failure, got: ${XrayVpnService.lastError.value}",
                XrayVpnService.lastError.value!!.startsWith("Connection failed")
            )
            assertFalse(
                "the wait that was replaced must not report that it gave up",
                XrayVpnService.logs.value.any { it.contains("could not be opened") }
            )
            assertNull(XrayVpnService.startupWait.value)
        } finally {
            service.get().onStartCommand(disconnect(), 0, 3)
            service.destroy()
            XrayVpnService.clearLastError()
        }
    }

    @Test
    fun `once the keystore answers, a start that waited for it stays on its way until it is over`() {
        start()
        VpnPreferencesStore(context).saveActiveTunnelSnapshot(snapshot)
        XrayVpnService.clearLastError()
        XrayVpnService.clearLogs()

        keystore.failuresLeft = 1_000
        start()
        val service = Robolectric.buildService(XrayVpnService::class.java, startedByAndroid()).create()
        // Everything the tile, the widget and the app are told about this start, in order. Each
        // change is noted on the thread that makes it, so none is missed.
        val told = Collections.synchronizedList(mutableListOf<StartupWait?>())
        val watching = CoroutineScope(Dispatchers.Unconfined).launch { XrayVpnService.startupWait.collect { told += it } }
        try {
            service.startCommand(0, 1)
            assertEquals(StartupWait.KEYSTORE, XrayVpnService.startupWait.value)
            waitUntil("the keystore was asked again") { 1_000 - keystore.failuresLeft >= 6 }

            keystore.failuresLeft = 0
            waitUntil("the service has the saved connection") {
                XrayVpnService.logs.value.any { it.contains("Android's keystore is ready") }
            }

            // With the key in hand it is still "on its way" while the tunnel is made: it is never
            // shown as off in between. (It ends here only because this machine has no VPN engine.)
            waitUntil("the start is over") { XrayVpnService.startupWait.value == null }
            val afterTheKeystore = told.toList().dropWhile { it != StartupWait.KEYSTORE }
            assertEquals(listOf(StartupWait.KEYSTORE, StartupWait.STARTING, null), afterTheKeystore)
        } finally {
            watching.cancel()
            service.get().onStartCommand(disconnect(), 0, 2)
            service.destroy()
            XrayVpnService.clearLastError()
        }
    }
}
