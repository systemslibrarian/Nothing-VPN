# Release checklist

Run this on a real phone before publishing a release. Unit tests cover the logic; this covers what
only a device can show. Record the phone, Android version and the result of each line in the
release's pull request.

Use a server you control, so you can watch what arrives. A second device on the same network with a
packet capture (or the router's own) is needed for the lines marked **capture**.

## Before you start

- [ ] `./gradlew :app:testDebugUnitTest :app:lintDebug` passes.
- [ ] The APK is signed with the release key: `apksigner verify --print-certs <file>.apk` shows
      the same certificate SHA-256 as the previous release.
- [ ] Installing over the previous release works and keeps saved servers and settings. Each
      server still connects, and Privacy Center › Saved servers says **Encrypted**.
- [ ] A new install starts in **Maximum privacy**, with Online lookups off.

## Addresses

- [ ] Connected: a browser shows the server's IPv4 address, not the phone's.
- [ ] Connected, IPv6 off (default), on a network with IPv6: an IPv6 test page reports no IPv6
      address. **Capture** shows no IPv6 traffic to the test site.
- [ ] Connected, IPv6 on, with a server that has IPv6: the page shows the server's IPv6 address.
- [ ] Privacy Center › Check exit address reports **Passed** with the server's address.

## DNS

- [ ] Connected: a DNS leak test page lists only the resolver chosen in the app.
- [ ] **Capture** shows no DNS packets from the phone to the network's own resolver for sites
      opened in a browser.
- [ ] NetShield on: a known ad domain does not resolve.
- [ ] Android Private DNS set to a hostname: connecting still works, and Privacy Center says so.

## Kill switch

- [ ] Always-on VPN and *Block connections without VPN* on: Privacy Center shows both as **On**
      (source: Android) while connected.
- [ ] Force-stop the app: other apps have no connectivity. **Capture** shows nothing leaving.
- [ ] Stop the server: other apps have no connectivity until the tunnel is back.
- [ ] Both off: Privacy Center shows the kill switch as **Off** and offers to open the setting.

## Network changes and restarts

- [ ] Wi-Fi to mobile data and back: the tunnel recovers without showing the phone's address.
- [ ] Aeroplane mode on and off: reconnects.
- [ ] Restart with Always-on VPN: the VPN is up before apps can connect. (It reads its saved
      configuration with nobody present, so this also checks that the key is available after a
      restart.)
- [ ] Restart with Always-on VPN and aeroplane mode on: the notification says *Waiting for a
      network* and the app shows *Connecting* with the reason under it. Turn aeroplane mode off:
      it connects by itself within a few seconds.
- [ ] Restart with Always-on VPN while the server is stopped: the notification says *No answer
      from the server yet. Trying again.* and other apps have no connectivity. Start the server:
      it connects by itself within about a minute.
- [ ] While it waits: the slider in the app, *Disconnect* in the notification, the tile and the
      widget each cancel it, and the VPN is then off. After cancelling from the notification with
      the app open, the home screen shows the VPN as off, not *Connecting*.
- [ ] Restart with Always-on VPN on a network that wants a sign-in (a hotel or café Wi-Fi): the
      notification says *This network needs a sign-in*. Note whether the sign-in page can be
      opened while the VPN waits. After signing in, it connects by itself.
- [ ] Disconnect and connect again at once, several times, also while it says *Connecting*: the
      last thing asked for is what happens, and a connection is never ended by an earlier
      disconnect.
- [ ] Restart with auto-connect on and Always-on off: reconnects after unlock, and waits in the
      same way when there is no network yet. On a phone with a lock screen, note whether the
      notification says *Waiting for Android's keystore* before the first unlock, and that it
      connects after it.
- [ ] Connect from the app with the server stopped: one check, then an error. It does not keep
      trying.
- [ ] With Always-on VPN on, crash the app (`adb shell am crash com.nothingvpn.app`): note
      whether the VPN comes back by itself. On an Android 16 emulator it does not, which is an
      open item in the README's next steps. With *Block connections without VPN* on, other apps
      must have no connectivity until it is back.

## Servers and imports

- [ ] One server of each kind connects: VLESS (REALITY and TLS), VMess, Trojan, Shadowsocks,
      Hysteria2, WireGuard, SOCKS.
- [ ] A link with `allowInsecure=1` to a server with an untrusted certificate does **not** connect,
      and Privacy Center says the request was ignored.
- [ ] A plain SOCKS server shows **NOT ENCRYPTED** in the list and a warning when connecting.
- [ ] Connected through it, the home screen says **NOT ENCRYPTED** in amber, never "You are
      protected", and the mode in Privacy Center and Settings carries the server warning.
- [ ] An `http://` subscription link is refused with an explanation. It works after turning on
      Plain HTTP subscriptions, and is refused again after turning it off.
- [ ] QR scan, file import and paste each add a server.

## Storage and logs

- [ ] Privacy Center › Saved servers says **Encrypted** and names where Android keeps the key. On a
      phone with a hardware keystore it says the key cannot be copied out; on one without, it says
      Android does not report hardware protection.
- [ ] Debug build on an emulator, keystore stopped (`adb root`, `adb shell stop keystore2`), app
      started afresh: Saved servers says **Key unavailable** and offers only *Try again*. Nothing
      can be removed, and the servers are still in the app's database. The server list says why it
      is empty. Adding a server, pasting a link and adding a subscription are each turned away
      with the reason, and searching the app's data for the password you tried to add finds
      nothing. Start the keystore again and press *Try again*: every server is back, and adding a
      server works.
- [ ] Debug build, after deleting the app's key file
      (`adb shell run-as <package> rm no_backup/saved-data.key`) and starting the app afresh: Saved
      servers says **Encrypted, some unreadable** and counts them. *Remove unreadable* asks for
      confirmation before anything is deleted.
- [ ] Debug build, after adding a server and a subscription and connecting: searching the app's
      data for the server's password and the subscription's token finds nothing, for example
      `adb shell run-as <package> grep -rl <password> .`
- [ ] Release build, connected, browsing: `adb logcat` shows no site names or addresses from the
      app (tags `GoLog`, `XrayVpnService`).
- [ ] The in-app log and **Share logs** contain no passwords, IDs, keys or subscription tokens.
- [ ] Copying a server or subscription link does not show its text in the clipboard preview
      (Android 13 and newer).
- [ ] History off (default): after a session, Usage shows nothing and
      `adb shell run-as <package> ls shared_prefs` has no usage file with data (debug build).
- [ ] History on, then off: earlier sessions are gone.
- [ ] Online lookups off: **capture** shows no connection to ipwho.is, ipapi.co, api.ip.sb or
      speed.cloudflare.com while opening the app, adding servers and testing them.
- [ ] Online lookups off, with a server whose traffic you can watch: adding it and testing it
      produces only the connectivity check (for example `www.gstatic.com`), and no request for
      the address services or speed.cloudflare.com.
- [ ] Connected in VPN mode: `adb shell ss -ltn` (or `netstat`) shows no listener on 10808 or 10809.

## Split tunneling

- [ ] An excluded app shows the phone's own address; other apps show the server's.
- [ ] "Only selected apps": a selected app shows the server's address; others show the phone's.
- [ ] Privacy Center shows **Some bypass** or **Selected only** with the right counts.

## Performance

- [ ] Download speed through a known-good server is within reach of the direct speed.
- [ ] One hour connected and idle: battery use is in line with the previous release.
- [ ] The notification's data counters move and match a transfer of known size.

## Accessibility and display

- [ ] TalkBack reads every control on Home, Servers, Settings and Privacy Center with a useful
      label, and each Privacy Center line as one item.
- [ ] Largest font size and display size: nothing is cut off on Home and Privacy Center.
- [ ] Light, dark and OLED themes: state colours stay readable.

## Supply chain

- [ ] The release workflow ran from the tag, and `gh attestation verify` succeeds on a downloaded
      APK.
- [ ] `SHA256SUMS.txt` matches the downloaded files.
- [ ] No dependency or GitHub Action changed since the last release without review.
- [ ] If the Xray core changed: the steps in CONTRIBUTING.md were followed.
