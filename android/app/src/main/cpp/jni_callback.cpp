// SPDX-License-Identifier: GPL-3.0-only
// jni_callback.cpp

#include <jni.h>
#include <android/log.h>

#include <mutex>

#include "camera_overlay.h"

#define LOG_TAG "camera_overlay_jni"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

// keep vm, class and ids together so a callback cant mix old and new ones
struct CallbackState {
    JavaVM* vm = nullptr;
    jclass bridge_class = nullptr;
    jmethodID shutter = nullptr;
    jmethodID gallery = nullptr;
    jmethodID settings = nullptr;
    jmethodID flash = nullptr;
};

CallbackState g_callbacks;
std::mutex g_callback_mutex;

enum class CallbackKind { Shutter, Gallery, Settings, Flash };

void call_static_void_method(CallbackKind kind) {
    std::lock_guard<std::mutex> lock(g_callback_mutex);

    JavaVM* vm = g_callbacks.vm;
    jclass bridge_class = g_callbacks.bridge_class;
    jmethodID method = nullptr;
    switch (kind) {
        case CallbackKind::Shutter: method = g_callbacks.shutter; break;
        case CallbackKind::Gallery: method = g_callbacks.gallery; break;
        case CallbackKind::Settings: method = g_callbacks.settings; break;
        case CallbackKind::Flash: method = g_callbacks.flash; break;
    }
    if (vm == nullptr || bridge_class == nullptr || method == nullptr) {
        return;
    }

    JNIEnv* env = nullptr;
    bool did_attach = false;
    jint get_env_result = vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (get_env_result == JNI_EDETACHED) {
        if (vm->AttachCurrentThread(&env, nullptr) != JNI_OK) {
            LOGE("AttachCurrentThread failed");
            return;
        }
        did_attach = true;
    } else if (get_env_result != JNI_OK) {
        LOGE("GetEnv failed: %d", get_env_result);
        return;
    }

    env->CallStaticVoidMethod(bridge_class, method);

    if (did_attach) {
        vm->DetachCurrentThread();
    }
}

void on_shutter_pressed_trampoline() {
    call_static_void_method(CallbackKind::Shutter);
}

void on_gallery_pressed_trampoline() {
    call_static_void_method(CallbackKind::Gallery);
}

void on_settings_pressed_trampoline() {
    call_static_void_method(CallbackKind::Settings);
}

void on_flash_pressed_trampoline() {
    call_static_void_method(CallbackKind::Flash);
}

jmethodID cache_method(JNIEnv* env, jclass clazz, const char* name) {
    jmethodID method = env->GetStaticMethodID(clazz, name, "()V");
    if (method == nullptr) {
        LOGE("GetStaticMethodID(%s) failed", name);
        env->ExceptionClear();
    }
    return method;
}

} // namespace

extern "C" JNIEXPORT void JNICALL
Java_org_cam0_app_NativeBridge_nativeInit(JNIEnv* env, jclass clazz) {
    JavaVM* vm = nullptr;
    if (env->GetJavaVM(&vm) != JNI_OK) {
        LOGE("GetJavaVM failed");
        return;
    }

    jclass global_class = static_cast<jclass>(env->NewGlobalRef(clazz));
    if (global_class == nullptr) {
        LOGE("NewGlobalRef failed");
        return;
    }

    // get all the method ids on the new class before showing any of it
    const jmethodID shutter = cache_method(env, global_class, "onShutterPressed");
    const jmethodID gallery = cache_method(env, global_class, "onGalleryPressed");
    const jmethodID settings = cache_method(env, global_class, "onSettingsPressed");
    const jmethodID flash = cache_method(env, global_class, "onFlashPressed");

    jclass old_class = nullptr;
    {
        // publish the whole set at once, and delete the old ref under
        // the same lock so a callback cant land on a dead class
        std::lock_guard<std::mutex> lock(g_callback_mutex);
        old_class = g_callbacks.bridge_class;
        g_callbacks.vm = vm;
        g_callbacks.bridge_class = global_class;
        g_callbacks.shutter = shutter;
        g_callbacks.gallery = gallery;
        g_callbacks.settings = settings;
        g_callbacks.flash = flash;
        if (old_class != nullptr && old_class != global_class) {
            env->DeleteGlobalRef(old_class);
        }
    }

    set_shutter_pressed_callback(on_shutter_pressed_trampoline);
    set_gallery_pressed_callback(on_gallery_pressed_trampoline);
    set_settings_pressed_callback(on_settings_pressed_trampoline);
    set_flash_pressed_callback(on_flash_pressed_trampoline);
}

extern "C" JNIEXPORT void JNICALL JNI_OnUnload(JavaVM* vm, void*) {
    // wait for any callback already in flight, then drop the whole set
    std::lock_guard<std::mutex> lock(g_callback_mutex);
    jclass old_class = g_callbacks.bridge_class;
    g_callbacks = CallbackState{};
    JNIEnv* env = nullptr;
    if (old_class != nullptr &&
        vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK) {
        env->DeleteGlobalRef(old_class);
    }
}
