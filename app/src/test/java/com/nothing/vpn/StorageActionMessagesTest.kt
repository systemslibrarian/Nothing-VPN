package com.nothing.vpn

import com.nothing.vpn.data.Removal
import com.nothing.vpn.data.StorageState
import com.nothing.vpn.ui.VpnViewModel
import com.nothing.vpn.ui.bannerMillis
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

    @Test
    fun `when nothing can be saved the app says which trouble it is and what to do about it`() {
        val outOfReach = VpnViewModel.storageBlockedMessage(StorageState.KEY_UNREADABLE)
        assertTrue(outOfReach.startsWith("Android's keystore is not handing over the key for your saved servers"))
        assertTrue(outOfReach.endsWith("Try again in a moment, or see Privacy Center."))
        assertFalse("a key that may come back is not called gone", outOfReach.contains("gone"))

        val gone = VpnViewModel.storageBlockedMessage(StorageState.KEY_LOST)
        assertTrue(gone.startsWith("The key for your saved servers is gone"))
        assertTrue("waiting does not help, so it names the way out", gone.endsWith("Make a new key in Settings, under Privacy Center."))
        assertFalse(gone.contains("Try again"))
    }

    @Test
    fun `after the list is cleared the app says so, and says when some servers stayed`() {
        assertEquals("All servers cleared", VpnViewModel.allClearedMessage(0))
        assertEquals(
            "All servers in the list cleared. 1 that cannot be opened was kept; see Privacy Center.",
            VpnViewModel.allClearedMessage(1)
        )
        assertEquals(
            "All servers in the list cleared. 3 that cannot be opened were kept; see Privacy Center.",
            VpnViewModel.allClearedMessage(3)
        )
    }

    @Test
    fun `a long message stays on screen long enough to be read`() {
        assertEquals("a short one stays as long as it always did", 2_400L, bannerMillis("Added NL"))
        assertEquals(2_400L, bannerMillis(""))
        val longOnes = listOf(
            VpnViewModel.storageBlockedMessage(StorageState.KEY_UNREADABLE),
            VpnViewModel.storageBlockedMessage(StorageState.KEY_LOST),
            VpnViewModel.allClearedMessage(3)
        )
        for (message in longOnes) {
            // Time to read it at twenty characters a second, which is an unhurried pace.
            assertTrue("$message: ${bannerMillis(message)} ms", bannerMillis(message) >= message.length * 50L)
        }
        assertEquals("and no message stays for ever", 9_000L, bannerMillis("x".repeat(5_000)))
        assertTrue(bannerMillis("x".repeat(60)) < bannerMillis("x".repeat(120)))
    }
}
