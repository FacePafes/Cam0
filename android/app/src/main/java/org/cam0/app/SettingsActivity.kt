// SPDX-License-Identifier: GPL-3.0-only
package org.cam0.app

import android.app.AlertDialog
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.Toast
import androidx.activity.ComponentActivity

/**
 * Very bare bones settings screen, reached via the "..." button on the camera screen.
 */
class SettingsActivity : ComponentActivity() {

    private lateinit var configInput: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        configInput = findViewById(R.id.settings_config_input)
        configInput.setText(ConfigStore.getRawConfig(this))

        findViewById<Button>(R.id.settings_save_button).setOnClickListener { saveAndClose() }
        findViewById<Button>(R.id.settings_reset_button).setOnClickListener { confirmReset() }
    }

    private fun saveAndClose() {
        ConfigStore.setRawConfig(this, configInput.text.toString())
        Toast.makeText(this, R.string.settings_saved, Toast.LENGTH_SHORT).show()
        finish()
    }

    /** Destructive and can't be undone, so this asks twice the button itself, then this dont want to delete saves. */
    private fun confirmReset() {
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_reset_confirm_title)
            .setMessage(R.string.settings_reset_confirm_message)
            .setPositiveButton(R.string.settings_reset_confirm_button) { _, _ -> resetToDefaults() }
            .setNegativeButton(R.string.cancel_button, null)
            .show()
    }

    private fun resetToDefaults() {
        ConfigStore.resetToDefaults(this)
        configInput.setText(ConfigStore.getRawConfig(this))
        Toast.makeText(this, R.string.settings_reset_done, Toast.LENGTH_SHORT).show()
    }
}