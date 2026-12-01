// SPDX-License-Identifier: GPL-3.0-only
// camera_overlay.cpp
//
// Draws the camera using GuiLite's core drawing primitives directly, rather than
// GuiLite's higher level widget/dialog system, or its text/font system
//
// Pinch to zoom and tap to focus are recognized on the Android side this file only draws
// the resulting state (stuff like the zoom number), it doesn't
// do any gesture stuff itself beyond shutter, gallery, settings and flash

#define GUILITE_ON  // required once, before including GuiLite.h.
#include "GuiLite.h"

#include "camera_overlay.h"

#include <math.h>
#include <string.h>
#include <stdlib.h>
#include <stdio.h>
#include <chrono>
#include <cstddef>
#include <cstdint>
#include <limits>
#include <mutex>

namespace {

inline unsigned int PIXEL_ARGB(unsigned char r, unsigned char g, unsigned char b, unsigned char a) {
    return (static_cast<unsigned int>(a) << 24) |
           (static_cast<unsigned int>(b) << 16) |
           (static_cast<unsigned int>(g) << 8) |
           static_cast<unsigned int>(r);
}

const unsigned int COLOR_TRANSPARENT = 0x00000000;

c_surface* g_surface = nullptr;
c_display* g_display = nullptr;
void* g_phy_fb = nullptr;
int g_width = 0;
int g_height = 0;

// Shutter button
int g_shutter_cx = 0;
int g_shutter_cy = 0;
int g_shutter_radius = 0;
const int SHUTTER_RING_THICKNESS = 6;
bool g_shutter_enabled = true;
bool g_shutter_pressed = false;
button_pressed_callback g_shutter_callback = nullptr;

// Gallery button
int g_gallery_left = 0;
int g_gallery_top = 0;
int g_gallery_size = 0;
bool g_gallery_pressed = false;
button_pressed_callback g_gallery_callback = nullptr;

// Settings button ("...")
int g_settings_left = 0;
int g_settings_top = 0;
int g_settings_size = 0;
bool g_settings_pressed = false;
button_pressed_callback g_settings_callback = nullptr;

// flash bolt, left of settings
int g_flash_left = 0;
int g_flash_top = 0;
int g_flash_size = 0;
bool g_flash_available = false;
bool g_flash_pressed = false;
int g_flash_mode = 0; // 0 off, 1 auto, 2 on
button_pressed_callback g_flash_callback = nullptr;

// Zoom readout
int g_zoom_badge_cx = 0;
int g_zoom_badge_top = 0;
int g_zoom_badge_max_w = 0;
int g_zoom_badge_h = 0;
float g_zoom_ratio = 1.0f;

// Focus reticle
bool g_focus_visible = false;
int g_focus_x = 0;
int g_focus_y = 0;
std::chrono::steady_clock::time_point g_focus_shown_at;
const int FOCUS_RETICLE_DURATION_MS = 650;

// Tracks which button a touch gesture started on, so a finger
// that goes down on one button and drags onto/off the other doesn't
// misfire either one.
enum class ActiveControl { NONE, SHUTTER, GALLERY, FLASH, SETTINGS };
ActiveControl g_active_control = ActiveControl::NONE;

// touches and setters come in on ui thread, tick/updateBitmap on
// render thread. every entry point holds the lock, redraws inside
// use the locked helper so they dont deadlock themselves
std::mutex g_overlay_mutex;

void invalidate_camera_overlay_locked() {
    if (g_surface == nullptr) return;
    // fill_rect bumps GuiLites write index. pixel (0,0) is already
    // transparent so it draws nothing itself
    g_surface->fill_rect(0, 0, 0, 0, COLOR_TRANSPARENT, Z_ORDER_LEVEL_0);
}

bool point_in_circle(int x, int y, int cx, int cy, int r) {
    const int dx = x - cx;
    const int dy = y - cy;
    return (dx * dx + dy * dy) <= (r * r);
}

bool point_in_rect(int x, int y, int left, int top, int size) {
    return x >= left && x <= (left + size) && y >= top && y <= (top + size);
}

// Fills a horizontal scanline based filled circle. GuiLite's core only
// exposes fill_rect/draw_pixel/draw_line, no native circle primitive.
void fill_circle(int cx, int cy, int r, unsigned int rgb) {
    for (int dy = -r; dy <= r; dy++) {
        const int dx = static_cast<int>(sqrt(static_cast<double>(r * r - dy * dy)));
        g_surface->fill_rect(cx - dx, cy + dy, cx + dx, cy + dy, rgb, Z_ORDER_LEVEL_0);
    }
}

// Fills a ring of the given outer radius and thickness.
void fill_ring(int cx, int cy, int r_outer, int thickness, unsigned int rgb) {
    const int r_inner = r_outer - thickness;
    for (int dy = -r_outer; dy <= r_outer; dy++) {
        const int dx_outer = static_cast<int>(sqrt(static_cast<double>(r_outer * r_outer - dy * dy)));
        if (abs(dy) <= r_inner) {
            const int dx_inner = static_cast<int>(sqrt(static_cast<double>(r_inner * r_inner - dy * dy)));
            g_surface->fill_rect(cx - dx_outer, cy + dy, cx - dx_inner, cy + dy, rgb, Z_ORDER_LEVEL_0);
            g_surface->fill_rect(cx + dx_inner, cy + dy, cx + dx_outer, cy + dy, rgb, Z_ORDER_LEVEL_0);
        } else {
            g_surface->fill_rect(cx - dx_outer, cy + dy, cx + dx_outer, cy + dy, rgb, Z_ORDER_LEVEL_0);
        }
    }
}

// Outline only rectangle, used for the
// gallery icon's two overlapping "photo" squares.
void draw_rect_outline(int left, int top, int right, int bottom, int thickness, unsigned int rgb) {
    g_surface->fill_rect(left, top, right, top + thickness - 1, rgb, Z_ORDER_LEVEL_0);
    g_surface->fill_rect(left, bottom - thickness + 1, right, bottom, rgb, Z_ORDER_LEVEL_0);
    g_surface->fill_rect(left, top, left + thickness - 1, bottom, rgb, Z_ORDER_LEVEL_0);
    g_surface->fill_rect(right - thickness + 1, top, right, bottom, rgb, Z_ORDER_LEVEL_0);
}

// zig zag bolt as 12 scanlines, no font asset needed
void draw_flash_bolt(int left, int top, int size, unsigned int color) {
    static const int rows[12][2] = {
        {7, 8}, {6, 8}, {5, 8}, {4, 7}, {3, 7}, {6, 10},
        {5, 9}, {4, 7}, {3, 6}, {2, 5}, {1, 4}, {2, 3}
    };
    const int cell = size / 12;
    if (cell < 1) return;
    const int origin_x = left + (size - cell * 12) / 2;
    const int origin_y = top + (size - cell * 12) / 2;
    for (int row = 0; row < 12; row++) {
        const int x0 = origin_x + rows[row][0] * cell;
        const int x1 = origin_x + rows[row][1] * cell + cell - 1;
        const int y0 = origin_y + row * cell;
        g_surface->fill_rect(x0, y0, x1, y0 + cell - 1, color, Z_ORDER_LEVEL_0);
    }
}

void draw_flash_slash(int cx, int cy, int r, unsigned int color) {
    for (int i = -r; i <= r; i++) {
        g_surface->fill_rect(cx + i - 1, cy + i, cx + i + 1, cy + i, color, Z_ORDER_LEVEL_0);
    }
}

void redraw_shutter() {
    // Clear just the button's bounding box back to transparent, then
    // redraw, rather than the whole buffer way cheaper, and nothing else
    // overlaps this region.
    const int pad = 2;
    g_surface->fill_rect(g_shutter_cx - g_shutter_radius - pad, g_shutter_cy - g_shutter_radius - pad,
                          g_shutter_cx + g_shutter_radius + pad, g_shutter_cy + g_shutter_radius + pad,
                          COLOR_TRANSPARENT, Z_ORDER_LEVEL_0);

    const unsigned int ring_color = PIXEL_ARGB(255, 255, 255, 255);
    fill_ring(g_shutter_cx, g_shutter_cy, g_shutter_radius, SHUTTER_RING_THICKNESS, ring_color);

    unsigned int fill_color;
    if (!g_shutter_enabled) {
        fill_color = PIXEL_ARGB(120, 120, 120, 200);
    } else if (g_shutter_pressed) {
        fill_color = PIXEL_ARGB(200, 200, 200, 255);
    } else {
        fill_color = PIXEL_ARGB(255, 255, 255, 235);
    }
    fill_circle(g_shutter_cx, g_shutter_cy, g_shutter_radius - SHUTTER_RING_THICKNESS - 4, fill_color);
    invalidate_camera_overlay_locked();
}

void redraw_gallery() {
    const int pad = 2;
    g_surface->fill_rect(g_gallery_left - pad, g_gallery_top - pad,
                          g_gallery_left + g_gallery_size + pad, g_gallery_top + g_gallery_size + pad,
                          COLOR_TRANSPARENT, Z_ORDER_LEVEL_0);

    const unsigned int alpha = g_gallery_pressed ? 255 : 210;
    const unsigned int icon_color = PIXEL_ARGB(255, 255, 255, alpha);
    const int thickness = 3;

    // Photo stack icon: two overlapping outlined squares.
    const int back_size = static_cast<int>(g_gallery_size * 0.62);
    const int back_left = g_gallery_left + (g_gallery_size - back_size) - (g_gallery_size / 8);
    const int back_top = g_gallery_top + (g_gallery_size / 10);
    draw_rect_outline(back_left, back_top, back_left + back_size, back_top + back_size, thickness, icon_color);

    const int front_size = back_size;
    const int front_left = g_gallery_left + (g_gallery_size / 10);
    const int front_top = g_gallery_top + (g_gallery_size - front_size) - (g_gallery_size / 10);
    // Clear the overlap region first so the front square reads as "on top".
    g_surface->fill_rect(front_left, front_top, front_left + front_size, front_top + front_size,
                          COLOR_TRANSPARENT, Z_ORDER_LEVEL_0);
    draw_rect_outline(front_left, front_top, front_left + front_size, front_top + front_size, thickness, icon_color);
    invalidate_camera_overlay_locked();
}

void redraw_settings() {
    const int pad = 2;
    g_surface->fill_rect(g_settings_left - pad, g_settings_top - pad,
                          g_settings_left + g_settings_size + pad, g_settings_top + g_settings_size + pad,
                          COLOR_TRANSPARENT, Z_ORDER_LEVEL_0);

    const unsigned int alpha = g_settings_pressed ? 255 : 210;
    const unsigned int dot_color = PIXEL_ARGB(255, 255, 255, alpha);

    // Three dots, evenly spaced on a horizontal line through the
    // button's center reads as an overflow/"more" menu at any size.
    const int cy = g_settings_top + g_settings_size / 2;
    const int dot_r = g_settings_size / 10 > 2 ? g_settings_size / 10 : 2;
    const int spacing = g_settings_size / 3;
    const int cx = g_settings_left + g_settings_size / 2;
    fill_circle(cx - spacing, cy, dot_r, dot_color);
    fill_circle(cx, cy, dot_r, dot_color);
    fill_circle(cx + spacing, cy, dot_r, dot_color);
    invalidate_camera_overlay_locked();
}

void redraw_flash() {
    if (g_surface == nullptr) return;
    const int pad = 2;
    g_surface->fill_rect(g_flash_left - pad, g_flash_top - pad,
                          g_flash_left + g_flash_size + pad, g_flash_top + g_flash_size + pad,
                          COLOR_TRANSPARENT, Z_ORDER_LEVEL_0);
    if (!g_flash_available) {
        invalidate_camera_overlay_locked();
        return;
    }

    const int cx = g_flash_left + g_flash_size / 2;
    const int cy = g_flash_top + g_flash_size / 2;

    // idle 210, pressed 255, off is dimmer on purpose
    int alpha = g_flash_pressed ? 255 : 210;
    if (g_flash_mode == 0) alpha = g_flash_pressed ? 145 : 95;
    const unsigned int bolt_color = PIXEL_ARGB(255, 255, 255, alpha);

    if (g_flash_mode == 2) {
        const unsigned int ring_color = PIXEL_ARGB(255, 255, 255, g_flash_pressed ? 255 : 230);
        fill_ring(cx, cy, g_flash_size / 2 - 2, 3, ring_color);
    }
    const int bolt_inset = (g_flash_mode == 2) ? 6 : 0;
    draw_flash_bolt(g_flash_left + bolt_inset, g_flash_top + bolt_inset,
                    g_flash_size - 2 * bolt_inset, bolt_color);
    if (g_flash_mode == 0) {
        draw_flash_slash(cx, cy, g_flash_size / 3, PIXEL_ARGB(255, 255, 255, 200));
    }
    invalidate_camera_overlay_locked();
}

// Zoom readout
//
// GuiLite does have a real text/font system, but
// it needs a compiled LATTICE_FONT_INFO font asset generated by
// GuiLite's own font conversion tool from a TTF there's no built in
// default font in GuiLite.h itself. Pulling in a whole glyph bitmap
// font asset for a handful of digits is a lot for "2.3x",
// so this draws digits as classic seven-segment bars instead, using
// the same fill_rect primitive as everything else in this file.

struct SevenSegPattern {
    bool a, b, c, d, e, f, g; // top, top right, bottom right, bottom, bottom left, top left, middle
};

SevenSegPattern digit_pattern(int digit) {
    switch (digit) {
        case 0: return {true, true, true, true, true, true, false};
        case 1: return {false, true, true, false, false, false, false};
        case 2: return {true, true, false, true, true, false, true};
        case 3: return {true, true, true, true, false, false, true};
        case 4: return {false, true, true, false, false, true, true};
        case 5: return {true, false, true, true, false, true, true};
        case 6: return {true, false, true, true, true, true, true};
        case 7: return {true, true, true, false, false, false, false};
        case 8: return {true, true, true, true, true, true, true};
        case 9: return {true, true, true, true, false, true, true};
        default: return {false, false, false, false, false, false, false};
    }
} // cool way to do it i know

// Draws one digit within [left, top] .. [left+w, top+h]. Returns w
// for layout purposes. Stroke is deliberately thin (w/6, not a chunky w/4) as i found this alot better personally.
int draw_seven_seg_digit(int left, int top, int w, int h, int digit, unsigned int color) {
    const SevenSegPattern seg = digit_pattern(digit);
    const int thickness = w / 6 > 1 ? w / 6 : 2;
    const int mid_y = top + h / 2;

    if (seg.a) g_surface->fill_rect(left, top, left + w, top + thickness, color, Z_ORDER_LEVEL_0);
    if (seg.g) g_surface->fill_rect(left, mid_y - thickness / 2, left + w, mid_y + thickness / 2, color, Z_ORDER_LEVEL_0);
    if (seg.d) g_surface->fill_rect(left, top + h - thickness, left + w, top + h, color, Z_ORDER_LEVEL_0);
    if (seg.f) g_surface->fill_rect(left, top, left + thickness, mid_y, color, Z_ORDER_LEVEL_0);
    if (seg.b) g_surface->fill_rect(left + w - thickness, top, left + w, mid_y, color, Z_ORDER_LEVEL_0);
    if (seg.e) g_surface->fill_rect(left, mid_y, left + thickness, top + h, color, Z_ORDER_LEVEL_0);
    if (seg.c) g_surface->fill_rect(left + w - thickness, mid_y, left + w, top + h, color, Z_ORDER_LEVEL_0);

    return w;
}

// Draws a small "x"  to read as a multiplier suffix (2.3x).
void draw_x_mark(int cx, int cy, int half_size, int thickness, unsigned int color) {
    for (int i = -half_size; i <= half_size; i++) {
        g_surface->fill_rect(cx + i - thickness / 2, cy + i - thickness / 2,
                              cx + i + thickness / 2, cy + i + thickness / 2, color, Z_ORDER_LEVEL_0);
        g_surface->fill_rect(cx + i - thickness / 2, cy - i - thickness / 2,
                              cx + i + thickness / 2, cy - i + thickness / 2, color, Z_ORDER_LEVEL_0);
    }
}

void redraw_zoom_badge() {
    if (g_surface == nullptr) return;
    // Always clear the full reserved badge area first the digit
    // count can change between updates
    // ("9.9x" -> "1.0x"), so a bounding box clear sized to the
    // max possible badge avoids leaving stray pixels behind.
    g_surface->fill_rect(g_zoom_badge_cx - g_zoom_badge_max_w / 2, g_zoom_badge_top,
                          g_zoom_badge_cx + g_zoom_badge_max_w / 2, g_zoom_badge_top + g_zoom_badge_h,
                          COLOR_TRANSPARENT, Z_ORDER_LEVEL_0);
    invalidate_camera_overlay_locked();

    // Hidden at the default 1.0x only show while actually zoomed in
    // or out, as its pretty stupid to show a zoom indicator when your not zoomed in...
    const float ZOOM_HIDE_EPSILON = 0.05f;
    if (fabsf(g_zoom_ratio - 1.0f) < ZOOM_HIDE_EPSILON) {
        return;
    }

    char text[8];
    float clamped = g_zoom_ratio;
    if (clamped < 0.0f) clamped = 0.0f;
    if (clamped > 99.9f) clamped = 99.9f;
    snprintf(text, sizeof(text), "%.1f", static_cast<double>(clamped));

    // Layout: measure first (digit widths + dot + gaps + x-mark), then
    // draw centered on g_zoom_badge_cx.
    const int digit_h = g_zoom_badge_h;
    const int digit_w = digit_h * 3 / 5;
    const int gap = digit_h / 6;
    const int dot_size = digit_h / 6;
    const int x_mark_half = digit_h / 3;
    const int x_mark_thickness = digit_h / 10 > 1 ? digit_h / 10 : 2;

    int content_w = 0;
    for (const char* p = text; *p != '\0'; p++) {
        if (*p == '.') {
            content_w += dot_size + gap;
        } else {
            content_w += digit_w + gap;
        }
    }
    content_w += x_mark_half * 2; // room for the trailing x mark

    int cursor_x = g_zoom_badge_cx - content_w / 2;
    const unsigned int color = PIXEL_ARGB(255, 255, 255, 235);

    for (const char* p = text; *p != '\0'; p++) {
        if (*p == '.') {
            g_surface->fill_rect(cursor_x, g_zoom_badge_top + digit_h - dot_size,
                                  cursor_x + dot_size, g_zoom_badge_top + digit_h, color, Z_ORDER_LEVEL_0);
            cursor_x += dot_size + gap;
        } else {
            draw_seven_seg_digit(cursor_x, g_zoom_badge_top, digit_w, digit_h, *p - '0', color);
            cursor_x += digit_w + gap;
        }
    }
    draw_x_mark(cursor_x + x_mark_half, g_zoom_badge_top + digit_h / 2, x_mark_half, x_mark_thickness, color);
}

void clear_focus_reticle_area(int r) {
    const int pad = 4;
    g_surface->fill_rect(g_focus_x - r - pad, g_focus_y - r - pad,
                          g_focus_x + r + pad, g_focus_y + r + pad, COLOR_TRANSPARENT, Z_ORDER_LEVEL_0);
}

int focus_reticle_radius() {
    return g_width / 10;
}

bool rects_overlap(int l1, int t1, int r1, int b1, int l2, int t2, int r2, int b2) {
    return l1 <= r2 && r1 >= l2 && t1 <= b2 && b1 >= t2;
}

// clear_focus_reticle_area() blindly punches a transparent square out of
// the buffer at the reticle's location. If that square overlaps the
// shutter or gallery button, it takes a bite out of them too since
// clearing doesn't know what else was drawn there. Redraw whichever
// button(s) the just cleared square overlapped so they heal immediately
// instead of staying visibly broken until next pressed.
void redraw_buttons_overlapping_focus_area(int r) {
    const int pad = 4;
    const int left = g_focus_x - r - pad;
    const int top = g_focus_y - r - pad;
    const int right = g_focus_x + r + pad;
    const int bottom = g_focus_y + r + pad;

    const int shutter_pad = 2;
    if (rects_overlap(left, top, right, bottom,
                       g_shutter_cx - g_shutter_radius - shutter_pad,
                       g_shutter_cy - g_shutter_radius - shutter_pad,
                       g_shutter_cx + g_shutter_radius + shutter_pad,
                       g_shutter_cy + g_shutter_radius + shutter_pad)) {
        redraw_shutter();
    }

    const int gallery_pad = 2;
    if (rects_overlap(left, top, right, bottom,
                       g_gallery_left - gallery_pad,
                       g_gallery_top - gallery_pad,
                       g_gallery_left + g_gallery_size + gallery_pad,
                       g_gallery_top + g_gallery_size + gallery_pad)) {
        redraw_gallery();
    }

    const int flash_pad = 2;
    if (g_flash_available && rects_overlap(left, top, right, bottom,
                                           g_flash_left - flash_pad,
                                           g_flash_top - flash_pad,
                                           g_flash_left + g_flash_size + flash_pad,
                                           g_flash_top + g_flash_size + flash_pad)) {
        redraw_flash();
    }

    const int settings_pad = 2;
    if (rects_overlap(left, top, right, bottom,
                       g_settings_left - settings_pad,
                       g_settings_top - settings_pad,
                       g_settings_left + g_settings_size + settings_pad,
                       g_settings_top + g_settings_size + settings_pad)) {
        redraw_settings();
    }

    const int zoom_left = g_zoom_badge_cx - g_zoom_badge_max_w / 2;
    const int zoom_right = g_zoom_badge_cx + g_zoom_badge_max_w / 2;
    const int zoom_bottom = g_zoom_badge_top + g_zoom_badge_h;
    if (rects_overlap(left, top, right, bottom,
                      zoom_left, g_zoom_badge_top, zoom_right, zoom_bottom)) {
        redraw_zoom_badge();
    }
}

void draw_focus_reticle() {
    const unsigned int color = PIXEL_ARGB(255, 214, 64, 255);
    fill_ring(g_focus_x, g_focus_y, focus_reticle_radius(), 3, color);
}

// controls clear their own rect first, which can take a bite
// out of a live reticle, so call this after those redraws
void restore_focus_if_visible() {
    if (g_focus_visible) {
        draw_focus_reticle();
        invalidate_camera_overlay_locked();
    }
}

} // namespace

extern "C" void start_camera_overlay(int width, int height) {
    std::lock_guard<std::mutex> lock(g_overlay_mutex);
    if (g_surface != nullptr) {
        return; // already started
    }
    if (width <= 0 || height <= 0 ||
        static_cast<uint64_t>(width) * height > SIZE_MAX / 4u) {
        return;
    }
    g_width = width;
    g_height = height;

    const int color_bytes = 4; // ARGB8888
    const size_t fb_bytes = static_cast<size_t>(width) * height * color_bytes;
    g_phy_fb = malloc(fb_bytes);
    if (g_phy_fb == nullptr) {
        g_width = 0;
        g_height = 0;
        return;
    }
    memset(g_phy_fb, 0, fb_bytes);

    static c_surface surface(width, height, color_bytes, Z_ORDER_LEVEL_0);
    static c_display display(g_phy_fb, width, height, &surface, nullptr);
    g_surface = &surface;
    g_display = &display;

    // Whole buffer starts fully transparent so the camera preview
    // beneath shows through everywhere except the buttons.
    g_surface->fill_rect(0, 0, width - 1, height - 1, COLOR_TRANSPARENT, Z_ORDER_LEVEL_0);

    // Shutter button: centered horizontally, near the bottom, sized
    // relative to the logical overlay resolution so it looks right at
    // any physical screen size.
    g_shutter_radius = width / 8;
    g_shutter_cx = width / 2;
    g_shutter_cy = height - g_shutter_radius - (height / 20);

    // Gallery button: bottom left, around half the shutter's diameter,
    // vertically centered against the shutter. Bottom right is
    // deliberately left free room for a future control there which would make more sense
    g_gallery_size = g_shutter_radius; // ~ half the shutter's diameter
    g_gallery_left = width / 12;
    g_gallery_top = g_shutter_cy - (g_gallery_size / 2);

    // Settings button: top right corner, out of the main shutter/
    // gallery row entirely. Smaller than the gallery button since it's
    // a secondary/infrequent action, not a primary shooting control.
    g_settings_size = height / 18;
    g_settings_left = width - g_settings_size - (width / 20);
    g_settings_top = height / 30;

    // bolt sits right left of settings, same size/top. gap
    // is real because point_in_rect is inclusive on both ends
    g_flash_size = g_settings_size;
    const int flash_gap = g_settings_size / 3 > 4 ? g_settings_size / 3 : 5;
    g_flash_left = g_settings_left - flash_gap - g_flash_size;
    g_flash_top = g_settings_top;

    // Zoom readout: top center. Sized small again i think it looks better that way
    g_zoom_badge_h = height / 40;
    g_zoom_badge_top = height / 30;
    g_zoom_badge_cx = width / 2;
    g_zoom_badge_max_w = width / 4;
    // clamp after bolt geometry so the clear rect cant eat it
    int zoom_half = g_zoom_badge_max_w / 2;
    const int available_half = g_flash_left - 4 - g_zoom_badge_cx;
    if (zoom_half > available_half) {
        zoom_half = available_half > 0 ? available_half : 0;
    }
    g_zoom_badge_max_w = zoom_half * 2;
    if (g_zoom_badge_max_w < 4 * g_zoom_badge_h) {
        g_zoom_badge_h = g_zoom_badge_max_w / 4;
    }

    redraw_shutter();
    redraw_gallery();
    redraw_flash();
    redraw_settings();
    redraw_zoom_badge();
    invalidate_camera_overlay_locked();
}

extern "C" int touch_camera_overlay(int x, int y, int is_down) {
    std::unique_lock<std::mutex> lock(g_overlay_mutex);
    if (g_surface == nullptr) {
        return 0;
    }
    const bool down = is_down != 0;
    const bool inside_shutter = g_shutter_enabled && point_in_circle(x, y, g_shutter_cx, g_shutter_cy, g_shutter_radius);
    const bool inside_gallery = point_in_rect(x, y, g_gallery_left, g_gallery_top, g_gallery_size);
    const bool inside_flash = g_flash_available && point_in_rect(x, y, g_flash_left, g_flash_top, g_flash_size);
    const bool inside_settings = point_in_rect(x, y, g_settings_left, g_settings_top, g_settings_size);
    const int inside_any = (inside_shutter || inside_gallery || inside_flash || inside_settings) ? 1 : 0;

    if (down) {
        if (g_active_control != ActiveControl::NONE) {
            return inside_any; // a gesture is already in progress
        }
        if (inside_shutter) {
            g_active_control = ActiveControl::SHUTTER;
            g_shutter_pressed = true;
            redraw_shutter();
            restore_focus_if_visible();
        } else if (inside_gallery) {
            g_active_control = ActiveControl::GALLERY;
            g_gallery_pressed = true;
            redraw_gallery();
            restore_focus_if_visible();
        } else if (inside_flash) {
            g_active_control = ActiveControl::FLASH;
            g_flash_pressed = true;
            redraw_flash();
            restore_focus_if_visible();
        } else if (inside_settings) {
            g_active_control = ActiveControl::SETTINGS;
            g_settings_pressed = true;
            redraw_settings();
            restore_focus_if_visible();
        }
        return inside_any;
    }

    // ACTION_UP only fires if release lands back inside the button
    // it started on. callback runs unlocked because it can
    // call straight back into setFlashMode()/setShutterEnabled()
    button_pressed_callback callback = nullptr;
    switch (g_active_control) {
        case ActiveControl::SHUTTER: {
            g_shutter_pressed = false;
            redraw_shutter();
            const bool inside = point_in_circle(x, y, g_shutter_cx, g_shutter_cy, g_shutter_radius);
            if (g_shutter_enabled && inside) callback = g_shutter_callback;
            restore_focus_if_visible();
            break;
        }
        case ActiveControl::GALLERY: {
            g_gallery_pressed = false;
            redraw_gallery();
            const bool inside = point_in_rect(x, y, g_gallery_left, g_gallery_top, g_gallery_size);
            if (inside) callback = g_gallery_callback;
            restore_focus_if_visible();
            break;
        }
        case ActiveControl::FLASH: {
            g_flash_pressed = false;
            redraw_flash();
            const bool inside = g_flash_available &&
                point_in_rect(x, y, g_flash_left, g_flash_top, g_flash_size);
            if (inside) callback = g_flash_callback;
            restore_focus_if_visible();
            break;
        }
        case ActiveControl::SETTINGS: {
            g_settings_pressed = false;
            redraw_settings();
            const bool inside = point_in_rect(x, y, g_settings_left, g_settings_top, g_settings_size);
            if (inside) callback = g_settings_callback;
            restore_focus_if_visible();
            break;
        }
        case ActiveControl::NONE:
        default:
            break;
    }
    g_active_control = ActiveControl::NONE;
    lock.unlock();
    if (callback != nullptr) {
        callback();
    }
    return inside_any;
}

extern "C" void cancel_camera_overlay_touch() {
    std::lock_guard<std::mutex> lock(g_overlay_mutex);
    if (g_surface == nullptr) return;
    if (g_shutter_pressed) {
        g_shutter_pressed = false;
        redraw_shutter();
    }
    if (g_gallery_pressed) {
        g_gallery_pressed = false;
        redraw_gallery();
    }
    if (g_flash_pressed) {
        g_flash_pressed = false;
        redraw_flash();
    }
    if (g_settings_pressed) {
        g_settings_pressed = false;
        redraw_settings();
    }
    g_active_control = ActiveControl::NONE;
    restore_focus_if_visible();
    invalidate_camera_overlay_locked();
}

extern "C" void* get_camera_overlay_fb(int* out_width, int* out_height) {
    std::lock_guard<std::mutex> lock(g_overlay_mutex);
    if (out_width != nullptr) {
        *out_width = g_width;
    }
    if (out_height != nullptr) {
        *out_height = g_height;
    }
    return g_phy_fb;
}

extern "C" void* consume_camera_overlay_fb(int* out_width, int* out_height) {
    std::lock_guard<std::mutex> lock(g_overlay_mutex);
    if (g_display == nullptr || g_surface == nullptr) {
        if (out_width != nullptr) *out_width = 0;
        if (out_height != nullptr) *out_height = 0;
        return nullptr;
    }
    // GuiLite tracks writes, this advances read index only when a
    // write happened since last consume
    return g_display->get_updated_fb(out_width, out_height);
}

extern "C" int copy_camera_overlay_fb(void* dst, int dst_stride, int dst_height) {
    std::lock_guard<std::mutex> lock(g_overlay_mutex);
    if (dst == nullptr || dst_stride <= 0 || dst_height <= 0 ||
        g_display == nullptr || g_surface == nullptr) {
        return 0;
    }

    // check the dest against our own geometry before get_updated_fb,
    // that advances the read index even when we cant copy so a bad
    // dest would swallow the dirty frame and never draw it
    if (dst_height != g_height) return 0;
    const uint64_t row_bytes64 = static_cast<uint64_t>(g_width) * 4u;
    if (row_bytes64 > static_cast<uint64_t>(std::numeric_limits<int>::max()) ||
        static_cast<uint64_t>(dst_stride) < row_bytes64) {
        return 0;
    }

    int fb_width = 0;
    int fb_height = 0;
    void* fb = g_display->get_updated_fb(&fb_width, &fb_height);
    if (fb == nullptr || fb_width != g_width || fb_height != g_height) {
        return 0;
    }

    const size_t row_bytes = static_cast<size_t>(row_bytes64);
    auto* src = static_cast<const uint8_t*>(fb);
    auto* out = static_cast<uint8_t*>(dst);
    for (int row = 0; row < fb_height; ++row) {
        memcpy(out + static_cast<size_t>(row) * static_cast<size_t>(dst_stride),
               src + static_cast<size_t>(row) * row_bytes,
               row_bytes);
    }
    return fb_width;
}

extern "C" void invalidate_camera_overlay() {
    std::lock_guard<std::mutex> lock(g_overlay_mutex);
    invalidate_camera_overlay_locked();
}

extern "C" void set_shutter_pressed_callback(button_pressed_callback cb) {
    std::lock_guard<std::mutex> lock(g_overlay_mutex);
    g_shutter_callback = cb;
}

extern "C" void set_gallery_pressed_callback(button_pressed_callback cb) {
    std::lock_guard<std::mutex> lock(g_overlay_mutex);
    g_gallery_callback = cb;
}

extern "C" void set_settings_pressed_callback(button_pressed_callback cb) {
    std::lock_guard<std::mutex> lock(g_overlay_mutex);
    g_settings_callback = cb;
}

extern "C" void set_flash_pressed_callback(button_pressed_callback cb) {
    std::lock_guard<std::mutex> lock(g_overlay_mutex);
    g_flash_callback = cb;
}

extern "C" void set_flash_available(int available) {
    std::lock_guard<std::mutex> lock(g_overlay_mutex);
    const bool new_val = available != 0;
    if (new_val != g_flash_available) {
        g_flash_available = new_val;
        if (!new_val && g_active_control == ActiveControl::FLASH) {
            g_flash_pressed = false;
            g_active_control = ActiveControl::NONE;
        }
        redraw_flash();
        restore_focus_if_visible();
    }
}

extern "C" void set_flash_mode(int mode) {
    std::lock_guard<std::mutex> lock(g_overlay_mutex);
    const int clamped = mode < 0 ? 0 : (mode > 2 ? 2 : mode);
    if (clamped != g_flash_mode) {
        g_flash_mode = clamped;
        redraw_flash();
        restore_focus_if_visible();
    }
}

extern "C" void set_shutter_enabled(int enabled) {
    std::lock_guard<std::mutex> lock(g_overlay_mutex);
    if (g_surface == nullptr) {
        return;
    }
    const bool new_val = enabled != 0;
    if (new_val != g_shutter_enabled) {
        g_shutter_enabled = new_val;
        redraw_shutter();
        restore_focus_if_visible();
    }
}

extern "C" void set_zoom_ratio(float ratio) {
    std::lock_guard<std::mutex> lock(g_overlay_mutex);
    // keep the ratio even before start, redraw_zoom_badge just no ops
    // until the fb exists, otherwise an early camera zoom update is lost
    // Small dead zone so float jitter from the camera pipeline doesn't
    // trigger a redraw every frame.
    if (fabsf(ratio - g_zoom_ratio) < 0.05f) {
        return;
    }
    g_zoom_ratio = ratio;
    redraw_zoom_badge();
    restore_focus_if_visible();
}

extern "C" void show_focus_reticle(int x, int y) {
    std::lock_guard<std::mutex> lock(g_overlay_mutex);
    if (g_surface == nullptr) {
        return;
    }
    if (g_focus_visible) {
        clear_focus_reticle_area(focus_reticle_radius());
        redraw_buttons_overlapping_focus_area(focus_reticle_radius());
    }
    g_focus_x = x;
    g_focus_y = y;
    g_focus_visible = true;
    g_focus_shown_at = std::chrono::steady_clock::now();
    draw_focus_reticle();
    invalidate_camera_overlay_locked();
}

extern "C" void tick_camera_overlay() {
    std::lock_guard<std::mutex> lock(g_overlay_mutex);
    if (g_surface == nullptr || !g_focus_visible) {
        return;
    }
    const auto elapsed_ms = std::chrono::duration_cast<std::chrono::milliseconds>(
        std::chrono::steady_clock::now() - g_focus_shown_at
    ).count();
    if (elapsed_ms >= FOCUS_RETICLE_DURATION_MS) {
        clear_focus_reticle_area(focus_reticle_radius());
        redraw_buttons_overlapping_focus_area(focus_reticle_radius());
        g_focus_visible = false;
        invalidate_camera_overlay_locked();
    }
}