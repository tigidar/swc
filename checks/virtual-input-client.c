/* virtual-input-client — probe for swc's virtual keyboard/pointer.
 *
 * Lists the registry (`GLOBAL <interface>` per global), then maps a toplevel
 * and prints what the seat delivers to it, one line each, flushed:
 *
 *   MAPPED                   first buffer committed after the first configure
 *   KEYBOARD_ENTER           wl_keyboard.enter on our surface
 *   KEY 0x<keysym>           wl_keyboard.key pressed, decoded with the keymap
 *                            the compositor sent (wtype uploads its own)
 *   POINTER_ENTER            wl_pointer.enter
 *   BUTTON <code> <state>    wl_pointer.button (272 = BTN_LEFT, 1 = pressed)
 *
 * `--registry` stops after the GLOBAL lines. Otherwise it runs until killed
 * (the check sends SIGTERM) or 45 s pass.
 *
 *   cc -o virtual-input-client checks/virtual-input-client.c \
 *      strutlib/resources/scala-native/protocols/xdg-shell-protocol.c \
 *      -Istrutlib/resources/scala-native/protocols \
 *      $(pkg-config --cflags --libs wayland-client xkbcommon)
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
#include <xkbcommon/xkbcommon.h>

#include "xdg-shell-client-protocol.h"

static struct wl_compositor *compositor;
static struct wl_shm *shm;
static struct xdg_wm_base *wm_base;
static struct wl_seat *seat;
static struct wl_keyboard *keyboard;
static struct wl_pointer *pointer;

static struct wl_surface *surface;
static int32_t pending_w, pending_h;
static int mapped;

static struct xkb_context *xkb_ctx;
static struct xkb_keymap *xkb_keymap;
static struct xkb_state *xkb_state;

/* ── Keyboard ──────────────────────────────────────────────────────── */

static void kb_keymap(void *data, struct wl_keyboard *kb, uint32_t format, int32_t fd, uint32_t size) {
    if (format != WL_KEYBOARD_KEYMAP_FORMAT_XKB_V1) {
        close(fd);
        return;
    }
    char *map = mmap(NULL, size, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (map == MAP_FAILED) {
        return;
    }
    struct xkb_keymap *km = xkb_keymap_new_from_string(xkb_ctx, map, XKB_KEYMAP_FORMAT_TEXT_V1,
                                                       XKB_KEYMAP_COMPILE_NO_FLAGS);
    munmap(map, size);
    if (km == NULL) {
        fprintf(stderr, "virtual-input-client: keymap did not compile\n");
        return;
    }
    if (xkb_state) xkb_state_unref(xkb_state);
    if (xkb_keymap) xkb_keymap_unref(xkb_keymap);
    xkb_keymap = km;
    xkb_state = xkb_state_new(km);
}
static void kb_enter(void *data, struct wl_keyboard *kb, uint32_t serial,
                     struct wl_surface *s, struct wl_array *keys) {
    printf("KEYBOARD_ENTER\n");
    fflush(stdout);
}
static void kb_leave(void *data, struct wl_keyboard *kb, uint32_t serial, struct wl_surface *s) {}
static void kb_key(void *data, struct wl_keyboard *kb, uint32_t serial, uint32_t time,
                   uint32_t key, uint32_t state) {
    if (state != WL_KEYBOARD_KEY_STATE_PRESSED) return;
    if (xkb_state == NULL) {
        printf("KEY_NO_KEYMAP %u\n", key);
    } else {
        /* evdev keycode + 8 = XKB keycode */
        printf("KEY 0x%x\n", xkb_state_key_get_one_sym(xkb_state, key + 8));
    }
    fflush(stdout);
}
static void kb_modifiers(void *data, struct wl_keyboard *kb, uint32_t serial, uint32_t depressed,
                         uint32_t latched, uint32_t locked, uint32_t group) {
    if (xkb_state) xkb_state_update_mask(xkb_state, depressed, latched, locked, 0, 0, group);
}
static void kb_repeat_info(void *data, struct wl_keyboard *kb, int32_t rate, int32_t delay) {}
static const struct wl_keyboard_listener keyboard_listener = {
    .keymap = kb_keymap, .enter = kb_enter, .leave = kb_leave, .key = kb_key,
    .modifiers = kb_modifiers, .repeat_info = kb_repeat_info,
};

/* ── Pointer ───────────────────────────────────────────────────────── */

static void ptr_enter(void *data, struct wl_pointer *p, uint32_t serial, struct wl_surface *s,
                      wl_fixed_t x, wl_fixed_t y) {
    printf("POINTER_ENTER %d %d\n", wl_fixed_to_int(x), wl_fixed_to_int(y));
    fflush(stdout);
}
static void ptr_leave(void *data, struct wl_pointer *p, uint32_t serial, struct wl_surface *s) {}
static void ptr_motion(void *data, struct wl_pointer *p, uint32_t time, wl_fixed_t x, wl_fixed_t y) {}
static void ptr_button(void *data, struct wl_pointer *p, uint32_t serial, uint32_t time,
                       uint32_t button, uint32_t state) {
    printf("BUTTON %u %u\n", button, state);
    fflush(stdout);
}
static void ptr_axis(void *data, struct wl_pointer *p, uint32_t time, uint32_t axis, wl_fixed_t v) {}
/* wl_seat v5 events: libwayland aborts on a NULL listener slot. */
static void ptr_frame(void *data, struct wl_pointer *p) {}
static void ptr_axis_source(void *data, struct wl_pointer *p, uint32_t source) {}
static void ptr_axis_stop(void *data, struct wl_pointer *p, uint32_t time, uint32_t axis) {}
static void ptr_axis_discrete(void *data, struct wl_pointer *p, uint32_t axis, int32_t discrete) {}
static const struct wl_pointer_listener pointer_listener = {
    .enter = ptr_enter, .leave = ptr_leave, .motion = ptr_motion,
    .button = ptr_button, .axis = ptr_axis, .frame = ptr_frame,
    .axis_source = ptr_axis_source, .axis_stop = ptr_axis_stop, .axis_discrete = ptr_axis_discrete,
};

/* ── Seat ──────────────────────────────────────────────────────────── */

static void seat_capabilities(void *data, struct wl_seat *s, uint32_t caps) {
    if ((caps & WL_SEAT_CAPABILITY_KEYBOARD) && keyboard == NULL) {
        keyboard = wl_seat_get_keyboard(s);
        wl_keyboard_add_listener(keyboard, &keyboard_listener, NULL);
    }
    if ((caps & WL_SEAT_CAPABILITY_POINTER) && pointer == NULL) {
        pointer = wl_seat_get_pointer(s);
        wl_pointer_add_listener(pointer, &pointer_listener, NULL);
    }
    fprintf(stderr, "virtual-input-client: seat capabilities %u\n", caps);
}
static void seat_name(void *data, struct wl_seat *s, const char *name) {}
static const struct wl_seat_listener seat_listener = {
    .capabilities = seat_capabilities, .name = seat_name,
};

/* ── Registry ──────────────────────────────────────────────────────── */

static void wm_base_ping(void *data, struct xdg_wm_base *base, uint32_t serial) {
    xdg_wm_base_pong(base, serial);
}
static const struct xdg_wm_base_listener wm_base_listener = { .ping = wm_base_ping };

static void registry_global(void *data, struct wl_registry *registry, uint32_t name,
                            const char *iface, uint32_t version) {
    printf("GLOBAL %s\n", iface);
    if (strcmp(iface, wl_compositor_interface.name) == 0) {
        compositor = wl_registry_bind(registry, name, &wl_compositor_interface, 4);
    } else if (strcmp(iface, wl_shm_interface.name) == 0) {
        shm = wl_registry_bind(registry, name, &wl_shm_interface, 1);
    } else if (strcmp(iface, xdg_wm_base_interface.name) == 0) {
        wm_base = wl_registry_bind(registry, name, &xdg_wm_base_interface, 1);
        xdg_wm_base_add_listener(wm_base, &wm_base_listener, NULL);
    } else if (strcmp(iface, wl_seat_interface.name) == 0 && seat == NULL) {
        seat = wl_registry_bind(registry, name, &wl_seat_interface, 5);
        wl_seat_add_listener(seat, &seat_listener, NULL);
    }
}
static void registry_global_remove(void *data, struct wl_registry *r, uint32_t name) {}
static const struct wl_registry_listener registry_listener = {
    .global = registry_global, .global_remove = registry_global_remove
};

/* ── Toplevel ──────────────────────────────────────────────────────── */

static struct wl_buffer *make_buffer(int width, int height) {
    int stride = width * 4;
    int size = stride * height;
    int fd = memfd_create("swc-virtual-input-test", MFD_CLOEXEC);
    if (fd < 0 || ftruncate(fd, size) < 0) {
        return NULL;
    }
    void *pixels = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (pixels == MAP_FAILED) {
        close(fd);
        return NULL;
    }
    memset(pixels, 0xFF, size);
    munmap(pixels, size);
    struct wl_shm_pool *pool = wl_shm_create_pool(shm, fd, size);
    struct wl_buffer *buffer =
        wl_shm_pool_create_buffer(pool, 0, width, height, stride, WL_SHM_FORMAT_ARGB8888);
    wl_shm_pool_destroy(pool);
    close(fd);
    return buffer;
}

static void toplevel_configure(void *data, struct xdg_toplevel *t, int32_t w, int32_t h,
                               struct wl_array *states) {
    pending_w = w;
    pending_h = h;
}
static void toplevel_close(void *data, struct xdg_toplevel *t) { exit(0); }
static const struct xdg_toplevel_listener toplevel_listener = {
    .configure = toplevel_configure, .close = toplevel_close,
};

/* Fill whatever size the tiler gives, so the pointer lands on the surface. */
static void surface_configure(void *data, struct xdg_surface *xdg_surface, uint32_t serial) {
    xdg_surface_ack_configure(xdg_surface, serial);
    int w = pending_w > 0 ? pending_w : 640;
    int h = pending_h > 0 ? pending_h : 480;
    struct wl_buffer *buffer = make_buffer(w, h);
    if (buffer == NULL) {
        fprintf(stderr, "virtual-input-client: no shm buffer\n");
        exit(1);
    }
    wl_surface_attach(surface, buffer, 0, 0);
    wl_surface_damage_buffer(surface, 0, 0, w, h);
    wl_surface_commit(surface);
    if (!mapped) {
        mapped = 1;
        printf("MAPPED %dx%d\n", w, h);
        fflush(stdout);
    }
}
static const struct xdg_surface_listener surface_listener = { .configure = surface_configure };

static void on_signal(int signum) { _exit(0); }

int main(int argc, char **argv) {
    int registry_only = argc > 1 && strcmp(argv[1], "--registry") == 0;
    signal(SIGTERM, on_signal);
    signal(SIGALRM, on_signal);
    alarm(45);

    struct wl_display *display = wl_display_connect(NULL);
    if (display == NULL) {
        fprintf(stderr, "virtual-input-client: cannot connect to WAYLAND_DISPLAY\n");
        return 1;
    }
    struct wl_registry *registry = wl_display_get_registry(display);
    wl_registry_add_listener(registry, &registry_listener, NULL);
    wl_display_roundtrip(display);
    fflush(stdout);
    if (registry_only) {
        return 0;
    }
    if (compositor == NULL || shm == NULL || wm_base == NULL || seat == NULL) {
        fprintf(stderr, "virtual-input-client: wl_compositor, wl_shm, xdg_wm_base or wl_seat missing\n");
        return 1;
    }
    xkb_ctx = xkb_context_new(XKB_CONTEXT_NO_FLAGS);

    surface = wl_compositor_create_surface(compositor);
    struct xdg_surface *xdg_surface = xdg_wm_base_get_xdg_surface(wm_base, surface);
    xdg_surface_add_listener(xdg_surface, &surface_listener, NULL);
    struct xdg_toplevel *toplevel = xdg_surface_get_toplevel(xdg_surface);
    xdg_toplevel_add_listener(toplevel, &toplevel_listener, NULL);
    xdg_toplevel_set_title(toplevel, "swc virtual input probe");
    xdg_toplevel_set_app_id(toplevel, "swc-virtual-input-probe");
    wl_surface_commit(surface);

    while (wl_display_dispatch(display) != -1) {
    }
    return 0;
}
