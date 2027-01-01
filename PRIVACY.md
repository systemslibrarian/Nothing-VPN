# Privacy

This page says what Nothing VPN does with your data. It is written from the code, and tests in
`app/src/test/java/com/nothing/vpn/BuildCommitmentsTest.kt` fail the build if the app gains a
permission, a dependency publisher or a remote host that this page does not describe.

The same facts are shown inside the app under **Settings › Privacy Center**, where each line says
how the app knows it: from Android, from your settings, from the server's configuration, from how
the app is built, or from a test it ran.

## In short

- There is no account, no backend and no server run by this project. The app talks to the VPN
  servers you add and to the few services listed below.
- There is no analytics, advertising, tracking or crash-reporting code in the app.
- Your servers, settings and (if you turn it on) history stay on your phone. They are not backed
  up to the cloud by Android.
- Server passwords, keys and links are encrypted on the phone, with a key that Android's keystore
  holds and the app cannot export.
- Nothing is looked up about you or your servers until you turn lookups on.
- Your VPN traffic goes to the server you chose. **Whoever runs that server can see where your
  traffic goes**, exactly as your internet provider could without a VPN. The app cannot change that.
  Use a server you trust.

## What the app cannot promise

- **It cannot check its own tunnel from the inside.** Nothing VPN is kept out of its own tunnel (an
  app that routed its own connection to the server through the tunnel would loop). So the app cannot
  send a request through the live tunnel, and it cannot see what other apps send. Privacy Center
  therefore never reports a "leak test: passed" that it has no way to run.
- **Its own requests go outside the tunnel.** Subscription downloads and the lookups below leave
  your phone on your normal connection, even while the VPN is connected.
- **Blocking traffic when the VPN drops is Android's job.** The kill switch is Android's
  *Always-on VPN* with *Block connections without VPN*. The app opens that setting for you and
  reports what Android says about it while connected. Android does not tell apps the answer while
  disconnected, so the app says "not tested" then.

## What is kept on your phone

Everything is in the app's private storage, which other apps cannot read, and it is excluded from
Android backup and device-to-device transfer. The parts that would let someone use your servers are
also encrypted by the app. The rest has the encryption Android gives the whole phone and no more.

| What | Where | Encrypted by the app | Notes |
| --- | --- | --- | --- |
| Servers and subscriptions | Database | **Yes:** passwords, IDs and keys, full configurations, share links, subscription links. **No:** addresses, ports, names, locations, test results. | The lists are sorted and searched by the parts that are not encrypted. |
| Settings | Preferences | Only the subscription link kept there. | Includes your split-tunneling app list, custom DNS servers and favourites (server address and port). |
| The last server you connected to | Preferences | **Yes:** its configuration, which holds the password or key. **No:** its name, address and port. | Kept so Always-on VPN can reconnect after a restart. Cleared when you clear servers. |
| Last downloaded subscription | File cache | **Yes** | Used when a subscription cannot be reached. Removed with its subscription. The file's name is a hash, not the link. |
| A speed figure for your connection | Preferences | No | One number, stored with the connection type (Wi-Fi, mobile, ethernet), not a network name. |
| Connection history | Preferences | No | **Off unless you turn it on.** Session times, server names and data totals, for up to 100 sessions and 90 days. Turning it off erases it. |
| Diagnostic log | Memory only | Not stored | Up to 250 lines, gone when the app closes. Shared only if you tap Share. |

### How the encryption works, and what it is worth

- **How.** Each value is encrypted with AES-256-GCM under one storage key made on your phone. The
  storage key is itself encrypted by a second key that is generated inside the Android Keystore.
  The app can use that key but cannot read or export it. On most phones the keystore keeps it in
  hardware that is separate from Android's own storage; **Privacy Center › Saved servers** shows
  what Android reports for yours.
- **What it is for.** A copy of the app's files is not enough to read a password, a key or a link:
  the keystore of the same phone is needed as well.
- **What it does not do.** It does not stop someone who can use your phone while it is unlocked, or
  software with root access: they can ask the keystore, as the app does. The key is not tied to
  your fingerprint or PIN, because the VPN has to reconnect by itself after a restart. Server
  addresses and names are not encrypted, so a copy of the files still shows which servers you
  saved. It keeps values secret; it is not a guard against someone who can already change the app's
  files.
- **Updating.** What an earlier version stored unencrypted is encrypted the first time this
  version starts, and the database is compacted so the old text is not left inside it. As with any
  file, the phone's storage may keep old blocks until it reuses them.
- **If the key cannot be used.** The app never deletes what it cannot open, and while the key may
  still come back it does not let anything be removed either. If the keystore does not hand the
  key over, those servers are hidden, and Privacy Center says **Key unavailable**, counts them and
  offers *Try again*. They come back when the keystore works again, which a restart of the phone
  usually brings about. Privacy Center offers to remove them only when waiting would not bring
  them back. That is when the key is gone for good (**Key lost**): Android 12 or newer reports that
  the keystore no longer holds it, or the part of the key that is kept with the app is damaged. It
  is when the app has a working key and these items were encrypted with a different one. And it is
  when the keystore still does not hand the key over after the phone has been restarted and has
  been running for five minutes. You then add those servers again.
- **Nothing is stored unencrypted while a key exists.** While the key is unavailable or lost, the
  app saves nothing new. A server or a subscription you try to add is turned away with the reason,
  a refresh does not run, and the server list says why it is empty. Nothing that is already saved
  is replaced or removed to make room. Saving works again as soon as the keystore hands the key
  over, or, after **Key lost**, once you have had a new key made in Privacy Center. *Delete all
  servers* and a refresh only ever remove servers that are in your list, never the hidden ones.
- **A phone whose keystore cannot make a key at all** is the one exception. There everything is
  stored as earlier versions stored it, and Privacy Center says **Not encrypted**. The app asks
  the keystore again each time it starts and before it saves, and encrypts everything once a key
  can be made. The same applies if you give up a key that a restart did not bring back and the
  keystore then cannot make a new one. The app says so when that happens.
- **Root mode** (only in builds made with `-ProotMode=true`). Xray runs as a separate program and
  reads its configuration from a file. The app deletes the file once Xray has started.

If you used a version before history became opt-in and already have history, it stays on until you
switch it off.

The diagnostic log records connection events (for example "tunnel verified"). The core's own log is
switched off completely in release builds, because even a warning can name a site that failed to
load. Its access log, which would list every site, is off in every build, and no log is ever written
to a file. What a release build does put in Android's system log is a few start and stop lines from
the app and the core's library (for example "starting core..."), which name no server and no site.
Debug builds also keep the core's warnings and errors there, for development.

Anything you copy from the app that can hold a password or token (a server link, a subscription
link, an export) is marked sensitive, so Android does not show it in the clipboard preview.

## Who the app contacts

Every request the app itself makes passes one rule set (`NetworkPolicy.kt`): plain HTTP is refused
unless you allowed it for subscriptions, and the lookup services are refused while lookups are off.

### Always

| Contact | When | What it learns |
| --- | --- | --- |
| Your VPN server | While connected, and when you test servers | Your address, and where your traffic goes. |
| Your subscription host | When you add or update a subscription | Your address and the link. The request says it comes from `v2rayNG/1.9.0 Xray/25.1.1 NothingVPN/1.0`, because many providers only answer clients they recognise. |
| A connection check, **through the server** | When connecting and when testing servers | A request for an empty page at `www.gstatic.com`, `cp.cloudflare.com` or `captive.apple.com` (you choose which in Settings › Latency test). They see the server's address, not yours. |
| DNS, **through the tunnel** | While connected | Apps' name lookups go to the resolver you chose: Cloudflare `1.1.1.1` by default, AdGuard when NetShield is on, or your own. |
| Your network's DNS | When connecting | The name of your VPN server has to be looked up before the tunnel exists. |

### Online lookups (off unless you turn them on)

These exist to show your address, place servers on the map and rank servers by speed. They are off
on a new install, and one switch controls all of them: **Privacy Center › Online lookups**.

If you updated from a version in which these lookups always ran, they stay on until you turn them
off there, or tap **Switch to maximum privacy**.

| Contact | When | What is sent |
| --- | --- | --- |
| `ipwho.is`, `ipapi.co`, `api.ip.sb` | When the app opens, when the network changes, when servers are added or tested | A request from your own connection (so the service sees your public address) and the addresses of your servers, to get a country for each. Requests to `ipapi.co` say they come from `NothingVPN/1.0`. |
| The same services, **through the server** | After connecting | A request to show where the server exits. They see the server's address. |
| `speed.cloudflare.com` | When ranking servers by speed | A 1.5 MB download from your own connection as a baseline, and through each server being ranked. Says it comes from `NothingVPN/1.0`. |

With lookups off, none of these requests are made, directly or through a server, and the app shows
a location only when a subscription names it. One exception is deliberate: **Check exit address** in Privacy Center is a
test you start by hand, so it runs even with lookups off. It asks `ipwho.is` (or `api.ip.sb` if
that fails) for your phone's address directly, and again through the server, and compares them.

### Only if you turn it on

| Contact | When | Notes |
| --- | --- | --- |
| A subscription over plain HTTP | **Privacy Center › Plain HTTP subscriptions** | Off by default. Anyone on the network can read the list and replace it. A redirect from HTTPS to HTTP is refused either way. |
| `cdn.jsdelivr.net`, `raw.githack.com` | Subscription mirrors | Copies of files hosted on `raw.githubusercontent.com`, tried when that host cannot be reached. Off by default, and this version has no switch that turns it on. |

### Links

Tapping **Support contact**, **Report an issue**, a third-party notice or the kill-switch help opens
a page in your browser. The app does not contact those sites itself. **Report an issue** pre-fills
the app version, Android version, phone model, connection status, server count and last error for
you to review before you send it.

## Permissions

| Permission | Why |
| --- | --- |
| `INTERNET` | To reach your servers and the services above. |
| `ACCESS_NETWORK_STATE` | To notice when the network changes and reconnect. |
| `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE` | To keep the VPN running with a notification while connected. |
| `POST_NOTIFICATIONS` | To show that notification. |
| `RECEIVE_BOOT_COMPLETED` | To reconnect after a restart, only if you turned on auto-connect. |
| `CAMERA` | To scan a QR code, only when you open the scanner. Optional. |
| `QUERY_ALL_PACKAGES` | To list your apps in the split-tunneling picker, including system apps. The list is read on the phone and never sent anywhere. |
| `PACKAGE_USAGE_STATS` | To show data use per app on the Usage page. Android asks you to grant this separately, and the app works without it. |

The VPN permission itself is granted through Android's own dialog the first time you connect.

## Build-time commitments

- Dependencies come only from AndroidX, Kotlin, OkHttp and ZXing, plus the Xray core, which is
  downloaded at a pinned version and checked against a SHA-256 stored in this repository.
- Root mode, which runs the core as root, is compiled out of every build unless the person
  building it opts in.
- See [SECURITY.md](SECURITY.md) for how releases are built and how to check one.

## Changes

Changes to this page are recorded in [CHANGELOG.md](CHANGELOG.md).
