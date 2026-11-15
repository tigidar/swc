/* toplevel-props-client — probe for title and app id changes after the map.
 *
 * Sets title `props-a` and app id `props-app-a` (or argv[1]) before
 * the first commit, maps a buffer and prints MAPPED. After 1 s it sets title
 * `props-b` and app id `props-app-b`, flushes, prints CHANGED and stays alive
 * (answering pings) until killed. The script reads `swcmsg list-windows` on
 * either side of the change; the client cannot see what the compositor
 * recorded.
 *
 *   cc -o toplevel-props-client checks/toplevel-props-client.c \
 *      strutlib/resources/scala-native/protocols/xdg-shell-protocol.c \
 *      -Istrutlib/resources/scala-native/protocols $(pkg-config --cflags --libs wayland-client)
 *
 * Usage: toplevel-props-client [app-id]  — app-id defaults to "props-app-a";
 * the 1 s title/app-id change to "props-b"/"props-app-b" always happens
 * (checks/window-rules-test.sh runs before it and does not care).
 */
#define _GNU_SOURCE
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
    int fd = memfd_create("swc-props-test", MFD_CLOEXEC);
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

static int fail(const char *msg) {
    fprintf(stderr, "PROPS_FAIL: %s\n", msg);
    return 1;
}

int main(int argc, char **argv) {
    const char *app_id = argc > 1 ? argv[1] : "props-app-a";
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

    struct wl_surface *surface = wl_compositor_create_surface(compositor);
    struct xdg_surface *xdg_surface = xdg_wm_base_get_xdg_surface(wm_base, surface);
    xdg_surface_add_listener(xdg_surface, &toplevel_surface_listener, NULL);
    struct xdg_toplevel *toplevel = xdg_surface_get_toplevel(xdg_surface);
    xdg_toplevel_set_title(toplevel, "props-a");
    xdg_toplevel_set_app_id(toplevel, app_id);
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
    printf("MAPPED\n");
    fflush(stdout);

    sleep(1);
    xdg_toplevel_set_title(toplevel, "props-b");
    xdg_toplevel_set_app_id(toplevel, "props-app-b");
    wl_display_flush(display);
    wl_display_roundtrip(display);
    printf("CHANGED\n");
    fflush(stdout);

    while (wl_display_dispatch(display) != -1) {
    }
    return 0;
}
