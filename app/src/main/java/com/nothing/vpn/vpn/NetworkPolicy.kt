package com.nothing.vpn.vpn

import com.nothing.vpn.data.PrivacySwitches
import java.io.IOException
import java.net.ProtocolException
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request

/** Tag for a subscription download: the only kind of request that may ever use plain HTTP. */
object SubscriptionRequest

/** Tag for a lookup the user started by hand, such as the exit check in the Privacy Center. */
object UserInitiatedLookup

/**
 * A request the user's privacy choices do not allow.
 *
 * It is a [ProtocolException] on purpose: OkHttp treats those as final, so a refused redirect hop
 * is not tried again on the host's other addresses.
 */
open class PrivacyPolicyException(message: String) : ProtocolException(message)

class LookupsDisabledException :
    PrivacyPolicyException("Online lookups are turned off in Privacy Center")

/** An HTTPS link answered with a redirect to plain HTTP. Never followed, whatever the settings. */
class HttpsDowngradeException(host: String) :
    PrivacyPolicyException("the link redirects from HTTPS to plain HTTP ($host), which is never followed")

class PlainHttpBlockedException(host: String) :
    PrivacyPolicyException("Nothing was sent to $host: plain HTTP links are off. Allow them in Privacy Center, or use https://.") {

    companion object {
        /** What the user is told. Short enough for the two-line banner. */
        const val USER_MESSAGE = "Plain HTTP links are off. Use https://, or allow them in Privacy Center."
    }
}

/**
 * Rules every HTTP request of the app itself has to pass, whichever code made it.
 *
 * (Traffic of other apps that flows through the tunnel is not affected; that is handled by the
 * Xray core.)
 */
internal object NetworkPolicy {

    /**
     * Throws when [request] is not allowed under the user's current privacy choices.
     *
     * @param original the request the app made, when [request] is a later hop of it (a redirect).
     */
    @Throws(IOException::class)
    fun check(request: Request, original: Request = request) {
        val host = request.url.host.lowercase()

        if (!request.isHttps) {
            // Allowing plain HTTP subscriptions is about links the user typed as http://. A link that
            // started as HTTPS must not be moved to plain HTTP by whoever answers it.
            if (original.isHttps) throw HttpsDowngradeException(host)
            val allowed = PrivacySwitches.plainHttpSubscriptions && request.tag(SubscriptionRequest::class.java) != null
            if (!allowed) throw PlainHttpBlockedException(host)
        }

        val isLookup = PrivacySwitches.LOOKUP_HOSTS.any { host == it || host.endsWith(".$it") }
        if (isLookup && !PrivacySwitches.onlineLookups && request.tag(UserInitiatedLookup::class.java) == null) {
            throw LookupsDisabledException()
        }
    }

    private val interceptor = Interceptor { chain ->
        // chain.call().request() is the request the app made; chain.request() is the current hop.
        check(chain.request(), original = chain.call().request())
        chain.proceed(chain.request())
    }

    /**
     * Installs the policy twice on purpose: as an application interceptor it stops a request
     * before any connection is opened, and as a network interceptor it sees every redirect hop,
     * so an https link cannot be quietly redirected to plain HTTP, even when plain HTTP
     * subscriptions are allowed.
     */
    fun OkHttpClient.Builder.withPrivacyPolicy(): OkHttpClient.Builder =
        addInterceptor(interceptor).addNetworkInterceptor(interceptor)
}
