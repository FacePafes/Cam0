// SPDX-License-Identifier: GPL-3.0-only
package org.cam0.app

import android.content.Context
import android.content.SharedPreferences

/**
 * Cam0's own user tweakable settings as one free form block of text,
 * one "key = value" per line (like an ini file with no sections) i personally
 * believe in full user autonomy and this is the best approach to achieve this without
 * requiring recompiling, in future a Gui mode and a text based mode may be implimented but the default will always be text config style.
 *
 * configs are just numeric ids. 0 is settings, only global keys live there
 * (right now active_profile and pipeline) and it can never be deleted.
 * positive ids are profiles. 1 is default, seeded from [DEFAULT_CONFIG_TEXT]
 * on a fresh install and deletable like any other non zero id, as long as
 * one config is left after the delete.
 *
 * active profile is active_profile inside config 0. image getters read that
 * profile, never settings. config text stays numeric, words are just ui
 * labels, never stored.
 *
 * the one time migration moves old image keys from config 0 into 1, fills
 * missing global keys, appends new profile keys, and dont recreate a profile
 * the user deleted.
 */
object ConfigStore {

    private const val PREFS_NAME = "cam0_config_store"
    private const val KEY_RAW_CONFIG = "raw_config"
    private const val KEY_INITIALIZED = "configs_initialized"
    private const val KEY_SETTINGS_GLOBAL_KEYS_ADDED = "settings_global_keys_added"
    private const val KEY_PROFILE_KEYS_ADDED = "profile_keys_added"

    const val SETTINGS_CONFIG_ID = 0
    const val DEFAULT_CONFIG_ID = 1

    private const val CONFIG_KEY_PREFIX = "config_"

    private const val KEY_ACTIVE_PROFILE = "active_profile"
    private const val KEY_PIPELINE = "pipeline"

    private const val KEY_BRIGHTNESS = "brightness"
    private const val KEY_BRIGHTNESS_BIAS = "brightness_bias"
    private const val KEY_SATURATION = "saturation"
    private const val KEY_WB_RED = "wb_red"
    private const val KEY_WB_GREEN = "wb_green"
    private const val KEY_WB_BLUE = "wb_blue"
    private const val KEY_S_CURVE = "s_curve"
    private const val KEY_SHARPEN = "sharpen"
    private const val KEY_SHARPEN_RADIUS = "sharpen_radius"
    private const val KEY_FLASH_MODE = "flash_mode"

    private const val KEY_CONTRAST = "contrast"
    private const val KEY_HUE_DEG = "hue_deg"
    private const val KEY_TINT_R = "tint_r"
    private const val KEY_TINT_G = "tint_g"
    private const val KEY_TINT_B = "tint_b"
    private const val KEY_SHADOWS = "shadows"
    private const val KEY_HIGHLIGHTS = "highlights"
    private const val KEY_VIGNETTE = "vignette"
    private const val KEY_EXPOSURE_EV = "exposure_ev"
    private const val KEY_FOCUS_FLAGS = "focus_flags"
    private const val KEY_FOCUS_CANCEL_S = "focus_cancel_s"
    private const val KEY_ZOOM_START = "zoom_start"
    private const val KEY_CAPTURE_MODE = "capture_mode"
    private const val KEY_CAPTURE_JPEG = "capture_jpeg"
    private const val KEY_SAVE_JPEG = "save_jpeg"
    private const val KEY_ASPECT = "aspect"
    private const val KEY_CAMERA_FACING = "camera_facing"
    private const val KEY_CLARITY = "clarity"
    private const val KEY_LOCAL_TONE_MAP = "local_tone_map"
    private const val KEY_DENOISE_SOFT = "denoise_soft"

    private const val DEFAULT_ACTIVE_PROFILE = 1
    private const val DEFAULT_PIPELINE = 1f

    // brightness is the alpha term of Pixel_out = alpha*Pixel_in
    // + beta, brightness_bias is the beta term. 1.0/0.0 is
    // the identity for that pair.
    private const val DEFAULT_BRIGHTNESS = 1.0f
    private const val DEFAULT_BRIGHTNESS_BIAS = 0f
    private const val DEFAULT_SATURATION = 1.0f
    // Per channel white balance gains: 1.0 = neutral.
    private const val DEFAULT_WB_RED = 1.0f
    private const val DEFAULT_WB_GREEN = 1.0f
    private const val DEFAULT_WB_BLUE = 1.0f
    // 0.35 i like.
    private const val DEFAULT_S_CURVE_STRENGTH = 0.35f
    private const val DEFAULT_SHARPEN_AMOUNT = 0.6f
    private const val DEFAULT_SHARPEN_RADIUS = 2f
    private const val DEFAULT_FLASH_MODE = 0

    // new options are neutral, shipped look stays the same
    private const val DEFAULT_CONTRAST = 1f
    private const val DEFAULT_HUE_DEG = 0f
    private const val DEFAULT_TINT = 0f
    private const val DEFAULT_SHADOWS = 0f
    private const val DEFAULT_HIGHLIGHTS = 0f
    private const val DEFAULT_VIGNETTE = 0f
    private const val DEFAULT_EXPOSURE_EV = 0f
    private const val DEFAULT_FOCUS_FLAGS = 3
    private const val DEFAULT_FOCUS_CANCEL_S = 3
    private const val DEFAULT_ZOOM_START = 1f
    private const val DEFAULT_CAPTURE_MODE = 0
    private const val DEFAULT_CAPTURE_JPEG = 95
    private const val DEFAULT_SAVE_JPEG = 92
    private const val DEFAULT_ASPECT = 0
    private const val DEFAULT_CAMERA_FACING = 0
    private const val DEFAULT_CLARITY = 0f
    private const val DEFAULT_LOCAL_TONE_MAP = 0f
    private const val DEFAULT_DENOISE_SOFT = 0f

    // the exact shipped image values. new neutral keys get appended below
    // by the options layer, these nine lines never change meaning
    const val DEFAULT_CONFIG_TEXT =
        "brightness = 1.0\n" +
            "brightness_bias = 0\n" +
            "saturation = 1.0\n" +
            "wb_red = 1.0\n" +
            "wb_green = 1.0\n" +
            "wb_blue = 1.0\n" +
            "s_curve = 0.35\n" +
            "sharpen = 0.6\n" +
            "sharpen_radius = 2\n" +
            "flash_mode = 0\n" +
            "contrast = 1.0\n" +
            "hue_deg = 0\n" +
            "tint_r = 0\n" +
            "tint_g = 0\n" +
            "tint_b = 0\n" +
            "shadows = 0.0\n" +
            "highlights = 0.0\n" +
            "vignette = 0.0\n" +
            "exposure_ev = 0.0\n" +
            "focus_flags = 3\n" +
            "focus_cancel_s = 3\n" +
            "zoom_start = 1.0\n" +
            "capture_mode = 0\n" +
            "capture_jpeg = 95\n" +
            "save_jpeg = 92\n" +
            "aspect = 0\n" +
            "camera_facing = 0\n" +
            "clarity = 0.0\n" +
            "local_tone_map = 0.0\n" +
            "denoise_soft = 0.0"

    const val SETTINGS_CONFIG_TEXT = "active_profile = 1\npipeline = 1"

    // every key that belongs in a profile, used when cleaning old config 0
    // during migration so profile keys dont linger in global config
    private val PROFILE_KEYS = DEFAULT_CONFIG_TEXT.lines().mapNotNull(::settingKey).toSet()

    /**
     * seeds config 1 once and migrates old single config installs once
     * markers are separate so a deleted profile is not
     * silently recreated, old installs still get the global keys
     */
    fun ensureInitialized(context: Context) {
        val prefs = prefs(context)
        var editor = prefs.edit()
        // seed only while migration is pending and there is no
        // profile. reading actual state also recovers from
        // a process killed mid migration, where the old code
        // set KEY_INITIALIZED before either stage landed
        val seedDefaultConfig = !prefs.getBoolean(KEY_SETTINGS_GLOBAL_KEYS_ADDED, false) &&
            configIdsIn(prefs) == setOf(SETTINGS_CONFIG_ID)

        if (!prefs.getBoolean(KEY_SETTINGS_GLOBAL_KEYS_ADDED, false)) {
            migrateGlobalSettings(prefs, editor, seedDefaultConfig)
            editor.putBoolean(KEY_SETTINGS_GLOBAL_KEYS_ADDED, true)
            // profile key pass reads prefs directly, so make
            // the new profile visible before it runs
            editor.apply()
            editor = prefs.edit()
        }
        if (!prefs.getBoolean(KEY_PROFILE_KEYS_ADDED, false)) {
            migrateProfileKeys(prefs, editor, seedDefaultConfig)
            editor.putBoolean(KEY_PROFILE_KEYS_ADDED, true)
            editor.apply()
            editor = prefs.edit()
        }
        // only mark migration done after both stages land
        if (!prefs.getBoolean(KEY_INITIALIZED, false)) {
            editor.putBoolean(KEY_INITIALIZED, true)
            editor.apply()
        }
    }

    /** every config id, including undeletable 0 */
    fun listConfigIds(context: Context): List<Int> {
        val ids = mutableSetOf(SETTINGS_CONFIG_ID)
        for (key in prefs(context).all.keys) {
            if (!key.startsWith(CONFIG_KEY_PREFIX)) continue
            val id = key.removePrefix(CONFIG_KEY_PREFIX).toIntOrNull() ?: continue
            if (id > SETTINGS_CONFIG_ID) ids.add(id)
        }
        return ids.sorted()
    }

    fun getConfig(context: Context, id: Int): String {
        if (id == SETTINGS_CONFIG_ID) {
            return prefs(context).getString(KEY_RAW_CONFIG, SETTINGS_CONFIG_TEXT)
                ?: SETTINGS_CONFIG_TEXT
        }
        return prefs(context).getString(configKey(id), DEFAULT_CONFIG_TEXT) ?: DEFAULT_CONFIG_TEXT
    }

    fun setConfig(context: Context, id: Int, text: String) {
        val key = if (id == SETTINGS_CONFIG_ID) KEY_RAW_CONFIG else configKey(id)
        prefs(context).edit().putString(key, text).apply()
    }

    /** next free profile id, shipped text. also used when flash needs a profile */
    fun createConfig(context: Context): Int {
        val id = (listConfigIds(context).maxOrNull() ?: SETTINGS_CONFIG_ID) + 1
        setConfig(context, id, DEFAULT_CONFIG_TEXT)
        return id
    }

    /**
     * deletes [id] unless it is settings. 0 can never go
     * so it is the fallback when no profile is selected. if
     * the deleted one was active, config 0 gets a new active_profile
     * in the same prefs commit
     */
    fun deleteConfig(context: Context, id: Int): Boolean {
        if (id == SETTINGS_CONFIG_ID) return false
        val ids = listConfigIds(context)
        if (!ids.contains(id)) return false

        val wasActive = getActiveProfile(context) == id
        val remainingIds = ids.filter { it != id }
        val fallback = if (remainingIds.contains(DEFAULT_ACTIVE_PROFILE)) {
            DEFAULT_ACTIVE_PROFILE
        } else {
            SETTINGS_CONFIG_ID
        }
        val settingsText = if (wasActive) {
            replaceSettingText(
                getConfig(context, SETTINGS_CONFIG_ID),
                KEY_ACTIVE_PROFILE,
                fallback.toString()
            )
        } else {
            null
        }

        val editor = prefs(context).edit().remove(configKey(id))
        if (settingsText != null) editor.putString(KEY_RAW_CONFIG, settingsText)
        editor.apply()
        return true
    }

    /**
     * reads active_profile from config 0. bad values fall back to 1 if
     * it exists, otherwise 0 (shipped defaults, no saved profile)
     */
    fun getActiveProfile(context: Context): Int {
        val stored = parseLines(getConfig(context, SETTINGS_CONFIG_ID))[KEY_ACTIVE_PROFILE]?.toIntOrNull()
        val ids = listConfigIds(context)
        return when {
            stored != null && ids.contains(stored) -> stored
            ids.contains(DEFAULT_ACTIVE_PROFILE) -> DEFAULT_ACTIVE_PROFILE
            else -> SETTINGS_CONFIG_ID
        }
    }

    /** writes active_profile into 0 and returns what stuck */
    fun setActiveProfile(context: Context, id: Int): Int {
        val ids = listConfigIds(context)
        val effective = when {
            ids.contains(id) -> id
            ids.contains(DEFAULT_ACTIVE_PROFILE) -> DEFAULT_ACTIVE_PROFILE
            else -> SETTINGS_CONFIG_ID
        }
        val updated = replaceSettingText(
            getConfig(context, SETTINGS_CONFIG_ID),
            KEY_ACTIVE_PROFILE,
            effective.toString()
        )
        setConfig(context, SETTINGS_CONFIG_ID, updated)
        return effective
    }

    /** pipeline 1 is on, 0 is off. anything else falls back to 1 */
    fun isPipelineEnabled(context: Context): Boolean {
        val raw = finiteValue(parseLines(getConfig(context, SETTINGS_CONFIG_ID))[KEY_PIPELINE])
            ?: DEFAULT_PIPELINE
        return raw > 0f
    }

    fun setPipelineEnabled(context: Context, enabled: Boolean): Boolean {
        val value = if (enabled) 1 else 0
        val updated = replaceSettingText(
            getConfig(context, SETTINGS_CONFIG_ID),
            KEY_PIPELINE,
            value.toString()
        )
        setConfig(context, SETTINGS_CONFIG_ID, updated)
        return enabled
    }

    /** old name for the raw settings config (0), not the active profile */
    fun getRawConfig(context: Context): String = getConfig(context, SETTINGS_CONFIG_ID)

    /** old name, saves still go to settings config */
    fun setRawConfig(context: Context, text: String) = setConfig(context, SETTINGS_CONFIG_ID, text)

    /** writes shipped text into the selected config only */
    fun resetConfig(context: Context, id: Int) {
        val text = if (id == SETTINGS_CONFIG_ID) SETTINGS_CONFIG_TEXT else DEFAULT_CONFIG_TEXT
        setConfig(context, id, text)
    }

    fun getBrightness(context: Context): Float = parsedValue(context, KEY_BRIGHTNESS, DEFAULT_BRIGHTNESS)

    fun getBrightnessBias(context: Context): Float =
        parsedValue(context, KEY_BRIGHTNESS_BIAS, DEFAULT_BRIGHTNESS_BIAS).coerceIn(-255f, 255f)

    fun getSaturation(context: Context): Float = parsedValue(context, KEY_SATURATION, DEFAULT_SATURATION)

    fun getWhiteBalanceRed(context: Context): Float =
        parsedValue(context, KEY_WB_RED, DEFAULT_WB_RED).coerceIn(0f, 3f)

    fun getWhiteBalanceGreen(context: Context): Float =
        parsedValue(context, KEY_WB_GREEN, DEFAULT_WB_GREEN).coerceIn(0f, 3f)

    fun getWhiteBalanceBlue(context: Context): Float =
        parsedValue(context, KEY_WB_BLUE, DEFAULT_WB_BLUE).coerceIn(0f, 3f)

    fun getSCurveStrength(context: Context): Float =
        parsedValue(context, KEY_S_CURVE, DEFAULT_S_CURVE_STRENGTH).coerceIn(0f, 2f)

    fun getSharpenAmount(context: Context): Float =
        parsedValue(context, KEY_SHARPEN, DEFAULT_SHARPEN_AMOUNT).coerceIn(0f, 3f)

    fun getSharpenRadius(context: Context): Int =
        parsedValue(context, KEY_SHARPEN_RADIUS, DEFAULT_SHARPEN_RADIUS).coerceIn(1f, 8f).toInt()

    /** 0 off, 1 auto, 2 on */
    fun getFlashMode(context: Context): Int =
        finiteValue(parseLines(activeProfileText(context))[KEY_FLASH_MODE])
            ?.coerceIn(0f, 2f)?.toInt() ?: DEFAULT_FLASH_MODE

    /** linear contrast around mid grey, 0..3 (1 unchanged) */
    fun getContrast(context: Context): Float =
        parsedFloat(context, KEY_CONTRAST, DEFAULT_CONTRAST, 0f, 3f)

    /** hue in degrees, minus 180 to 180, folded into the colour matrix */
    fun getHueDegrees(context: Context): Float =
        parsedFloat(context, KEY_HUE_DEG, DEFAULT_HUE_DEG, -180f, 180f)

    /** additive per channel byte offsets, minus 255 to 255, next to brightness_bias */
    fun getTintRed(context: Context): Float =
        parsedFloat(context, KEY_TINT_R, DEFAULT_TINT, -255f, 255f)

    fun getTintGreen(context: Context): Float =
        parsedFloat(context, KEY_TINT_G, DEFAULT_TINT, -255f, 255f)

    fun getTintBlue(context: Context): Float =
        parsedFloat(context, KEY_TINT_B, DEFAULT_TINT, -255f, 255f)

    /** toe/shoulder shaping in the s curve lut, minus 1 to 1 (0 unchanged) */
    fun getShadows(context: Context): Float =
        parsedFloat(context, KEY_SHADOWS, DEFAULT_SHADOWS, -1f, 1f)

    fun getHighlights(context: Context): Float =
        parsedFloat(context, KEY_HIGHLIGHTS, DEFAULT_HIGHLIGHTS, -1f, 1f)

    /** radial darkening, 0..1.5 (0 unchanged) */
    fun getVignette(context: Context): Float =
        parsedFloat(context, KEY_VIGNETTE, DEFAULT_VIGNETTE, 0f, 1.5f)

    /** exposure compensation in ev, minus 10 to 10 (0 unchanged) */
    fun getExposureEv(context: Context): Float =
        parsedFloat(context, KEY_EXPOSURE_EV, DEFAULT_EXPOSURE_EV, -10f, 10f)

    /** bitmask 1 af, 2 ae, 4 awb; 0 falls back to af in the camera layer */
    fun getFocusFlags(context: Context): Int =
        parsedInt(context, KEY_FOCUS_FLAGS, DEFAULT_FOCUS_FLAGS, 0, 7)

    /** tap to focus metering auto cancel, 1..60 seconds */
    fun getFocusCancelSeconds(context: Context): Int =
        parsedInt(context, KEY_FOCUS_CANCEL_S, DEFAULT_FOCUS_CANCEL_S, 1, 60)

    /** zoom ratio on bind, 0.1..20, clamped to camera range */
    fun getZoomStart(context: Context): Float =
        parsedFloat(context, KEY_ZOOM_START, DEFAULT_ZOOM_START, 0.1f, 20f)

    /** 0 latency, 1 quality, 2 zsl */
    fun getCaptureMode(context: Context): Int =
        parsedInt(context, KEY_CAPTURE_MODE, DEFAULT_CAPTURE_MODE, 0, 2)

    /** camera jpeg quality, 1..100 */
    fun getCaptureJpeg(context: Context): Int =
        parsedInt(context, KEY_CAPTURE_JPEG, DEFAULT_CAPTURE_JPEG, 1, 100)

    /** saved jpeg quality, 1..100 */
    fun getSaveJpeg(context: Context): Int =
        parsedInt(context, KEY_SAVE_JPEG, DEFAULT_SAVE_JPEG, 1, 100)

    /** 0 sensor default, 1 4:3, 2 16:9, 3 1:1 */
    fun getAspect(context: Context): Int =
        parsedInt(context, KEY_ASPECT, DEFAULT_ASPECT, 0, 3)

    /** 0 back, 1 front if the device has one */
    fun getCameraFacing(context: Context): Int =
        parsedInt(context, KEY_CAMERA_FACING, DEFAULT_CAMERA_FACING, 0, 1)

    /** wider radius unsharp pass, 0..2 (0 skipped) */
    fun getClarity(context: Context): Float =
        parsedFloat(context, KEY_CLARITY, DEFAULT_CLARITY, 0f, 2f)

    /** local luminance contrast, 0..1 (0 skipped) */
    fun getLocalToneMap(context: Context): Float =
        parsedFloat(context, KEY_LOCAL_TONE_MAP, DEFAULT_LOCAL_TONE_MAP, 0f, 1f)

    /** edge aware 3x3 denoise, 0..1 (0 skipped) */
    fun getDenoiseSoft(context: Context): Float =
        parsedFloat(context, KEY_DENOISE_SOFT, DEFAULT_DENOISE_SOFT, 0f, 1f)

    /** writes one number into the active profile, never touches 0 */
    fun setActiveProfileValue(context: Context, key: String, value: String): Boolean {
        val id = getActiveProfile(context)
        if (id == SETTINGS_CONFIG_ID) return false
        val updated = replaceSettingText(getConfig(context, id), key, value)
        setConfig(context, id, updated)
        return true
    }

    @Deprecated("Use getActiveProfile(); active_config is no longer used.")
    fun getActiveConfig(context: Context): Int = getActiveProfile(context)

    @Deprecated("Use setActiveProfile(); active_config is no longer used.")
    fun setActiveConfig(context: Context, id: Int): Int = setActiveProfile(context, id)

    private fun configKey(id: Int) = "$CONFIG_KEY_PREFIX$id"

    private fun settingKey(line: String): String? {
        val separatorIndex = line.indexOf('=')
        if (separatorIndex <= 0) return null
        val key = line.substring(0, separatorIndex).trim().lowercase()
        return key.takeIf { it.isNotEmpty() }
    }

    private fun isProfileKeyLine(line: String): Boolean {
        val key = settingKey(line) ?: return false
        return PROFILE_KEYS.contains(key)
    }

    private fun parseLines(text: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        for (line in text.lines()) {
            val key = settingKey(line) ?: continue
            val value = line.substring(line.indexOf('=') + 1).trim()
            if (value.isNotEmpty()) {
                result[key] = value
            }
        }
        return result
    }

    private fun finiteValue(raw: String?): Float? {
        val value = raw?.toFloatOrNull() ?: return null
        return if (value.isFinite()) value else null
    }

    private fun activeProfileText(context: Context): String {
        val id = getActiveProfile(context)
        return if (id == SETTINGS_CONFIG_ID) DEFAULT_CONFIG_TEXT else getConfig(context, id)
    }

    private fun parsedValue(context: Context, key: String, default: Float): Float {
        val raw = finiteValue(parseLines(activeProfileText(context))[key]) ?: return default
        return raw.coerceIn(-Float.MAX_VALUE, Float.MAX_VALUE)
    }

    private fun parsedFloat(context: Context, key: String, default: Float, min: Float, max: Float): Float =
        parsedValue(context, key, default).coerceIn(min, max)

    private fun parsedInt(context: Context, key: String, default: Int, min: Int, max: Int): Int =
        finiteValue(parseLines(activeProfileText(context))[key])
            ?.coerceIn(min.toFloat(), max.toFloat())?.toInt() ?: default

    private fun configIdsIn(prefs: SharedPreferences): Set<Int> {
        val ids = mutableSetOf(SETTINGS_CONFIG_ID)
        for (key in prefs.all.keys) {
            if (!key.startsWith(CONFIG_KEY_PREFIX)) continue
            val id = key.removePrefix(CONFIG_KEY_PREFIX).toIntOrNull() ?: continue
            if (id > SETTINGS_CONFIG_ID) ids.add(id)
        }
        return ids
    }

    private fun appendLines(text: String, lines: Collection<String>): String {
        val base = if (text.isEmpty()) emptyList() else text.lines()
        val trailingNewline = text.endsWith("\n")
        return (base + lines).joinToString("\n") + if (trailingNewline) "\n" else ""
    }

    private fun normalizeImageLine(line: String, shippedDefaults: Map<String, String>): String {
        val separatorIndex = line.indexOf('=')
        val originalKey = line.substring(0, separatorIndex).trim()
        val value = line.substring(separatorIndex + 1).trim()
        val numericDefault = shippedDefaults[originalKey.lowercase()]
        return if (finiteValue(value) == null && numericDefault != null) {
            "$originalKey = $numericDefault"
        } else {
            line
        }
    }

    /** replaces a key in place, drops dupes, leaves everything else alone */
    private fun replaceSettingText(text: String, key: String, value: String): String {
        val targetKey = key.lowercase()
        val source = if (text.isEmpty()) emptyList() else text.lines()
        val trailingNewline = text.endsWith("\n")
        val result = mutableListOf<String>()
        var replaced = false

        for (line in source) {
            if (settingKey(line) == targetKey) {
                if (!replaced) {
                    result.add("$key = $value")
                    replaced = true
                }
            } else {
                result.add(line)
            }
        }
        if (!replaced) result.add("$key = $value")

        return result.joinToString("\n") + if (trailingNewline && result.isNotEmpty()) "\n" else ""
    }

    private fun migrateGlobalSettings(
        prefs: SharedPreferences,
        editor: SharedPreferences.Editor,
        seedDefaultConfig: Boolean
    ) {
        val settingsText = prefs.getString(KEY_RAW_CONFIG, null).orEmpty()
        val settingsLines = if (settingsText.isEmpty()) emptyList() else settingsText.lines()

        // read the users old values before seeding config 1
        // otherwise the seed has every key and the real values get
        // dropped as already there then stripped from 0
        val shippedDefaults = parseLines(DEFAULT_CONFIG_TEXT)
        val legacyValues = settingsLines
            .filter { isProfileKeyLine(it) }
            .map { normalizeImageLine(it, shippedDefaults) }
            .associateBy { settingKey(it)!! }

        var defaultText = prefs.getString(configKey(DEFAULT_CONFIG_ID), null)
        var defaultTextChanged = false
        if (defaultText == null && seedDefaultConfig) {
            defaultText = DEFAULT_CONFIG_TEXT
            defaultTextChanged = true
        }

        if (defaultText != null && legacyValues.isNotEmpty()) {
            var merged: String = defaultText
            for ((key, line) in legacyValues) {
                merged = replaceSettingText(merged, key, line.substringAfter('=').trim())
            }
            if (merged != defaultText) {
                defaultText = merged
                defaultTextChanged = true
            }
        }

        if (defaultTextChanged && defaultText != null) {
            editor.putString(configKey(DEFAULT_CONFIG_ID), defaultText)
        }

        var migratedSettings = if (settingsLines.any { isProfileKeyLine(it) }) {
            settingsLines.filterNot { isProfileKeyLine(it) }.joinToString("\n")
        } else {
            settingsText
        }

        val availableIds = configIdsIn(prefs).toMutableSet()
        if (defaultText != null || seedDefaultConfig) availableIds.add(DEFAULT_CONFIG_ID)

        val preferredProfile = if (availableIds.contains(DEFAULT_ACTIVE_PROFILE)) {
            DEFAULT_ACTIVE_PROFILE
        } else {
            SETTINGS_CONFIG_ID
        }

        val storedProfile = parseLines(migratedSettings)[KEY_ACTIVE_PROFILE]?.toIntOrNull()
        if (storedProfile == null || !availableIds.contains(storedProfile)) {
            migratedSettings = replaceSettingText(
                migratedSettings,
                KEY_ACTIVE_PROFILE,
                preferredProfile.toString()
            )
        }
        if (finiteValue(parseLines(migratedSettings)[KEY_PIPELINE]) == null) {
            migratedSettings = replaceSettingText(
                migratedSettings,
                KEY_PIPELINE,
                DEFAULT_PIPELINE.toInt().toString()
            )
        }

        editor.putString(KEY_RAW_CONFIG, migratedSettings)
    }

    /** appends new profile keys to every profile, keeps user text */
    private fun migrateProfileKeys(
        prefs: SharedPreferences,
        editor: SharedPreferences.Editor,
        seedDefaultConfig: Boolean
    ) {
        val ids = configIdsIn(prefs).toMutableSet()
        if (seedDefaultConfig) ids.add(DEFAULT_CONFIG_ID)
        val defaultLines = DEFAULT_CONFIG_TEXT.lines().filter { settingKey(it) != null }
        for (id in ids) {
            if (id == SETTINGS_CONFIG_ID) continue
            var text = prefs.getString(configKey(id), null)
            if (text == null && id == DEFAULT_CONFIG_ID && seedDefaultConfig) {
                text = DEFAULT_CONFIG_TEXT
            }
            if (text == null) continue
            val existingKeys = parseLines(text).keys
            val additions = defaultLines.filterNot { settingKey(it) in existingKeys }
            if (additions.isNotEmpty()) {
                editor.putString(configKey(id), appendLines(text, additions))
            }
        }
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
