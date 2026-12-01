// SPDX-License-Identifier: GPL-3.0-only
package org.cam0.app

import android.app.AlertDialog
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.ComponentActivity

/**
 * Very bare bones settings screen, reached via the "..." button on the camera screen.
 *
 * tabs only pick which config gets edited. 0 is settings and
 * permanent. positive ids are profiles, camera uses active_profile from
 * 0, so switching tabs dont switch the look
 */
class SettingsActivity : ComponentActivity() {

    private lateinit var configInput: EditText
    private lateinit var tabsRow: LinearLayout
    private var selectedTab: Int = ConfigStore.SETTINGS_CONFIG_ID

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        ConfigStore.ensureInitialized(this)

        configInput = findViewById(R.id.settings_config_input)
        tabsRow = findViewById(R.id.settings_config_tabs)

        selectedTab = savedInstanceState?.getInt(STATE_ACTIVE_CONFIG, ConfigStore.SETTINGS_CONFIG_ID)
            ?: ConfigStore.SETTINGS_CONFIG_ID
        if (selectedTab !in ConfigStore.listConfigIds(this)) {
            selectedTab = ConfigStore.SETTINGS_CONFIG_ID
        }

        renderTabs()
        render()

        findViewById<Button>(R.id.settings_save_button).setOnClickListener { saveAndClose() }
        findViewById<Button>(R.id.settings_reset_button).setOnClickListener { confirmReset() }
        findViewById<Button>(R.id.settings_delete_button).setOnClickListener { confirmDelete() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(STATE_ACTIVE_CONFIG, selectedTab)
        super.onSaveInstanceState(outState)
    }

    private fun renderTabs() {
        tabsRow.removeAllViews()
        for (id in ConfigStore.listConfigIds(this)) {
            val label = when (id) {
                ConfigStore.SETTINGS_CONFIG_ID -> getString(R.string.settings_tab_settings)
                ConfigStore.DEFAULT_CONFIG_ID -> getString(R.string.settings_tab_default)
                else -> getString(R.string.settings_tab_config, id)
            }
            val tab = Button(this).apply {
                text = label
                isAllCaps = false
                setTextColor(Color.WHITE)
                setBackgroundColor(
                    if (id == selectedTab) Color.rgb(64, 64, 64) else Color.rgb(32, 32, 32)
                )
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    selectedTab = id
                    renderTabs()
                    render()
                }
            }
            tabsRow.addView(tab)
        }
    }

    private fun render() {
        configInput.setText(ConfigStore.getConfig(this, selectedTab))
        findViewById<Button>(R.id.settings_delete_button).visibility =
            if (selectedTab == ConfigStore.SETTINGS_CONFIG_ID) View.GONE else View.VISIBLE
    }

    private fun saveAndClose() {
        val text = configInput.text.toString()
        val seenKeys = HashSet<String>()
        val numericOnly = text.lines().all { line ->
            if (line.isBlank()) {
                true
            } else {
                val separator = line.indexOf('=')
                if (separator <= 0) {
                    false
                } else {
                    val key = line.substring(0, separator).trim().lowercase()
                    val finite = line.substring(separator + 1).trim().toFloatOrNull()?.isFinite() == true
                    // dupes would silently become last one wins, so dont save them
                    finite && seenKeys.add(key)
                }
            }
        }
        if (!numericOnly) {
            Toast.makeText(this, R.string.settings_numeric_required, Toast.LENGTH_LONG).show()
            return
        }
        ConfigStore.setConfig(this, selectedTab, text)
        Toast.makeText(this, R.string.settings_saved, Toast.LENGTH_SHORT).show()
        finish()
    }

    /** destructive so it asks first, only the selected config is touched */
    private fun confirmReset() {
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_reset_confirm_title)
            .setMessage(R.string.settings_reset_confirm_message)
            .setPositiveButton(R.string.settings_reset_confirm_button) { _, _ -> resetSelectedTab() }
            .setNegativeButton(R.string.cancel_button, null)
            .show()
    }

    private fun resetSelectedTab() {
        ConfigStore.resetConfig(this, selectedTab)
        configInput.setText(ConfigStore.getConfig(this, selectedTab))
        Toast.makeText(this, R.string.settings_reset_done, Toast.LENGTH_SHORT).show()
    }

    /** 0 has no delete button, any other id can go if one config survives */
    private fun confirmDelete() {
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_delete_confirm_title)
            .setMessage(R.string.settings_delete_confirm_message)
            .setPositiveButton(R.string.settings_delete_confirm_button) { _, _ ->
                if (ConfigStore.deleteConfig(this@SettingsActivity, selectedTab)) {
                    selectedTab = ConfigStore.SETTINGS_CONFIG_ID
                    renderTabs()
                    render()
                    Toast.makeText(this@SettingsActivity, R.string.settings_deleted, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(R.string.cancel_button, null)
            .show()
    }

    private companion object {
        const val STATE_ACTIVE_CONFIG = "state_active_config"
    }
}
