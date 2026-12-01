# Cam0

Cam0 is a lightweight camera application using minimum system resources.
Cam0 aims to bridge the gap between heavy OEM camera bloatware and overly
stripped down open source alternatives, while needing as little
permissions as possible.

A from scratch, fully open source Android camera app. GuiLite renders
the UI and CameraX drives the actual camera. Long term goal of the project is to
get close to OEM camera quality, the project is still MVP do not expect OEM quality as of now, this is simply as of now a camera.

Licensed under the GPLv3 (see `LICENSE`).

Confirmed building and running with no changes needed on:
- Google Pixel 9a running GrapheneOS
- Moto G62 5G running stock Android
- These are the only devices i own and can confidently test on i have 0 reason to suspect why it wouldnt work on other devices

## Status

MVP with: live preview, pinch to zoom, tap to focus, capture to JPEG, a folder you pick once, a settings
screen for tweaking the look of your photos, and an in app gallery to review shots without leaving the app.

Flash is controlled by the bolt button to the left of the settings dots and by the numeric
`flash_mode` key in the active profile: 0 = off, 1 = auto, 2 = on. The button is not drawn on
devices without a flash unit.

Missing as of MVP: RAW, video.

## Setup / first run

First launch asks for the Camera permission, then a dialog explains
that Cam0 needs a folder to save/load photos from before the system
folder picker opens (a subfolder like Pictures/Cam0 works well). Two
prompts total and thats it.

## Settings

Settings is the three dots, top right. Plain text config, one `key = value`
per line, no sliders yet, following my personal belief of "the person using the app
should decide how they use the app." A faceless dev like myself does not know you better
 than yourself, an app like cam0 should exists to serve you not the other way around.

There are two kinds of config, both edited on the same screen:

- **settings** (config ID 0): global keys only, `active_profile` and `pipeline`.
  `active_profile` is the numeric ID of the profile whose values are used (1 is
  the shipped "default" profile). `pipeline = 1` keeps the tonal/enhancement
  pipeline on; `0` skips the S-curve, sharpening and heavy look passes in both
  preview and capture while leaving the basic colour adjustments intact.
  Config 0 can't be deleted and never holds image keys.
- **profiles** (ID 1 and up): the actual image/camera values. ID 1 is "default",
  seeded from the shipped text; each new profile starts from that same text.
  All image getters read only the profile selected by `active_profile`.

The shipped profile values are `brightness`, `brightness_bias`, `saturation`,
`wb_red`/`wb_green`/`wb_blue`, `s_curve`, `sharpen`, `sharpen_radius`, plus
`flash_mode` (0 = off, 1 = auto, 2 = on, also cycled by the bolt button). Live
preview shows a cheap hardware-layer approximation; captured photos get the real
native colour matrix, S-curve and unsharp mask baked in properly.

Extra numeric options are appended to every profile, all neutral by default:

| key | numeric meaning |
| --- | --- |
| `contrast` | 0..3 linear contrast about mid grey, 1.0 = unchanged |
| `hue_deg` | -180..180 degrees, folded into the colour matrix |
| `tint_r`, `tint_g`, `tint_b` | -255..255 additive byte offsets per channel |
| `shadows`, `highlights` | -1..1 S-curve toe/shoulder shaping, 0 = unchanged |
| `vignette` | 0..1.5 radial darkening, 0 = off |
| `exposure_ev` | -10..10 EV, rounded to the camera's exposure step |
| `focus_flags` | bitmask 1 = AF, 2 = AE, 4 = AWB; 3 = AF\|AE (shipped), 0 falls back to AF |
| `focus_cancel_s` | 1..60 seconds before tap-to-focus metering auto-cancels |
| `zoom_start` | 0.1..20 ratio applied once on bind, clamped to camera range |
| `capture_mode` | 0 = minimize latency, 1 = maximize quality, 2 = zero shutter lag when supported and flash is off (quality fallback when unsupported; CameraX falls back to minimize latency when flash is on) |
| `capture_jpeg` | 1..100 JPEG quality passed to the camera |
| `save_jpeg` | 1..100 JPEG quality of the saved file (92 by default) |
| `aspect` | 0 = camera default, 1 = 4:3, 2 = 16:9, 3 = 1:1 centre crop of the saved photo |
| `camera_facing` | 0 = back, 1 = front (front only if the device has one) |
| `clarity` | 0..2 wider-radius unsharp pass, 0 = skipped |
| `local_tone_map` | 0..1 local luminance contrast, 0 = skipped |
| `denoise_soft` | 0..1 edge-aware 3x3 denoise, 0 = skipped |

`vignette`, `clarity`, `local_tone_map` and `denoise_soft` are native-only: if
native processing fails, the Kotlin fallback keeps the S-curve (including
shadows/highlights) and sharpening but skips those four. Those four heavy look
options are 0 by default; turning them up can increase save time and peak
memory. They share one scratch buffer rather than allocating one per pass, so
memory still stays predictable, but `denoise_soft` in particular is
deliberately expensive. The other new keys use the neutral values shown above,
not 0 (for example `contrast = 1.0`, `focus_flags = 3` and `save_jpeg = 92`).

There's a "reset to shipped defaults" button for resetting to "decent enough"
options. Config parsing just silently ignores anything it
can't parse i dont think this is a problem cause adding none existent
keys is a user problem.

## Architecture

```
cam0/
├── core/                       GuiLite UI code (C++)
│   ├── camera_overlay.h/.cpp   Draws shutter/gallery/flash/settings buttons, zoom readout, focus reticle, hit-tests touches
│   └── CMakeLists.txt
├── third_party/GuiLite/       Vendored copy of github.com/idea4good/GuiLite (plain files, tracked directly)
└── android/                  Android Studio project
    └── app/src/main/
        ├── java/org/cam0/app/
        │   ├── MainActivity.kt        CameraX setup, capture, zoom, focus, save orchestration, crash-safe capture recovery
        │   ├── CameraOverlayView.kt   Transparent SurfaceView hosting GuiLite + gesture routing
        │   ├── NativeBridge.kt        The only class touching JNI
        │   ├── PhotoStore.kt          SAF folder grant + photo enumeration (DocumentsContract)
        │   ├── PendingCaptureStore.kt Durable on-disk staging for captures mid-pipeline, survives a process kill
        │   ├── ConfigStore.kt         The plain text settings, parsing + shipped defaults
        │   ├── ColourAdjustments.kt   Live preview colour filter + baked in brightness/saturation/white balance
        │   ├── PhotoEnhancer.kt       S-curve tone map + unsharp mask, applied to actual captures only
        │   ├── SettingsActivity.kt    The settings screen itself
        │   ├── GalleryActivity.kt     Thumbnail grid (GridView/BaseAdapter)
        │   ├── PhotoViewerActivity.kt Full screen viewer host
        │   └── ZoomableImageView.kt   Pinch/pan image view (Matrix + gesture detectors)
        └── cpp/
            ├── jni_bridge.cpp         start/touch/updateBitmap/etc JNI glue
            ├── jni_callback.cpp       lets C++ call back into Kotlin (shutter + gallery + flash + settings taps)
            ├── photo_enhance.cpp      native colour matrix, S-curve and pixel passes for captures
            └── CMakeLists.txt
```

- **`PreviewView` (CameraX)** live preview, hardware path,
  CameraX/Camera2 owns it entirely.
- **`CameraOverlayView`** a transparent `SurfaceView`
  (`setZOrderOnTop(true)`, `PixelFormat.TRANSLUCENT`) that shows
  whatever GuiLite draws the shutter button, gallery
  button, flash button, settings button, zoom readout, and a brief focus reticle wherever you tap to focus.

## Building

GuiLite is vendored directly in `third_party/GuiLite`

You'll need Android Studio obviously.

Open the `android/` folder in Android Studio. If it
asks you to pick a Gradle JVM, use JDK 21, then let it sync.

## License

GPLv3. GuiLite itself is Apache-2.0 (see `third_party/GuiLite`), which
is compatible for inclusion here.
