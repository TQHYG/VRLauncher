package com.tqhyg.vrlauncher.xposed

/**
 * Shared IPC contract between the LSPosed system_server Toast hook and VRLauncher.
 */
object VrToastContract {
    const val VR_LAUNCHER_PACKAGE = "com.tqhyg.vrlauncher"

    const val ACTION_VR_TOAST = "com.tqhyg.vrlauncher.ACTION_VR_TOAST"
    const val EXTRA_PACKAGE = "pkg"
    const val EXTRA_TEXT = "text"
    const val EXTRA_DURATION = "duration"
    const val EXTRA_IS_CUSTOM = "is_custom"

    /**
     * Settings.Global key holding an epoch-ms lease timestamp until which VRLauncher's
     * VR space is actively running in the foreground.
     * 0 or expired timestamp => hook passes all Toasts through untouched.
     */
    const val SETTINGS_KEY_ACTIVE_UNTIL = "vrlauncher_vr_active_until"

    /**
     * Settings.Global key written by the system_server hook when initialized,
     * allowing VRLauncher's 2D Onboarding/Settings UI to display hook activation status.
     */
    const val SETTINGS_KEY_HOOK_ACTIVE_TS = "vrlauncher_xposed_toast_hook_ts"

    /** Lease duration written by VRLauncher and renewed every LEASE_RENEW_INTERVAL_MS. */
    const val LEASE_DURATION_MS = 15_000L
    const val LEASE_RENEW_INTERVAL_MS = 5_000L
}
