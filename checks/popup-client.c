/* popup-client — end-to-end regression probe for xdg_popup mapping.
 *
 * Creates a toplevel, then a popup on it, and reports whether the compositor
 * ever answers the popup's initial commit with a configure. A popup that is
 * never configured can never attach a buffer (xdg-shell forbids it) and so
 * never maps — which is what "right-click does nothing" looks like from the
 * outside. swc grafted popups into the scene graph but sent no configure; a
 * build-only check cannot see that, hence this client.
 *
 * Two cases. A popup well inside the screen must be configured at all
 * (POPUP_OK). A popup anchored far off-screen must come back configured at a
 * position the compositor moved (UNCONSTRAIN_OK) — the client asks in
 * parent-surface coordinates and cannot see the output, so only the compositor
 * can keep a menu on-screen. Exits 1 with POPUP_TIMEOUT / UNCONSTRAIN_FAIL.
 *
 *   cc -o popup-client checks/popup-client.c \
 *      strutlib/resources/scala-native/protocols/xdg-shell-protocol.c \
 *      -Istrutlib/resources/scala-native/protocols $(pkg-config --cflags --libs wayland-client)
 */
#define _GNU_SOURCE
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>
#include <wayland-client.h>

#include "xdg-shell-client-protocol.h"

static struct wl_compositor *compositor;
static struct wl_shm *shm;
static struct xdg_wm_base *wm_base;

static int toplevel_configured;
static int popup_configured;   /* xdg_surface.configure arrived for the popup */
static int popup_dismissed;    /* xdg_popup.popup_done                        */

static void wm_base_ping(void *data, struct xdg_wm_base *base, uint32_t serial) {
    xdg_wm_base_pong(base, serial);
}
static const struct xdg_wm_base_listener wm_base_listener = { .ping = wm_base_ping };

static void registry_global(void *data, struct wl_registry *registry, uint32_t name,
                            const char *iface, uint32_t version) {
    if (strcmp(iface, wl_compositor_interface.name) == 0) {
        compositor = wl_registry_bind(registry, name, &wl_compositor_interface, 4);
    } else if (strcmp(iface, wl_shm_interface.name) == 0) {
        shm = wl_registry_bind(registry, name, &wl_shm_interface, 1);
    } else if (strcmp(iface, xdg_wm_base_interface.name) == 0) {
        wm_base = wl_registry_bind(registry, name, &xdg_wm_base_interface, 1);
        xdg_wm_base_add_listener(wm_base, &wm_base_listener, NULL);
    }
}
static void registry_global_remove(void *data, struct wl_registry *r, uint32_t name) {}
static const struct wl_registry_listener registry_listener = {
    .global = registry_global, .global_remove = registry_global_remove
};

/* An all-opaque ARGB buffer. Content is irrelevant — only that one exists. */
static struct wl_buffer *make_buffer(int width, int height) {
    int stride = width * 4;
    int size = stride * height;
    int fd = memfd_create("swc-popup-test", MFD_CLOEXEC);
    if (fd < 0 || ftruncate(fd, size) < 0) {
        return NULL;
    }
    void *mapped = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (mapped == MAP_FAILED) {
        close(fd);
        return NULL;
    }
    memset(mapped, 0xFF, size);
    struct wl_shm_pool *pool = wl_shm_create_pool(shm, fd, size);
    struct wl_buffer *buffer =
        wl_shm_pool_create_buffer(pool, 0, width, height, stride, WL_SHM_FORMAT_ARGB8888);
    wl_shm_pool_destroy(pool);
    close(fd);
    return buffer;
}

static void toplevel_surface_configure(void *data, struct xdg_surface *xdg_surface, uint32_t serial) {
    xdg_surface_ack_configure(xdg_surface, serial);
    toplevel_configured = 1;
}
static const struct xdg_surface_listener toplevel_surface_listener = {
    .configure = toplevel_surface_configure
};

static struct wl_surface *popup_surface;
static int32_t placed_x, placed_y;   /* position from xdg_popup.configure */

static void popup_surface_configure(void *data, struct xdg_surface *xdg_surface, uint32_t serial) {
    xdg_surface_ack_configure(xdg_surface, serial);
    /* Only now may a buffer be attached — this is the step the missing
     * configure made unreachable. */
    struct wl_buffer *buffer = make_buffer(120, 80);
    if (buffer != NULL) {
        wl_surface_attach(popup_surface, buffer, 0, 0);
        wl_surface_damage_buffer(popup_surface, 0, 0, 120, 80);
        wl_surface_commit(popup_surface);
        popup_configured = 1;
    }
}
static const struct xdg_surface_listener popup_surface_listener = {
    .configure = popup_surface_configure
};

static void popup_configure(void *data, struct xdg_popup *popup,
                            int32_t x, int32_t y, int32_t width, int32_t height) {
    fprintf(stderr, "popup-client: xdg_popup.configure %dx%d+%d+%d\n", width, height, x, y);
    placed_x = x;
    placed_y = y;
}
static void popup_done(void *data, struct xdg_popup *popup) { popup_dismissed = 1; }
static const struct xdg_popup_listener popup_listener = {
    .configure = popup_configure, .popup_done = popup_done
};

/* Open one popup anchored at (anchor_x, anchor_y) in parent-surface
 * coordinates, drive it to the point where it has been configured and has a
 * buffer, then tear it down. Returns 0 on success. */
static int probe_popup(struct wl_display *display, struct xdg_surface *parent,
                       int32_t anchor_x, int32_t anchor_y) {
    popup_configured = 0;
    popup_dismissed = 0;
    placed_x = anchor_x;
    placed_y = anchor_y;

    struct xdg_positioner *positioner = xdg_wm_base_create_positioner(wm_base);
    xdg_positioner_set_size(positioner, 120, 80);
    xdg_positioner_set_anchor_rect(positioner, anchor_x, anchor_y, 20, 20);
    xdg_positioner_set_anchor(positioner, XDG_POSITIONER_ANCHOR_BOTTOM_LEFT);
    xdg_positioner_set_gravity(positioner, XDG_POSITIONER_GRAVITY_BOTTOM_RIGHT);
    /* Ask to be kept on-screen — the compositor still has to act on it. */
    xdg_positioner_set_constraint_adjustment(
        positioner,
        XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_SLIDE_X |
        XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_SLIDE_Y |
        XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_FLIP_X |
        XDG_POSITIONER_CONSTRAINT_ADJUSTMENT_FLIP_Y);

    popup_surface = wl_compositor_create_surface(compositor);
    struct xdg_surface *popup_xdg_surface = xdg_wm_base_get_xdg_surface(wm_base, popup_surface);
    xdg_surface_add_listener(popup_xdg_surface, &popup_surface_listener, NULL);
    struct xdg_popup *popup = xdg_surface_get_popup(popup_xdg_surface, parent, positioner);
    xdg_popup_add_listener(popup, &popup_listener, NULL);
    xdg_positioner_destroy(positioner);
    wl_surface_commit(popup_surface);  /* initial commit — awaits a configure */

    while (!popup_configured && !popup_dismissed && wl_display_dispatch(display) != -1) {
    }
    if (!popup_configured) {
        return -1;
    }
    wl_display_roundtrip(display);

    xdg_popup_destroy(popup);
    xdg_surface_destroy(popup_xdg_surface);
    wl_surface_destroy(popup_surface);
    popup_surface = NULL;
    wl_display_roundtrip(display);
    return 0;
}

static void on_timeout(int signum) {
    fprintf(stderr, "POPUP_TIMEOUT: popup was never configured "
                    "(toplevel_configured=%d, dismissed=%d)\n",
            toplevel_configured, popup_dismissed);
    _exit(1);
}

static int fail(const char *msg) {
    fprintf(stderr, "POPUP_FAIL: %s\n", msg);
    return 1;
}

int main(void) {
    signal(SIGALRM, on_timeout);
    alarm(15);

    struct wl_display *display = wl_display_connect(NULL);
    if (display == NULL) {
        return fail("cannot connect to WAYLAND_DISPLAY");
    }
    struct wl_registry *registry = wl_display_get_registry(display);
    wl_registry_add_listener(registry, &registry_listener, NULL);
    wl_display_roundtrip(display);

    if (compositor == NULL || shm == NULL || wm_base == NULL) {
        return fail("compositor, wl_shm or xdg_wm_base global missing");
    }

    /* ── Toplevel ──────────────────────────────────────────────────── */
    struct wl_surface *surface = wl_compositor_create_surface(compositor);
    struct xdg_surface *xdg_surface = xdg_wm_base_get_xdg_surface(wm_base, surface);
    xdg_surface_add_listener(xdg_surface, &toplevel_surface_listener, NULL);
    struct xdg_toplevel *toplevel = xdg_surface_get_toplevel(xdg_surface);
    xdg_toplevel_set_title(toplevel, "swc popup probe");
    xdg_toplevel_set_app_id(toplevel, "swc-popup-client");
    wl_surface_commit(surface);

    while (!toplevel_configured && wl_display_dispatch(display) != -1) {
    }
    struct wl_buffer *buffer = make_buffer(400, 300);
    if (buffer == NULL) {
        return fail("could not allocate shm buffer");
    }
    wl_surface_attach(surface, buffer, 0, 0);
    wl_surface_damage_buffer(surface, 0, 0, 400, 300);
    wl_surface_commit(surface);
    wl_display_roundtrip(display);
    fprintf(stderr, "popup-client: toplevel mapped\n");

    /* ── Case 1: a popup well inside the screen must simply appear ──── */
    if (probe_popup(display, xdg_surface, 10, 10) != 0) {
        return fail("popup was never configured — it can never map (SWC popup fix)");
    }
    printf("POPUP_OK\n");

    /* ── Case 2: a popup anchored off-screen must be pulled back ─────
     * The anchor is far beyond any plausible output. An unconstraining
     * compositor slides or flips it back; one that ignores positioning echoes
     * the request. Comparing against the request needs no knowledge of the
     * output size, so this holds on any backend. */
    const int32_t far_off = 5000;
    if (probe_popup(display, xdg_surface, far_off, far_off) != 0) {
        return fail("off-screen popup was never configured");
    }
    if (placed_x >= far_off || placed_y >= far_off) {
        fprintf(stderr,
                "UNCONSTRAIN_FAIL: popup anchored at %d,%d was placed at %d,%d — "
                "not pulled back on-screen\n",
                far_off, far_off, placed_x, placed_y);
        return 1;
    }
    fprintf(stderr, "popup-client: off-screen anchor %d,%d placed at %d,%d\n",
            far_off, far_off, placed_x, placed_y);
    printf("UNCONSTRAIN_OK\n");
    return 0;
}
