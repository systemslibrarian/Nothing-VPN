# Security

## Reporting a vulnerability

Please report security problems privately, not in a public issue.

1. Open this repository's **Security** tab on GitHub.
2. Choose **Report a vulnerability**.
3. Say what you found, how to reproduce it, which version you used and what an attacker gains.

We aim to reply within seven days and to tell you when a fix is released. If you would like credit
in the changelog, say so in the report.

Only the latest release is supported. Fixes are not backported.

**In scope:** anything that exposes a user's traffic, address, servers or credentials; anything
that lets a server, a subscription host or another app on the phone make the app less safe than
its settings say; and anything wrong in how releases are built or signed.

**Out of scope:** what a server operator can see of traffic sent through their own server (that is
how a VPN works), and problems in Xray-core itself, which should go to
[XTLS/Xray-core](https://github.com/XTLS/Xray-core).

## What the app defends against

| Threat | Defence |
| --- | --- |
| Someone on your network reading or changing your traffic | The tunnel, when the server's link is encrypted. The app works out whether it is from the server's configuration, warns in the server list and when connecting if it is not, and never picks an unencrypted server for you (failover, fastest server) while you have an encrypted one. |
| A fake VPN server | The server's certificate is always checked. A link or file that asks to skip the check (`allowInsecure`) is imported with the check left on. A self-signed server can be pinned by certificate hash instead. |
| A tampered subscription | Subscription links must use HTTPS unless you allow plain HTTP. A redirect from HTTPS to HTTP is refused. |
| A hostile server configuration | Every configuration is rewritten before it reaches the core: the app's own inbound replaces any declared ones, management and statistics services are removed, TLS key logging is removed, and logging is forced quiet. A configuration that cannot be made safe is refused instead of run. |
| Another app on the phone using or probing the proxy | In VPN mode the core opens no listening port while connected. Server tests open a port on this phone only, for a few seconds. |
| Traffic outside the tunnel when the VPN drops | Android's Always-on VPN with *Block connections without VPN*. The app reports what Android says while connected. |
| The phone going online without the VPN after a restart | When Android's Always-on VPN or the app's auto-connect starts the VPN and it cannot connect yet (no network, or no answer from the server), the tunnel stays up and keeps trying, so apps that use the VPN have no connection until it does. Before the tunnel is up, and while the saved connection waits for Android's keystore, only Android's *Block connections without VPN* holds traffic back. |
| IPv6 going around the tunnel | IPv6 is routed into the tunnel and dropped there unless you turn IPv6 on. |
| A copy of the app's files in the wrong hands (taken with a backup tool, from a computer the phone trusted, or from its storage) | Server passwords, IDs and keys, share links, subscription links, the running tunnel's configuration and downloaded server lists are encrypted with AES-256-GCM. The key is wrapped by a key that is generated in the Android Keystore and cannot be exported, so the files alone do not open them. While that key exists and cannot be used, nothing new is saved, so no secret is written unencrypted beside the encrypted ones. Only a phone whose keystore cannot make a key at all stores them unencrypted, and Privacy Center says so. Server addresses and names are not encrypted. App data is also excluded from Android backup and device-to-device transfer. |
| A tampered build dependency | The Xray core and the map data are downloaded at pinned versions and checked against SHA-256 values in this repository. The build fails on a mismatch. |

## What it does not defend against

- **The server operator.** They see where your traffic goes. Use a server you trust.
- **A compromised phone.** Root access or malware on the phone defeats any VPN app. Saved
  passwords and keys are encrypted, but the key is used through the Android Keystore without asking
  for your fingerprint or PIN (the VPN has to reconnect by itself), so software running as the app
  or as root on an unlocked phone can have them decrypted.
- **Someone who can change the app's files.** The encryption keeps saved values secret. It does not
  stop a person who can already write to the app's private storage from adding or swapping servers.
- **Being identified as a VPN user.** Some networks can tell that a VPN is in use.
- **Apps you exclude.** Split tunneling sends the apps or addresses you choose around the tunnel.
- **The app's own requests.** Subscription downloads and lookups go outside the tunnel. See
  [PRIVACY.md](PRIVACY.md).
- **VMess or Shadowsocks without TLS.** They are encrypted, but without forward secrecy: if the
  server's password leaks later, recorded traffic can be decrypted. The app says so.
- **Future quantum computers.** The app never claims post-quantum protection, because it cannot
  verify it from a configuration.

Root mode and proxy-only mode are outside these guarantees. Root mode is compiled out of every
build unless the person building it opts in, and Privacy Center shows both as weakening the tunnel.
In a build with root mode, a VPN that starts by itself makes a single attempt: it does not wait for
a network or for the server, and stays off when that attempt fails.

## Checking a release

Releases are built by the workflow in `.github/workflows/android.yml` from a version tag.

- **Signature.** The workflow refuses to publish a build signed with a debug key, and checks that
  every APK carries the same certificate. The certificate's SHA-256 is printed in the release
  notes. Compare it with your download:

  ```bash
  apksigner verify --print-certs NothingVPN-v1.4-arm64-v8a.apk
  ```

  It must be the same for every release. Android refuses an update signed with a different key.

- **Integrity.** Each release has a `SHA256SUMS.txt`:

  ```bash
  sha256sum --check SHA256SUMS.txt
  ```

- **Provenance.** Each file carries a build attestation saying which repository, commit and
  workflow produced it. Replace `OWNER/REPO` with the repository you downloaded from:

  ```bash
  gh attestation verify NothingVPN-v1.4-arm64-v8a.apk --repo OWNER/REPO
  ```

## How the build is protected

- Every GitHub Action is pinned to a full commit hash, kept current by Dependabot.
- The workflow token is read-only. Only the release job can write, and it runs no code from the
  source tree.
- The signing key is available only to the two commands that build a release, never to tests, lint
  or pull-request builds. Release builds restore no cache.
- The app takes dependencies only from the version catalog and the checksum-verified Xray core.
  A test fails if a dependency from an unapproved publisher is added.

## When the Xray core is updated

The app's statements about encryption were checked against the source of the pinned core version.
Updating `libv2ray.version` makes a test fail until `ServerCryptoProfile.kt` has been re-checked
against the new version. See [CONTRIBUTING.md](CONTRIBUTING.md).
