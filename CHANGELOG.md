# Changelog

Notable changes, newest first. Versions follow the release tags.

## Unreleased

### Added

- **Privacy Center** (Settings › Privacy Center). Every protection on one page: kill switch,
  always-on, full tunnel, local network, IPv6, DNS, tunnel encryption, certificate checks, exit
  address, online lookups, history, plain-HTTP subscriptions, local proxy port, traffic log and
  tracking. Each line is labelled with where its answer comes from (Android, settings, server
  configuration, how the app is built, or a test) and says *Passed* or *Failed* only when a test
  produced that result.
- **Security modes**, worked out from your settings: Maximum privacy, Everyday protection and
  Advanced. *Switch to maximum privacy* lists what it will change before changing it. A mode
  describes your settings only: when the selected server does not encrypt the tunnel, the mode says
  so next to its name, in Privacy Center and in Settings. Maximum privacy also says that the app's
  own requests, such as subscription updates, go outside the tunnel.
- **Server protection** page: how the selected server's link is encrypted, from its actual
  configuration. Checked against the source of the bundled Xray core. Post-quantum protection is
  never claimed.
- **Check exit address**: a test you start by hand that compares the address sites see through a
  server with your phone's own, IPv4 with IPv4 and IPv6 with IPv6. Results expire when the server,
  its configuration or the network changes, and after 15 minutes.
- A **NOT ENCRYPTED** label in the server list and a warning when connecting, for servers whose
  link does not encrypt the tunnel. Servers the bundled core cannot run are labelled
  **WILL NOT CONNECT**.
- **Online lookups** switch: turns off every request to the address and location services and every
  speed test, whether it would go out directly or through a server. One list of hosts decides what
  the switch covers, and it is enforced for every request the app makes.
- **Saved servers are encrypted on the phone.** Server passwords, IDs and keys, full
  configurations, share links, subscription links, the running tunnel's configuration and
  downloaded server lists are encrypted with AES-256-GCM before they are stored. The key is wrapped
  by a key that is generated in the Android Keystore and cannot be exported. Server addresses and
  names are not encrypted. Privacy Center › *Saved servers* shows the state and where Android keeps
  the key. What an earlier version stored unencrypted is encrypted the first time this version
  starts. Nothing is ever deleted because a key could not be read: such servers are hidden and
  counted in Privacy Center. While the key may still come back (**Key unavailable**), Privacy
  Center offers only *Try again*, and nothing can be removed. It offers to remove them when the key
  is gone for good (**Key lost**), or when a restart of the phone has not brought the key back.
  While a key exists and cannot be used, nothing new is saved and nothing is stored unencrypted in
  its place: adding a server or a subscription is turned away with the reason, a refresh does not
  run, and the server list says why it is empty. Only a phone whose keystore cannot make a key at
  all stores servers unencrypted, and Privacy Center says so.
- **Third-party notices** page in the app, available offline.
- Certificate pinning from share links (`pcs`, `vcn`), and `wg://` and `socks5h://` links.
- `PRIVACY.md`, `SECURITY.md`, `CONTRIBUTING.md`, `THIRD_PARTY_NOTICES.md` and a per-release
  device checklist.

### Changed

- **Online lookups are off on a new install.** The app looks up nothing about your address or your
  servers until you turn lookups on in Privacy Center, so a new install starts in the Maximum
  privacy mode. If you update from a version in which lookups always ran, they stay on until you
  switch them off.
- **Connection history is off unless you turn it on.** If you already have history from an earlier
  version it stays on until you switch it off. Switching it off erases it.
- **A VPN that starts by itself keeps trying instead of giving up.** When Android's Always-on VPN
  or *Auto-connect on boot* starts the VPN and the phone has no network yet, or the server does not
  answer, the VPN used to stop after one failed check and stay off until you opened the app. It now
  waits: for a network, then for the server, which it checks again after 2, 4, 8, 15 and 30 seconds
  and then once a minute. The notification, the home screen, the tile and the widget say what it is
  waiting for, and each of them can cancel it. The tunnel is up while it waits for a network or for
  the server, so apps that use the VPN have no connection until the server answers, where before
  they went online without it. If Android's keystore is not ready to open the saved connection,
  which can happen right after a restart, the VPN waits for it for up to five minutes.
  *Auto-connect on boot* gives the keystore a few seconds, then hands over to that wait, which
  brings back the last connection. On a network that wants a sign-in first, such as a hotel's
  Wi-Fi, the notification says so instead of blaming the server. A connection you start yourself
  is unchanged: one check, and a message if it fails. Root mode is not covered: there a VPN that
  starts by itself still makes one attempt.
- **Subscription links must use HTTPS** unless you allow plain HTTP in Privacy Center. A redirect
  from HTTPS to HTTP is refused in every case, including when plain HTTP is allowed.
- **Automatic choices never trade away encryption.** Failover and *Fastest server* do not pick an
  unencrypted server while you have an encrypted one.
- **The home screen no longer says "You are protected" for an unencrypted server.** It says
  "Not encrypted" in amber, with a line explaining that your network can still read your traffic.
- Server links and subscription links copied from the app are marked sensitive, so Android does
  not preview them.
- App data is excluded from Android cloud backup and from device-to-device transfer. Use the
  app's export to move servers to a new phone.
- The saved copy of a subscription's server list is removed when the subscription is removed.
- **A refresh replaces a server list in one step.** The old servers are removed only once the new
  ones are stored. Servers that cannot be opened are never removed by a refresh or by *Delete all
  servers*: only *Remove unreadable* in Privacy Center removes them.
- A message that takes longer to read stays on screen longer.
- The Settings pages open at the top and return to where you were.

### Security

- A link or file that asks to skip certificate checks (`allowInsecure`) is imported with the check
  left on. With the bundled core such servers previously failed to connect at all.
- Every configuration is rewritten before it reaches the core: declared inbounds are replaced by
  the app's own, management, statistics and reverse-proxy sections are removed, and TLS key logging
  is removed. A configuration that cannot be made safe is refused.
- In VPN mode the core no longer opens a local SOCKS port while connected.
- The core's access log is off in every build, and the core's log is off completely in release
  builds. Previously it was written to Android's system log.
- The per-session key used for UDP is random. It was derived from a device identifier.
- Root mode is compiled out unless the build opts in with `-ProotMode=true`. In such a build, the
  configuration file handed to Xray is deleted once Xray has started.
- The Xray core and the map data are downloaded at pinned versions and checked against SHA-256
  values. Only the verified core is taken from `app/libs`.
- Releases: GitHub Actions are pinned to commit hashes, the workflow token is read-only, the
  signing key is visible only to the release build, a debug-signed build is never published, and
  each file gets a build provenance attestation.

### Fixed

- Disconnecting and connecting again straight away could leave the VPN off. The first command's
  clean-up ran after the second had begun and ended the new connection.
- A start that was turned away before it began, for want of the VPN permission or of a server
  configuration, stopped the service without showing its notification. When the start came from
  the tile, the widget or the phone's start, Android answered that by ending the app.
- Updating no longer risks losing saved servers: database upgrades from versions 7 and 8 are
  migrated, and the schema is exported and tested.
- Crashes on Android 7 from APIs that need a newer version.
- The in-app licences link opened a page that does not exist.
- The *Add manually* hint listed a link type the app does not support.
