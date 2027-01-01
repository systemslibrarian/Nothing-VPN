package com.nothing.vpn.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.nothing.vpn.data.ThirdPartyNotices
import com.nothing.vpn.ui.components.NothingDottedDivider
import com.nothing.vpn.ui.components.NothingIcons
import com.nothing.vpn.ui.theme.NothingInk
import com.nothing.vpn.ui.theme.NothingInkSecondary
import com.nothing.vpn.ui.theme.NothingSizes
import com.nothing.vpn.ui.theme.NothingSpace
import com.nothing.vpn.ui.theme.NothingText

/** The notices for everything bundled with the app. Works offline: nothing here needs a network. */
@Composable
internal fun ThirdPartyNoticesPage(onOpenUrl: (String) -> Unit) {
    DetailDescription(
        "Nothing VPN is built on other people's work. These are the projects bundled inside the app and the " +
            "licences they are shared under. Tap one to open its source."
    )
    Spacer(Modifier.height(NothingSpace.Md))
    FeatureCard(contentPadding = 0.dp) {
        ThirdPartyNotices.ALL.forEachIndexed { index, notice ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = NothingSizes.SettingRowMin)
                    .clickable(role = Role.Button) { onOpenUrl(notice.url) }
                    .semantics(mergeDescendants = true) {
                        contentDescription = "${notice.name}, ${notice.license}. ${notice.use} Opens in browser."
                    }
                    .padding(horizontal = NothingSpace.Lg, vertical = NothingSpace.Md)
                    .testTag("notice_$index"),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(notice.name, style = NothingText.Body, color = NothingInk)
                    Spacer(Modifier.height(NothingSpace.Xs))
                    MicroText(notice.license.uppercase())
                    Spacer(Modifier.height(NothingSpace.Xs))
                    Text(notice.use, style = NothingText.Small, color = NothingInkSecondary)
                }
                Icon(
                    imageVector = NothingIcons.OpenInNew,
                    contentDescription = null,
                    tint = NothingInkSecondary,
                    modifier = Modifier.padding(start = NothingSpace.Sm).size(NothingSizes.IconSm)
                )
            }
            if (index < ThirdPartyNotices.ALL.lastIndex) NothingDottedDivider()
        }
    }
    Spacer(Modifier.height(NothingSpace.Md))
    FeatureCaption("The full licence texts are in each project's repository.")
}
