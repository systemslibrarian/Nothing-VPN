package com.nothing.vpn

import com.nothing.vpn.data.AppSettingsState
import com.nothing.vpn.data.PrivacySwitches
import com.nothing.vpn.vpn.LookupsDisabledException
import com.nothing.vpn.vpn.NetworkPolicy
import com.nothing.vpn.vpn.NetworkPolicy.withPrivacyPolicy
import com.nothing.vpn.vpn.PlainHttpBlockedException
import com.nothing.vpn.vpn.SubscriptionRequest
import com.nothing.vpn.vpn.UserInitiatedLookup
import com.nothing.vpn.vpn.V2RayParserAndFetcher
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The rules every HTTP request of the app itself has to pass. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NetworkPolicyTest {

    private val servers = mutableListOf<HttpServer>()

    private fun apply(lookups: Boolean = true, plainHttp: Boolean = false) =
        PrivacySwitches.apply(AppSettingsState(onlineLookups = lookups, allowPlainHttpSubscriptions = plainHttp))

    @Before
    fun setUp() = apply()

    @After
    fun tearDown() {
        servers.forEach { it.stop(0) }
        PrivacySwitches.apply(AppSettingsState())
    }

    private fun request(url: String, subscription: Boolean = false, userLookup: Boolean = false): Request {
        val builder = Request.Builder().url(url)
        if (subscription) builder.tag(SubscriptionRequest::class.java, SubscriptionRequest)
        if (userLookup) builder.tag(UserInitiatedLookup::class.java, UserInitiatedLookup)
        return builder.build()
    }

    // ------------------------------------------------------------ the rules

    @Test
    fun `https requests to ordinary hosts are allowed`() {
        NetworkPolicy.check(request("https://example.org/sub"))
        NetworkPolicy.check(request("https://example.org/sub", subscription = true))
    }

    @Test
    fun `plain http is refused unless it is a subscription the user allowed`() {
        assertThrows(PlainHttpBlockedException::class.java) { NetworkPolicy.check(request("http://example.org/sub")) }
        assertThrows(PlainHttpBlockedException::class.java) {
            NetworkPolicy.check(request("http://example.org/sub", subscription = true))
        }

        apply(plainHttp = true)
        NetworkPolicy.check(request("http://example.org/sub", subscription = true))
        // The setting is about subscriptions only: nothing else may use plain HTTP.
        assertThrows(PlainHttpBlockedException::class.java) { NetworkPolicy.check(request("http://example.org/other")) }
        assertThrows(PlainHttpBlockedException::class.java) {
            NetworkPolicy.check(request("http://example.org/x", userLookup = true))
        }
    }

    @Test
    fun `lookup services are refused while lookups are off, except a check the user started`() {
        val lookupUrls = listOf("https://ipwho.is/", "https://ipwho.is/1.2.3.4", "https://ipapi.co/json/", "https://api.ip.sb/geoip", "https://www.ipwho.is/")
        lookupUrls.forEach { NetworkPolicy.check(request(it)) }

        apply(lookups = false)
        lookupUrls.forEach { url ->
            assertThrows(url, LookupsDisabledException::class.java) { NetworkPolicy.check(request(url)) }
            NetworkPolicy.check(request(url, userLookup = true))
        }
        // Only the listed services are affected.
        NetworkPolicy.check(request("https://example.org/"))
        NetworkPolicy.check(request("https://notipwho.is/"))
    }

    @Test
    fun `the policy is installed for the first request and for every redirect hop`() {
        val client = OkHttpClient.Builder().withPrivacyPolicy().build()
        assertEquals(1, client.interceptors.size)
        assertEquals(1, client.networkInterceptors.size)
    }

    // ------------------------------------------------------------ subscription links

    @Test
    fun `a plain http subscription link is refused with an explanation`() {
        assertTrue(V2RayParserAndFetcher.isBlockedPlainHttp("http://example.org/sub"))
        assertTrue(V2RayParserAndFetcher.isBlockedPlainHttp("  HTTP://example.org/sub"))
        assertFalse(V2RayParserAndFetcher.isBlockedPlainHttp("https://example.org/sub"))

        val error = assertThrows(PlainHttpBlockedException::class.java) {
            V2RayParserAndFetcher.requireUsableSubscriptionUrl("http://user:token@example.org:8080/sub?x=1")
        }
        assertTrue(error.message!!.contains("example.org"))
        assertFalse("the token must not be echoed", error.message!!.contains("token"))
        assertThrows(IllegalArgumentException::class.java) { V2RayParserAndFetcher.requireUsableSubscriptionUrl("ftp://example.org/sub") }
        V2RayParserAndFetcher.requireUsableSubscriptionUrl("https://example.org/sub")

        apply(plainHttp = true)
        assertFalse(V2RayParserAndFetcher.isBlockedPlainHttp("http://example.org/sub"))
        V2RayParserAndFetcher.requireUsableSubscriptionUrl("http://example.org/sub")
    }

    // ------------------------------------------------------------ on the wire

    /** A local plain-HTTP server that counts what reaches it. */
    private fun server(hits: AtomicInteger, handler: (path: String) -> Pair<Int, Map<String, String>> = { 200 to emptyMap() }): String {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            hits.incrementAndGet()
            val (status, headers) = handler(exchange.requestURI.path)
            headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
            val body = "ok".toByteArray()
            exchange.sendResponseHeaders(status, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        servers += server
        return "http://127.0.0.1:${server.address.port}"
    }

    private val client = OkHttpClient.Builder().withPrivacyPolicy().build()

    @Test
    fun `a refused request never reaches the server`() {
        val hits = AtomicInteger()
        val base = server(hits)

        assertThrows(IOException::class.java) { client.newCall(request("$base/sub")).execute() }
        assertThrows(IOException::class.java) { client.newCall(request("$base/sub", subscription = true)).execute() }
        assertEquals(0, hits.get())
    }

    @Test
    fun `an allowed plain http subscription is downloaded, redirects included`() {
        apply(plainHttp = true)
        val hits = AtomicInteger()
        val target = server(hits)
        val first = server(hits) { path -> if (path == "/start") 302 to mapOf("Location" to "$target/final") else 200 to emptyMap() }

        client.newCall(request("$first/start", subscription = true)).execute().use { response ->
            assertEquals(200, response.code)
            assertEquals("ok", response.body.string())
            assertEquals("$target/final", response.request.url.toString())
        }
        assertEquals(2, hits.get())
    }

    @Test
    fun `the policy is enforced again on a redirect hop`() {
        apply(plainHttp = true)
        val targetHits = AtomicInteger()
        val target = server(targetHits)
        val firstHits = AtomicInteger()
        // The first hop is allowed. By the time its redirect is followed, the rule no longer allows it:
        // only a check on the redirect hop itself can stop the second request.
        val first = server(firstHits) {
            apply(plainHttp = false)
            302 to mapOf("Location" to "$target/final")
        }

        assertThrows(PlainHttpBlockedException::class.java) {
            client.newCall(request("$first/start", subscription = true)).execute()
        }
        assertEquals(1, firstHits.get())
        assertEquals("the redirected request must not be sent", 0, targetHits.get())
    }
}
