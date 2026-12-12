package com.tqhyg.vrlauncher.ui

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.tqhyg.vrlauncher.data.VrPreferences

/**
 * Launcher entry point:
 * - First launch: opens OnboardingActivity to grant privilege (Root/Shizuku) and permissions.
 * - Subsequent launches: enters VrSpaceActivity directly.
 */
class MainEntryActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = VrPreferences(this)
        val target = if (prefs.onboardingCompleted) {
            VrSpaceActivity::class.java
        } else {
            OnboardingActivity::class.java
        }
        startActivity(Intent(this, target))
        finish()
    }
}
