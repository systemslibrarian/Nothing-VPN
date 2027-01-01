# Third-party notices

Nothing VPN is built on other people's work. This page lists what is bundled inside the app and what
is used only to build and test it. The same list is shown in the app under
**Settings › Third-party notices**, and a test keeps the two in step.

The full licence texts are in each project's repository.

## Bundled in the app

| Project | Licence | Used for |
| --- | --- | --- |
| [Xray-core](https://github.com/XTLS/Xray-core) | MPL-2.0 | The VPN core: every protocol, and the tunnel itself. |
| [AndroidLibXrayLite](https://github.com/2dust/AndroidLibXrayLite) | LGPL-3.0 | The Android build of Xray-core. The version is pinned in `gradle.properties`. |
| Go and the Go modules inside the core | BSD-3-Clause and others | Each module and its version is listed in the core's `go.mod` at the pinned version. |
| [v2ray-rules-dat](https://github.com/Loyalsoldier/v2ray-rules-dat) | GPL-3.0 | Address and domain lists (`geoip.dat`, `geosite.dat`) packaged with the core for routing rules. |
| [Loyalsoldier geoip](https://github.com/Loyalsoldier/geoip) | CC-BY-SA-4.0 | A smaller address list packaged with the core. See the project for its data sources. |
| [AndroidX and Jetpack Compose](https://github.com/androidx/androidx) | Apache-2.0 | The interface, saved servers (Room) and the QR camera (CameraX). |
| [Kotlin and kotlinx.coroutines](https://github.com/JetBrains/kotlin) | Apache-2.0 | The language the app is written in, and its background work. |
| [OkHttp and Okio](https://github.com/square/okhttp) | Apache-2.0 | Downloads subscriptions and runs the app's own checks. |
| [ZXing](https://github.com/zxing/zxing) | Apache-2.0 | Reads and draws QR codes. |
| [Natural Earth](https://github.com/nvkelso/natural-earth-vector) | Public domain | The outlines on the world map. |
| [Geist and Geist Mono](https://github.com/vercel/geist-font) | OFL-1.1 | The app's text typefaces. |
| [Doto](https://github.com/oliverlalan/Doto) | OFL-1.1 | The dot-matrix display typeface. |

The Xray core is downloaded as a prebuilt library from the AndroidLibXrayLite release page and
checked against a SHA-256 stored in `gradle.properties`. Its source is available from the two
repositories above at the pinned version.

## Used to build and test only

| Project | Licence |
| --- | --- |
| Android Gradle Plugin, Gradle | Apache-2.0 |
| Kotlin Symbol Processing (KSP) | Apache-2.0 |
| JUnit 4 | EPL-1.0 |
| Robolectric | MIT |

## This project's own licence

See the **Licence** section of [README.md](README.md).
