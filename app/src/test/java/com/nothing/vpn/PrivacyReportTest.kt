package com.nothing.vpn

import com.nothing.vpn.data.AppSettingsState
import com.nothing.vpn.data.KeyProtection
import com.nothing.vpn.data.PrivacySwitches
import com.nothing.vpn.data.StorageReport
import com.nothing.vpn.data.StorageState
import com.nothing.vpn.data.ServerEntity
import com.nothing.vpn.vpn.AndroidVpnReport
import com.nothing.vpn.vpn.CheckState
import com.nothing.vpn.vpn.Evidence
import com.nothing.vpn.vpn.ExitCheck
import com.nothing.vpn.vpn.PrivacyAction
import com.nothing.vpn.vpn.PrivacyInputs
import com.nothing.vpn.vpn.PrivacyReport
import com.nothing.vpn.vpn.PrivacyRow
import com.nothing.vpn.vpn.PrivacyToggle
import com.nothing.vpn.vpn.ProfileTone
import com.nothing.vpn.vpn.SecurityMode
import com.nothing.vpn.vpn.SecurityModes
import com.nothing.vpn.vpn.V2RayParserAndFetcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The Privacy Center must never say more than the app knows. These tests pin each row's state
 * and evidence label, and the rule that only an explicit test can produce "Passed".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PrivacyReportTest {

    private val parser = V2RayParserAndFetcher()
    private val now = 1_800_000_000_000L

    private val encryptedServer: ServerEntity =
        parser.parseImportPayload("trojan://secret@nl.example.org:8443?security=tls&sni=nl.example.org#NL").single().copy(id = 7)
    private val plainServer: ServerEntity =
        parser.parseImportPayload("socks5://203.0.113.13:1080#Socks").single().copy(id = 8)

    private fun inputs(
        settings: AppSettingsState = AppSettingsState(),
        connected: Boolean = false,
        report: AndroidVpnReport? = null,
        sdk: Int = 36,
        server: ServerEntity? = null,
        exitCheck: ExitCheck = ExitCheck.NotRun,
        networkKey: String = "net-1",
        strictPrivateDns: Boolean = false
    ) = PrivacyInputs(
        settings = settings,
        connected = connected,
        androidReport = report,
        sdkInt = sdk,
        server = server,
        exitCheck = exitCheck,
        networkKey = networkKey,
        strictPrivateDns = strictPrivateDns,
        nowMillis = now
    )

    private fun rows(inputs: PrivacyInputs): Map<String, PrivacyRow> =
        PrivacyReport.build(inputs).flatMap { it.rows }.associateBy { it.id }

    private fun lockdown(on: Boolean, alwaysOn: Boolean = on) = AndroidVpnReport(alwaysOn = alwaysOn, lockdown = on, atMillis = now)

    // ------------------------------------------------------------ shape

    @Test
    fun `the report has the three sections and every row explains itself`() {
        val sections = PrivacyReport.build(inputs(server = encryptedServer))
        assertEquals(listOf("Tunnel", "Server", "On this phone"), sections.map { it.title })
        val all = sections.flatMap { it.rows }
        assertEquals("row ids must be unique", all.size, all.map { it.id }.toSet().size)
        all.forEach { row ->
            assertTrue("${row.id} needs a title", row.title.isNotBlank())
            assertTrue("${row.id} needs a detail", row.detail.length > 20)
            assertTrue("${row.id} needs a status", row.value.isNotBlank())
        }
    }

    @Test
    fun `nothing is reported as passed unless a test produced it`() {
        val variations = listOf(
            inputs(),
            inputs(server = encryptedServer),
            inputs(server = plainServer, connected = true, report = lockdown(true)),
            inputs(settings = SecurityModes.applyMaximum(AppSettingsState()), connected = true, report = lockdown(true), server = encryptedServer),
            inputs(settings = AppSettingsState(tunMode = false), server = encryptedServer),
            inputs(server = encryptedServer, exitCheck = ExitCheck.Running)
        )
        variations.forEach { input ->
            rows(input).values.forEach { row ->
                assertFalse("${row.id} claims PASSED without a test", row.state == CheckState.PASSED)
                if (row.evidence != Evidence.TEST) {
                    assertFalse("${row.id} claims FAILED without a test", row.state == CheckState.FAILED)
                }
            }
        }
    }

    // ------------------------------------------------------------ Android's answers

    @Test
    fun `kill switch is not tested while disconnected, and says why`() {
        val row = rows(inputs()).getValue("kill_switch")
        assertEquals(CheckState.NOT_TESTED, row.state)
        assertEquals(Evidence.ANDROID, row.evidence)
        assertEquals(PrivacyAction.OPEN_VPN_SETTINGS, row.action)
        assertTrue(row.detail.contains("only answers this while the VPN is connected"))
    }

    @Test
    fun `kill switch follows what Android reports while connected`() {
        val on = rows(inputs(connected = true, report = lockdown(true))).getValue("kill_switch")
        assertEquals(CheckState.ENABLED, on.state)
        assertEquals(ProfileTone.GOOD, on.tone)
        assertEquals(Evidence.ANDROID, on.evidence)
        assertNull(on.action)

        val off = rows(inputs(connected = true, report = lockdown(false))).getValue("kill_switch")
        assertEquals(CheckState.OFF, off.state)
        assertEquals(ProfileTone.WARNING, off.tone)
        assertEquals(PrivacyAction.OPEN_VPN_SETTINGS, off.action)

        // Connected, but Android has not answered: still unknown, never assumed.
        assertEquals(CheckState.NOT_TESTED, rows(inputs(connected = true, report = null)).getValue("kill_switch").state)
        // A stale answer from an earlier connection does not count once disconnected.
        assertEquals(CheckState.NOT_TESTED, rows(inputs(connected = false, report = lockdown(true))).getValue("kill_switch").state)
    }

    @Test
    fun `always-on is reported separately from the kill switch`() {
        val r = rows(inputs(connected = true, report = lockdown(on = false, alwaysOn = true)))
        assertEquals(CheckState.ENABLED, r.getValue("always_on").state)
        assertEquals(CheckState.OFF, r.getValue("kill_switch").state)
    }

    @Test
    fun `old Android versions, root mode and proxy mode cannot report a kill switch`() {
        val old = rows(inputs(connected = true, report = null, sdk = 28)).getValue("kill_switch")
        assertEquals(CheckState.NOT_TESTED, old.state)
        assertTrue(old.detail.contains("does not tell apps"))

        val root = rows(inputs(settings = AppSettingsState(rootMode = true), connected = true)).getValue("kill_switch")
        assertEquals(CheckState.NOT_APPLICABLE, root.state)
        assertEquals(ProfileTone.WARNING, root.tone)

        val proxy = rows(inputs(settings = AppSettingsState(tunMode = false), connected = true)).getValue("kill_switch")
        assertEquals(CheckState.NOT_APPLICABLE, proxy.state)
    }

    // ------------------------------------------------------------ settings

    @Test
    fun `a full tunnel is on by default and names the one exception`() {
        val row = rows(inputs()).getValue("full_tunnel")
        assertEquals(CheckState.ENABLED, row.state)
        assertEquals("All apps", row.value)
        assertEquals(Evidence.SETTINGS, row.evidence)
        assertTrue(row.detail.contains("Nothing VPN itself"))
    }

    @Test
    fun `split tunneling is reported with what goes around the tunnel`() {
        val bypass = AppSettingsState(perAppProxyEnabled = true, bypassSelectedApps = true, splitExcludeApps = setOf("a", "b"), splitExcludeIps = listOf("10.0.0.0/8"))
        val bypassRow = rows(inputs(settings = bypass)).getValue("full_tunnel")
        assertEquals(CheckState.OFF, bypassRow.state)
        assertEquals("Some bypass", bypassRow.value)
        assertTrue(bypassRow.detail.contains("2 apps and 1 address"))
        assertEquals(PrivacyAction.OPEN_SPLIT_TUNNELING, bypassRow.action)

        val only = AppSettingsState(perAppProxyEnabled = true, bypassSelectedApps = false, splitIncludeApps = setOf("a"))
        val onlyRow = rows(inputs(settings = only)).getValue("full_tunnel")
        assertEquals("Selected only", onlyRow.value)
        assertTrue(onlyRow.detail.contains("only 1 app"))

        // Switched on but with nothing selected, split tunneling changes nothing.
        val empty = AppSettingsState(perAppProxyEnabled = true)
        assertEquals(CheckState.ENABLED, rows(inputs(settings = empty)).getValue("full_tunnel").state)
        assertFalse(PrivacyReport.splitTunnelingActive(empty))
    }

    @Test
    fun `IPv6 is either blocked or tunnelled, never left outside`() {
        assertEquals("Blocked", rows(inputs()).getValue("ipv6").value)
        assertEquals("Tunnelled", rows(inputs(settings = AppSettingsState(ipv6Enabled = true))).getValue("ipv6").value)
        val listed = AppSettingsState(perAppProxyEnabled = true, bypassSelectedApps = false, splitIncludeIps = listOf("1.2.3.4/32"))
        assertEquals(CheckState.NOT_APPLICABLE, rows(inputs(settings = listed)).getValue("ipv6").state)
    }

    @Test
    fun `DNS names the resolver and admits it was not leak-tested`() {
        val default = rows(inputs()).getValue("dns")
        assertEquals(CheckState.ENABLED, default.state)
        assertEquals(Evidence.SETTINGS, default.evidence)
        assertTrue(default.detail.contains("1.1.1.1 (Cloudflare)"))
        assertTrue(default.detail.contains("Not leak-tested"))

        val shield = rows(inputs(settings = AppSettingsState(netShieldEnabled = true))).getValue("dns")
        assertTrue(shield.detail.contains("94.140.14.14 and 94.140.15.15 (AdGuard)"))

        val custom = AppSettingsState(customDnsEnabled = true, customDnsList = listOf("192.0.2.53"))
        assertTrue(rows(inputs(settings = custom)).getValue("dns").detail.contains("192.0.2.53,"))
        assertEquals(listOf("192.0.2.53"), PrivacyReport.tunnelDnsServers(custom))

        val private = rows(inputs(strictPrivateDns = true)).getValue("dns")
        assertTrue(private.detail.contains("Private DNS is on"))
    }

    @Test
    fun `local network bypass is stated as a choice`() {
        assertEquals(CheckState.OFF, rows(inputs()).getValue("lan").state)
        val on = rows(inputs(settings = AppSettingsState(routingMode = AppSettingsState.ROUTING_BYPASS_LAN))).getValue("lan")
        assertEquals(CheckState.ENABLED, on.state)
        assertEquals(ProfileTone.NEUTRAL, on.tone)
    }

    // ------------------------------------------------------------ server

    @Test
    fun `tunnel encryption comes from the selected server's configuration`() {
        val none = rows(inputs()).getValue("encryption")
        assertEquals(CheckState.NOT_APPLICABLE, none.state)

        val good = rows(inputs(server = encryptedServer)).getValue("encryption")
        assertEquals(CheckState.ENABLED, good.state)
        assertEquals("Encrypted", good.value)
        assertEquals(Evidence.SERVER_CONFIG, good.evidence)
        assertEquals(PrivacyAction.OPEN_SERVER_PROFILE, good.action)

        val bad = rows(inputs(server = plainServer)).getValue("encryption")
        assertEquals(CheckState.OFF, bad.state)
        assertEquals("Not encrypted", bad.value)
        assertEquals(ProfileTone.BAD, bad.tone)
    }

    @Test
    fun `certificate checks are always on and mention a server that asked to skip them`() {
        val plain = rows(inputs(server = encryptedServer)).getValue("certificates")
        assertEquals(CheckState.ENABLED, plain.state)
        assertEquals(Evidence.DESIGN, plain.evidence)
        assertFalse(plain.detail.contains("asked to skip"))

        val insecure = parser.parseImportPayload("trojan://s@203.0.113.14:443?security=tls&sni=x.example&allowInsecure=1#I").single()
        assertTrue(rows(inputs(server = insecure)).getValue("certificates").detail.contains("asked to skip the check"))
    }

    // ------------------------------------------------------------ the one real test

    private fun done(
        direct: String,
        exit: String,
        server: ServerEntity = encryptedServer,
        network: String = "net-1",
        age: Long = 60_000,
        hasIpv6: Boolean? = null
    ) = ExitCheck.Done(
        serverKey = ExitCheck.serverKey(server),
        networkKey = network,
        atMillis = now - age,
        ownAddresses = direct.split(',').map { it.trim() }.filter { it.isNotEmpty() },
        exitIp = exit,
        exitCountry = "Netherlands",
        ownNetworkHasIpv6 = hasIpv6
    )

    private fun exitRow(check: ExitCheck) = rows(inputs(server = encryptedServer, exitCheck = check)).getValue("exit")

    @Test
    fun `the exit check passes only when the server shows a different address`() {
        val notRun = rows(inputs(server = encryptedServer)).getValue("exit")
        assertEquals(CheckState.NOT_TESTED, notRun.state)
        assertEquals(PrivacyAction.RUN_EXIT_CHECK, notRun.action)
        assertEquals(Evidence.TEST, notRun.evidence)

        val passed = rows(inputs(server = encryptedServer, exitCheck = done("198.51.100.4", "203.0.113.7"))).getValue("exit")
        assertEquals(CheckState.PASSED, passed.state)
        assertTrue(passed.detail.contains("203.0.113.7 (Netherlands)"))
        assertTrue(passed.detail.contains("198.51.100.4"))
        assertTrue("the limits of the test are stated", passed.detail.contains("not that every app is using the tunnel"))

        val same = rows(inputs(server = encryptedServer, exitCheck = done("198.51.100.4", "198.51.100.4"))).getValue("exit")
        assertEquals(CheckState.FAILED, same.state)

        val nothing = rows(inputs(server = encryptedServer, exitCheck = done("198.51.100.4", ""))).getValue("exit")
        assertEquals(CheckState.FAILED, nothing.state)

        // Without this phone's own address there is nothing to compare with, so it is not a pass.
        val half = rows(inputs(server = encryptedServer, exitCheck = done("", "203.0.113.7"))).getValue("exit")
        assertEquals(CheckState.NOT_TESTED, half.state)
        assertEquals("Incomplete", half.value)

        val running = rows(inputs(server = encryptedServer, exitCheck = ExitCheck.Running)).getValue("exit")
        assertEquals("Testing…", running.value)
        assertNull(running.action)

        // A test is named as the source of an answer only once it has produced one.
        assertEquals("Tested by the app", passed.evidenceLabel)
        assertEquals("Tested by the app", same.evidenceLabel)
        listOf(notRun, half, running, rows(inputs()).getValue("exit")).forEach { row ->
            assertEquals("Needs a test", row.evidenceLabel)
        }
        assertEquals("Reported by Android", rows(inputs()).getValue("kill_switch").evidenceLabel)
    }

    @Test
    fun `an IPv4 address is never compared with an IPv6 one`() {
        // The phone is known by its IPv6 address only and the server shows an IPv4 one: no verdict.
        val mixed = exitRow(done("2001:db8:1:2::10", "203.0.113.7"))
        assertEquals(CheckState.NOT_TESTED, mixed.state)
        assertEquals("Incomplete", mixed.value)
        assertTrue(mixed.detail.contains("could not compare like with like"))

        // With both of the phone's addresses known, the matching kind is the one compared.
        val both = exitRow(done("198.51.100.4, 2001:db8:1:2::10", "203.0.113.7"))
        assertEquals(CheckState.PASSED, both.state)
        assertTrue(both.detail.contains("instead of your address, 198.51.100.4"))

        // A server that shows the phone's own IPv4 address fails even when the IPv6 lookup came first.
        assertEquals(CheckState.FAILED, exitRow(done("2001:db8:1:2::10, 198.51.100.4", "198.51.100.4")).state)

        // The server shows IPv6 and Android says this phone's network has none: nothing of the phone's to match.
        assertEquals(CheckState.PASSED, exitRow(done("198.51.100.4", "2001:db8:ffff::1", hasIpv6 = false)).state)
        // The phone does have IPv6, or Android does not say: its IPv6 address is unknown, so no verdict.
        assertEquals(CheckState.NOT_TESTED, exitRow(done("198.51.100.4", "2001:db8:ffff::1", hasIpv6 = true)).state)
        assertEquals(CheckState.NOT_TESTED, exitRow(done("198.51.100.4", "2001:db8:ffff::1", hasIpv6 = null)).state)
    }

    @Test
    fun `an exit on the phone's own IPv6 network fails`() {
        // Every device on a network has its own IPv6 address, so equal text is the wrong test.
        val sameNetwork = exitRow(done("2001:db8:1:2:aaaa:bbbb:cccc:dddd", "2001:db8:1:2::1"))
        assertEquals(CheckState.FAILED, sameNetwork.state)
        assertTrue(sameNetwork.detail.contains("on the same network as this phone"))

        assertEquals(CheckState.PASSED, exitRow(done("2001:db8:1:2:aaaa:bbbb:cccc:dddd", "2001:db8:1:3::1")).state)

        assertTrue(ExitCheck.sameOrigin("2001:DB8:1:2::1", "2001:db8:1:2:ffff::9"))
        assertTrue(ExitCheck.sameOrigin("198.51.100.4", " 198.51.100.4 "))
        assertFalse(ExitCheck.sameOrigin("198.51.100.4", "198.51.100.5"))
        assertFalse(ExitCheck.sameOrigin("198.51.100.4", "2001:db8::1"))
        assertFalse("a name is never resolved", ExitCheck.sameOrigin("example.org", "example.org"))
        assertFalse(ExitCheck.sameOrigin("", ""))
    }

    @Test
    fun `an exit result expires with the server, the network and time`() {
        val good = done("198.51.100.4", "203.0.113.7")

        val otherServer = rows(inputs(server = plainServer, exitCheck = good)).getValue("exit")
        assertEquals(CheckState.NOT_TESTED, otherServer.state)
        assertTrue(otherServer.detail.contains("different server or configuration"))

        val edited = encryptedServer.copy(rawConfigJson = encryptedServer.rawConfigJson + " ")
        assertEquals(CheckState.NOT_TESTED, rows(inputs(server = edited, exitCheck = good)).getValue("exit").state)

        val otherNetwork = rows(inputs(server = encryptedServer, exitCheck = good, networkKey = "net-2")).getValue("exit")
        assertEquals(CheckState.NOT_TESTED, otherNetwork.state)
        assertTrue(otherNetwork.detail.contains("network has changed"))

        val old = done("198.51.100.4", "203.0.113.7", age = ExitCheck.MAX_AGE_MILLIS + 1)
        val expired = rows(inputs(server = encryptedServer, exitCheck = old)).getValue("exit")
        assertEquals(CheckState.NOT_TESTED, expired.state)
        assertTrue(expired.detail.contains("more than 15 minutes old"))
    }

    // ------------------------------------------------------------ this phone

    @Test
    fun `the user's three switches are shown with their current state`() {
        val defaults = rows(inputs())
        assertEquals(CheckState.OFF, defaults.getValue("lookups").state)
        assertEquals(ProfileTone.GOOD, defaults.getValue("lookups").tone)
        assertEquals(PrivacyToggle.ONLINE_LOOKUPS, defaults.getValue("lookups").toggle)

        assertEquals(CheckState.OFF, defaults.getValue("history").state)
        assertEquals(PrivacyToggle.USAGE_HISTORY, defaults.getValue("history").toggle)
        assertEquals(CheckState.OFF, defaults.getValue("plain_http").state)
        assertEquals(PrivacyToggle.PLAIN_HTTP_SUBSCRIPTIONS, defaults.getValue("plain_http").toggle)

        val changed = rows(inputs(settings = AppSettingsState(onlineLookups = true, usageHistoryEnabled = true, allowPlainHttpSubscriptions = true)))
        assertEquals(CheckState.ENABLED, changed.getValue("lookups").state)
        assertEquals(ProfileTone.WARNING, changed.getValue("lookups").tone)
        assertTrue(changed.getValue("lookups").detail.contains("api.ip.sb, ipapi.co, ipwho.is"))
        assertEquals(CheckState.ENABLED, changed.getValue("history").state)
        assertEquals(CheckState.ENABLED, changed.getValue("plain_http").state)
        assertEquals(ProfileTone.WARNING, changed.getValue("plain_http").tone)
    }

    // ------------------------------------------------------------ saved servers

    private fun storageRow(storage: StorageReport?) = rows(inputs().copy(storage = storage)).getValue("storage")

    @Test
    fun `saved servers are called encrypted only while the key is in hand`() {
        val waiting = storageRow(null)
        assertEquals(CheckState.NOT_TESTED, waiting.state)
        assertEquals("Checking", waiting.value)

        val encrypted = storageRow(StorageReport(StorageState.ENCRYPTED, KeyProtection.SECURE_HARDWARE))
        assertEquals(CheckState.ENABLED, encrypted.state)
        assertEquals("Encrypted", encrypted.value)
        assertEquals(ProfileTone.GOOD, encrypted.tone)
        assertEquals(Evidence.ANDROID, encrypted.evidence)
        assertNull(encrypted.action)
        assertTrue(encrypted.detail.contains("held by a protected area of this phone's processor, which does not let it be copied out"))
        // It says what is not covered, too.
        assertTrue(encrypted.detail.contains("Server addresses and names are not encrypted."))
        assertTrue(encrypted.detail.contains("None of this stops someone who holds this phone unlocked."))

        val software = storageRow(StorageReport(StorageState.ENCRYPTED, KeyProtection.SOFTWARE))
        assertEquals("Encrypted", software.value)
        assertFalse("no hardware claim without hardware", software.detail.contains("does not let it be copied out"))
        assertTrue(software.detail.contains("Android does not report hardware protection for it on this phone."))

        val chip = storageRow(StorageReport(StorageState.ENCRYPTED, KeyProtection.STRONGBOX))
        assertTrue(chip.detail.contains("held by a separate security chip in this phone, which does not let it be copied out"))

        val none = storageRow(StorageReport(StorageState.KEYSTORE_UNAVAILABLE))
        assertEquals(CheckState.OFF, none.state)
        assertEquals("Not encrypted", none.value)
        assertEquals(ProfileTone.WARNING, none.tone)
        assertNull(none.action)
        assertTrue(none.detail.contains("stored unencrypted in the app's private storage"))
        assertTrue(none.detail.contains("asks the keystore again each time it starts and each time it saves something"))
    }

    @Test
    fun `saved servers that cannot be opened are counted, and removed only when the user says so`() {
        val some = storageRow(
            StorageReport(StorageState.ENCRYPTED, KeyProtection.SECURE_HARDWARE, unreadableServers = 2, unreadableSubscriptions = 1)
        )
        assertEquals(ProfileTone.WARNING, some.tone)
        assertEquals(PrivacyAction.REMOVE_UNREADABLE, some.action)
        assertTrue(some.detail.startsWith("2 saved servers and 1 subscription are encrypted with a key this phone no longer has, so they cannot"))

        val single = storageRow(StorageReport(StorageState.ENCRYPTED, KeyProtection.SECURE_HARDWARE, unreadableServers = 1))
        assertTrue(single.detail.startsWith("1 saved server is encrypted with a key this phone no longer has, so it cannot be opened and is not"))
        assertTrue(single.detail.contains("Remove it to clear it from storage"))

    }

    @Test
    fun `while the key may still come back the Privacy Center offers to try again, and nothing that deletes`() {
        val locked = storageRow(StorageReport(StorageState.KEY_UNREADABLE, unreadableServers = 3))
        assertEquals("Key unavailable", locked.value)
        assertEquals(CheckState.OFF, locked.state)
        assertEquals(ProfileTone.BAD, locked.tone)
        assertEquals("the only thing on offer changes nothing", PrivacyAction.RETRY_STORAGE_KEY, locked.action)
        assertTrue(locked.detail.contains("so 3 saved servers cannot be opened right now and are not in your lists."))
        assertTrue(locked.detail.contains("Nothing has been deleted, and nothing can be removed from here while the key may still come back."))
        assertTrue(locked.detail.contains("Restarting the phone often fixes this."))
        assertTrue(
            locked.detail.endsWith(
                "Until the key is back nothing new is saved, because the app stores no password or key unencrypted while a key exists."
            )
        )
        assertFalse("nothing is stored unencrypted while a key exists", locked.detail.contains("is stored unencrypted"))
        assertFalse(locked.detail.contains("remove them"))

        val lockedAndEmpty = storageRow(StorageReport(StorageState.KEY_UNREADABLE))
        assertEquals("no new key is made over one that may come back", PrivacyAction.RETRY_STORAGE_KEY, lockedAndEmpty.action)
        assertFalse(lockedAndEmpty.detail.contains("make a new key"))
    }

    @Test
    fun `only when a restart did not help, or the key is gone, can what it protects be given up`() {
        val stillOut = storageRow(StorageReport(StorageState.KEY_UNREADABLE, unreadableServers = 3, restartDidNotHelp = true))
        assertEquals("Key unavailable", stillOut.value)
        assertEquals(PrivacyAction.REMOVE_UNREADABLE, stillOut.action)
        assertTrue(stillOut.detail.startsWith("Android's keystore is still not handing over the key for your saved servers, after the phone was restarted, so 3 saved servers cannot be opened"))
        assertTrue(stillOut.detail.contains("Nothing has been deleted, and until this is fixed nothing new is saved."))
        assertFalse(stillOut.detail.contains("is stored unencrypted"))
        assertTrue(
            stillOut.detail.endsWith(
                "If you do not expect the key to come back, remove them to start again with a new key, then add your servers again."
            )
        )

        val stillOutAndEmpty = storageRow(StorageReport(StorageState.KEY_UNREADABLE, restartDidNotHelp = true))
        assertEquals(PrivacyAction.RESET_STORAGE_KEY, stillOutAndEmpty.action)
        assertTrue(stillOutAndEmpty.detail.endsWith("If you do not expect the key to come back, make a new key."))

        val lost = storageRow(StorageReport(StorageState.KEY_LOST, unreadableServers = 1, unreadableSubscriptions = 2))
        assertEquals("Key lost", lost.value)
        assertEquals(CheckState.OFF, lost.state)
        assertEquals(ProfileTone.BAD, lost.tone)
        assertEquals(PrivacyAction.REMOVE_UNREADABLE, lost.action)
        assertTrue(lost.detail.startsWith("The key for your saved servers is gone"))
        assertTrue(lost.detail.contains("So 1 saved server and 2 subscriptions can no longer be opened and are not in your lists."))
        assertTrue(lost.detail.contains("Nothing has been deleted, and until there is a new key nothing new is saved."))
        assertFalse(lost.detail.contains("is stored unencrypted"))
        assertTrue(lost.detail.endsWith("Remove them to start again with a new key, then add your servers again."))

        val lostAndEmpty = storageRow(StorageReport(StorageState.KEY_LOST))
        assertEquals(PrivacyAction.RESET_STORAGE_KEY, lostAndEmpty.action)
        assertTrue(lostAndEmpty.detail.endsWith("Make a new key to add servers again."))
        assertFalse(lostAndEmpty.detail.contains("is stored unencrypted"))
    }

    @Test
    fun `the server list says why servers are missing from it, and says nothing when none are`() {
        assertNull(PrivacyReport.serverListNotice(null))
        assertNull(PrivacyReport.serverListNotice(StorageReport(StorageState.ENCRYPTED, KeyProtection.SECURE_HARDWARE)))
        assertNull(PrivacyReport.serverListNotice(StorageReport(StorageState.KEYSTORE_UNAVAILABLE)))

        val outOfReach = PrivacyReport.serverListNotice(StorageReport(StorageState.KEY_UNREADABLE, unreadableServers = 3, unreadableSubscriptions = 1))!!
        assertTrue(outOfReach.startsWith("3 saved servers and 1 subscription cannot be opened right now: Android's keystore is not handing over their key."))
        assertTrue(outOfReach.contains("Nothing has been deleted."))
        assertTrue(outOfReach.contains("Nothing new can be saved until the key is back."))
        assertTrue(outOfReach.endsWith("See Settings, Privacy Center."))
        assertFalse("a key that may come back is not called gone", outOfReach.contains("gone"))

        // With nothing saved yet the list is empty for another reason, and adding is still not possible.
        val outOfReachAndEmpty = PrivacyReport.serverListNotice(StorageReport(StorageState.KEY_UNREADABLE))!!
        assertTrue(outOfReachAndEmpty.startsWith("Saved servers cannot be opened right now: Android's keystore is not handing over their key."))
        assertTrue(outOfReachAndEmpty.contains("Nothing new can be saved until the key is back."))

        val gone = PrivacyReport.serverListNotice(StorageReport(StorageState.KEY_LOST, unreadableServers = 1))!!
        assertEquals(
            "1 saved server can no longer be opened: the key is gone. Nothing new can be saved until a new key is made in Settings, Privacy Center.",
            gone
        )
        assertEquals(
            "The key for saved servers is gone. Nothing new can be saved until a new key is made in Settings, Privacy Center.",
            PrivacyReport.serverListNotice(StorageReport(StorageState.KEY_LOST))
        )

        // The key is fine and some rows are damaged: they are missing, and adding works.
        val damaged = PrivacyReport.serverListNotice(StorageReport(StorageState.ENCRYPTED, KeyProtection.SECURE_HARDWARE, unreadableServers = 2))!!
        assertEquals("2 saved servers cannot be opened and are not listed. See Settings, Privacy Center.", damaged)
        assertFalse(damaged.contains("Nothing new can be saved"))
        assertEquals(
            "1 saved server cannot be opened and is not listed. See Settings, Privacy Center.",
            PrivacyReport.serverListNotice(StorageReport(StorageState.ENCRYPTED, KeyProtection.SECURE_HARDWARE, unreadableServers = 1))
        )
    }

    @Test
    fun `the traffic log row describes the build it is in`() {
        val release = rows(inputs().copy(coreLogAllowed = false)).getValue("traffic_log")
        assertEquals(CheckState.OFF, release.state)
        assertTrue(release.detail.contains("switched off completely"))
        assertFalse("a release build must not mention a system log it never writes to", release.detail.contains("system log"))

        val debug = rows(inputs().copy(coreLogAllowed = true)).getValue("traffic_log")
        assertEquals(CheckState.OFF, debug.state)
        assertTrue(debug.detail.contains("debug build"))
        assertTrue(debug.detail.contains("system log"))
    }

    @Test
    fun `VPN mode opens no local port and proxy mode says which ports are open`() {
        assertEquals("None", rows(inputs()).getValue("local_port").value)
        val proxy = rows(inputs(settings = AppSettingsState(tunMode = false))).getValue("local_port")
        assertEquals("Open", proxy.value)
        assertTrue(proxy.detail.contains("127.0.0.1:10808"))
        assertTrue(proxy.detail.contains("127.0.0.1:10809"))
    }

    // ------------------------------------------------------------ modes

    @Test
    fun `a new install starts in maximum privacy and lookups are one step from it`() {
        val defaults = AppSettingsState()
        assertEquals(SecurityMode.MAXIMUM_PRIVACY, SecurityModes.of(defaults))
        assertTrue(SecurityModes.weakenings(defaults).isEmpty())
        assertTrue(SecurityModes.conveniences(defaults).isEmpty())
        assertTrue(SecurityModes.changesForMaximum(defaults).isEmpty())
        assertEquals("maximum privacy has nothing to change on a new install", defaults, SecurityModes.applyMaximum(defaults))

        // Turning online lookups on is a convenience: one step down, and one step back.
        val withLookups = defaults.copy(onlineLookups = true)
        assertEquals(SecurityMode.EVERYDAY, SecurityModes.of(withLookups))
        assertEquals(listOf("Online lookups are on."), SecurityModes.conveniences(withLookups))
        assertEquals(listOf("Turn off online lookups"), SecurityModes.changesForMaximum(withLookups))
        assertEquals(defaults, SecurityModes.applyMaximum(withLookups))
    }

    @Test
    fun `maximum privacy undoes every weakening and convenience and says so first`() {
        val loose = AppSettingsState(
            tunMode = false,
            rootMode = true,
            allowPlainHttpSubscriptions = true,
            mirrorsEnabled = true,
            perAppProxyEnabled = true,
            bypassSelectedApps = true,
            splitExcludeApps = setOf("a"),
            routingMode = AppSettingsState.ROUTING_BYPASS_LAN,
            onlineLookups = true,
            usageHistoryEnabled = true
        )
        assertEquals(SecurityMode.ADVANCED, SecurityModes.of(loose))
        assertEquals(4, SecurityModes.weakenings(loose).size)
        assertEquals(4, SecurityModes.conveniences(loose).size)
        val announced = SecurityModes.changesForMaximum(loose)
        assertEquals(8, announced.size)
        assertTrue("erasing history is announced", announced.any { it.contains("erase") })

        val max = SecurityModes.applyMaximum(loose)
        assertEquals(SecurityMode.MAXIMUM_PRIVACY, SecurityModes.of(max))
        assertTrue(max.tunMode)
        assertFalse(max.rootMode)
        assertFalse(max.perAppProxyEnabled)
        assertEquals("the user's app list is kept for later", setOf("a"), max.splitExcludeApps)
    }

    @Test
    fun `maximum privacy claims only what the settings establish`() {
        val summary = SecurityMode.MAXIMUM_PRIVACY.summary
        // The app keeps itself out of the tunnel, so "everything" would be untrue.
        assertFalse(summary.contains("Everything", ignoreCase = true))
        assertTrue(summary.contains("every other app"))
        assertTrue(summary.contains("The app's own requests, such as subscription updates, go outside the tunnel."))
        // The kill switch belongs to Android and is reported in its own row, never implied by the mode.
        assertFalse(summary.contains("kill switch", ignoreCase = true))
        assertFalse(summary.contains("block", ignoreCase = true))
    }

    @Test
    fun `the lookups row names every service behind the switch`() {
        val on = rows(inputs(settings = AppSettingsState(onlineLookups = true))).getValue("lookups")
        (PrivacySwitches.ADDRESS_LOOKUP_HOSTS + PrivacySwitches.SPEED_TEST_HOSTS).forEach { host ->
            assertTrue("$host should be named", on.detail.contains(host))
        }
        assertTrue(on.detail.contains("through servers being ranked"))

        val off = rows(inputs(settings = AppSettingsState(onlineLookups = false))).getValue("lookups")
        assertEquals(CheckState.OFF, off.state)
        assertTrue(off.detail.contains("runs no speed tests"))
    }

    @Test
    fun `a mode never hides a server that does not encrypt`() {
        val max = SecurityModes.applyMaximum(AppSettingsState())
        assertEquals(SecurityMode.MAXIMUM_PRIVACY, SecurityModes.of(max))

        assertNull(SecurityModes.serverCaveat(null))
        assertNull(SecurityModes.serverCaveat(encryptedServer))
        assertTrue(SecurityModes.serverCaveat(plainServer)!!.contains("does not encrypt the tunnel"))

        assertEquals("Maximum privacy", SecurityModes.summaryLine(max, encryptedServer))
        assertEquals("Maximum privacy", SecurityModes.summaryLine(max, null))
        assertEquals("Maximum privacy · server not encrypted", SecurityModes.summaryLine(max, plainServer))
        assertEquals(
            "Everyday protection · server not encrypted",
            SecurityModes.summaryLine(AppSettingsState(onlineLookups = true), plainServer)
        )
    }

    @Test
    fun `everyday protection removes only what weakens the tunnel`() {
        val loose = AppSettingsState(tunMode = false, allowPlainHttpSubscriptions = true, usageHistoryEnabled = true, onlineLookups = true)
        val everyday = SecurityModes.applyEveryday(loose)
        assertEquals(SecurityMode.EVERYDAY, SecurityModes.of(everyday))
        assertTrue(everyday.usageHistoryEnabled)
        assertTrue(everyday.onlineLookups)
        assertTrue(SecurityModes.weakenings(everyday).isEmpty())
    }
}
