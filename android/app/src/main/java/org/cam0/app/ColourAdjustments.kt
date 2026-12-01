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
    val whiteBalanceBlue: Float,
    // defaults keep anything constructed directly on the shipped look
    val contrast: Float = 1f,
    val hueDegrees: Float = 0f,
    val tintRed: Float = 0f,
    val tintGreen: Float = 0f,
    val tintBlue: Float = 0f
) {
    companion object {
        fun from(context: Context): LinearAdjustments = LinearAdjustments(
            brightness = ConfigStore.getBrightness(context),
            brightnessBias = ConfigStore.getBrightnessBias(context),
            saturation = ConfigStore.getSaturation(context),
            whiteBalanceRed = ConfigStore.getWhiteBalanceRed(context),
            whiteBalanceGreen = ConfigStore.getWhiteBalanceGreen(context),
            whiteBalanceBlue = ConfigStore.getWhiteBalanceBlue(context),
            contrast = ConfigStore.getContrast(context),
            hueDegrees = ConfigStore.getHueDegrees(context),
            tintRed = ConfigStore.getTintRed(context),
            tintGreen = ConfigStore.getTintGreen(context),
            tintBlue = ConfigStore.getTintBlue(context)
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
        // tints are additive byte offsets in the same terms as brightness_bias
        val biasR = bias + adjustments.tintRed.coerceIn(-255f, 255f)
        val biasG = bias + adjustments.tintGreen.coerceIn(-255f, 255f)
        val biasB = bias + adjustments.tintBlue.coerceIn(-255f, 255f)
        val result = ColorMatrix(
            floatArrayOf(
                kr, 0f, 0f, 0f, biasR,
                0f, kg, 0f, 0f, biasG,
                0f, 0f, kb, 0f, biasB,
                0f, 0f, 0f, 1f, 0f
            )
        )
        val saturationMatrix = ColorMatrix().apply { setSaturation(adjustments.saturation.coerceIn(0f, 3f)) }
        result.postConcat(saturationMatrix)

        val hue = adjustments.hueDegrees.coerceIn(-180f, 180f)
        if (hue != 0f) {
            result.postConcat(ColorMatrix().apply { setRotate(0, hue) })
        }
        val contrast = adjustments.contrast.coerceIn(0f, 3f)
        if (contrast != 1f) {
            // linear contrast around mid grey. 1.0 is identity so
            // the shipped look gets no extra matrix
            val translate = 128f * (1f - contrast)
            result.postConcat(
                ColorMatrix(
                    floatArrayOf(
                        contrast, 0f, 0f, 0f, translate,
                        0f, contrast, 0f, 0f, translate,
                        0f, 0f, contrast, 0f, translate,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            )
        }
        return result
    }

    private fun previewMatrix(adjustments: LinearAdjustments, sCurveStrength: Float): ColorMatrix {
        val result = baseMatrix(adjustments)
        val contrastFactor = (1f + sCurveStrength).coerceIn(1f, 4f)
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
     * 20 floats from Android's ColorMatrix, for the native capture path
     * [adjustments] has contrast/hue/tint too, so this is the full
     * colour stage, s curve and pixel passes stay native
     */
    fun captureMatrix(adjustments: LinearAdjustments): FloatArray = baseMatrix(adjustments).getArray()

    /**
     * Puts adjustments into a new bitmap. Purposefully leaving the
     * tone curve/sharpening to PhotoEnhancer.kt, used by the fallback path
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