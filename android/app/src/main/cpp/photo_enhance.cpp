// SPDX-License-Identifier: GPL-3.0-only
// photo_enhance.cpp
//
// native in place version of PhotoEnhancer's s curve and unsharp mask, with an
// optional fused colour matrix pass so the capture path can skip an extra
// full size Bitmap and Canvas draw. captured jpegs are opaque, so alpha is
// just passed through.
//
// the nine float params layout is documented in NativeBridge.kt. neutral
// values skip every new pass, so the shipped look is untouched

#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <functional>
#include <limits>
#include <memory>
#include <new>
#include <thread>

#define LOG_TAG "photo_enhance"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr int kMaxWorkers = 4;
constexpr int kParamCount = 9;

// mirrors NativeBridge.kt's params array, already clamped for native use
struct Params {
    float sCurveStrength;
    float sharpenAmount;
    float sharpenRadius;
    float shadows;
    float highlights;
    float vignette;
    float clarity;
    float localToneMap;
    float denoiseSoft;
};

float clampRange(float lo, float hi, float v) {
    return v < lo ? lo : (v > hi ? hi : v);
}

int clamp255(int v) {
    return v < 0 ? 0 : (v > 255 ? 255 : v);
}

int clampIndex(int v, int max) {
    return v < 0 ? 0 : (v > max ? max : v);
}

float clamp01(float v) {
    return v < 0.f ? 0.f : (v > 1.f ? 1.f : v);
}

bool readParams(JNIEnv* env, jfloatArray array, Params& out) {
    if (array == nullptr || env->GetArrayLength(array) < kParamCount) return false;
    float raw[kParamCount];
    env->GetFloatArrayRegion(array, 0, kParamCount, raw);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return false;
    }
    for (float v : raw) {
        if (!std::isfinite(v)) return false;
    }
    out.sCurveStrength = clampRange(0.f, 2.f, raw[0]);
    out.sharpenAmount = clampRange(0.f, 3.f, raw[1]);
    out.sharpenRadius = clampRange(1.f, 8.f, raw[2]);
    out.shadows = clampRange(-1.f, 1.f, raw[3]);
    out.highlights = clampRange(-1.f, 1.f, raw[4]);
    out.vignette = clampRange(0.f, 1.5f, raw[5]);
    out.clarity = clampRange(0.f, 2.f, raw[6]);
    out.localToneMap = clampRange(0.f, 1.f, raw[7]);
    out.denoiseSoft = clampRange(0.f, 1.f, raw[8]);
    return true;
}

// splits row/column ranges across at most four workers. thread creation
// failure gets handled by running the remaining ranges on the calling thread
template <typename Body>
void parallelRanges(int count, Body body) {
    std::function<void(int, int)> work(body);
    const int n = std::min(kMaxWorkers, std::max(1, static_cast<int>(std::thread::hardware_concurrency())));
    const int workers = std::min(n, count);
    if (workers <= 1) {
        work(0, count);
        return;
    }

    struct Range { int lo, hi; } ranges[kMaxWorkers];
    const int chunk = (count + workers - 1) / workers;
    for (int i = 0; i < workers; i++) {
        ranges[i].lo = i * chunk;
        ranges[i].hi = std::min(count, ranges[i].lo + chunk);
    }

    std::thread threads[kMaxWorkers];
    int started = 0;
    try {
        for (int i = 0; i < workers; i++) {
            if (ranges[i].lo >= ranges[i].hi) break;
            const int lo = ranges[i].lo;
            const int hi = ranges[i].hi;
            threads[started++] = std::thread([&work, lo, hi]() { work(lo, hi); });
        }
    } catch (...) {
        LOGE("worker thread creation failed, finishing ranges inline");
    }
    for (int i = 0; i < started; i++) threads[i].join();
    for (int i = started; i < workers; i++) {
        if (ranges[i].lo < ranges[i].hi) work(ranges[i].lo, ranges[i].hi);
    }
}

uint32_t* rowAt(uint8_t* base, int strideBytes, int row) {
    return reinterpret_cast<uint32_t*>(base + static_cast<size_t>(row) * strideBytes);
}

const uint32_t* rowAt(const uint8_t* base, int strideBytes, int row) {
    return reinterpret_cast<const uint32_t*>(base + static_cast<size_t>(row) * strideBytes);
}

// same gamma lut as PhotoEnhancer.applySCurve, including truncating toInt()
// shadows/highlights add a modest toe/shoulder term, both zero does nothing
void buildSCurveLut(const Params& p, uint8_t* lut) {
    const float gamma = std::min(4.f, std::max(1.f, 1.f + p.sCurveStrength));
    const float toe = p.shadows * 0.25f;
    const float shoulder = p.highlights * 0.25f;
    for (int i = 0; i < 256; i++) {
        const float x = i / 255.f;
        const float base = x < 0.5f
            ? 0.5f * std::pow(2.f * x, gamma)
            : 1.f - 0.5f * std::pow(2.f * (1.f - x), gamma);
        const float y = base + toe * (1.f - x) * (1.f - x) + shoulder * x * x;
        lut[i] = static_cast<uint8_t>(static_cast<int>(clamp01(y) * 255.f));
    }
}

void applySCurveRange(uint8_t* base, int stride, int y0, int y1, int width, const uint8_t* lut) {
    for (int y = y0; y < y1; y++) {
        uint32_t* row = rowAt(base, stride, y);
        for (int x = 0; x < width; x++) {
            const uint32_t p = row[x];
            const uint32_t a = p & 0xFF000000u; // opacity is not a colour channel
            const uint32_t r = lut[(p >> 16) & 0xFF];
            const uint32_t g = lut[(p >> 8) & 0xFF];
            const uint32_t b = lut[p & 0xFF];
            row[x] = a | (r << 16) | (g << 8) | b;
        }
    }
}

// radial darkening, 0 at the centre, up to ~0.5*r^2 at the corners
void applyVignetteRange(uint8_t* base, int stride, int y0, int y1,
                        int width, int height, float strength) {
    for (int y = y0; y < y1; y++) {
        const float dy = (y + 0.5f) * (2.f / height) - 1.f;
        uint32_t* row = rowAt(base, stride, y);
        for (int x = 0; x < width; x++) {
            const float dx = (x + 0.5f) * (2.f / width) - 1.f;
            const float factor = clamp01(1.f - strength * 0.5f * (dx * dx + dy * dy));
            const uint32_t p = row[x];
            const uint32_t r = static_cast<uint32_t>(std::lround(((p >> 16) & 0xFF) * factor));
            const uint32_t g = static_cast<uint32_t>(std::lround(((p >> 8) & 0xFF) * factor));
            const uint32_t b = static_cast<uint32_t>(std::lround((p & 0xFF) * factor));
            row[x] = (p & 0xFF000000u) | (r << 16) | (g << 8) | b;
        }
    }
}

// Android ColorMatrix is 4x5 over normalised RGBA. RGB rows may include an
// alpha term, and results are clamped to [0,1] before conversion back to bytes
// alpha itself is left untouched, the matrix alpha row is identity here
void applyColourMatrixRange(uint8_t* base, int stride, int y0, int y1, int width, const float* m) {
    for (int y = y0; y < y1; y++) {
        uint32_t* row = rowAt(base, stride, y);
        for (int x = 0; x < width; x++) {
            const uint32_t p = row[x];
            const float r = ((p >> 16) & 0xFF) / 255.f;
            const float g = ((p >> 8) & 0xFF) / 255.f;
            const float b = (p & 0xFF) / 255.f;
            const float a = (p >> 24) / 255.f;
            // Android ColorMatrix offsets are in byte units, while r/g/b/a
            // here are normalised to 0..1, so divide the translation terms
            const int nr = static_cast<int>(std::lround(clamp01(m[0] * r + m[1] * g + m[2] * b + m[3] * a + m[4] / 255.f) * 255.f));
            const int ng = static_cast<int>(std::lround(clamp01(m[5] * r + m[6] * g + m[7] * b + m[8] * a + m[9] / 255.f) * 255.f));
            const int nb = static_cast<int>(std::lround(clamp01(m[10] * r + m[11] * g + m[12] * b + m[13] * a + m[14] / 255.f) * 255.f));
            row[x] = (p & 0xFF000000u) | (static_cast<uint32_t>(nr) << 16) |
                     (static_cast<uint32_t>(ng) << 8) | static_cast<uint32_t>(nb);
        }
    }
}

// horizontal box blur into the single scratch buffer. edge indices are
// clamped exactly like PhotoEnhancer.boxBlurHorizontalPass
void blurHorizontalRange(uint8_t* base, int stride, uint32_t* dst, int y0, int y1, int width, int radius) {
    const int window = radius * 2 + 1;
    for (int y = y0; y < y1; y++) {
        const uint32_t* src = rowAt(base, stride, y);
        uint32_t* out = dst + static_cast<size_t>(y) * width;
        int sumA = 0, sumR = 0, sumG = 0, sumB = 0;
        for (int k = -radius; k <= radius; k++) {
            const uint32_t p = src[clampIndex(k, width - 1)];
            sumA += (p >> 24) & 0xFF;
            sumR += (p >> 16) & 0xFF;
            sumG += (p >> 8) & 0xFF;
            sumB += p & 0xFF;
        }
        for (int col = 0; col < width; col++) {
            out[col] = (static_cast<uint32_t>(sumA / window) << 24) |
                       (static_cast<uint32_t>(sumR / window) << 16) |
                       (static_cast<uint32_t>(sumG / window) << 8) |
                        static_cast<uint32_t>(sumB / window);
            const uint32_t leaving = src[clampIndex(col - radius, width - 1)];
            const uint32_t entering = src[clampIndex(col + radius + 1, width - 1)];
            sumA += static_cast<int>((entering >> 24) & 0xFF) - static_cast<int>((leaving >> 24) & 0xFF);
            sumR += static_cast<int>((entering >> 16) & 0xFF) - static_cast<int>((leaving >> 16) & 0xFF);
            sumG += static_cast<int>((entering >> 8) & 0xFF) - static_cast<int>((leaving >> 8) & 0xFF);
            sumB += static_cast<int>(entering & 0xFF) - static_cast<int>(leaving & 0xFF);
        }
    }
}

int sharpenChannel(int orig, int blur, float amount) {
    // kotlin's Int conversion truncates toward zero
    return clamp255(orig + static_cast<int>((orig - blur) * amount));
}

// vertical blur fused with the unsharp subtraction/boost/clamp, writing
// straight back into the original bitmap's pixel memory
void blurVerticalSharpenRange(const uint32_t* src, uint8_t* base, int stride,
                              int x0, int x1, int width, int height,
                              int radius, float amount) {
    const int window = radius * 2 + 1;
    for (int col = x0; col < x1; col++) {
        int sumR = 0, sumG = 0, sumB = 0;
        for (int k = -radius; k <= radius; k++) {
            const uint32_t p = src[clampIndex(k, height - 1) * width + col];
            sumR += (p >> 16) & 0xFF;
            sumG += (p >> 8) & 0xFF;
            sumB += p & 0xFF;
        }
        for (int row = 0; row < height; row++) {
            uint32_t* out = rowAt(base, stride, row);
            const uint32_t orig = out[col];
            const int r = sharpenChannel((orig >> 16) & 0xFF, sumR / window, amount);
            const int g = sharpenChannel((orig >> 8) & 0xFF, sumG / window, amount);
            const int b = sharpenChannel(orig & 0xFF, sumB / window, amount);
            out[col] = (orig & 0xFF000000u) | (static_cast<uint32_t>(r) << 16) |
                       (static_cast<uint32_t>(g) << 8) | static_cast<uint32_t>(b);

            const uint32_t leaving = src[clampIndex(row - radius, height - 1) * width + col];
            const uint32_t entering = src[clampIndex(row + radius + 1, height - 1) * width + col];
            sumR += static_cast<int>((entering >> 16) & 0xFF) - static_cast<int>((leaving >> 16) & 0xFF);
            sumG += static_cast<int>((entering >> 8) & 0xFF) - static_cast<int>((leaving >> 8) & 0xFF);
            sumB += static_cast<int>(entering & 0xFF) - static_cast<int>(leaving & 0xFF);
        }
    }
}

float luminance(uint32_t p) {
    return 0.299f * ((p >> 16) & 0xFF) +
           0.587f * ((p >> 8) & 0xFF) +
           0.114f * (p & 0xFF);
}

uint32_t blurredAt(const uint32_t* src, int width, int height, int x, int y) {
    return src[clampIndex(y, height - 1) * width + clampIndex(x, width - 1)];
}

// local tone mapping, the scratch holds a horizontally blurred image, this
// vertical pass adds a vertically blurred local luminance and compares it to
// the current pixel. pixels above their local mean get a gain, pixels below
// get a cut (max plus or minus 50% at full strength), which is real local contrast
void localToneVerticalRange(const uint32_t* src, uint8_t* base, int stride,
                            int x0, int x1, int width, int height,
                            int radius, float strength) {
    const int window = radius * 2 + 1;
    for (int col = x0; col < x1; col++) {
        float sumLum = 0.f;
        for (int k = -radius; k <= radius; k++) {
            sumLum += luminance(blurredAt(src, width, height, col, k));
        }
        for (int row = 0; row < height; row++) {
            uint32_t* out = rowAt(base, stride, row);
            const uint32_t orig = out[col];
            const float diff = clampRange(-0.5f, 0.5f,
                                          (luminance(orig) - sumLum / window) / 96.f);
            const float gain = 1.f + strength * diff;
            const uint32_t r = static_cast<uint32_t>(std::lround(((orig >> 16) & 0xFF) * gain));
            const uint32_t g = static_cast<uint32_t>(std::lround(((orig >> 8) & 0xFF) * gain));
            const uint32_t b = static_cast<uint32_t>(std::lround((orig & 0xFF) * gain));
            out[col] = (orig & 0xFF000000u) | (clamp255(static_cast<int>(r)) << 16) |
                       (clamp255(static_cast<int>(g)) << 8) | clamp255(static_cast<int>(b));

            sumLum += luminance(blurredAt(src, width, height, col, row + radius + 1)) -
                      luminance(blurredAt(src, width, height, col, row - radius));
        }
    }
}

void copyRowsToScratch(const uint8_t* base, int stride, uint32_t* dst,
                       int y0, int y1, int width) {
    for (int y = y0; y < y1; y++) {
        const uint32_t* src = rowAt(base, stride, y);
        std::copy(src, src + width, dst + static_cast<size_t>(y) * width);
    }
}

// edge aware 3x3 mix. the scratch holds the untouched input so neighbours
// can be read while output is written in place, the weight falls off with
// luminance difference, so flat areas smooth and edges stay put
void denoiseRange(const uint32_t* snapshot, uint8_t* base, int stride,
                  int y0, int y1, int width, int height, float strength) {
    for (int y = y0; y < y1; y++) {
        uint32_t* out = rowAt(base, stride, y);
        for (int x = 0; x < width; x++) {
            const uint32_t center = snapshot[static_cast<size_t>(y) * width + x];
            const float centerLum = luminance(center);
            float sumR = 0.f, sumG = 0.f, sumB = 0.f, total = 0.f;
            for (int dy = -1; dy <= 1; dy++) {
                for (int dx = -1; dx <= 1; dx++) {
                    const uint32_t p = snapshot[
                        static_cast<size_t>(clampIndex(y + dy, height - 1)) * width +
                        clampIndex(x + dx, width - 1)];
                    const float diff = std::fabs(luminance(p) - centerLum);
                    const float weight = 1.f / (1.f + diff * diff * 0.001f);
                    sumR += ((p >> 16) & 0xFF) * weight;
                    sumG += ((p >> 8) & 0xFF) * weight;
                    sumB += (p & 0xFF) * weight;
                    total += weight;
                }
            }
            const int r = static_cast<int>(std::lround(
                ((center >> 16) & 0xFF) * (1.f - strength) + (sumR / total) * strength));
            const int g = static_cast<int>(std::lround(
                ((center >> 8) & 0xFF) * (1.f - strength) + (sumG / total) * strength));
            const int b = static_cast<int>(std::lround(
                (center & 0xFF) * (1.f - strength) + (sumB / total) * strength));
            out[x] = (center & 0xFF000000u) | (static_cast<uint32_t>(clamp255(r)) << 16) |
                     (static_cast<uint32_t>(clamp255(g)) << 8) | clamp255(b);
        }
    }
}

// all validation and allocation happens before pixels are locked or written,
// so a false return always leaves the incoming Bitmap untouched
bool runEnhance(JNIEnv* env, jobject bitmap, const float* matrix, bool fused,
                const Params& p) {
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) < 0 ||
        info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        info.width <= 0 || info.height <= 0 || (info.stride % 4) != 0) {
        LOGE("unsupported bitmap for native enhancement");
        return false;
    }
    if (fused && matrix == nullptr) return false;

    const int width = static_cast<int>(info.width);
    const int height = static_cast<int>(info.height);
    if (static_cast<uint64_t>(info.stride) < static_cast<uint64_t>(width) * 4u ||
        info.stride > static_cast<uint32_t>(std::numeric_limits<int>::max()) ||
        static_cast<uint64_t>(width) * height > SIZE_MAX / sizeof(uint32_t)) {
        LOGE("invalid bitmap geometry for native enhancement");
        return false;
    }
    const bool doSharpen = p.sharpenAmount > 0.f;
    const int radius = std::min(8, std::max(1, static_cast<int>(p.sharpenRadius)));
    const bool doClarity = p.clarity > 0.f;
    const int clarityRadius = std::min(16, 1 + static_cast<int>(p.clarity * 8.f));
    const bool doLocalTone = p.localToneMap > 0.f;
    const int localRadius = std::min(24, 2 + static_cast<int>(p.localToneMap * 16.f));
    const bool doDenoise = p.denoiseSoft > 0.f;
    const bool needsLut = p.sCurveStrength > 0.f || p.shadows != 0.f || p.highlights != 0.f;
    const bool needsScratch = doSharpen || doClarity || doLocalTone || doDenoise;

    // one buffer is shared by every pass, each pass finishes with the bitmap
    // before the next reuses the scratch, so peak memory stays at one extra
    // full resolution image even with clarity/tone map/denoise enabled
    std::unique_ptr<uint32_t[]> scratch;
    if (needsScratch) {
        scratch.reset(new (std::nothrow) uint32_t[static_cast<size_t>(width) * height]);
        if (!scratch.get()) {
            LOGE("scratch allocation failed");
            return false;
        }
    }

    uint8_t lut[256];
    if (needsLut) buildSCurveLut(p, lut);

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) < 0) {
        LOGE("AndroidBitmap_lockPixels failed");
        return false;
    }
    uint8_t* base = static_cast<uint8_t*>(pixels);
    const int stride = static_cast<int>(info.stride);

    if (fused) {
        parallelRanges(height, [&](int y0, int y1) {
            applyColourMatrixRange(base, stride, y0, y1, width, matrix);
        });
    }
    if (needsLut) {
        parallelRanges(height, [&](int y0, int y1) {
            applySCurveRange(base, stride, y0, y1, width, lut);
        });
    }
    if (p.vignette > 0.f) {
        parallelRanges(height, [&](int y0, int y1) {
            applyVignetteRange(base, stride, y0, y1, width, height, p.vignette);
        });
    }
    if (doSharpen) {
        parallelRanges(height, [&](int y0, int y1) {
            blurHorizontalRange(base, stride, scratch.get(), y0, y1, width, radius);
        });
        parallelRanges(width, [&](int x0, int x1) {
            blurVerticalSharpenRange(scratch.get(), base, stride, x0, x1,
                                     width, height, radius, p.sharpenAmount);
        });
    }
    if (doClarity) {
        parallelRanges(height, [&](int y0, int y1) {
            blurHorizontalRange(base, stride, scratch.get(), y0, y1, width, clarityRadius);
        });
        parallelRanges(width, [&](int x0, int x1) {
            blurVerticalSharpenRange(scratch.get(), base, stride, x0, x1,
                                     width, height, clarityRadius, p.clarity);
        });
    }
    if (doLocalTone) {
        parallelRanges(height, [&](int y0, int y1) {
            blurHorizontalRange(base, stride, scratch.get(), y0, y1, width, localRadius);
        });
        parallelRanges(width, [&](int x0, int x1) {
            localToneVerticalRange(scratch.get(), base, stride, x0, x1,
                                   width, height, localRadius, p.localToneMap);
        });
    }
    if (doDenoise) {
        parallelRanges(height, [&](int y0, int y1) {
            copyRowsToScratch(base, stride, scratch.get(), y0, y1, width);
        });
        parallelRanges(height, [&](int y0, int y1) {
            denoiseRange(scratch.get(), base, stride, y0, y1,
                         width, height, p.denoiseSoft);
        });
    }

    AndroidBitmap_unlockPixels(env, bitmap);
    return true;
}

} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_org_cam0_app_NativeBridge_enhanceBitmapInPlace(
        JNIEnv* env, jclass, jobject bitmap, jfloatArray params) {
    Params p;
    if (!readParams(env, params, p)) return JNI_FALSE;
    return runEnhance(env, bitmap, nullptr, false, p) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_cam0_app_NativeBridge_enhanceBitmapFull(
        JNIEnv* env, jclass, jobject bitmap, jfloatArray colorMatrix, jfloatArray params) {
    if (colorMatrix == nullptr || env->GetArrayLength(colorMatrix) != 20) return JNI_FALSE;
    Params p;
    if (!readParams(env, params, p)) return JNI_FALSE;
    float matrix[20];
    env->GetFloatArrayRegion(colorMatrix, 0, 20, matrix);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return JNI_FALSE;
    }
    return runEnhance(env, bitmap, matrix, true, p) ? JNI_TRUE : JNI_FALSE;
}
