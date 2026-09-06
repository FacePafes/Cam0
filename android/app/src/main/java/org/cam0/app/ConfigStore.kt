// SPDX-License-Identifier: GPL-3.0-only
package org.cam0.app

import android.content.Context

/**
 * Cam0's own user tweakable settings as one free form block of text,
 * one "key = value" per line (like an ini file with no sections) i personally
 * believe in full user autonomy and this is the best approach to achieve this without
 * requiring recompiling, in future a Gui mode and a text based mode may be implimented but the default will always be text config style.
 *
 * "Shipped defaults" are the values a fresh install starts with,
 * resetToDefaults puts everything back to exactly that text, a emergence escape if you will.
 */
object ConfigStore {

    private const val PREFS_NAME = "cam0_config_store"
    private const val KEY_RAW_CONFIG = "raw_config"

    private const val KEY_BRIGHTNESS = "brightness"
    private const val KEY_BRIGHTNESS_BIAS = "brightness_bias"
    private const val KEY_SATURATION = "saturation"
    private const val KEY_WB_RED = "wb_red"
    private const val KEY_WB_GREEN = "wb_green"
    private const val KEY_WB_BLUE = "wb_blue"
    private const val KEY_S_CURVE = "s_curve"
    private const val KEY_SHARPEN = "sharpen"
    private const val KEY_SHARPEN_RADIUS = "sharpen_radius"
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

    // The exact shipped text...
    const val DEFAULT_CONFIG_TEXT =
        "brightness = 1.0\n" +
            "brightness_bias = 0\n" +
            "saturation = 1.0\n" +
            "wb_red = 1.0\n" +
            "wb_green = 1.0\n" +
            "wb_blue = 1.0\n" +
            "s_curve = 0.35\n" +
            "sharpen = 0.6\n" +
            "sharpen_radius = 2"

    fun getRawConfig(context: Context): String =
        prefs(context).getString(KEY_RAW_CONFIG, DEFAULT_CONFIG_TEXT) ?: DEFAULT_CONFIG_TEXT

    fun setRawConfig(context: Context, text: String) {
        prefs(context).edit().putString(KEY_RAW_CONFIG, text).apply()
    }

    /** Wipes the stored override, back to what a fresh install has. */
    fun resetToDefaults(context: Context) {
        prefs(context).edit().clear().apply()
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

    private fun parseLines(text: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        for (line in text.lines()) {
            val separatorIndex = line.indexOf('=')
            if (separatorIndex <= 0) continue
            val key = line.substring(0, separatorIndex).trim().lowercase()
            val value = line.substring(separatorIndex + 1).trim()
            if (key.isNotEmpty() && value.isNotEmpty()) {
                result[key] = value
            }
        }
        return result
    }

    private fun parsedValue(context: Context, key: String, default: Float): Float {
        val raw = parseLines(getRawConfig(context))[key] ?: return default
        return raw.toFloatOrNull() ?: default
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}