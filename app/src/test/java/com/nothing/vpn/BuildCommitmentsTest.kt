package com.nothing.vpn

import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import com.nothing.vpn.data.PrivacySwitches
import com.nothing.vpn.data.ThirdPartyNotices
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The public commitments in PRIVACY.md, held to the build itself.
 *
 * Each test fails when the app grows a dependency, a permission or a remote host that the
 * privacy notice does not yet describe, so the notice cannot quietly fall behind the code.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BuildCommitmentsTest {

    private val root: File = generateSequence(File("").absoluteFile) { it.parentFile }
        .first { File(it, "gradle/libs.versions.toml").isFile }

    private val privacyNotice: String by lazy { File(root, "PRIVACY.md").readText() }

    private fun sources(): List<File> =
        File(root, "app/src/main/java").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    // ------------------------------------------------------------ dependencies

    @Test
    fun `every dependency comes from an approved publisher`() {
        val catalog = File(root, "gradle/libs.versions.toml").readText()
        val groups = Regex("""group\s*=\s*"([^"]+)"""").findAll(catalog).map { it.groupValues[1] }.toSet()
        assertTrue("the catalog should declare dependencies", groups.size > 5)
        val unapproved = groups.filterNot { group -> APPROVED_GROUPS.any { group == it || group.startsWith("$it.") } }
        assertEquals(
            "New dependency publisher. Confirm it collects nothing, describe it in PRIVACY.md, then add it to APPROVED_GROUPS.",
            emptyList<String>(),
            unapproved
        )

        val plugins = Regex("""id\s*=\s*"([^"]+)"""").findAll(catalog).map { it.groupValues[1] }.toSet()
        assertEquals(setOf("com.android.application", "org.jetbrains.kotlin.plugin.compose", "com.google.devtools.ksp"), plugins)
    }

    @Test
    fun `the app module takes dependencies only from the catalog and the verified core`() {
        val build = File(root, "app/build.gradle.kts").readText()
        val block = build.substringAfter("\ndependencies {").substringBefore("\n}")
        val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("//") }
        assertTrue(lines.size > 10)
        val outside = lines.filterNot { line ->
            line.contains("(libs.") || line.contains("platform(libs.") || line == "implementation(files(libV2rayFile))"
        }
        assertEquals("Dependencies must be declared in gradle/libs.versions.toml", emptyList<String>(), outside)
    }

    // ------------------------------------------------------------ permissions

    @Test
    fun `the app requests only the permissions the privacy notice explains`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val info = context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        // The merged manifest, so a permission added by a library counts too.
        val requested = info.requestedPermissions.orEmpty()
            .filterNot { it.endsWith(".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION") }
            .toSet()
        assertEquals(EXPLAINED_PERMISSIONS, requested)
        EXPLAINED_PERMISSIONS.forEach { permission ->
            val name = permission.substringAfterLast('.')
            assertTrue("PRIVACY.md must explain $name", privacyNotice.contains("`$name`"))
        }
    }

    // ------------------------------------------------------------ remote hosts

    @Test
    fun `every remote host in the code is named in the privacy notice`() {
        val urls = Regex("""https?://([A-Za-z0-9.-]+\.[A-Za-z]{2,})""")
        val found = sources().flatMap { file -> urls.findAll(file.readText()).map { it.groupValues[1].lowercase() } }.toSet()
        assertTrue("the scan should find the hosts the app uses", found.containsAll(PrivacySwitches.LOOKUP_HOSTS))
        assertEquals(
            "New remote host. Describe it in PRIVACY.md, then add it to EXPLAINED_HOSTS.",
            emptyList<String>(),
            (found - EXPLAINED_HOSTS).sorted()
        )
        (EXPLAINED_HOSTS - LINK_ONLY_HOSTS).forEach { host ->
            assertTrue("PRIVACY.md must name $host", privacyNotice.contains(host))
        }
    }

    @Test
    fun `every request the app can make goes through the privacy policy`() {
        val files = sources()
        // Each HTTP client must be built with the policy, so no request can skip the user's switches.
        val builder = Regex("""OkHttpClient\s*\.\s*Builder\s*\(\s*\)""")
        val sites = files.flatMap { file ->
            val text = file.readText()
            builder.findAll(text).map { match ->
                val statement = text.substring(match.range.first).substringBefore(".build()")
                "${file.name}:${text.substring(0, match.range.first).count { it == '\n' } + 1}" to
                    statement.contains(".withPrivacyPolicy()")
            }
        }
        assertTrue("the scan should find the app's HTTP clients", sites.size >= 3)
        assertEquals("HTTP clients built without the privacy policy", emptyList<String>(), sites.filterNot { it.second }.map { it.first })

        // No other way of fetching something from the network is used: each would bypass the policy.
        val bypasses = listOf(
            "OkHttpClient()", "HttpURLConnection", "HttpsURLConnection", ".openConnection(", ".openStream(",
            "WebView", "DownloadManager", "android.webkit"
        )
        val hits = files.flatMap { file ->
            val text = file.readText()
            bypasses.filter { text.contains(it) }.map { "${file.name}: $it" }
        }
        assertEquals(emptyList<String>(), hits)

        // The speed test and the address services are all behind the one Online lookups switch,
        // and the privacy notice names each of them.
        PrivacySwitches.LOOKUP_HOSTS.forEach { host ->
            assertTrue("PRIVACY.md must name $host", privacyNotice.contains(host))
        }
    }

    @Test
    fun `the notices shown in the app match the notices file`() {
        val file = File(root, "THIRD_PARTY_NOTICES.md").readText()
        assertTrue(ThirdPartyNotices.ALL.size >= 10)
        ThirdPartyNotices.ALL.forEach { notice ->
            val sameLine = Regex(Regex.escape(notice.name) + ".*" + Regex.escape(notice.license))
            assertTrue("THIRD_PARTY_NOTICES.md must list ${notice.name} as ${notice.license}", sameLine.containsMatchIn(file))
            assertTrue("${notice.name} needs a source link", notice.url.startsWith("https://github.com/"))
            assertTrue("${notice.name} needs a description", notice.use.length > 15)
        }
        // Every publisher in the dependency catalog is covered by a notice.
        val covered = mapOf(
            "androidx" to "AndroidX and Jetpack Compose",
            "org.jetbrains.kotlinx" to "Kotlin and kotlinx.coroutines",
            "com.squareup.okhttp3" to "OkHttp and Okio",
            "com.google.zxing" to "ZXing"
        )
        val names = ThirdPartyNotices.ALL.map { it.name }.toSet()
        (APPROVED_GROUPS - TEST_ONLY_GROUPS).forEach { group ->
            assertTrue("no notice covers $group", covered[group] in names)
        }
    }

    // ------------------------------------------------------------ storage

    @Test
    fun `saved servers reach storage only through the layer that encrypts them`() {
        val files = sources()
        fun users(marker: String) = files.filter { it.readText().contains(marker) }.map { it.name }.sorted()

        // The tables as they are stored can be reached from two files: the one that defines the
        // database, and the layer that encrypts on the way in and decrypts on the way out.
        assertEquals(listOf("SealedVpnDao.kt", "VpnModels.kt"), users("StoredVpnDao"))
        assertEquals(listOf("VpnModels.kt"), users("storedDao()"))
        assertEquals(listOf("VpnModels.kt"), users("vpn_servers"))
        assertEquals(listOf("VpnModels.kt"), users("vpn_subscriptions"))

        // The settings file that holds the subscription link and the tunnel's configuration has
        // one owner, and so has the folder of downloaded server lists.
        assertEquals(listOf("VpnModels.kt"), users("\"v2ray_vpn_prefs\""))
        assertEquals(listOf("SubscriptionCache.kt"), users("\"nothing_cache\""))

        // The privacy notice says what is encrypted, with what, and what is not.
        listOf("AES-256-GCM", "Android Keystore", "addresses, ports, names", "Not encrypted").forEach { phrase ->
            assertTrue("PRIVACY.md should say: $phrase", privacyNotice.contains(phrase))
        }
    }

    @Test
    fun `there is no analytics, advertising or crash reporting code`() {
        val markers = listOf(
            "firebase", "crashlytics", "com.google.android.gms", "google-analytics", "appsflyer", "adjust.com",
            "mixpanel", "amplitude", "sentry", "bugsnag", "appcenter", "flurry", "onesignal", "admob", "facebook.com"
        )
        val files = sources() + File(root, "gradle/libs.versions.toml") + File(root, "app/build.gradle.kts") +
            File(root, "app/src/main/AndroidManifest.xml")
        val hits = files.flatMap { file ->
            val text = file.readText().lowercase()
            markers.filter { text.contains(it) }.map { "${file.name}: $it" }
        }
        assertEquals(emptyList<String>(), hits)
    }

    private companion object {
        val TEST_ONLY_GROUPS = setOf("junit", "org.robolectric")

        val APPROVED_GROUPS = setOf(
            "androidx",
            "org.jetbrains.kotlinx",
            "com.squareup.okhttp3",
            "com.google.zxing"
        ) + TEST_ONLY_GROUPS

        val EXPLAINED_PERMISSIONS = setOf(
            "android.permission.INTERNET",
            "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_SPECIAL_USE",
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.CAMERA",
            "android.permission.RECEIVE_BOOT_COMPLETED",
            "android.permission.QUERY_ALL_PACKAGES",
            "android.permission.PACKAGE_USAGE_STATS"
        )

        /** Opened in the browser when the user taps a link; the app itself never contacts them. */
        val LINK_ONLY_HOSTS = setOf("github.com", "developer.android.com")

        val EXPLAINED_HOSTS = setOf(
            "ipwho.is",
            "ipapi.co",
            "api.ip.sb",
            "www.gstatic.com",
            "cp.cloudflare.com",
            "captive.apple.com",
            "speed.cloudflare.com",
            "raw.githubusercontent.com",
            "cdn.jsdelivr.net",
            "raw.githack.com"
        ) + LINK_ONLY_HOSTS
    }
}
