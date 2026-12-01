// SPDX-License-Identifier: GPL-3.0-only
// jni_bridge.cpp


#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <cstring>
#include <cstdint>
#include <limits>

#include "camera_overlay.h"

#define LOG_TAG "camera_overlay_jni"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

extern "C" JNIEXPORT void JNICALL
Java_org_cam0_app_NativeBridge_start(JNIEnv*, jclass, jint width, jint height) {
    start_camera_overlay(width, height);
    invalidate_camera_overlay();
}

extern "C" JNIEXPORT void JNICALL
Java_org_cam0_app_NativeBridge_invalidateOverlay(JNIEnv*, jclass) {
    invalidate_camera_overlay();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_cam0_app_NativeBridge_touch(JNIEnv*, jclass, jint x, jint y, jboolean isDown) {
    const int hit_control = touch_camera_overlay(x, y, isDown == JNI_TRUE ? 1 : 0);
    return hit_control != 0 ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_org_cam0_app_NativeBridge_cancelTouch(JNIEnv*, jclass) {
    cancel_camera_overlay_touch();
}

extern "C" JNIEXPORT void JNICALL
Java_org_cam0_app_NativeBridge_setZoomRatio(JNIEnv*, jclass, jfloat ratio) {
    set_zoom_ratio(ratio);
}

extern "C" JNIEXPORT void JNICALL
Java_org_cam0_app_NativeBridge_showFocusReticle(JNIEnv*, jclass, jint x, jint y) {
    show_focus_reticle(x, y);
}

extern "C" JNIEXPORT void JNICALL
Java_org_cam0_app_NativeBridge_tick(JNIEnv*, jclass) {
    tick_camera_overlay();
}

extern "C" JNIEXPORT void JNICALL
Java_org_cam0_app_NativeBridge_setShutterEnabled(JNIEnv*, jclass, jboolean enabled) {
    set_shutter_enabled(enabled == JNI_TRUE ? 1 : 0);
}

extern "C" JNIEXPORT void JNICALL
Java_org_cam0_app_NativeBridge_setFlashAvailable(JNIEnv*, jclass, jboolean available) {
    set_flash_available(available == JNI_TRUE ? 1 : 0);
}

extern "C" JNIEXPORT void JNICALL
Java_org_cam0_app_NativeBridge_setFlashMode(JNIEnv*, jclass, jint mode) {
    set_flash_mode(mode);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_cam0_app_NativeBridge_updateBitmap(JNIEnv* env, jclass, jobject bitmap) {
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) < 0) {
        LOGE("AndroidBitmap_getInfo failed");
        return JNI_FALSE;
    }
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        LOGE("Bitmap is not ARGB_8888");
        return JNI_FALSE;
    }
    if (info.width > static_cast<uint32_t>(std::numeric_limits<int>::max()) ||
        info.height > static_cast<uint32_t>(std::numeric_limits<int>::max()) ||
        info.stride > static_cast<uint32_t>(std::numeric_limits<int>::max())) {
        LOGE("Bitmap dimensions/stride too large");
        return JNI_FALSE;
    }

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) < 0) {
        LOGE("AndroidBitmap_lockPixels failed");
        return JNI_FALSE;
    }

    // copy under the overlay lock so a ui thread redraw cant
    // rip the pixels out from under us
    const int copied_width = copy_camera_overlay_fb(
        pixels, static_cast<int>(info.stride), static_cast<int>(info.height));
    AndroidBitmap_unlockPixels(env, bitmap);

    if (copied_width == 0) {
        // nothing changed since last copy. render loop keeps
        // poking at it, so this aint a blank frame
        return JNI_FALSE;
    }
    if (copied_width != static_cast<int>(info.width)) {
        LOGE("Overlay width %d does not match bitmap width %u", copied_width, info.width);
        return JNI_FALSE;
    }
    return JNI_TRUE;
}
