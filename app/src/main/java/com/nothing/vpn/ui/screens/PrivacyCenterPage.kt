package com.nothing.vpn.ui.screens

import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nothing.vpn.BuildConfig
import com.nothing.vpn.data.AppSettingsState
import com.nothing.vpn.data.ServerEntity
import com.nothing.vpn.data.StorageReport
import com.nothing.vpn.ui.components.NothingAlert
import com.nothing.vpn.ui.components.NothingAlertKind
import com.nothing.vpn.ui.components.NothingDottedDivider
import com.nothing.vpn.ui.components.NothingIcons
import com.nothing.vpn.ui.components.NothingSwitch
import com.nothing.vpn.ui.theme.NothingError
import com.nothing.vpn.ui.theme.NothingInk
import com.nothing.vpn.ui.theme.NothingInkSecondary
import com.nothing.vpn.ui.theme.NothingLineHeight
import com.nothing.vpn.ui.theme.NothingMonoFamily
import com.nothing.vpn.ui.theme.NothingRadius
import com.nothing.vpn.ui.theme.NothingSizes
import com.nothing.vpn.ui.theme.NothingSpace
import com.nothing.vpn.ui.theme.NothingSuccess
import com.nothing.vpn.ui.theme.NothingText
import com.nothing.vpn.ui.theme.NothingTracking
import com.nothing.vpn.ui.theme.NothingType
import com.nothing.vpn.ui.theme.NothingWarning
import com.nothing.vpn.vpn.CheckState
import com.nothing.vpn.vpn.ExitCheck
import com.nothing.vpn.vpn.NetworkIdentity
import com.nothing.vpn.vpn.PrivacyAction
import com.nothing.vpn.vpn.PrivacyInputs
import com.nothing.vpn.vpn.PrivacyReport
import com.nothing.vpn.vpn.PrivacyRow
import com.nothing.vpn.vpn.PrivacyToggle
import com.nothing.vpn.vpn.ProfileTone
import com.nothing.vpn.vpn.SecurityMode
import com.nothing.vpn.vpn.SecurityModes
import com.nothing.vpn.vpn.ServerCryptoProfile
import com.nothing.vpn.vpn.ServerCryptoProfiles
import com.nothing.vpn.vpn.TunnelEncryption
import com.nothing.vpn.vpn.XrayVpnService
import kotlinx.coroutines.delay

@Composable
private fun toneColor(tone: ProfileTone): Color = when (tone) {
    ProfileTone.GOOD -> NothingSuccess
    ProfileTone.NEUTRAL -> NothingInkSecondary
    ProfileTone.WARNING -> NothingWarning
    ProfileTone.BAD -> NothingError
}

@Composable
internal fun MicroText(text: String, modifier: Modifier = Modifier, color: Color = NothingInkSecondary) {
    Text(
        text = text,
        fontFamily = NothingMonoFamily,
        fontSize = NothingType.Micro,
        letterSpacing = NothingTracking.Micro,
        lineHeight = NothingLineHeight.Micro,
        color = color,
        modifier = modifier
    )
}

/**
 * The Privacy Center: every protection, its state, and how the app knows.
 *
 * All wording comes from [PrivacyReport]; this file only draws it.
 */
@Composable
internal fun PrivacyCenterPage(
    settings: AppSettingsState,
    server: ServerEntity?,
    serverConfigJson: String?,
    exitCheck: ExitCheck,
    storage: StorageReport?,
    onUpdateSettings: ((AppSettingsState) -> AppSettingsState) -> Unit,
    onRunExitCheck: () -> Unit,
    onRemoveUnreadable: () -> Unit,
    onRetryStorageKey: () -> Unit,
    onOpenSystemVpnSettings: () -> Unit,
    onOpenSplitTunneling: () -> Unit,
    onOpenServerProfile: () -> Unit
) {
    val ctx = LocalContext.current
    val connected by XrayVpnService.isServiceRunning.collectAsStateWithLifecycle()
    val androidReport by XrayVpnService.androidReport.collectAsStateWithLifecycle()
    val privateDns = rememberPrivateDnsActive()

    // Android's answer can change while the user is away in system settings, and a test result
    // ages, so the page is rebuilt when it comes back to the front and every few seconds.
    var tick by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                XrayVpnService.refreshAndroidReport()
                tick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(connected) { XrayVpnService.refreshAndroidReport() }
    LaunchedEffect(Unit) {
        while (true) {
            delay(5_000)
            tick++
        }
    }

    val sections = remember(settings, connected, androidReport, server, serverConfigJson, exitCheck, privateDns, storage, tick) {
        PrivacyReport.build(
            PrivacyInputs(
                settings = settings,
                connected = connected,
                androidReport = androidReport,
                sdkInt = Build.VERSION.SDK_INT,
                server = server,
                serverConfigJson = serverConfigJson,
                exitCheck = exitCheck,
                networkKey = NetworkIdentity.current(ctx),
                strictPrivateDns = privateDns,
                storage = storage
            )
        )
    }

    FeatureHero(NothingIcons.Shield)
    Spacer(Modifier.height(NothingSpace.Md))
    DetailDescription(
        "What protects you right now, and how the app knows. \"On\" means a protection is switched on. " +
            "Only a row marked \"Tested by the app\" was actually checked."
    )

    SecurityModeCard(
        settings = settings,
        serverCaveat = remember(server?.id, server?.rawConfigJson, server?.shareUri, serverConfigJson) {
            SecurityModes.serverCaveat(server, serverConfigJson)
        },
        onUpdateSettings = onUpdateSettings
    )

    var confirmEraseHistory by remember { mutableStateOf(false) }
    var confirmRemoveUnreadable by remember { mutableStateOf(false) }
    sections.forEach { section ->
        SettingsSectionHeader(section.title)
        FeatureCard(contentPadding = 0.dp) {
            section.rows.forEachIndexed { index, row ->
                // Removing unreadable servers cannot be undone, so that row asks first too.
                val removing = row.action == PrivacyAction.REMOVE_UNREADABLE || row.action == PrivacyAction.RESET_STORAGE_KEY
                PrivacyRowView(
                    row = row,
                    confirming = (row.toggle == PrivacyToggle.USAGE_HISTORY && confirmEraseHistory) ||
                        (removing && confirmRemoveUnreadable),
                    confirmLabel = when (row.action) {
                        PrivacyAction.REMOVE_UNREADABLE -> "Remove for good"
                        PrivacyAction.RESET_STORAGE_KEY -> "Make a new key"
                        else -> "Erase and turn off"
                    },
                    onToggle = { on ->
                        when (row.toggle) {
                            PrivacyToggle.ONLINE_LOOKUPS -> onUpdateSettings { it.copy(onlineLookups = on) }
                            PrivacyToggle.PLAIN_HTTP_SUBSCRIPTIONS ->
                                onUpdateSettings { it.copy(allowPlainHttpSubscriptions = on) }
                            // Switching history off erases it, so that one asks first.
                            PrivacyToggle.USAGE_HISTORY ->
                                if (on) onUpdateSettings { it.copy(usageHistoryEnabled = true) } else confirmEraseHistory = true
                            null -> Unit
                        }
                    },
                    onConfirm = {
                        if (removing) {
                            confirmRemoveUnreadable = false
                            onRemoveUnreadable()
                        } else {
                            confirmEraseHistory = false
                            onUpdateSettings { it.copy(usageHistoryEnabled = false) }
                        }
                    },
                    onCancel = {
                        confirmEraseHistory = false
                        confirmRemoveUnreadable = false
                    },
                    onAction = {
                        when (row.action) {
                            PrivacyAction.OPEN_VPN_SETTINGS -> onOpenSystemVpnSettings()
                            PrivacyAction.OPEN_SPLIT_TUNNELING -> onOpenSplitTunneling()
                            PrivacyAction.OPEN_SERVER_PROFILE -> onOpenServerProfile()
                            PrivacyAction.RUN_EXIT_CHECK -> onRunExitCheck()
                            PrivacyAction.REMOVE_UNREADABLE, PrivacyAction.RESET_STORAGE_KEY -> confirmRemoveUnreadable = true
                            PrivacyAction.RETRY_STORAGE_KEY -> onRetryStorageKey()
                            null -> Unit
                        }
                    }
                )
                if (index < section.rows.lastIndex) NothingDottedDivider()
            }
        }
    }

    FeatureCaption(
        "Nothing VPN cannot see what your server's operator does with your traffic, and no app can promise that. " +
            "Use servers run by people you trust."
    )
}

@Composable
private fun SecurityModeCard(
    settings: AppSettingsState,
    serverCaveat: String?,
    onUpdateSettings: ((AppSettingsState) -> AppSettingsState) -> Unit
) {
    val mode = SecurityModes.of(settings)
    val weakenings = SecurityModes.weakenings(settings)
    val conveniences = SecurityModes.conveniences(settings)
    var confirming by remember(mode) { mutableStateOf(false) }

    FeatureCard(modifier = Modifier.padding(vertical = NothingSpace.Sm).testTag("privacy_mode_card")) {
        MicroText("YOUR SETTINGS")
        Spacer(Modifier.height(NothingSpace.Xs))
        Text(
            text = mode.title,
            style = NothingText.Heading,
            color = when (mode) {
                // Green means nothing is left to do, which is not true while the server is the weak point.
                SecurityMode.MAXIMUM_PRIVACY -> if (serverCaveat == null) NothingSuccess else NothingInk
                SecurityMode.EVERYDAY -> NothingInk
                SecurityMode.ADVANCED -> NothingWarning
            },
            modifier = Modifier.testTag("privacy_mode_title").semantics { heading() }
        )
        Spacer(Modifier.height(NothingSpace.Xs))
        MicroText(mode.summary)

        if (serverCaveat != null) {
            Spacer(Modifier.height(NothingSpace.Md))
            NothingAlert(
                kind = NothingAlertKind.Error,
                text = serverCaveat,
                modifier = Modifier.testTag("privacy_mode_server_caveat")
            )
        }

        if (weakenings.isNotEmpty()) {
            Spacer(Modifier.height(NothingSpace.Md))
            weakenings.forEach { ModeBullet(it, NothingWarning) }
        }
        if (conveniences.isNotEmpty()) {
            Spacer(Modifier.height(NothingSpace.Md))
            conveniences.forEach { ModeBullet(it, NothingInkSecondary) }
        }

        when {
            mode == SecurityMode.MAXIMUM_PRIVACY -> {
                Spacer(Modifier.height(NothingSpace.Md))
                MicroText(
                    "Android's kill switch is a system setting the app cannot turn on for you. " +
                        "The first row below shows what Android reports."
                )
            }
            confirming -> {
                Spacer(Modifier.height(NothingSpace.Md))
                MicroText("MAXIMUM PRIVACY WILL:", color = NothingInk)
                Spacer(Modifier.height(NothingSpace.Xs))
                SecurityModes.changesForMaximum(settings).forEach { ModeBullet(it, NothingInk) }
                Spacer(Modifier.height(NothingSpace.Md))
                Row(horizontalArrangement = Arrangement.spacedBy(NothingSpace.Sm)) {
                    FeatureButton(
                        label = "Apply",
                        onClick = {
                            confirming = false
                            onUpdateSettings(SecurityModes::applyMaximum)
                        },
                        modifier = Modifier.weight(1f),
                        testTag = "btn_apply_max_privacy"
                    )
                    FeatureButton(
                        label = "Cancel",
                        onClick = { confirming = false },
                        modifier = Modifier.weight(1f),
                        primary = false,
                        testTag = "btn_cancel_max_privacy"
                    )
                }
            }
            else -> {
                Spacer(Modifier.height(NothingSpace.Md))
                FeatureButton(
                    label = "Switch to maximum privacy",
                    onClick = { confirming = true },
                    modifier = Modifier.fillMaxWidth(),
                    testTag = "btn_max_privacy"
                )
                if (mode == SecurityMode.ADVANCED) {
                    Spacer(Modifier.height(NothingSpace.Sm))
                    FeatureButton(
                        label = "Restore everyday protection",
                        onClick = { onUpdateSettings(SecurityModes::applyEveryday) },
                        modifier = Modifier.fillMaxWidth(),
                        primary = false,
                        testTag = "btn_everyday_protection"
                    )
                }
            }
        }
    }
}

@Composable
private fun ModeBullet(text: String, color: Color) {
    Row(modifier = Modifier.padding(vertical = 2.dp)) {
        MicroText("•", color = color)
        Spacer(Modifier.width(NothingSpace.Sm))
        MicroText(text, color = color, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun PrivacyRowView(
    row: PrivacyRow,
    confirming: Boolean,
    confirmLabel: String,
    onToggle: (Boolean) -> Unit,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    onAction: () -> Unit
) {
    val tone = toneColor(row.tone)
    val checked = row.state == CheckState.ENABLED
    Column(modifier = Modifier.fillMaxWidth().testTag("privacy_row_${row.id}")) {
        // The title, its state and the switch are one control for a screen reader.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (row.toggle != null) {
                        Modifier
                            .clickable(role = Role.Switch) { onToggle(!checked) }
                            .semantics { stateDescription = row.value }
                            .testTag("privacy_switch_${row.id}")
                    } else {
                        Modifier.semantics(mergeDescendants = true) { }
                    }
                )
                .heightIn(min = NothingSizes.SettingRowMin)
                .padding(start = NothingSpace.Lg, end = NothingSpace.Lg, top = NothingSpace.Md),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = row.title, style = NothingText.Body, color = NothingInk)
                Spacer(Modifier.height(NothingSpace.Xs))
                MicroText(
                    text = row.value.uppercase(),
                    color = tone,
                    modifier = Modifier.testTag("privacy_state_${row.id}")
                )
            }
            if (row.toggle != null) {
                Spacer(Modifier.width(NothingSpace.Md))
                NothingSwitch(checked = checked, onCheckedChange = onToggle)
            }
        }

        MicroText(
            text = row.detail,
            modifier = Modifier.padding(horizontal = NothingSpace.Lg, vertical = NothingSpace.Sm)
        )

        if (confirming) {
            Row(
                modifier = Modifier.padding(horizontal = NothingSpace.Lg).padding(bottom = NothingSpace.Sm),
                horizontalArrangement = Arrangement.spacedBy(NothingSpace.Sm)
            ) {
                FeatureButton(
                    label = confirmLabel,
                    onClick = onConfirm,
                    modifier = Modifier.weight(1f),
                    testTag = "btn_confirm_${row.id}"
                )
                FeatureButton(
                    label = "Keep",
                    onClick = onCancel,
                    modifier = Modifier.weight(1f),
                    primary = false,
                    testTag = "btn_cancel_${row.id}"
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = NothingSpace.Lg, end = NothingSpace.Sm, bottom = NothingSpace.Sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            MicroText(
                text = row.evidenceLabel.uppercase(),
                modifier = Modifier.weight(1f).testTag("privacy_evidence_${row.id}")
            )
            val action = row.action
            if (action != null) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .clip(RoundedCornerShape(NothingRadius.Sm))
                        .clickable(role = Role.Button, onClick = onAction)
                        .heightIn(min = NothingSizes.Control)
                        .padding(horizontal = NothingSpace.Sm)
                        .semantics { contentDescription = "${action.label}, ${row.title}" }
                        .testTag("privacy_action_${row.id}")
                ) {
                    Text(text = action.label.uppercase(), style = NothingText.ButtonSmall, color = NothingInk)
                }
            } else {
                Spacer(Modifier.height(NothingSpace.Sm))
            }
        }
    }
}

/** The cryptographic profile of one server, read from its configuration. */
@Composable
internal fun ServerProfilePage(server: ServerEntity?, serverConfigJson: String?) {
    FeatureHero(NothingIcons.Lock)
    Spacer(Modifier.height(NothingSpace.Md))

    if (server == null) {
        DetailDescription("No server is selected. Pick a server to see how its link is protected.")
        return
    }
    val profile: ServerCryptoProfile = remember(server.id, server.rawConfigJson, server.shareUri, serverConfigJson) {
        ServerCryptoProfiles.of(server, serverConfigJson)
    }

    MicroText(
        text = listOf(server.countryName, server.host).filter { it.isNotBlank() }.joinToString(" · ").uppercase(),
        modifier = Modifier.padding(start = NothingSpace.Xxs)
    )
    Spacer(Modifier.height(NothingSpace.Xs))
    Text(
        text = profile.headline,
        style = NothingText.Heading,
        color = when (profile.encryption) {
            TunnelEncryption.ENCRYPTED -> if (profile.warnings.isEmpty()) NothingSuccess else NothingInk
            TunnelEncryption.NOT_ENCRYPTED -> NothingError
            TunnelEncryption.UNKNOWN -> NothingWarning
        },
        modifier = Modifier
            .padding(start = NothingSpace.Xxs, bottom = NothingSpace.Sm)
            .testTag("server_profile_headline")
            .semantics { heading() }
    )

    profile.warnings.forEach { warning ->
        NothingAlert(
            kind = if (profile.encryption == TunnelEncryption.NOT_ENCRYPTED) NothingAlertKind.Error else NothingAlertKind.Warning,
            text = warning,
            modifier = Modifier.padding(vertical = NothingSpace.Xs)
        )
    }

    if (profile.rows.isNotEmpty()) {
        Spacer(Modifier.height(NothingSpace.Sm))
        FeatureCard(contentPadding = 0.dp) {
            profile.rows.forEachIndexed { index, row ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics(mergeDescendants = true) { }
                        .padding(horizontal = NothingSpace.Lg, vertical = NothingSpace.Md)
                ) {
                    MicroText(row.label.uppercase())
                    Spacer(Modifier.height(NothingSpace.Xs))
                    Text(
                        text = row.value,
                        style = NothingText.Body,
                        color = if (row.tone == ProfileTone.NEUTRAL) NothingInk else toneColor(row.tone)
                    )
                }
                if (index < profile.rows.lastIndex) NothingDottedDivider()
            }
        }
    }

    profile.notes.forEach { note ->
        NothingAlert(kind = NothingAlertKind.Info, text = note, modifier = Modifier.padding(vertical = NothingSpace.Xs))
    }

    FeatureCaption(ServerCryptoProfile.SCOPE_NOTE)
    FeatureCaption("Checked against the bundled Xray core, ${BuildConfig.LIBV2RAY_VERSION}.")
}
