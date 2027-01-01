package com.nothing.vpn.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle

// ClipDescription.EXTRA_IS_SENSITIVE, which only has a name from Android 13. Older versions ignore it.
private const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"

/**
 * Copies text that can hold credentials: a server link carries its password or account ID, and
 * a subscription link usually carries an access token.
 *
 * Marking the clip sensitive keeps Android from showing its contents in the clipboard preview.
 */
internal fun copySecret(context: Context, label: String, text: String) {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    val clip = ClipData.newPlainText(label, text)
    clip.description.extras = PersistableBundle().apply { putBoolean(EXTRA_IS_SENSITIVE, true) }
    manager.setPrimaryClip(clip)
}
