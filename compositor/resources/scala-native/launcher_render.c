/*
 * Launcher widget rendering for SWC compositor.
 *
 * Provides:
 * - Custom wlr_buffer implementation for raw ARGB8888 pixel data; the
 *   pixels are written from Scala (core.widget.RasterNative over pixfont)
 *   through helper_launcher_buffer_get_data
 * - Scene buffer helpers for wlr_scene integration
 * - XKB keysym-to-UTF32 conversion
 */

#define _POSIX_C_SOURCE 199309L
#define WLR_USE_UNSTABLE

#include <wayland-server-core.h>
#include <wlr/interfaces/wlr_buffer.h>
#include <wlr/types/wlr_scene.h>
#include <xkbcommon/xkbcommon.h>
#include <drm_fourcc.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>

/* ── Custom wlr_buffer for raw ARGB8888 pixel data ──────────────── */

struct launcher_buffer {
    struct wlr_buffer base;
    uint8_t *data;
    uint32_t stride;
};

static void lb_destroy(struct wlr_buffer *wlr_buf) {
    struct launcher_buffer *buf = wl_container_of(wlr_buf, buf, base);
    free(buf->data);
    free(buf);
}

static bool lb_begin_data_ptr_access(struct wlr_buffer *wlr_buf,
        uint32_t flags, void **data, uint32_t *format, size_t *stride) {
    struct launcher_buffer *buf = wl_container_of(wlr_buf, buf, base);
    *data = buf->data;
    *format = DRM_FORMAT_ARGB8888;
    *stride = buf->stride;
    return true;
}

static void lb_end_data_ptr_access(struct wlr_buffer *wlr_buf) {
    /* no-op */
}

static const struct wlr_buffer_impl launcher_buffer_impl = {
    .destroy = lb_destroy,
    .begin_data_ptr_access = lb_begin_data_ptr_access,
    .end_data_ptr_access = lb_end_data_ptr_access,
};

/* ── Buffer management ──────────────────────────────────────────── */

struct wlr_buffer *helper_launcher_buffer_create(int width, int height) {
    struct launcher_buffer *buf = calloc(1, sizeof(*buf));
    if (!buf) return NULL;
    buf->stride = (uint32_t)width * 4;
    buf->data = calloc((size_t)width * (size_t)height, 4);
    if (!buf->data) {
        free(buf);
        return NULL;
    }
    wlr_buffer_init(&buf->base, &launcher_buffer_impl, width, height);
    return &buf->base;
}

/*
 * The pixel sink: tightly packed ARGB8888, stride = width * 4, so
 * the Scala raster uses the width as its pitch. The size accessors read the
 * wlr_buffer's own fields so the raster can never outrun the allocation.
 */
uint8_t *helper_launcher_buffer_get_data(struct wlr_buffer *wlr_buf) {
    struct launcher_buffer *buf = wl_container_of(wlr_buf, buf, base);
    return buf->data;
}

int helper_launcher_buffer_width(struct wlr_buffer *wlr_buf) { return wlr_buf->width; }
int helper_launcher_buffer_height(struct wlr_buffer *wlr_buf) { return wlr_buf->height; }
