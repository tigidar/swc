/*
 * Check helper: set the Wayland clipboard selection.
 *
 * Real clipboard tools (wl-copy) create no surface and wait for a keyboard
 * event to get a serial for `wl_data_device.set_selection` — swc only sends
 * `wl_keyboard.enter`/`.keymap` to a client once it actually holds keyboard
 * focus (the keyboard listener of a mapped toplevel confirms this), so a
 * surfaceless client never receives one and `wl-copy` hangs forever on this
 * headless compositor with no other input. This probe instead maps a tiny,
 * fully transparent 1x1 toplevel of its own (app id `clipboard-set-probe`,
 * never routed anywhere by the agentica window rule) just long enough to
 * receive `wl_keyboard.enter`'s serial, uses that for `set_selection`, then
 * keeps running to serve `wl_data_source.send` until killed — the same
 * `cc ... $(pkg-config --cflags --libs wayland-client)` pattern as
 * popup-client.c / toplevel-props-client.c.
 *
 *   cc -o clipboard-set-client checks/clipboard-set-client.c \
 *      strutlib/resources/scala-native/protocols/xdg-shell-protocol.c \
 *      -Istrutlib/resources/scala-native/protocols $(pkg-config --cflags --libs wayland-client)
 *
 * Usage: clipboard-set-client <payload-file>
 * Re-reads <payload-file> on every `wl_data_source.send`, so the caller can
 * swap the clipboard's content without a second focus-stealing instance —
 * the one `focusWindow` round trip (map steals focus, unmap gives it back)
 * this check needs turned out far less reliable than the C level above it
 * suggests (see agentica-window-test.sh's Notes).
 */
#define _GNU_SOURCE
#include <wayland-client.h>

#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

#include "xdg-shell-client-protocol.h"

#define MIME "text/plain;charset=utf-8"

static struct wl_compositor *compositor;
static struct wl_shm *shm;
static struct xdg_wm_base *wm_base;
static struct wl_seat *seat;
static struct wl_data_device_manager *manager;

static const char *payload_path;

static int got_enter;
static uint32_t enter_serial;

static int toplevel_configured;

static void wm_base_ping(void *data, struct xdg_wm_base *base, uint32_t serial) {
    (void)data;
    xdg_wm_base_pong(base, serial);
}
static const struct xdg_wm_base_listener wm_base_listener = { .ping = wm_base_ping };

static void reg_global(void *data, struct wl_registry *r, uint32_t name,
                       const char *iface, uint32_t version) {
    (void)data; (void)version;
    if (strcmp(iface, wl_compositor_interface.name) == 0)
        compositor = wl_registry_bind(r, name, &wl_compositor_interface, 4);
    else if (strcmp(iface, wl_shm_interface.name) == 0)
        shm = wl_registry_bind(r, name, &wl_shm_interface, 1);
    else if (strcmp(iface, xdg_wm_base_interface.name) == 0) {
        wm_base = wl_registry_bind(r, name, &xdg_wm_base_interface, 1);
        xdg_wm_base_add_listener(wm_base, &wm_base_listener, NULL);
    } else if (strcmp(iface, wl_seat_interface.name) == 0)
        seat = wl_registry_bind(r, name, &wl_seat_interface, 1);
    else if (strcmp(iface, wl_data_device_manager_interface.name) == 0)
        manager = wl_registry_bind(r, name, &wl_data_device_manager_interface, 1);
}
static void reg_global_remove(void *data, struct wl_registry *r, uint32_t name) {
    (void)data; (void)r; (void)name;
}
static const struct wl_registry_listener reg_listener = { reg_global, reg_global_remove };

static void kbd_keymap(void *data, struct wl_keyboard *k, uint32_t format, int32_t fd, uint32_t size) {
    (void)data; (void)k; (void)format;
    close(fd); (void)size;
}
static void kbd_enter(void *data, struct wl_keyboard *k, uint32_t serial,
                      struct wl_surface *surf, struct wl_array *keys) {
    (void)data; (void)k; (void)surf; (void)keys;
    got_enter = 1;
    enter_serial = serial;
}
static void kbd_leave(void *data, struct wl_keyboard *k, uint32_t serial, struct wl_surface *surf) {
    (void)data; (void)k; (void)serial; (void)surf;
}
static void kbd_key(void *data, struct wl_keyboard *k, uint32_t serial, uint32_t time,
                    uint32_t key, uint32_t state) {
    (void)data; (void)k; (void)serial; (void)time; (void)key; (void)state;
}
static void kbd_modifiers(void *data, struct wl_keyboard *k, uint32_t serial, uint32_t dep,
                          uint32_t lat, uint32_t locked, uint32_t group) {
    (void)data; (void)k; (void)serial; (void)dep; (void)lat; (void)locked; (void)group;
}
static void kbd_repeat_info(void *data, struct wl_keyboard *k, int32_t rate, int32_t delay) {
    (void)data; (void)k; (void)rate; (void)delay;
}
static const struct wl_keyboard_listener keyboard_listener = {
    kbd_keymap, kbd_enter, kbd_leave, kbd_key, kbd_modifiers, kbd_repeat_info,
};

static void src_target(void *data, struct wl_data_source *s, const char *mime) {
    (void)data; (void)s; (void)mime;
}
static void src_send(void *data, struct wl_data_source *s, const char *mime, int32_t fd) {
    (void)data; (void)s;
    if (strcmp(mime, MIME) == 0) {
        FILE *f = fopen(payload_path, "rb");
        if (f) {
            char buf[65536];
            size_t n;
            int write_error = 0;
            while (!write_error && (n = fread(buf, 1, sizeof buf, f)) > 0) {
                size_t off = 0;
                while (off < n) {
                    ssize_t w = write(fd, buf + off, n - off);
                    if (w <= 0) { write_error = 1; break; }
                    off += (size_t)w;
                }
            }
            fclose(f);
        }
    }
    close(fd);
}
static void src_cancelled(void *data, struct wl_data_source *s) {
    (void)data;
    wl_data_source_destroy(s);
}
static void src_dnd_drop_performed(void *data, struct wl_data_source *s) { (void)data; (void)s; }
static void src_dnd_finished(void *data, struct wl_data_source *s) { (void)data; (void)s; }
static void src_action(void *data, struct wl_data_source *s, uint32_t action) {
    (void)data; (void)s; (void)action;
}
static const struct wl_data_source_listener src_listener = {
    src_target, src_send, src_cancelled, src_dnd_drop_performed, src_dnd_finished, src_action,
};

static void toplevel_surface_configure(void *data, struct xdg_surface *xs, uint32_t serial) {
    (void)data;
    xdg_surface_ack_configure(xs, serial);
    toplevel_configured = 1;
}
static const struct xdg_surface_listener toplevel_surface_listener = { .configure = toplevel_surface_configure };

/* A fully transparent 1x1 ARGB buffer: present on screen, never visible. */
static struct wl_buffer *make_buffer(void) {
    int fd = memfd_create("swc-clipboard-probe", MFD_CLOEXEC);
    if (fd < 0 || ftruncate(fd, 4) < 0) return NULL;
    void *p = mmap(NULL, 4, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (p == MAP_FAILED) { close(fd); return NULL; }
    memset(p, 0, 4);
    munmap(p, 4);
    struct wl_shm_pool *pool = wl_shm_create_pool(shm, fd, 4);
    struct wl_buffer *b = wl_shm_pool_create_buffer(pool, 0, 1, 1, 4, WL_SHM_FORMAT_ARGB8888);
    wl_shm_pool_destroy(pool);
    close(fd);
    return b;
}

int main(int argc, char **argv) {
    if (argc != 2) { fprintf(stderr, "usage: %s <payload-file>\n", argv[0]); return 2; }
    payload_path = argv[1];

    struct wl_display *display = wl_display_connect(NULL);
    if (!display) { fprintf(stderr, "clipboard-set-client: no display\n"); return 1; }
    struct wl_registry *registry = wl_display_get_registry(display);
    wl_registry_add_listener(registry, &reg_listener, NULL);
    wl_display_roundtrip(display);
    if (!compositor || !shm || !wm_base || !seat || !manager) {
        fprintf(stderr, "clipboard-set-client: a required global is missing\n");
        return 1;
    }
    struct wl_keyboard *keyboard = wl_seat_get_keyboard(seat);
    wl_keyboard_add_listener(keyboard, &keyboard_listener, NULL);

    struct wl_surface *surface = wl_compositor_create_surface(compositor);
    struct xdg_surface *xdg_surface = xdg_wm_base_get_xdg_surface(wm_base, surface);
    xdg_surface_add_listener(xdg_surface, &toplevel_surface_listener, NULL);
    struct xdg_toplevel *toplevel = xdg_surface_get_toplevel(xdg_surface);
    xdg_toplevel_set_app_id(toplevel, "clipboard-set-probe");
    xdg_toplevel_set_title(toplevel, "clipboard-set-probe");
    wl_surface_commit(surface);
    while (!toplevel_configured) {
        if (wl_display_dispatch(display) < 0) { fprintf(stderr, "clipboard-set-client: display error\n"); return 1; }
    }
    struct wl_buffer *buffer = make_buffer();
    if (!buffer) { fprintf(stderr, "clipboard-set-client: shm buffer failed\n"); return 1; }
    wl_surface_attach(surface, buffer, 0, 0);
    wl_surface_damage_buffer(surface, 0, 0, 1, 1);
    wl_surface_commit(surface);

    while (!got_enter) {
        if (wl_display_dispatch(display) < 0) { fprintf(stderr, "clipboard-set-client: display error\n"); return 1; }
    }

    struct wl_data_source *source = wl_data_device_manager_create_data_source(manager);
    wl_data_source_add_listener(source, &src_listener, NULL);
    wl_data_source_offer(source, MIME);
    struct wl_data_device *device = wl_data_device_manager_get_data_device(manager, seat);
    wl_data_device_set_selection(device, source, enter_serial);
    wl_display_flush(display);
    fprintf(stderr, "clipboard-set-client: selection set, serving %s\n", payload_path);

    while (wl_display_dispatch(display) >= 0) { }
    return 0;
}
