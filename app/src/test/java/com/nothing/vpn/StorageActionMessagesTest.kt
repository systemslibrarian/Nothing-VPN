package com.nothing.vpn

import com.nothing.vpn.data.Removal
import com.nothing.vpn.data.StorageState
import com.nothing.vpn.ui.VpnViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the app says after the user acts on saved servers that cannot be opened. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StorageActionMessagesTest {

    @Test
    fun `after a removal the app says what happened, and whether new servers are encrypted`() {
        assertEquals(
            "Nothing was removed. The key may still come back, and your saved servers with it.",
            VpnViewModel.removalMessage(Removal.Kept)
        )
        assertEquals(
            "Removed 1 item that could not be opened.",
            VpnViewModel.removalMessage(Removal.Done(1, StorageState.ENCRYPTED))
        )
        assertEquals(
            "Removed 4 items that could not be opened.",
            VpnViewModel.removalMessage(Removal.Done(4, StorageState.ENCRYPTED))
        )
        assertEquals("Done. New servers will be encrypted.", VpnViewModel.removalMessage(Removal.Done(0, StorageState.ENCRYPTED)))

        // It does not promise encryption that the keystore could not deliver.
        val notEncrypted = VpnViewModel.removalMessage(Removal.Done(4, StorageState.KEYSTORE_UNAVAILABLE))
        assertTrue(notEncrypted.startsWith("Removed 4 items that could not be opened."))
        assertTrue(notEncrypted.endsWith("so what you add is stored unencrypted."))
        assertFalse(VpnViewModel.removalMessage(Removal.Done(0, StorageState.KEYSTORE_UNAVAILABLE)).contains("will be encrypted"))
    }

    @Test
    fun `after asking the keystore again the app says what it answered`() {
        assertEquals(
            "The key is back. Your saved servers can be opened again.",
            VpnViewModel.keyRetryMessage(StorageState.ENCRYPTED)
        )
        assertEquals(
            "Still no key from Android's keystore. Nothing was changed.",
            VpnViewModel.keyRetryMessage(StorageState.KEY_UNREADABLE)
        )
        for (state in StorageState.values()) assertTrue(VpnViewModel.keyRetryMessage(state).isNotBlank())
    }
}
