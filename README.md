<p align="center">
  <img src="docs/banner.svg" alt="Nothing VPN" width="100%">
</p>

<p align="center">
  <a href="https://github.com/SyedTahseen/Nothing-VPN/releases/latest"><img alt="Latest release" src="https://img.shields.io/github/v/release/SyedTahseen/Nothing-VPN?include_prereleases&style=flat-square"></a>
  <a href="https://github.com/SyedTahseen/Nothing-VPN/actions/workflows/android.yml"><img alt="Build" src="https://img.shields.io/github/actions/workflow/status/SyedTahseen/Nothing-VPN/android.yml?style=flat-square&label=build"></a>
  <img alt="Android 7.0+" src="https://img.shields.io/badge/Android-7.0%2B-3DDC84?style=flat-square">
</p>

# Nothing VPN

A free VPN app for Android with a clean, minimal design and public source code.

Nothing VPN connects your phone to VPN servers you provide, such as a subscription link from your provider. It keeps your traffic private on public Wi-Fi and helps you reach blocked sites and apps.

It is built to show its work. There is no account, no backend and no tracking, and the app tells you what it knows about your connection and how it knows it.

> **Licence needed.** This project does not have a licence yet, so its code cannot legally be reused or redistributed. See [Licence](#licence) for a request to the maintainer.

## Features

- One-tap connect, with an option to pick the fastest server automatically
- Add servers by subscription link, pasted link, QR code or file
- **Privacy Center**: every protection on one page, each labelled with where the answer comes from (Android, your settings, the server's configuration, how the app is built, or a test)
- **Server protection**: how each server's link is encrypted, worked out from its actual configuration, with a warning on any server that does not encrypt the tunnel
- Saved server passwords, keys and links are encrypted on the phone, with a key held by the Android Keystore
- Kill switch through Android's Always-on VPN, ad and tracker blocking, custom DNS
- Comes back by itself after a restart: if the phone has no network yet or the server does not answer, the VPN waits and connects as soon as it can
- Choose which apps use the VPN (split tunneling)
- Usage history (off unless you turn it on), home-screen widget and quick-settings tile
- Light, dark and OLED-black themes

Supported server types: VLESS, VMess, Trojan, Shadowsocks, Hysteria2, WireGuard and SOCKS.

## Install

1. Open the [Releases page](https://github.com/SyedTahseen/Nothing-VPN/releases) and download the latest `.apk`.
   - `arm64-v8a` suits most phones. Choose it if you are not sure.
   - `armeabi-v7a` is for older 32-bit phones.
   - `universal` works on both, but the file is larger.
2. Open the file on your phone and allow installing from unknown sources if Android asks.
3. Open Nothing VPN.

Requires Android 7.0 or newer.

## How to use

1. Tap **Add** and add a server. Paste a subscription or server link, scan a QR code, or import a file.
2. Choose a server, or leave it on **Fastest server**.
3. Tap **Connect** and allow the VPN permission when Android asks.

> **Note:** Free public servers are run by strangers. Don't use them for banking, passwords or anything sensitive. Use a server you trust.

## Privacy and security

- **No account, no backend, no analytics, no ads.** The app talks to your servers and to a short, documented list of services.
- **Private from the first start.** A new install looks nothing up about you or your servers until you turn lookups on, keeps no history, and starts in the *Maximum privacy* mode.
- **One switch back to maximum privacy.** Settings › Privacy Center › *Switch to maximum privacy* turns off every optional lookup and anything that weakens the tunnel, and lists what it will change first.
- **Saved secrets are encrypted.** Server passwords, keys, share links and subscription links are encrypted before they are stored, with a key that stays in the Android Keystore. If that key cannot be used for a while, the app saves nothing new in the meantime and stores nothing unencrypted in its place. Server addresses and names are not encrypted, and none of this stops someone who holds the phone unlocked. Privacy Center shows the state.
- **Honest status.** The app is kept out of its own tunnel, so it cannot run a leak test from the inside, and it does not pretend to. A line says *Passed* only when a test produced that result.
- **Certificates are always checked.** A server link that asks to skip the check is imported with the check left on.
- **No silent downgrade.** The app never picks an unencrypted server for you while you have an encrypted one.
- **Your server can see your traffic.** That is true of every VPN. Use one you trust.

Details: [PRIVACY.md](PRIVACY.md) lists everything the app stores and every host it contacts. [SECURITY.md](SECURITY.md) covers the threat model, how to check a release and how to report a vulnerability.

## Build from source

You need JDK 21 and the Android SDK. Python 3 is used once to generate the world map.

```bash
git clone https://github.com/SyedTahseen/Nothing-VPN.git
cd Nothing-VPN
./gradlew assembleDebug
```

The APK is created in `app/build/outputs/apk/`. Run the tests with `./gradlew testDebugUnitTest` and lint with `./gradlew lintDebug`.

The first build downloads the Xray core and the map data at pinned versions and checks each against a SHA-256 stored in this repository. The build stops if either does not match.

To build a signed release, set `KEYSTORE_PATH`, `STORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD`, then run `./gradlew assembleRelease`. Without them the release build is signed with a debug key, which is fine for testing and must not be published.

Pushing a version tag such as `v1.4` builds and publishes a release through GitHub Actions. The workflow needs the signing secrets described at the top of `.github/workflows/android.yml` and refuses to publish a debug-signed build.

Root mode, which runs the core as root, is left out of every build unless you add `-ProotMode=true`.

## Contributing

Found a bug or have an idea? [Open an issue](https://github.com/SyedTahseen/Nothing-VPN/issues), or fork the repo and send a pull request. [CONTRIBUTING.md](CONTRIBUTING.md) explains how to build, test and what the tests enforce. Report security problems privately, as described in [SECURITY.md](SECURITY.md).

## Credits

Built with [Xray-core](https://github.com/XTLS/Xray-core) and [AndroidLibXrayLite](https://github.com/2dust/AndroidLibXrayLite). Map data from [Natural Earth](https://www.naturalearthdata.com/). Fonts: Geist and Doto, under the SIL Open Font License.

Every bundled component and its licence is listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and in the app under Settings › Third-party notices.

## Licence

**This project does not have a licence yet, and it needs one.**

No licence has been published for this project's own code. Until one is, every right stays with the author. You can read the code and fork it on GitHub, but the usual open-source permissions to copy, change, build on and redistribute it have not been granted. That holds back contributors, anyone who wants to rebuild the app to check it, and stores such as F-Droid, which only accept licensed software. The bundled components keep their own licences.

### A request to the maintainer

Please add a `LICENSE` file to the root of the repository. On GitHub, choose **Add file › Create new file**, type `LICENSE` as the name, then use **Choose a license template**.

Only the author can make this choice. A few things bear on it (this is not legal advice):

- **What the app already ships with.** AndroidLibXrayLite is LGPL-3.0, Xray-core is MPL-2.0, and the routing data packaged with the core is GPL-3.0 and CC-BY-SA-4.0. Those licences apply whatever is chosen. The full list is in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
- **GPL-3.0 is the straightforward fit.** It is generally regarded as compatible with everything above and with the Apache-2.0 libraries the app uses, and comparable Xray clients such as v2rayNG use it. Modified versions have to stay open.
- **A permissive licence, such as Apache-2.0 or MIT,** lets others reuse the app's own code with fewer conditions. The LGPL and GPL components would still carry their own obligations, which would need a closer look.

Once a licence is chosen, this section should name it.

## Next steps

What is still open, most important first:

1. **Choose a licence.** See [Licence](#licence). Publishing and packaging the app depend on it.
2. **Publish a release through the workflow for the first time.** Its tests, lint and builds now run on GitHub for every pull request and every push to `main`. The release path has not run yet: signing with a real release key, the check that refuses a debug-signed release, the provenance attestation and the published GitHub Release. Add the signing secrets listed at the top of `.github/workflows/android.yml`, push a version tag, and confirm the published files verify as [SECURITY.md](SECURITY.md) describes.
3. **Turn on private vulnerability reporting** in the repository's settings, under Code security. [SECURITY.md](SECURITY.md) asks reporters to use it.
4. **Test on real phones with real servers.** Work through [docs/RELEASE_CHECKLIST.md](docs/RELEASE_CHECKLIST.md) with one server of each type. The newest changes have so far been exercised on an emulator through a local SOCKS proxy. That includes the encryption of saved servers, which the emulator's keystore does in software: a phone whose keystore uses separate hardware has not been tried yet. It also includes the waiting after a restart, which was tried with Always-on VPN on an emulator that has no lock screen. The two states of a key that cannot be used (*Key unavailable* and *Key lost*), and a network that wants a sign-in, were produced on the emulator by stopping its keystore and by tests, not by a real phone's hardware or a real hotel network.
5. **Bring the VPN back after the app's process ends.** Seen on one Android 16 emulator image with Always-on VPN set, in three tries: when the app's process was killed (`kill -9`, twice) or made to crash (`adb shell am crash`, once), Android did not start the VPN again, and it stayed off until the app was opened or the phone restarted. This is not the *Force stop* button in Android's settings, after which Android starts nothing of an app until you open it. With *Block connections without VPN* on, Android blocks traffic in the meantime. Without it, traffic goes out unprotected. Not yet checked on a real phone.
6. **Show a server's own name when its location is unknown.** With lookups off, a server whose name does not mention a country is listed as *Unknown*, with its address underneath.
7. **Work through the engineering backlog.** Move the interface text into string resources so the app can be translated. Split the largest source files. Add Gradle dependency verification. Check the new pages with a screen reader.
8. **Decide on the name.** The app is not affiliated with Nothing Technology Limited, and a name of its own would avoid confusion.

## Disclaimer

Nothing VPN is provided as is, without warranty. You are responsible for using it legally where you live. This project is not affiliated with Nothing Technology Limited.

<p align="center">
  <sub>Made with ❤️ and a red dot.</sub>
</p>