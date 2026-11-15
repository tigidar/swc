/* deco-client — probe for swc's server-side decorations.
 *
 *   deco-client registry
 *       DECO_GLOBAL yes|no   zxdg_decoration_manager_v1 in the registry
 *
 *   deco-client window <title> <client|server|none|nobind> [--exit-early]
 *                      [--app-id <id>] [--late-app-id <id>]
 *       A solid magenta toplevel (0xFFFF00FF) that gets a toplevel
 *       decoration when the manager exists and asks for <client|server>
 *       (none: asks nothing, the compositor picks; nobind: never creates
 *       the decoration object). Prints, flushed, one per line:
 *         DECO_ABSENT            no decoration global
 *         DECO_CONFIGURE <mode>  zxdg_toplevel_decoration_v1.configure
 *                                (1 client_side, 2 server_side)
 *         CONFIGURE <w>x<h>      every xdg_toplevel.configure with a size
 *         MAPPED                 first buffer committed
 *         CLOSE                  xdg_toplevel.close (then exits 0)
 *         ENTER <sx> <sy>        wl_pointer.enter (the focus
 *                                border lets the pointer through)
 *         BUTTON <x> <y> <code>  wl_pointer.button pressed, at the last
 *                                enter/motion surface position (code:
 *                                BTN_LEFT=272, BTN_RIGHT=273)
 *       --exit-early: disconnect right after the initial commit, before
 *       any configure is acked (destroyed mid-mode-negotiation).
 *       --app-id: the app id set before the initial commit (default
 *       deco-client). --late-app-id: set this app id after the
 *       first buffer is committed (after MAPPED), printing APP_ID <id>.
 *
 *   deco-client ptr [abs <x> <y> | press | release | sleep <ms> |
 *                    flood <n> <x> <y> <w> <h>]...
 *       A sequence on ONE zwlr_virtual_pointer_v1 (absolute motion over a
 *       1920x1080 extent, BTN_LEFT), each followed by a frame and a
 *       roundtrip, printing `PTR <step>`; then exit. `flood`:
 *       n absolute motions, each with a frame, walking inside the w x h
 *       rectangle at x y, one roundtrip per 100. The compositor needs
 *       SWC_VIRTUAL_INPUT=1.
 */
#define _GNU_SOURCE
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <time.h>
#include <signal.h>
#include <unistd.h>
#include <wayland-client.h>

#include "xdg-shell-client-protocol.h"
#include "xdg-decoration-unstable-v1-client-protocol.h"
#include "wlr-virtual-pointer-unstable-v1-client-protocol.h"

#define COLOUR 0xFFFF00FFu
#define BTN_LEFT 0x110

static struct wl_compositor *compositor;
static struct wl_shm *shm;
static struct xdg_wm_base *wm_base;
static struct zxdg_decoration_manager_v1 *deco_mgr;
static struct zwlr_virtual_pointer_manager_v1 *vptr_mgr;
static struct wl_surface *surface;
static struct wl_seat *seat;
static double ptr_x, ptr_y;

static int32_t pending_w, pending_h;
static int mapped;
static struct xdg_toplevel *toplevel_obj;
static const char *late_app_id;

static void say(const char *fmt, ...) __attribute__((format(printf, 1, 2)));
#include <stdarg.h>
static void say(const char *fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    vprintf(fmt, ap);
    va_end(ap);
    printf("\n");
    fflush(stdout);
}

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
    } else if (strcmp(iface, zxdg_decoration_manager_v1_interface.name) == 0) {
        deco_mgr = wl_registry_bind(registry, name, &zxdg_decoration_manager_v1_interface, 1);
    } else if (strcmp(iface, wl_seat_interface.name) == 0 && seat == NULL) {
        seat = wl_registry_bind(registry, name, &wl_seat_interface, 1);
    } else if (strcmp(iface, zwlr_virtual_pointer_manager_v1_interface.name) == 0) {
        vptr_mgr = wl_registry_bind(registry, name, &zwlr_virtual_pointer_manager_v1_interface, 1);
    }
}
static void registry_global_remove(void *data, struct wl_registry *r, uint32_t name) {}
static const struct wl_registry_listener registry_listener = {
    .global = registry_global, .global_remove = registry_global_remove
};

static struct wl_buffer *make_buffer(int width, int height) {
    int stride = width * 4;
    int size = stride * height;
    int fd = memfd_create("swc-deco-client", MFD_CLOEXEC);
    if (fd < 0 || ftruncate(fd, size) < 0) return NULL;
    uint32_t *pixels = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (pixels == MAP_FAILED) { close(fd); return NULL; }
    for (int i = 0; i < width * height; i++) pixels[i] = COLOUR;
    munmap(pixels, size);
    struct wl_shm_pool *pool = wl_shm_create_pool(shm, fd, size);
    struct wl_buffer *buffer =
        wl_shm_pool_create_buffer(pool, 0, width, height, stride, WL_SHM_FORMAT_ARGB8888);
    wl_shm_pool_destroy(pool);
    close(fd);
    return buffer;
}

static void surface_configure(void *data, struct xdg_surface *xdg_surface, uint32_t serial) {
    xdg_surface_ack_configure(xdg_surface, serial);
    int w = pending_w > 0 ? pending_w : 400;
    int h = pending_h > 0 ? pending_h : 300;
    struct wl_buffer *buffer = make_buffer(w, h);
    if (buffer == NULL) {
        fprintf(stderr, "deco-client: could not allocate a %dx%d shm buffer\n", w, h);
        exit(1);
    }
    wl_surface_attach(surface, buffer, 0, 0);
    wl_surface_damage_buffer(surface, 0, 0, w, h);
    wl_surface_commit(surface);
    if (!mapped) {
        mapped = 1;
        say("MAPPED");
        if (late_app_id != NULL) {
            xdg_toplevel_set_app_id(toplevel_obj, late_app_id);
            wl_surface_commit(surface);
            say("APP_ID %s", late_app_id);
        }
    }
}
static const struct xdg_surface_listener surface_listener = { .configure = surface_configure };

static void toplevel_configure(void *data, struct xdg_toplevel *toplevel,
                               int32_t width, int32_t height, struct wl_array *states) {
    pending_w = width;
    pending_h = height;
    if (width > 0 && height > 0) say("CONFIGURE %dx%d", width, height);
}
static void toplevel_close(void *data, struct xdg_toplevel *toplevel) {
    say("CLOSE");
    exit(0);
}
static const struct xdg_toplevel_listener toplevel_listener = {
    .configure = toplevel_configure, .close = toplevel_close
};

static void deco_configure(void *data, struct zxdg_toplevel_decoration_v1 *d, uint32_t mode) {
    say("DECO_CONFIGURE %u", mode);
}
static const struct zxdg_toplevel_decoration_v1_listener deco_listener = { .configure = deco_configure };

static void ptr_enter(void *d, struct wl_pointer *p, uint32_t serial, struct wl_surface *s,
                      wl_fixed_t sx, wl_fixed_t sy) {
    ptr_x = wl_fixed_to_double(sx);
    ptr_y = wl_fixed_to_double(sy);
    say("ENTER %d %d", (int)ptr_x, (int)ptr_y);
}
static void ptr_leave(void *d, struct wl_pointer *p, uint32_t serial, struct wl_surface *s) {}
static void ptr_motion(void *d, struct wl_pointer *p, uint32_t time, wl_fixed_t sx, wl_fixed_t sy) {
    ptr_x = wl_fixed_to_double(sx);
    ptr_y = wl_fixed_to_double(sy);
}
static void ptr_button(void *d, struct wl_pointer *p, uint32_t serial, uint32_t time,
                       uint32_t button, uint32_t state) {
    if (state == WL_POINTER_BUTTON_STATE_PRESSED) say("BUTTON %d %d %u", (int)ptr_x, (int)ptr_y, button);
}
static void ptr_axis(void *d, struct wl_pointer *p, uint32_t time, uint32_t axis, wl_fixed_t v) {}
static const struct wl_pointer_listener pointer_listener = {
    .enter = ptr_enter, .leave = ptr_leave, .motion = ptr_motion, .button = ptr_button, .axis = ptr_axis
};

static struct wl_display *connect_display(void) {
    struct wl_display *display = wl_display_connect(NULL);
    if (display == NULL) {
        fprintf(stderr, "deco-client: cannot connect to the Wayland display\n");
        exit(1);
    }
    struct wl_registry *registry = wl_display_get_registry(display);
    wl_registry_add_listener(registry, &registry_listener, NULL);
    wl_display_roundtrip(display);
    return display;
}

static uint32_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint32_t)(ts.tv_sec * 1000 + ts.tv_nsec / 1000000);
}

static int run_ptr(int argc, char **argv) {
    struct wl_display *display = connect_display();
    if (vptr_mgr == NULL) {
        fprintf(stderr, "deco-client: no zwlr_virtual_pointer_manager_v1 (SWC_VIRTUAL_INPUT=1?)\n");
        return 1;
    }
    /* One device for the whole sequence: wlroots releases a destroyed
     * device's held buttons (wlr_pointer_finish), which would end a drag. */
    struct zwlr_virtual_pointer_v1 *p = zwlr_virtual_pointer_manager_v1_create_virtual_pointer(vptr_mgr, NULL);
    signal(SIGPIPE, SIG_IGN);
    for (int i = 2; i < argc; i++) {
        const char *step = argv[i];
        if (strcmp(argv[i], "abs") == 0 && i + 2 < argc) {
            zwlr_virtual_pointer_v1_motion_absolute(p, now_ms(),
                (uint32_t)atoi(argv[i + 1]), (uint32_t)atoi(argv[i + 2]), 1920, 1080);
            i += 2;
        } else if (strcmp(argv[i], "flood") == 0 && i + 5 < argc) {
            int n = atoi(argv[i + 1]), x = atoi(argv[i + 2]), y = atoi(argv[i + 3]);
            int w = atoi(argv[i + 4]), h = atoi(argv[i + 5]);
            for (int k = 0; k < n; k++) {
                zwlr_virtual_pointer_v1_motion_absolute(p, now_ms(),
                    (uint32_t)(x + k % w), (uint32_t)(y + (k / w) % h), 1920, 1080);
                zwlr_virtual_pointer_v1_frame(p);
                if (k % 100 == 99 && wl_display_roundtrip(display) < 0) break;
            }
            i += 5;
        } else if (strcmp(argv[i], "press") == 0) {
            zwlr_virtual_pointer_v1_button(p, now_ms(), BTN_LEFT, WL_POINTER_BUTTON_STATE_PRESSED);
        } else if (strcmp(argv[i], "release") == 0) {
            zwlr_virtual_pointer_v1_button(p, now_ms(), BTN_LEFT, WL_POINTER_BUTTON_STATE_RELEASED);
        } else if (strcmp(argv[i], "sleep") == 0 && i + 1 < argc) {
            usleep((useconds_t)atoi(argv[i + 1]) * 1000);
            i += 1;
            continue;
        } else {
            fprintf(stderr, "usage: deco-client ptr [abs <x> <y> | press | release | sleep <ms> | flood <n> <x> <y> <w> <h>]...\n");
            return 2;
        }
        zwlr_virtual_pointer_v1_frame(p);
        if (wl_display_roundtrip(display) < 0) {
            say("PTR_ERROR %s errno=%d protocol_error=%d", step, wl_display_get_error(display),
                wl_display_get_protocol_error(display, NULL, NULL));
            return 1;
        }
        say("PTR %s", step);
    }
    zwlr_virtual_pointer_v1_destroy(p);
    wl_display_roundtrip(display);
    wl_display_disconnect(display);
    return 0;
}

int main(int argc, char **argv) {
    if (argc >= 2 && strcmp(argv[1], "registry") == 0) {
        struct wl_display *display = connect_display();
        say("DECO_GLOBAL %s", deco_mgr ? "yes" : "no");
        wl_display_disconnect(display);
        return 0;
    }
    if (argc >= 2 && strcmp(argv[1], "ptr") == 0) return run_ptr(argc, argv);
    if (argc < 4 || strcmp(argv[1], "window") != 0) {
        fprintf(stderr, "usage: deco-client registry | window <title> <client|server|none|nobind> [--exit-early] [--app-id <id>] [--late-app-id <id>] | ptr ...\n");
        return 2;
    }
    const char *title = argv[2];
    const char *mode = argv[3];
    int exit_early = 0;
    const char *app_id = "deco-client";
    for (int i = 4; i < argc; i++) {
        if (strcmp(argv[i], "--exit-early") == 0) exit_early = 1;
        else if (strcmp(argv[i], "--app-id") == 0 && i + 1 < argc) app_id = argv[++i];
        else if (strcmp(argv[i], "--late-app-id") == 0 && i + 1 < argc) late_app_id = argv[++i];
        else {
            fprintf(stderr, "deco-client: unknown window option %s\n", argv[i]);
            return 2;
        }
    }

    struct wl_display *display = connect_display();
    if (compositor == NULL || shm == NULL || wm_base == NULL) {
        fprintf(stderr, "deco-client: wl_compositor, wl_shm or xdg_wm_base missing\n");
        return 1;
    }
    if (seat != NULL) {
        struct wl_pointer *pointer = wl_seat_get_pointer(seat);
        wl_pointer_add_listener(pointer, &pointer_listener, NULL);
    }
    surface = wl_compositor_create_surface(compositor);
    struct xdg_surface *xdg_surface = xdg_wm_base_get_xdg_surface(wm_base, surface);
    xdg_surface_add_listener(xdg_surface, &surface_listener, NULL);
    struct xdg_toplevel *toplevel = xdg_surface_get_toplevel(xdg_surface);
    toplevel_obj = toplevel;
    xdg_toplevel_add_listener(toplevel, &toplevel_listener, NULL);
    xdg_toplevel_set_title(toplevel, title);
    xdg_toplevel_set_app_id(toplevel, app_id);

    if (deco_mgr == NULL) {
        say("DECO_ABSENT");
    } else if (strcmp(mode, "nobind") != 0) {
        struct zxdg_toplevel_decoration_v1 *deco =
            zxdg_decoration_manager_v1_get_toplevel_decoration(deco_mgr, toplevel);
        zxdg_toplevel_decoration_v1_add_listener(deco, &deco_listener, NULL);
        if (strcmp(mode, "client") == 0)
            zxdg_toplevel_decoration_v1_set_mode(deco, ZXDG_TOPLEVEL_DECORATION_V1_MODE_CLIENT_SIDE);
        else if (strcmp(mode, "server") == 0)
            zxdg_toplevel_decoration_v1_set_mode(deco, ZXDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE);
    }
    wl_surface_commit(surface);

    if (exit_early) {
        wl_display_flush(display);
        say("EXIT_EARLY");
        wl_display_disconnect(display);
        return 0;
    }
    while (wl_display_dispatch(display) != -1) {
    }
    return 0;
}
