// SPDX-License-Identifier: GPL-3.0-only
package org.cam0.app

import android.graphics.Bitmap

/**
 * Thin JNI bridge to the native GuiLite overlay. No other class in this app should touch
 * System.loadLibrary or JNI directly everything native related goes
 * through HERE ONLY!!
 */
object NativeBridge {

    init {
        System.loadLibrary("camera_overlay_jni")
        nativeInit()
    }

    /** One-time JNI setup. */
    @JvmStatic
    private external fun nativeInit()

    /** Must be called once before touch()/updateBitmap(). */
    @JvmStatic
    external fun start(width: Int, height: Int)

    /**
     * Coordinates must already be in the overlay's logical resolution.
     * true if (x, y) is on a control (shutter,
     * gallery, settings or flash), used on down events
     * to tell a button tap from a tap elsewhere (eg tap to focus)
     */
    @JvmStatic
    external fun touch(x: Int, y: Int, isDown: Boolean): Boolean

    /** cancels a press without firing the button */
    @JvmStatic
    external fun cancelTouch()

    @JvmStatic
    external fun updateBitmap(bitmap: Bitmap): Boolean

    /** force one redraw on next render pass (new/resized surface) */
    @JvmStatic
    external fun invalidateOverlay()

    /**
     * pixel options for both native entry points, always nine floats:
     *   0 sCurveStrength   s curve gamma strength (0 skip)
     *   1 sharpenAmount    unsharp amount (0 skip)
     *   2 sharpenRadius    unsharp box radius in pixels
     *   3 shadows          s curve toe shaping, minus 1 to 1
     *   4 highlights       s curve shoulder shaping, minus 1 to 1
     *   5 vignette         radial darkening, 0 skip (native only)
     *   6 clarity          wider unsharp pass, 0 skip (native only)
     *   7 localToneMap     local luminance contrast, 0 skip (native only)
     *   8 denoiseSoft      edge aware 3x3 denoise, 0 skip (native only)
     * last four are ignored by the Kotlin fallback in PhotoEnhancer
     *
     * applies s curve + unsharp straight to [bitmap] pixels
     * false without touching bitmap if native fails
     */
    @JvmStatic
    external fun enhanceBitmapInPlace(bitmap: Bitmap, params: FloatArray): Boolean

    /** full colour matrix + s curve + pixel passes, in place */
    @JvmStatic
    external fun enhanceBitmapFull(
        bitmap: Bitmap,
        colorMatrix: FloatArray,
        params: FloatArray
    ): Boolean

    /** Visually + functionally disables the shutter button (like while saving). */
    @JvmStatic
    external fun setShutterEnabled(enabled: Boolean)

    /** show/hide bolt based on cameraInfo.hasFlashUnit() */
    @JvmStatic
    external fun setFlashAvailable(available: Boolean)

    /** 0 off, 1 auto, 2 on (our profile mapping) */
    @JvmStatic
    external fun setFlashMode(mode: Int)

    /** Updates the top center zoom readout, 1.0f, 2.3f. */
    @JvmStatic
    external fun setZoomRatio(ratio: Float)

    /**
     * Shows a brief fading focus reticle at the given overlay-logical
     * coordinates.
     */
    @JvmStatic
    external fun showFocusReticle(x: Int, y: Int)

    /**
     * Drives time-based effects.
     * Call roughly once per rendered frame CameraOverlayView's
     * render loop already does this, nothing else needs to.
     */
    @JvmStatic
    external fun tick()

    var shutterListener: (() -> Unit)? = null

    var galleryListener: (() -> Unit)? = null

    var settingsListener: (() -> Unit)? = null

    var flashListener: (() -> Unit)? = null

    // Called via JNI (see jni_callback.cpp) D0 NOT RENAME WITHOUT
    // updating the C++ side.
    @Suppress("unused")
    @JvmStatic
    fun onShutterPressed() {
        shutterListener?.invoke()
    }

    // Called via JNI (see jni_callback.cpp) -- D0 N0T RENAME WITH0UT
    // updating the C++ side.
    @Suppress("unused")
    @JvmStatic
    fun onGalleryPressed() {
        galleryListener?.invoke()
    }

    // Called via JNI (see jni_callback.cpp) -- D0 N0T RENAME WITH0UT
    // updating the C++ side.
    @Suppress("unused")
    @JvmStatic
    fun onSettingsPressed() {
        settingsListener?.invoke()
    }

    // Called via JNI (see jni_callback.cpp) -- D0 N0T RENAME WITH0UT
    // updating the C++ side.
    @Suppress("unused")
    @JvmStatic
    fun onFlashPressed() {
        flashListener?.invoke()
    }
}