// SPDX-License-Identifier: GPL-3.0-only
package org.cam0.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.view.View

data class LinearAdjustments(
    val brightness: Float,
    val brightnessBias: Float,
    val saturation: Float,
    val whiteBalanceRed: Float,
    val whiteBalanceGreen: Float,
    val whiteBalanceBlue: Float
) {
    companion object {
        fun from(context: Context): LinearAdjustments = LinearAdjustments(
            brightness = ConfigStore.getBrightness(context),
            brightnessBias = ConfigStore.getBrightnessBias(context),
            saturation = ConfigStore.getSaturation(context),
            whiteBalanceRed = ConfigStore.getWhiteBalanceRed(context),
            whiteBalanceGreen = ConfigStore.getWhiteBalanceGreen(context),
            whiteBalanceBlue = ConfigStore.getWhiteBalanceBlue(context)
        )
    }
}

object ColourAdjustments {

    private fun baseMatrix(adjustments: LinearAdjustments): ColorMatrix {
        val gain = adjustments.brightness.coerceIn(0f, 3f)
        val kr = gain * adjustments.whiteBalanceRed.coerceIn(0f, 3f)
        val kg = gain * adjustments.whiteBalanceGreen.coerceIn(0f, 3f)
        val kb = gain * adjustments.whiteBalanceBlue.coerceIn(0f, 3f)
        val bias = adjustments.brightnessBias.coerceIn(-255f, 255f)
        val result = ColorMatrix(
            floatArrayOf(
                kr, 0f, 0f, 0f, bias,
                0f, kg, 0f, 0f, bias,
                0f, 0f, kb, 0f, bias,
                0f, 0f, 0f, 1f, 0f
            )
        )
        val saturationMatrix = ColorMatrix().apply { setSaturation(adjustments.saturation.coerceIn(0f, 3f)) }
        result.postConcat(saturationMatrix)
        return result
    }

    private fun previewMatrix(adjustments: LinearAdjustments, sCurveStrength: Float): ColorMatrix {
        val result = baseMatrix(adjustments)
        val contrastFactor = (1f + sCurveStrength).coerceIn(1f, 3f)
        val translate = 128f * (1f - contrastFactor)
        val contrastMatrix = ColorMatrix(
            floatArrayOf(
                contrastFactor, 0f, 0f, 0f, translate,
                0f, contrastFactor, 0f, 0f, translate,
                0f, 0f, contrastFactor, 0f, translate,
                0f, 0f, 0f, 1f, 0f
            )
        )
        result.postConcat(contrastMatrix)
        return result
    }

    /** Applies adjustments to live virew, by a hardware layer. */
    fun applyToView(view: View, adjustments: LinearAdjustments, sCurveStrength: Float) {
        val paint = Paint().apply {
            colorFilter = ColorMatrixColorFilter(previewMatrix(adjustments, sCurveStrength))
        }
        view.setLayerType(View.LAYER_TYPE_HARDWARE, paint)
    }

    /**
     * Puts adjustments into a new bitmap. Purposefully leaving the
     * tone curve/sharpening to PhotoEnhancer.kt.
     */
    fun applyToBitmap(source: Bitmap, adjustments: LinearAdjustments): Bitmap {
        val output = Bitmap.createBitmap(source.width, source.height, source.config ?: Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(baseMatrix(adjustments))
        }
        canvas.drawBitmap(source, 0f, 0f, paint)
        return output
    }
}