// SPDX-License-Identifier: GPL-3.0-only
package org.cam0.app

import android.graphics.Bitmap
import kotlin.math.pow

/**
 * The two "OEM look" (still getting there) processing steps most phone cameras bake into
 * every shot an S-curve tone map for instant contrast/punch, and an
 * unsharp mask for edge crispness.
 *
 * Deliberately only applied to the captured photo, not the live
 * preview a per-pixel loop over every preview frame at 30-60fps would
 * need a GPU shader pipeline this app doesn't have [ColourAdjustments]
 * gives the live view a cheap contrast approximation instead, and this
 * does the real thing once, on the actual photo, right before it's saved.
 *
 * Each full resolution IntArray here is width*height*4 bytes on a
 * 12 megapixel photo, that's roughly around 48MB per buffer, so how many of these
 * are alive at once matters a lot on memory constrained devices.
 * [enhance] is written to need at most three the source pixels, one
 * horizontally blurred intermediate, and the final output see
 * [applyUnsharpMask]'s doc for how the naive four buffer version of
 * this was cut down to three.
 *
 * [enhance] takes the same nine floats as NativeBridge. native uses
 * all nine, this Kotlin fallback only does the s curve (including
 * shadows/highlights) and unsharp. vignette, clarity, local tone map
 * and denoise are native only and ignored here
 */
object PhotoEnhancer {

    /**
     * Runs both, in the order most camera pipelines do tone curve
     * first for overall contrast, then sharpening so the extra
     * contrast the curve added doesn't get softened back out by the
     * unsharp mask's own blur pass.
     *
     * Can throw OutOfMemoryError on a large photo under real memory
     * pressure deliberately left uncaught here rather than swallowed,
     * so the caller can decide how to degrade (eg. skip enhancement
     * entirely and save a plainer copy) rather than this object
     * silently producing a half processed result.
     */
    fun enhance(source: Bitmap, params: FloatArray): Bitmap {
        val sCurveStrength = param(params, 0, 0f)
        val sharpenAmount = param(params, 1, 0f)
        val sharpenRadius = param(params, 2, 2f).coerceIn(1f, 8f).toInt()
        val shadows = param(params, 3, 0f)
        val highlights = param(params, 4, 0f)
        // params 5..8 are native only
        // native edits source in place and returns it, callers must not
        // recycle it when it is the same bitmap
        if (NativeBridge.enhanceBitmapInPlace(source, params)) {
            return source
        }
        val width = source.width
        val height = source.height
        val pixels = IntArray(width * height)
        source.getPixels(pixels, 0, width, 0, 0, width, height)

        if (sCurveStrength > 0f || shadows != 0f || highlights != 0f) {
            applySCurve(pixels, sCurveStrength, shadows, highlights)
        }
        val output = if (sharpenAmount > 0f) {
            applyUnsharpMask(pixels, width, height, sharpenAmount, sharpenRadius)
        } else {
            pixels
        }

        val result = Bitmap.createBitmap(width, height, source.config ?: Bitmap.Config.ARGB_8888)
        result.setPixels(output, 0, width, 0, 0, width, height)
        return result
    }

    private fun param(params: FloatArray, index: Int, default: Float): Float =
        if (index < params.size && params[index].isFinite()) params[index] else default

    // ---- S-curve ----

    /**
     * Classic gamma based S-curve darkens shadows and brightens
     * highlights while pivoting around mid grey, leaving black/mid-grey/
     * white fixed so it reads as "more contrast", not "different
     * exposure". [strength] 0 = no change, higher = punchier.
     * [shadows]/[highlights] lift or cut toe/shoulder, both 0
     * leaves the lut bitwise alone. same formula in
     * photo_enhance.cpp so native and fallback agree
     */
    private fun applySCurve(pixels: IntArray, strength: Float, shadows: Float, highlights: Float) {
        val gamma = (1f + strength).coerceIn(1f, 4f)
        val toe = shadows.coerceIn(-1f, 1f) * 0.25f
        val shoulder = highlights.coerceIn(-1f, 1f) * 0.25f
        val lut = IntArray(256) { i ->
            val x = i / 255f
            val base = if (x < 0.5f) {
                0.5f * (2f * x).pow(gamma)
            } else {
                1f - 0.5f * (2f * (1f - x)).pow(gamma)
            }
            val y = base + toe * (1f - x) * (1f - x) + shoulder * x * x
            (y.coerceIn(0f, 1f) * 255f).toInt()
        }
        for (i in pixels.indices) {
            val p = pixels[i]
            val a = p ushr 24 and 0xFF
            val r = lut[p ushr 16 and 0xFF]
            val g = lut[p ushr 8 and 0xFF]
            val b = lut[p and 0xFF]
            pixels[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    // ---- Unsharp mask ----

    /**
     * result = original + amount * (original - blurred), the standard
     * unsharp mask formula. The naive way to compute this needs FOUR
     * full size buffers alive at once pixels (original), a
     * horizontally blurred intermediate, a fully (horizontal+vertical)
     * blurred image, and the final sharpened output. The vertical blur
     * pass and the "subtract from original, boost, clamp" step are
     * fused into one traversal here instead, [boxBlurVerticalPassAndSharpen]
     * writes the finished sharpened pixel directly rather than a
     * "blurred" value that a separate loop would then need to diff
     * against [pixels] cutting the buffer count to three.
     */
    private fun applyUnsharpMask(pixels: IntArray, width: Int, height: Int, amount: Float, radius: Int): IntArray {
        val horizontal = IntArray(pixels.size)
        boxBlurHorizontalPass(pixels, horizontal, width, height, radius)
        val output = IntArray(pixels.size)
        boxBlurVerticalPassAndSharpen(horizontal, pixels, output, width, height, radius, amount)
        return output
    }

    private fun sharpenChannel(orig: Int, blur: Int, amount: Float): Int =
        (orig + ((orig - blur) * amount).toInt()).coerceIn(0, 255)

    /**
     * A box blur is a cheap stand in for a true Gaussian here close
     * enough for unsharp masking's purposes, and running it as a
     * horizontal pass then a vertical pass keeps the whole thing
     * O(width*height) instead of O(width*height*radius^2), which
     * matters at full photo resolution.
     */
    private fun boxBlurHorizontalPass(src: IntArray, dst: IntArray, width: Int, height: Int, radius: Int) {
        val windowSize = radius * 2 + 1
        for (row in 0 until height) {
            fun indexAt(col: Int): Int = row * width + col.coerceIn(0, width - 1)

            var sumA = 0
            var sumR = 0
            var sumG = 0
            var sumB = 0
            for (k in -radius..radius) {
                val p = src[indexAt(k)]
                sumA += p ushr 24 and 0xFF
                sumR += p ushr 16 and 0xFF
                sumG += p ushr 8 and 0xFF
                sumB += p and 0xFF
            }

            for (col in 0 until width) {
                dst[indexAt(col)] = ((sumA / windowSize) shl 24) or
                    ((sumR / windowSize) shl 16) or
                    ((sumG / windowSize) shl 8) or
                    (sumB / windowSize)

                val leaving = src[indexAt(col - radius)]
                val entering = src[indexAt(col + radius + 1)]
                sumA += (entering ushr 24 and 0xFF) - (leaving ushr 24 and 0xFF)
                sumR += (entering ushr 16 and 0xFF) - (leaving ushr 16 and 0xFF)
                sumG += (entering ushr 8 and 0xFF) - (leaving ushr 8 and 0xFF)
                sumB += (entering and 0xFF) - (leaving and 0xFF)
            }
        }
    }

    /**
     * The second (vertical) blur pass over [src] fused with the unsharp mask's
     *  diffagainst [original]/boost/clamp step so the fully blurred image is never
     * materialised as its own buffer only the final sharpened result is.
     */
    private fun boxBlurVerticalPassAndSharpen(
        src: IntArray,
        original: IntArray,
        dst: IntArray,
        width: Int,
        height: Int,
        radius: Int,
        amount: Float
    ) {
        val windowSize = radius * 2 + 1
        for (col in 0 until width) {
            fun indexAt(row: Int): Int = row.coerceIn(0, height - 1) * width + col

            var sumA = 0
            var sumR = 0
            var sumG = 0
            var sumB = 0
            for (k in -radius..radius) {
                val p = src[indexAt(k)]
                sumA += p ushr 24 and 0xFF
                sumR += p ushr 16 and 0xFF
                sumG += p ushr 8 and 0xFF
                sumB += p and 0xFF
            }

            for (row in 0 until height) {
                val idx = indexAt(row)
                val orig = original[idx]
                // Alpha is opacity, not colour keep it exactly as
                // captured rather than running it through the sharpen
                // formula too.
                val origA = orig ushr 24 and 0xFF
                val r = sharpenChannel(orig ushr 16 and 0xFF, sumR / windowSize, amount)
                val g = sharpenChannel(orig ushr 8 and 0xFF, sumG / windowSize, amount)
                val b = sharpenChannel(orig and 0xFF, sumB / windowSize, amount)
                dst[idx] = (origA shl 24) or (r shl 16) or (g shl 8) or b

                val leaving = src[indexAt(row - radius)]
                val entering = src[indexAt(row + radius + 1)]
                sumA += (entering ushr 24 and 0xFF) - (leaving ushr 24 and 0xFF)
                sumR += (entering ushr 16 and 0xFF) - (leaving ushr 16 and 0xFF)
                sumG += (entering ushr 8 and 0xFF) - (leaving ushr 8 and 0xFF)
                sumB += (entering and 0xFF) - (leaving and 0xFF)
            }
        }
    }
}