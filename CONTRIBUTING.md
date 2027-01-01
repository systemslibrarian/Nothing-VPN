# Contributing

Thanks for helping. Bug reports, fixes and ideas are all welcome.

For a security problem, follow [SECURITY.md](SECURITY.md) instead of opening an issue.

## Build and test

You need JDK 21, the Android SDK and, for the map, Python 3.

```bash
./gradlew :app:assembleDebug        # build
./gradlew :app:testDebugUnitTest    # unit tests (Robolectric, no device needed)
./gradlew :app:lintDebug            # Android lint
```

The first build downloads two things and checks each against a SHA-256 stored in the repository:

- the Xray core (`app/libs/libv2ray.aar`), pinned in `gradle.properties`;
- Natural Earth map data, pinned in `scripts/build-map.py`, used to generate
  `app/src/main/assets/world.bin`. Without Python or a network the build continues and the app
  shows no map outline.

Run all three commands before you send a pull request. CI runs the same ones.

## Where things are

| Path | What |
| --- | --- |
| `app/src/main/java/com/nothing/vpn/vpn/` | The VPN service, configuration parsing and hardening, network policy, Privacy Center model |
| `app/src/main/java/com/nothing/vpn/ui/` | Compose screens and the view model |
| `app/src/main/java/com/nothing/vpn/data/` | Settings, database, encryption of saved secrets, usage history |
| `app/src/test/` | Unit tests |
| `app/schemas/` | Exported database schemas, one file per version |

## Rules that tests enforce

These keep the app's promises true. A failing test tells you what to update.

- **A new permission, remote host or dependency publisher** must be described in
  [PRIVACY.md](PRIVACY.md) and added to the matching list in `BuildCommitmentsTest.kt`.
- **A new bundled component** goes in `ThirdPartyNotices.kt` and
  [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
- **Every request the app makes** uses a client built with `withPrivacyPolicy()`, so plain HTTP and
  the lookup switch are enforced in one place.
- **A database change** needs a migration and a new schema file. Saved servers must survive an
  update: see `DatabaseMigrationTest.kt`.
- **Anything secret that is written to storage** (a password, a key, a link that carries a token)
  goes through `StorageCipher`. `SealedStorageTest.kt` uses the app the way a person would and then
  searches every file it wrote for the test passwords. The tables as stored are reachable only from
  the data layer: the rest of the app uses `VpnDao`, which encrypts on the way in.
- **Privacy Center never says more than the app knows.** A row may say "Passed" or "Failed" only
  when a test produced that result. Everything else is labelled with where the answer came from.

## Updating the Xray core

1. Change `libv2ray.version` and `libv2ray.sha256` in `gradle.properties`. Take the digest from the
   AndroidLibXrayLite release page.
2. Re-check what `ServerCryptoProfile.kt` and `XrayConfigHardening.kt` say against the new core's
   source: which ciphers and transports it accepts, what it refuses, and its defaults.
3. Update `ServerCryptoProfiles.VERIFIED_AGAINST_CORE`. A test fails until you do.
4. Run the release checklist in [docs/RELEASE_CHECKLIST.md](docs/RELEASE_CHECKLIST.md) on a device.

## Style

- Match the code around your change. Kotlin, four-space indent, 120 columns.
- Text the user reads is plain and specific. Say what happens, not how safe it is. Do not write
  "secure", "military-grade" or "quantum-safe".
- Keep user-facing claims testable, and add the test.
- One change per pull request, with the reason in the description.

## Root mode

Root mode is compiled out unless you build with `-ProotMode=true` and provide `libxray.so`. Changes
that touch it should keep it out of default builds.
