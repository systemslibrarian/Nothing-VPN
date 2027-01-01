package com.nothing.vpn.data

/**
 * The user's privacy choices, readable from anywhere in the process without a Context.
 *
 * Every switch starts in its most private position and only changes when settings are loaded or
 * saved (see [VpnPreferencesStore]), so a code path that runs before settings are read can never
 * be more permissive than the user asked for.
 */
object PrivacySwitches {

    /**
     * Third-party services the app can ask for the device's public IP address and for the
     * location of a server.
     */
    val ADDRESS_LOOKUP_HOSTS: Set<String> = setOf("ipwho.is", "ipapi.co", "api.ip.sb")

    /** Where the speed test downloads its file from, directly and through a server being ranked. */
    val SPEED_TEST_HOSTS: Set<String> = setOf("speed.cloudflare.com")

    /**
     * Every host behind the Online lookups switch. [com.nothing.vpn.vpn.NetworkPolicy] refuses a
     * request to any of them while the switch is off, whichever code makes it and whether it goes
     * out directly or through a server.
     */
    val LOOKUP_HOSTS: Set<String> = ADDRESS_LOOKUP_HOSTS + SPEED_TEST_HOSTS

    /** Automatic requests to [LOOKUP_HOSTS] are allowed. */
    @Volatile
    var onlineLookups: Boolean = false
        private set

    /** Connection history and data totals may be written to storage. */
    @Volatile
    var usageHistory: Boolean = false
        private set

    /** Subscriptions may be downloaded over unencrypted HTTP. */
    @Volatile
    var plainHttpSubscriptions: Boolean = false
        private set

    fun apply(settings: AppSettingsState) {
        onlineLookups = settings.onlineLookups
        usageHistory = settings.usageHistoryEnabled
        plainHttpSubscriptions = settings.allowPlainHttpSubscriptions
    }
}
