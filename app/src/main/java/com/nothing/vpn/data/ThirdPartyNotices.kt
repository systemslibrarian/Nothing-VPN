package com.nothing.vpn.data

import com.nothing.vpn.BuildConfig

/** Someone else's work that ships inside the app, and the terms it is shared under. */
internal data class ThirdPartyNotice(
    val name: String,
    val license: String,
    val use: String,
    val url: String
)

/**
 * Everything bundled into the APK that the project did not write.
 *
 * Shown in Settings so the notices travel with the app itself, and mirrored in
 * THIRD_PARTY_NOTICES.md (a test keeps the two in step).
 */
internal object ThirdPartyNotices {
    val ALL: List<ThirdPartyNotice> = listOf(
        ThirdPartyNotice(
            name = "Xray-core",
            license = "MPL-2.0",
            use = "The VPN core: every protocol, and the tunnel itself.",
            url = "https://github.com/XTLS/Xray-core"
        ),
        ThirdPartyNotice(
            name = "AndroidLibXrayLite",
            license = "LGPL-3.0",
            use = "The Android build of Xray-core, ${BuildConfig.LIBV2RAY_VERSION}.",
            url = "https://github.com/2dust/AndroidLibXrayLite"
        ),
        ThirdPartyNotice(
            name = "Go and the Go modules inside the core",
            license = "BSD-3-Clause and others",
            use = "Each module and its version is listed in the core's go.mod file.",
            url = "https://github.com/2dust/AndroidLibXrayLite/blob/${BuildConfig.LIBV2RAY_VERSION}/go.mod"
        ),
        ThirdPartyNotice(
            name = "v2ray-rules-dat",
            license = "GPL-3.0",
            use = "Address and domain lists (geoip.dat, geosite.dat) packaged with the core for routing rules.",
            url = "https://github.com/Loyalsoldier/v2ray-rules-dat"
        ),
        ThirdPartyNotice(
            name = "Loyalsoldier geoip",
            license = "CC-BY-SA-4.0",
            use = "A smaller address list packaged with the core. See the project for its data sources.",
            url = "https://github.com/Loyalsoldier/geoip"
        ),
        ThirdPartyNotice(
            name = "AndroidX and Jetpack Compose",
            license = "Apache-2.0",
            use = "The interface, saved servers (Room) and the QR camera (CameraX).",
            url = "https://github.com/androidx/androidx"
        ),
        ThirdPartyNotice(
            name = "Kotlin and kotlinx.coroutines",
            license = "Apache-2.0",
            use = "The language the app is written in, and its background work.",
            url = "https://github.com/JetBrains/kotlin"
        ),
        ThirdPartyNotice(
            name = "OkHttp and Okio",
            license = "Apache-2.0",
            use = "Downloads subscriptions and runs the app's own checks.",
            url = "https://github.com/square/okhttp"
        ),
        ThirdPartyNotice(
            name = "ZXing",
            license = "Apache-2.0",
            use = "Reads and draws QR codes.",
            url = "https://github.com/zxing/zxing"
        ),
        ThirdPartyNotice(
            name = "Natural Earth",
            license = "Public domain",
            use = "The outlines on the world map.",
            url = "https://github.com/nvkelso/natural-earth-vector"
        ),
        ThirdPartyNotice(
            name = "Geist and Geist Mono",
            license = "OFL-1.1",
            use = "The app's text typefaces.",
            url = "https://github.com/vercel/geist-font"
        ),
        ThirdPartyNotice(
            name = "Doto",
            license = "OFL-1.1",
            use = "The dot-matrix display typeface.",
            url = "https://github.com/oliverlalan/Doto"
        )
    )
}
