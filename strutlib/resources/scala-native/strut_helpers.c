/*
 * strut — Wayland layer-shell client helpers.
 *
 * Same three-layer FFI convention as the compositor
 * (compositor/resources/scala-native/wlr_helpers.c): all wayland-client struct
 * layout and listener wiring lives here, and Scala sees only flat functions.
 * Listeners are structs of function pointers, which is exactly the shape
 * Scala Native handles worst, so they stay on this side of the boundary.
 *
 * Scala owns: configuration, geometry (core.panel.Panel), and pixel content.
 * This file owns: the protocol handshake and buffer plumbing.
 */

#define _GNU_SOURCE

#include <wayland-client.h>
#include <wayland-cursor.h>
#include "wlr-layer-shell-unstable-v1-client-protocol.h"
#include "xdg-shell-client-protocol.h"
#include <xkbcommon/xkbcommon.h>

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/timerfd.h>
#include <unistd.h>
#include <sys/mman.h>
#include <time.h>


/* ── Connection state ───────────────────────────────────────────────── */

static struct wl_display    *display;
static struct wl_registry   *registry;
static struct wl_compositor *compositor;
static struct wl_shm        *shm;
static struct zwlr_layer_shell_v1 *layer_shell;
static uint32_t layer_shell_version;

static struct wl_seat    *seat;
static uint32_t           seat_version;
static struct wl_pointer *pointer;
static int                log_pointer;
static struct wl_keyboard *keyboard;

/* Bound in reg_global below; agentui_helpers.c builds the wl_data_device on it. */
static struct wl_data_device_manager *data_device_manager;

static struct wl_surface              *surface;
static struct zwlr_layer_surface_v1   *layer_surface;
static struct wl_buffer               *buffer;

static uint8_t *pixels;
static size_t   pixels_len;
static int32_t  buf_w, buf_h;

static int32_t cfg_w, cfg_h;
static int      configured;
static int      closed;

/* The xdg-shell toplevel (one per process), see the Toplevel section. */
static struct xdg_wm_base *wm_base;
static struct wl_surface  *tl_surface;
#define TOPLEVEL_SURFACE 3   /* strutlib.Surface.ToplevelSurface: pointer/key events' surface id */

/*
 * Popups — overlay layer surfaces beside the panel, one per id: 1 the
 * detail popup, 2 the configuration popup. Surface id
 * 0 is the panel itself; the ids are the `surface` of the pointer and key
 * queues and of core.widget.RasterNative's popup sink (strut_popup_pixels).
 */
#define POPUPS 3
struct popup {
    struct wl_surface            *surface;
    struct zwlr_layer_surface_v1 *layer;
    struct wl_buffer             *buffer;
    uint8_t *pixels;
    size_t   len;
    int32_t  w, h;
    int32_t  cfg_w, cfg_h;
    int      configured;
    int      closed;
};
static struct popup popups[POPUPS];

/* ── Pointer event queue ────────────────────────────────────────────── */

/*
 * The listeners below only enqueue; Scala drains the queue with
 * strut_pointer_next() after each strut_poll() (dispatch runs inside it)
 * and folds the events through core.panel.PanelPointer. A queue rather than
 * a C→Scala callback keeps every Scala call on Scala's own stack and the
 * listeners free of FFI. Consecutive motions on one surface coalesce into
 * the newest; when full, new events are dropped.
 */
enum { PTR_ENTER = 0, PTR_LEAVE = 1, PTR_MOTION = 2, PTR_BUTTON = 3 };

struct ptr_event { int kind, surface, x, y, button, pressed; };

#define PTR_QUEUE_LEN 64
static struct ptr_event ptr_queue[PTR_QUEUE_LEN];
static int ptr_head, ptr_count;
static int ptr_surface = -1;   /* 0 panel, 1.. a popup id, -1 none / not ours */

static void ptr_push(struct ptr_event ev) {
    if (ptr_count > 0) {
        struct ptr_event *last = &ptr_queue[(ptr_head + ptr_count - 1) % PTR_QUEUE_LEN];
        if (ev.kind == PTR_MOTION && last->kind == PTR_MOTION && last->surface == ev.surface) {
            *last = ev;
            return;
        }
    }
    if (ptr_count == PTR_QUEUE_LEN) return;
    ptr_queue[(ptr_head + ptr_count) % PTR_QUEUE_LEN] = ev;
    ptr_count++;
}

/* Scala's synthetic events (`--click`, the headless check) take the same path. */
void strut_pointer_inject(int kind, int surf, int x, int y, int button, int pressed) {
    struct ptr_event ev = { kind, surf, x, y, button, pressed };
    if (kind == PTR_ENTER) ptr_surface = surf;
    else if (kind == PTR_LEAVE) ptr_surface = -1;
    ptr_push(ev);
}

/* Oldest queued event into out[0..5] (kind, surface, x, y, button, pressed); 1 = one was there. */
int strut_pointer_next(int *out) {
    if (ptr_count == 0) return 0;
    struct ptr_event ev = ptr_queue[ptr_head];
    ptr_head = (ptr_head + 1) % PTR_QUEUE_LEN;
    ptr_count--;
    out[0] = ev.kind; out[1] = ev.surface; out[2] = ev.x;
    out[3] = ev.y;    out[4] = ev.button;  out[5] = ev.pressed;
    return 1;
}

static int surface_id(struct wl_surface *surf) {
    if (!surf) return -1;
    if (surf == surface) return 0;
    if (tl_surface && surf == tl_surface) return TOPLEVEL_SURFACE;
    for (int i = 1; i < POPUPS; i++)
        if (surf == popups[i].surface) return i;
    return -1;
}

/* ── Keyboard event queue ───────────────────────────────────────────── */

/*
 * Same shape as the pointer queue: the wl_keyboard listeners only enqueue,
 * Scala drains with strut_key_next(). The compositor's keymap is
 * compiled with xkbcommon, so every queued press carries its keysym and
 * UTF-32 under the current xkb state (strutlib.Input maps them through
 * core.widget.WidgetInput.fromKeySym); sym 0 — a press before any keymap,
 * or one queued by strut_key_inject — falls back to core.panel.EvdevKeys.
 * Held keys repeat from wl_keyboard.repeat_info on a one-shot-then-periodic
 * timerfd that strut_poll() polls: each expiration queues one more press.
 */
enum { KEY_EV_KEY = 0, KEY_EV_ENTER = 1, KEY_EV_LEAVE = 2 };

struct key_event { int kind, surface, code, pressed, mods, sym, utf32; };

#define KEY_QUEUE_LEN 64
static struct key_event key_queue[KEY_QUEUE_LEN];
static int key_head, key_count;
static int key_surface = -1;
/* bit 0 Shift held, bit 1 Caps Lock on — from the xkb state once a keymap is loaded. */
static int key_mods;

static struct xkb_context *xkb_ctx;
static struct xkb_keymap  *xkb_map;
static struct xkb_state   *xkb_st;

/* repeat_info: rate in keys/s (0 = no repeat), delay in ms; the protocol's usual values until it arrives. */
static int32_t repeat_rate = 25, repeat_delay = 600;
static int     repeat_fd = -1;
static int     repeat_key = -1;   /* evdev code of the held key that repeats, -1 none */

static void key_push(struct key_event ev) {
    if (key_count == KEY_QUEUE_LEN) return;
    key_queue[(key_head + key_count) % KEY_QUEUE_LEN] = ev;
    key_count++;
}

/* `--key` / `--type` (checks): queued exactly as the listeners queue, no keysym. */
void strut_key_inject(int kind, int surf, int code, int pressed, int mods) {
    key_push((struct key_event){ kind, surf, code, pressed, mods, 0, 0 });
}

/* Oldest queued key event into out[0..6] (kind, surface, code, pressed, mods, sym, utf32); 1 = one was there. */
int strut_key_next(int *out) {
    if (key_count == 0) return 0;
    struct key_event ev = key_queue[key_head];
    key_head = (key_head + 1) % KEY_QUEUE_LEN;
    key_count--;
    out[0] = ev.kind; out[1] = ev.surface; out[2] = ev.code; out[3] = ev.pressed; out[4] = ev.mods;
    out[5] = ev.sym;  out[6] = ev.utf32;
    return 1;
}

static void repeat_arm(int delay_ms, int interval_ms) {
    if (repeat_fd < 0) return;
    struct itimerspec its = {
        .it_value    = { delay_ms / 1000, (long)(delay_ms % 1000) * 1000000L },
        .it_interval = { interval_ms / 1000, (long)(interval_ms % 1000) * 1000000L },
    };
    timerfd_settime(repeat_fd, 0, &its, NULL);
}

static void repeat_stop(void) {
    repeat_key = -1;
    repeat_arm(0, 0);   /* a zero it_value disarms (timerfd_settime(2)) */
}

/* A press of evdev `key` under the current state: keysym, UTF-32, Shift/Caps from xkb. */
static struct key_event key_press(int key) {
    struct key_event ev = { KEY_EV_KEY, key_surface, key, 1, key_mods, 0, 0 };
    if (xkb_st) {
        xkb_keycode_t kc = (xkb_keycode_t)key + 8;
        ev.sym   = (int)xkb_state_key_get_one_sym(xkb_st, kc);
        ev.utf32 = (int)xkb_state_key_get_utf32(xkb_st, kc);
    }
    return ev;
}

static void kbd_keymap(void *data, struct wl_keyboard *k, uint32_t format, int32_t fd, uint32_t size) {
    (void)data; (void)k;
    if (format != WL_KEYBOARD_KEYMAP_FORMAT_XKB_V1) { close(fd); return; }
    char *text = mmap(NULL, size, PROT_READ, MAP_PRIVATE, fd, 0);
    close(fd);
    if (text == MAP_FAILED) { fprintf(stderr, "[strut] keyboard: keymap mmap failed\n"); return; }
    if (!xkb_ctx) xkb_ctx = xkb_context_new(XKB_CONTEXT_NO_FLAGS);
    struct xkb_keymap *map = xkb_ctx
        ? xkb_keymap_new_from_string(xkb_ctx, text, XKB_KEYMAP_FORMAT_TEXT_V1, XKB_KEYMAP_COMPILE_NO_FLAGS)
        : NULL;
    munmap(text, size);
    struct xkb_state *st = map ? xkb_state_new(map) : NULL;
    if (!st) {
        if (map) xkb_keymap_unref(map);
        fprintf(stderr, "[strut] keyboard: keymap rejected, keeping the previous one\n");
        return;
    }
    repeat_stop();
    if (xkb_st)  xkb_state_unref(xkb_st);
    if (xkb_map) xkb_keymap_unref(xkb_map);
    xkb_map = map;
    xkb_st  = st;
    fprintf(stderr, "[strut] keyboard: keymap loaded\n");
}

static void kbd_enter(void *data, struct wl_keyboard *k, uint32_t serial,
                      struct wl_surface *surf, struct wl_array *keys) {
    (void)data; (void)k; (void)serial; (void)keys;
    key_surface = surface_id(surf);
    if (key_surface >= 0) key_push((struct key_event){ KEY_EV_ENTER, key_surface, 0, 0, key_mods, 0, 0 });
}

static void kbd_leave(void *data, struct wl_keyboard *k, uint32_t serial, struct wl_surface *surf) {
    (void)data; (void)k; (void)serial; (void)surf;
    repeat_stop();
    if (key_surface >= 0) key_push((struct key_event){ KEY_EV_LEAVE, key_surface, 0, 0, key_mods, 0, 0 });
    key_surface = -1;
}

/* The serial of the last press, for agentui's wl_data_device.set_selection. */
static uint32_t key_press_serial;

static void kbd_key(void *data, struct wl_keyboard *k, uint32_t serial, uint32_t time,
                    uint32_t key, uint32_t state) {
    (void)data; (void)k; (void)time;
    if (key_surface < 0) return;
    if (state == WL_KEYBOARD_KEY_STATE_PRESSED) {
        key_press_serial = serial;
        key_push(key_press((int)key));
        if (xkb_map && repeat_rate > 0 && xkb_keymap_key_repeats(xkb_map, key + 8)) {
            repeat_key = (int)key;
            int interval = 1000 / repeat_rate;
            repeat_arm(repeat_delay > 0 ? repeat_delay : 1, interval > 0 ? interval : 1);
        }
    } else {
        if ((int)key == repeat_key) repeat_stop();
        key_push((struct key_event){ KEY_EV_KEY, key_surface, (int)key, 0, key_mods, 0, 0 });
    }
}

static void kbd_modifiers(void *data, struct wl_keyboard *k, uint32_t serial, uint32_t depressed,
                          uint32_t latched, uint32_t locked, uint32_t group) {
    (void)data; (void)k; (void)serial;
    if (xkb_st) {
        xkb_state_update_mask(xkb_st, depressed, latched, locked, 0, 0, group);
        /* bit 2: Ctrl+V — effective Ctrl, same as Shift above. */
        key_mods = (xkb_state_mod_name_is_active(xkb_st, XKB_MOD_NAME_SHIFT, XKB_STATE_MODS_EFFECTIVE) > 0 ? 1 : 0)
                 | (xkb_state_mod_name_is_active(xkb_st, XKB_MOD_NAME_CAPS, XKB_STATE_MODS_LOCKED) > 0 ? 2 : 0)
                 | (xkb_state_mod_name_is_active(xkb_st, XKB_MOD_NAME_CTRL, XKB_STATE_MODS_EFFECTIVE) > 0 ? 4 : 0);
    } else {
        key_mods = (depressed & 1u ? 1 : 0) | (locked & 2u ? 2 : 0);
    }
}

static void kbd_repeat_info(void *data, struct wl_keyboard *k, int32_t rate, int32_t delay) {
    (void)data; (void)k;
    repeat_rate  = rate;
    repeat_delay = delay;
    if (rate <= 0) repeat_stop();
}

/* The repeat timerfd fired: one more press of the held key per expiration. */
static void repeat_drain(void) {
    uint64_t n = 0;
    if (repeat_fd < 0 || read(repeat_fd, &n, sizeof n) != (ssize_t)sizeof n) return;
    if (repeat_key < 0 || key_surface < 0) return;
    for (uint64_t i = 0; i < n && key_count < KEY_QUEUE_LEN; i++) key_push(key_press(repeat_key));
}

static const struct wl_keyboard_listener keyboard_listener = {
    .keymap      = kbd_keymap,
    .enter       = kbd_enter,
    .leave       = kbd_leave,
    .key         = kbd_key,
    .modifiers   = kbd_modifiers,
    .repeat_info = kbd_repeat_info,
};

/* ── Seat / pointer ─────────────────────────────────────────────────── */

/*
 * Each event is queued for Scala (above); `--log-pointer` also
 * prints it to stderr.
 */

static void tl_set_cursor(struct wl_pointer *p, uint32_t serial);

static void ptr_enter(void *data, struct wl_pointer *p, uint32_t serial,
                      struct wl_surface *surf, wl_fixed_t x, wl_fixed_t y) {
    (void)data;
    if (log_pointer)
        fprintf(stderr, "[strut] pointer enter x=%.2f y=%.2f\n",
                wl_fixed_to_double(x), wl_fixed_to_double(y));
    ptr_surface = surface_id(surf);
    if (ptr_surface == TOPLEVEL_SURFACE) tl_set_cursor(p, serial);
    if (ptr_surface >= 0)
        ptr_push((struct ptr_event){ PTR_ENTER, ptr_surface, wl_fixed_to_int(x), wl_fixed_to_int(y), 0, 0 });
}

static void ptr_leave(void *data, struct wl_pointer *p, uint32_t serial,
                      struct wl_surface *surf) {
    (void)data; (void)p; (void)serial; (void)surf;
    if (log_pointer)
        fprintf(stderr, "[strut] pointer leave\n");
    if (ptr_surface >= 0)
        ptr_push((struct ptr_event){ PTR_LEAVE, ptr_surface, 0, 0, 0, 0 });
    ptr_surface = -1;
}

static void ptr_motion(void *data, struct wl_pointer *p, uint32_t time,
                       wl_fixed_t x, wl_fixed_t y) {
    (void)data; (void)p; (void)time;
    if (log_pointer)
        fprintf(stderr, "[strut] pointer motion x=%.2f y=%.2f\n",
                wl_fixed_to_double(x), wl_fixed_to_double(y));
    if (ptr_surface >= 0)
        ptr_push((struct ptr_event){ PTR_MOTION, ptr_surface, wl_fixed_to_int(x), wl_fixed_to_int(y), 0, 0 });
}

static void ptr_button(void *data, struct wl_pointer *p, uint32_t serial,
                       uint32_t time, uint32_t button, uint32_t state) {
    (void)data; (void)p; (void)serial; (void)time;
    if (log_pointer)
        fprintf(stderr, "[strut] pointer button %u %s\n", button,
                state == WL_POINTER_BUTTON_STATE_PRESSED ? "pressed" : "released");
    if (ptr_surface >= 0)
        ptr_push((struct ptr_event){ PTR_BUTTON, ptr_surface, 0, 0, (int)button,
                                     state == WL_POINTER_BUTTON_STATE_PRESSED });
}

/* Scroll/frame events: libwayland calls a NULL listener member and crashes
 * when it arrives, so every member up to version 5 must be non-NULL —
 * these stay silent no-ops (the Decided section limits this ticket to
 * enter/leave/motion/button). */
static void ptr_axis(void *data, struct wl_pointer *p, uint32_t time,
                     uint32_t axis, wl_fixed_t value) {
    (void)data; (void)p; (void)time; (void)axis; (void)value;
}

static void ptr_frame(void *data, struct wl_pointer *p) {
    (void)data; (void)p;
}

static void ptr_axis_source(void *data, struct wl_pointer *p, uint32_t source) {
    (void)data; (void)p; (void)source;
}

static void ptr_axis_stop(void *data, struct wl_pointer *p, uint32_t time,
                          uint32_t axis) {
    (void)data; (void)p; (void)time; (void)axis;
}

static void ptr_axis_discrete(void *data, struct wl_pointer *p, uint32_t axis,
                              int32_t discrete) {
    (void)data; (void)p; (void)axis; (void)discrete;
}

static const struct wl_pointer_listener pointer_listener = {
    .enter         = ptr_enter,
    .leave         = ptr_leave,
    .motion        = ptr_motion,
    .button        = ptr_button,
    .axis          = ptr_axis,
    .frame         = ptr_frame,
    .axis_source   = ptr_axis_source,
    .axis_stop     = ptr_axis_stop,
    .axis_discrete = ptr_axis_discrete,
};

static void seat_capabilities(void *data, struct wl_seat *s, uint32_t caps) {
    (void)data;
    if ((caps & WL_SEAT_CAPABILITY_POINTER) && !pointer) {
        pointer = wl_seat_get_pointer(s);
        wl_pointer_add_listener(pointer, &pointer_listener, NULL);
        fprintf(stderr, "[strut] seat: pointer bound\n");
    } else if (!(caps & WL_SEAT_CAPABILITY_POINTER) && pointer) {
        if (seat_version >= 3) wl_pointer_release(pointer);
        else wl_pointer_destroy(pointer);
        pointer = NULL;
        fprintf(stderr, "[strut] seat: pointer released\n");
    }
    if ((caps & WL_SEAT_CAPABILITY_KEYBOARD) && !keyboard) {
        keyboard = wl_seat_get_keyboard(s);
        wl_keyboard_add_listener(keyboard, &keyboard_listener, NULL);
        if (repeat_fd < 0) repeat_fd = timerfd_create(CLOCK_MONOTONIC, TFD_NONBLOCK | TFD_CLOEXEC);
        fprintf(stderr, "[strut] seat: keyboard bound\n");
    } else if (!(caps & WL_SEAT_CAPABILITY_KEYBOARD) && keyboard) {
        if (seat_version >= 3) wl_keyboard_release(keyboard);
        else wl_keyboard_destroy(keyboard);
        keyboard = NULL;
        key_surface = -1;
        repeat_stop();
    }
}

static void seat_name(void *data, struct wl_seat *s, const char *name) {
    (void)data; (void)s; (void)name;
}

static const struct wl_seat_listener seat_listener = {
    .capabilities = seat_capabilities,
    .name         = seat_name,
};

void strut_set_log_pointer(int on) { log_pointer = on; }

/*
 * Handles for agentui_helpers.c (a separate translation unit, C to
 * C, no Scala FFI of its own) to build its `wl_data_device` on — the seat
 * and the data-device-manager global are both this file's, like every other
 * registry-bound object. NULL before strut_connect()/until the global
 * arrives.
 */
void *strut_seat_handle(void)                { return seat; }
void *strut_data_device_manager_handle(void) { return data_device_manager; }
void  strut_display_flush(void)              { if (display) wl_display_flush(display); }
/* wlroots refuses a set_selection whose serial was never sent to the client. */
uint32_t strut_key_press_serial(void)         { return key_press_serial; }

/* Defined in the Toplevel section below. */
static const struct xdg_wm_base_listener wm_base_listener;
static void output_add(struct wl_registry *r, uint32_t name, uint32_t version);
static void output_remove(uint32_t name);

/* ── Registry ───────────────────────────────────────────────────────── */

static void reg_global(void *data, struct wl_registry *r, uint32_t name,
                       const char *iface, uint32_t version) {
    (void)data;
    if (strcmp(iface, wl_compositor_interface.name) == 0)
        compositor = wl_registry_bind(r, name, &wl_compositor_interface, 4);
    else if (strcmp(iface, wl_shm_interface.name) == 0)
        shm = wl_registry_bind(r, name, &wl_shm_interface, 1);
    else if (strcmp(iface, zwlr_layer_shell_v1_interface.name) == 0) {
        /* v4 for keyboard_interactivity on_demand (the config popup). */
        layer_shell_version = version < 4 ? version : 4;
        layer_shell = wl_registry_bind(r, name, &zwlr_layer_shell_v1_interface, layer_shell_version);
    }
    else if (strcmp(iface, xdg_wm_base_interface.name) == 0) {
        /* swc advertises v3; nothing past v3 is used. */
        wm_base = wl_registry_bind(r, name, &xdg_wm_base_interface, version < 3 ? version : 3);
        xdg_wm_base_add_listener(wm_base, &wm_base_listener, NULL);
    }
    else if (strcmp(iface, wl_output_interface.name) == 0)
        output_add(r, name, version);
    else if (strcmp(iface, wl_seat_interface.name) == 0) {
        seat_version = version < 5 ? version : 5;
        seat = wl_registry_bind(r, name, &wl_seat_interface, seat_version);
        wl_seat_add_listener(seat, &seat_listener, NULL);
    }
    /* Bound here (core globals), wired up by agentui_helpers.c via the
     * handle getters below — clipboard paste is an agentui-only concern. */
    else if (strcmp(iface, wl_data_device_manager_interface.name) == 0) {
        uint32_t v = version < 3 ? version : 3;
        data_device_manager = wl_registry_bind(r, name, &wl_data_device_manager_interface, v);
    }
}

static void reg_global_remove(void *data, struct wl_registry *r, uint32_t name) {
    (void)data; (void)r;
    output_remove(name);
}

static const struct wl_registry_listener reg_listener = {
    .global        = reg_global,
    .global_remove = reg_global_remove,
};

/* ── Layer surface ──────────────────────────────────────────────────── */

static void ls_configure(void *data, struct zwlr_layer_surface_v1 *ls,
                         uint32_t serial, uint32_t w, uint32_t h) {
    (void)data;
    cfg_w = (int32_t)w;
    cfg_h = (int32_t)h;
    configured = 1;
    /* Must ack before the surface may be committed with content. */
    zwlr_layer_surface_v1_ack_configure(ls, serial);
}

static void ls_closed(void *data, struct zwlr_layer_surface_v1 *ls) {
    (void)data; (void)ls;
    closed = 1;
}

static const struct zwlr_layer_surface_v1_listener ls_listener = {
    .configure = ls_configure,
    .closed    = ls_closed,
};

/* ── Connect ────────────────────────────────────────────────────────── */

/* Returns 0 on success; negative identifies which step failed. */
int strut_connect(void) {
    display = wl_display_connect(NULL);
    if (!display) return -1;

    registry = wl_display_get_registry(display);
    if (!registry) return -2;

    wl_registry_add_listener(registry, &reg_listener, NULL);
    /* One roundtrip to receive the global advertisements, a second so the
     * binds we issued during the first are processed before we use them. */
    wl_display_roundtrip(display);
    wl_display_roundtrip(display);

    if (!compositor)  return -3;
    if (!shm)         return -4;
    if (!layer_shell) return -5;   /* compositor has no zwlr_layer_shell_v1 */
    return 0;
}

int strut_has_layer_shell(void) { return layer_shell != NULL; }

int strut_layer_shell_version(void) { return (int)layer_shell_version; }

/* ── Panel surface ──────────────────────────────────────────────────── */

/*
 * Create the layer surface. Geometry values come from core.panel.Panel:
 * `anchor` is Panel.anchorMask, `req_w`/`req_h` are Panel.requestedSize
 * (0 on the long axis = compositor decides), `excl` is Panel.exclusiveZone.
 */
int strut_create_panel(uint32_t layer, uint32_t anchor, int32_t excl,
                       int32_t req_w, int32_t req_h, uint32_t kbd, const char *ns) {
    configured = 0;
    surface = wl_compositor_create_surface(compositor);
    if (!surface) return -1;

    /* NULL output => the compositor picks (typically the focused one). */
    layer_surface = zwlr_layer_shell_v1_get_layer_surface(
        layer_shell, surface, NULL, layer, ns);
    if (!layer_surface) return -2;

    zwlr_layer_surface_v1_set_anchor(layer_surface, anchor);
    zwlr_layer_surface_v1_set_size(layer_surface, (uint32_t)req_w, (uint32_t)req_h);
    zwlr_layer_surface_v1_set_exclusive_zone(layer_surface, excl);
    /* A bar takes no keyboard focus — set explicitly, not left to the default
     * (the value is `Surface.Layer`'s keyboardInteractivity; the panel passes 0). */
    zwlr_layer_surface_v1_set_keyboard_interactivity(layer_surface, kbd);
    zwlr_layer_surface_v1_add_listener(layer_surface, &ls_listener, NULL);

    /* Commit with no buffer to trigger the initial configure. */
    wl_surface_commit(surface);
    wl_display_roundtrip(display);
    return configured ? 0 : -3;
}

int strut_configured_width(void)  { return cfg_w; }
int strut_configured_height(void) { return cfg_h; }
int strut_closed(void)            { return closed; }

/*
 * Re-request size/exclusive zone on the already-created layer
 * surface and wait for the compositor's new configure — same handshake as
 * strut_create_panel's initial one, minus surface creation. 0 = ok; -1 = no
 * panel surface yet; -2 = no configure arrived.
 */
int strut_resize_panel(int32_t req_w, int32_t req_h, int32_t excl) {
    if (!layer_surface) return -1;
    configured = 0;
    zwlr_layer_surface_v1_set_size(layer_surface, (uint32_t)req_w, (uint32_t)req_h);
    zwlr_layer_surface_v1_set_exclusive_zone(layer_surface, excl);
    wl_surface_commit(surface);
    wl_display_roundtrip(display);
    return configured ? 0 : -2;
}

/*
 * A new placement from the configuration popup — destroy the
 * panel's layer surface and create it again with the new layer, anchor,
 * size and exclusive zone (layer and anchor are fixed at creation for a
 * v1 layer shell). The shm buffer survives; Scala reallocates it at the new
 * configure's size and presents. 0 = ok, else strut_create_panel's code.
 */
int strut_replace_panel(uint32_t layer, uint32_t anchor, int32_t excl,
                        int32_t req_w, int32_t req_h, const char *ns) {
    if (layer_surface) { zwlr_layer_surface_v1_destroy(layer_surface); layer_surface = NULL; }
    if (surface)       { wl_surface_destroy(surface); surface = NULL; }
    if (ptr_surface == 0) ptr_surface = -1;
    closed = 0;
    return strut_create_panel(layer, anchor, excl, req_w, req_h, 0, ns);
}

/* ── Shared-memory buffer ───────────────────────────────────────────── */

/* An ARGB8888 wl_shm buffer, stride = w * 4, mapped at *px. 0 = ok. */
static int alloc_shm(int32_t w, int32_t h, struct wl_buffer **out, uint8_t **px, size_t *len) {
    if (w <= 0 || h <= 0) return -1;

    size_t stride = (size_t)w * 4;
    size_t size   = stride * (size_t)h;

    int fd = memfd_create("strut-shm", MFD_CLOEXEC);
    if (fd < 0) return -2;
    if (ftruncate(fd, (off_t)size) < 0) { close(fd); return -3; }

    uint8_t *p = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (p == MAP_FAILED) { close(fd); return -4; }

    struct wl_shm_pool *pool = wl_shm_create_pool(shm, fd, (int32_t)size);
    if (!pool) { munmap(p, size); close(fd); return -5; }

    struct wl_buffer *b = wl_shm_pool_create_buffer(pool, 0, w, h, (int32_t)stride,
                                                    WL_SHM_FORMAT_ARGB8888);
    wl_shm_pool_destroy(pool);
    close(fd);                     /* the pool holds its own reference */
    if (!b) { munmap(p, size); return -6; }

    *out = b;
    *px  = p;
    *len = size;
    return 0;
}

/*
 * ARGB8888, stride = w * 4. Scala writes pixels via strut_pixels(). A prior
 * buffer (the auto-hide resize round trip calls this again, after
 * strut_resize_panel) is only torn down once the new one is mapped, so a
 * failed resize leaves the old buffer intact rather than leaking the panel
 * blank.
 */
int strut_alloc_buffer(int32_t w, int32_t h) {
    struct wl_buffer *new_buf;
    uint8_t          *new_px;
    size_t            new_len;
    int rc = alloc_shm(w, h, &new_buf, &new_px, &new_len);
    if (rc != 0) return rc;

    if (buffer) wl_buffer_destroy(buffer);
    if (pixels) munmap(pixels, pixels_len);

    buffer     = new_buf;
    pixels     = new_px;
    pixels_len = new_len;
    buf_w = w;
    buf_h = h;
    return 0;
}

/* The panel sink of core.widget.RasterNative (pixfont); pitch = buf_w. */
uint8_t *strut_pixels(void) { return pixels; }
int strut_buffer_width(void)  { return buf_w; }
int strut_buffer_height(void) { return buf_h; }

/* ── Present ────────────────────────────────────────────────────────── */

void strut_present(void) {
    if (!surface || !buffer) return;
    wl_surface_attach(surface, buffer, 0, 0);
    wl_surface_damage_buffer(surface, 0, 0, buf_w, buf_h);
    wl_surface_commit(surface);
    wl_display_flush(display);
}

/* Commit the buffer with only (x, y, w, h) damaged — a hover change. */
void strut_present_damage(int32_t x, int32_t y, int32_t w, int32_t h) {
    if (!surface || !buffer) return;
    wl_surface_attach(surface, buffer, 0, 0);
    wl_surface_damage_buffer(surface, x, y, w, h);
    wl_surface_commit(surface);
    wl_display_flush(display);
}

/*
 * Local wall-clock time (localtime_r, honours TZ) into out[0..6]: year,
 * month 1-12, day, weekday 0 = Sunday, hour, minute, second — the order of
 * core.panel.ClockState. 0 = ok, -1 = failure.
 */
int strut_local_time(int *out) {
    time_t now = time(NULL);
    struct tm tm;
    if (!localtime_r(&now, &tm)) return -1;
    out[0] = tm.tm_year + 1900;
    out[1] = tm.tm_mon + 1;
    out[2] = tm.tm_mday;
    out[3] = tm.tm_wday;
    out[4] = tm.tm_hour;
    out[5] = tm.tm_min;
    out[6] = tm.tm_sec;
    return 0;
}

/* ── Popups (detail, config) ──────────────────────────────────────── */

static struct popup *popup_at(int id) {
    return id > 0 && id < POPUPS ? &popups[id] : NULL;
}

static void popup_configure(void *data, struct zwlr_layer_surface_v1 *ls,
                            uint32_t serial, uint32_t w, uint32_t h) {
    struct popup *p = data;
    p->cfg_w = (int32_t)w;
    p->cfg_h = (int32_t)h;
    p->configured = 1;
    zwlr_layer_surface_v1_ack_configure(ls, serial);
}

static void popup_closed_ev(void *data, struct zwlr_layer_surface_v1 *ls) {
    struct popup *p = data;
    (void)ls;
    p->closed = 1;
}

static const struct zwlr_layer_surface_v1_listener popup_listener = {
    .configure = popup_configure,
    .closed    = popup_closed_ev,
};

void strut_popup_close(int id) {
    struct popup *p = popup_at(id);
    if (!p) return;
    if (p->layer)   { zwlr_layer_surface_v1_destroy(p->layer); p->layer = NULL; }
    if (p->surface) { wl_surface_destroy(p->surface); p->surface = NULL; }
    if (p->buffer)  { wl_buffer_destroy(p->buffer); p->buffer = NULL; }
    if (p->pixels)  { munmap(p->pixels, p->len); p->pixels = NULL; }
    if (ptr_surface == id) ptr_surface = -1;
    if (key_surface == id) key_surface = -1;
    p->configured = 0;
    p->closed = 0;
    if (display) wl_display_flush(display);
}

/*
 * An overlay layer surface of exactly w x h, anchored and margined from
 * core.panel.DetailPopup.place; exclusive zone -1 so the margins count from
 * the output edge (past the panel's own zone). `keyboard` 1 asks for
 * keyboard_interactivity on_demand (needs a v4 layer shell —
 * on an older one the popup takes no keyboard, never `exclusive`, which
 * would steal the compositor's chords); 0 none. Waits for the configure and
 * allocates the buffer; Scala then renders and presents. 0 = ok; any failure
 * leaves no popup behind.
 */
int strut_popup_open(int id, uint32_t anchor, int32_t top, int32_t right, int32_t bottom,
                     int32_t left, int32_t w, int32_t h, int keyboard_on_demand, const char *ns) {
    struct popup *p = popup_at(id);
    if (!p) return -5;
    strut_popup_close(id);
    p->surface = wl_compositor_create_surface(compositor);
    if (!p->surface) return -1;
    p->layer = zwlr_layer_shell_v1_get_layer_surface(
        layer_shell, p->surface, NULL, ZWLR_LAYER_SHELL_V1_LAYER_OVERLAY, ns);
    if (!p->layer) { strut_popup_close(id); return -2; }

    uint32_t kbd = keyboard_on_demand && layer_shell_version >= 4
        ? ZWLR_LAYER_SURFACE_V1_KEYBOARD_INTERACTIVITY_ON_DEMAND
        : ZWLR_LAYER_SURFACE_V1_KEYBOARD_INTERACTIVITY_NONE;
    zwlr_layer_surface_v1_set_anchor(p->layer, anchor);
    zwlr_layer_surface_v1_set_size(p->layer, (uint32_t)w, (uint32_t)h);
    zwlr_layer_surface_v1_set_margin(p->layer, top, right, bottom, left);
    zwlr_layer_surface_v1_set_exclusive_zone(p->layer, -1);
    zwlr_layer_surface_v1_set_keyboard_interactivity(p->layer, kbd);
    zwlr_layer_surface_v1_add_listener(p->layer, &popup_listener, p);
    wl_surface_commit(p->surface);
    wl_display_roundtrip(display);
    if (!p->configured) { strut_popup_close(id); return -3; }

    /* We asked for w x h on both axes; a compositor that says 0 leaves it to us. */
    int32_t bw = p->cfg_w > 0 ? p->cfg_w : w;
    int32_t bh = p->cfg_h > 0 ? p->cfg_h : h;
    if (alloc_shm(bw, bh, &p->buffer, &p->pixels, &p->len) != 0) {
        strut_popup_close(id);
        return -4;
    }
    p->w = bw;
    p->h = bh;
    return 0;
}

int strut_popup_is_open(int id) {
    struct popup *p = popup_at(id);
    return p && p->buffer != NULL && !p->closed;
}

void strut_popup_present(int id) {
    struct popup *p = popup_at(id);
    if (!p || !p->surface || !p->buffer) return;
    wl_surface_attach(p->surface, p->buffer, 0, 0);
    wl_surface_damage_buffer(p->surface, 0, 0, p->w, p->h);
    wl_surface_commit(p->surface);
    wl_display_flush(display);
}

/* Popup `id`'s shm pixels (NULL when closed) and size — the popup sink of
 * core.widget.RasterNative, as strut_pixels()/strut_buffer_width() are the panel's. */
uint8_t *strut_popup_pixels(int id) { struct popup *p = popup_at(id); return p ? p->pixels : NULL; }
int strut_popup_width(int id)  { struct popup *p = popup_at(id); return p ? p->w : 0; }
int strut_popup_height(int id) { struct popup *p = popup_at(id); return p ? p->h : 0; }

/* ── Toplevel ───────────────────────────────────────────────────────── */

/*
 * An xdg-shell window beside the layer surfaces (agentica-window design §1,
 * §4): one xdg_surface + xdg_toplevel per process. Order on the wire:
 * create → set_app_id / set_title → the initial bufferless commit (swc
 * matches window rules at map time, so the app id must precede the first
 * commit) → configure → ack_configure → buffer at the configured size ×
 * the integer wl_output.scale → attach/damage/commit.
 *
 * The listeners only record: the pending configure (its serial and the
 * size of the xdg_toplevel.configure before it), the scale of the outputs
 * the surface entered, and which of the two wl_shm buffers the compositor
 * has released. Scala reads helper_toplevel_pending() once per loop
 * iteration and acks, reallocates and repaints from there — the ack is sent
 * right before the commit that answers it.
 *
 * Two buffers: paint only into one whose wl_buffer.release has arrived
 * (helper_toplevel_acquire); with both still held by the compositor the
 * frame is skipped and repainted when a release wakes the loop.
 */

#define TL_OUTPUTS 8

struct tl_output { uint32_t name; struct wl_output *o; int32_t scale; int entered; };
static struct tl_output tl_outputs[TL_OUTPUTS];

struct tl_buffer { struct wl_buffer *b; uint8_t *px; size_t len; int busy; };
static struct tl_buffer tl_bufs[2];
static int tl_cur = -1;                      /* the acquired buffer, -1 none */
static int32_t tl_buf_w, tl_buf_h;           /* device pixels */

static struct xdg_surface  *tl_xdg_surface;
static struct xdg_toplevel *tl_toplevel;
static int32_t  tl_next_w, tl_next_h;        /* last xdg_toplevel.configure */
static int32_t  tl_w, tl_h;                  /* acked, logical; 0 = client decides */
static uint32_t tl_serial;
static int      tl_configure_pending;
static int      tl_activated;
static int32_t  tl_scale = 1, tl_buf_scale = 1;
static int      tl_released;

static void wm_base_ping(void *data, struct xdg_wm_base *b, uint32_t serial) {
    (void)data;
    xdg_wm_base_pong(b, serial);
}

static const struct xdg_wm_base_listener wm_base_listener = { .ping = wm_base_ping };

/* The surface's scale: the largest integer scale among the outputs it is on, ≥ 1. */
static void tl_rescale(void) {
    int32_t s = 1;
    for (int i = 0; i < TL_OUTPUTS; i++)
        if (tl_outputs[i].o && tl_outputs[i].entered && tl_outputs[i].scale > s) s = tl_outputs[i].scale;
    tl_scale = s;
}

static void out_geometry(void *d, struct wl_output *o, int32_t x, int32_t y, int32_t pw, int32_t ph,
                         int32_t sub, const char *make, const char *model, int32_t transform) {
    (void)d; (void)o; (void)x; (void)y; (void)pw; (void)ph; (void)sub; (void)make; (void)model; (void)transform;
}
static void out_mode(void *d, struct wl_output *o, uint32_t flags, int32_t w, int32_t h, int32_t refresh) {
    (void)d; (void)o; (void)flags; (void)w; (void)h; (void)refresh;
}
static void out_done(void *d, struct wl_output *o) { (void)d; (void)o; tl_rescale(); }
static void out_scale(void *d, struct wl_output *o, int32_t factor) {
    (void)o;
    ((struct tl_output *)d)->scale = factor > 0 ? factor : 1;
}
static void out_name(void *d, struct wl_output *o, const char *name) { (void)d; (void)o; (void)name; }
static void out_description(void *d, struct wl_output *o, const char *desc) { (void)d; (void)o; (void)desc; }

static const struct wl_output_listener output_listener = {
    .geometry = out_geometry, .mode = out_mode, .done = out_done, .scale = out_scale,
    .name = out_name, .description = out_description,
};

static void output_add(struct wl_registry *r, uint32_t name, uint32_t version) {
    for (int i = 0; i < TL_OUTPUTS; i++) {
        if (tl_outputs[i].o) continue;
        /* v2: scale + done; nothing later is read. */
        tl_outputs[i] = (struct tl_output){ name, wl_registry_bind(r, name, &wl_output_interface,
                                                                   version < 2 ? version : 2), 1, 0 };
        wl_output_add_listener(tl_outputs[i].o, &output_listener, &tl_outputs[i]);
        return;
    }
}

static void output_remove(uint32_t name) {
    for (int i = 0; i < TL_OUTPUTS; i++) {
        if (!tl_outputs[i].o || tl_outputs[i].name != name) continue;
        wl_output_destroy(tl_outputs[i].o);
        tl_outputs[i] = (struct tl_output){ 0 };
        tl_rescale();
    }
}

static void tl_surface_enter(void *d, struct wl_surface *s, struct wl_output *o) {
    (void)d; (void)s;
    for (int i = 0; i < TL_OUTPUTS; i++) if (tl_outputs[i].o == o) tl_outputs[i].entered = 1;
    tl_rescale();
}
static void tl_surface_leave(void *d, struct wl_surface *s, struct wl_output *o) {
    (void)d; (void)s;
    for (int i = 0; i < TL_OUTPUTS; i++) if (tl_outputs[i].o == o) tl_outputs[i].entered = 0;
    tl_rescale();
}
static void tl_surface_pref_scale(void *d, struct wl_surface *s, int32_t f) { (void)d; (void)s; (void)f; }
static void tl_surface_pref_transform(void *d, struct wl_surface *s, uint32_t t) { (void)d; (void)s; (void)t; }

static const struct wl_surface_listener tl_surface_listener = {
    .enter = tl_surface_enter, .leave = tl_surface_leave,
    .preferred_buffer_scale = tl_surface_pref_scale, .preferred_buffer_transform = tl_surface_pref_transform,
};

static void tl_xdg_configure(void *d, struct xdg_surface *xs, uint32_t serial) {
    (void)d; (void)xs;
    tl_serial = serial;
    tl_configure_pending = 1;
}

static const struct xdg_surface_listener tl_xdg_surface_listener = { .configure = tl_xdg_configure };

static void tl_configure(void *d, struct xdg_toplevel *t, int32_t w, int32_t h, struct wl_array *states) {
    (void)d; (void)t;
    tl_next_w = w;
    tl_next_h = h;
    tl_activated = 0;
    uint32_t *st;
    wl_array_for_each(st, states) if (*st == XDG_TOPLEVEL_STATE_ACTIVATED) tl_activated = 1;
}
static void tl_close(void *d, struct xdg_toplevel *t) { (void)d; (void)t; closed = 1; }
static void tl_bounds(void *d, struct xdg_toplevel *t, int32_t w, int32_t h) { (void)d; (void)t; (void)w; (void)h; }
static void tl_caps(void *d, struct xdg_toplevel *t, struct wl_array *c) { (void)d; (void)t; (void)c; }

static const struct xdg_toplevel_listener tl_toplevel_listener = {
    .configure = tl_configure, .close = tl_close, .configure_bounds = tl_bounds, .wm_capabilities = tl_caps,
};

static void tl_buffer_release(void *d, struct wl_buffer *b) {
    (void)b;
    ((struct tl_buffer *)d)->busy = 0;
    tl_released = 1;
}

static const struct wl_buffer_listener tl_buffer_listener = { .release = tl_buffer_release };

static void tl_free_buffers(void) {
    for (int i = 0; i < 2; i++) {
        if (tl_bufs[i].b)  wl_buffer_destroy(tl_bufs[i].b);
        if (tl_bufs[i].px) munmap(tl_bufs[i].px, tl_bufs[i].len);
        tl_bufs[i] = (struct tl_buffer){ 0 };
    }
    tl_cur = -1;
}

int helper_has_xdg_wm_base(void) { return wm_base != NULL; }

/*
 * The wl_surface, xdg_surface and xdg_toplevel; no commit yet (app id and
 * title go first). `min_w`/`min_h` > 0 → set_min_size. 0 = ok; -1 no
 * xdg_wm_base; -2 a toplevel exists; -3 a create request failed.
 */
int helper_toplevel_create(int32_t min_w, int32_t min_h) {
    if (!wm_base) return -1;
    if (tl_surface) return -2;
    tl_surface = wl_compositor_create_surface(compositor);
    if (!tl_surface) return -3;
    wl_surface_add_listener(tl_surface, &tl_surface_listener, NULL);
    tl_xdg_surface = xdg_wm_base_get_xdg_surface(wm_base, tl_surface);
    if (!tl_xdg_surface) return -3;
    xdg_surface_add_listener(tl_xdg_surface, &tl_xdg_surface_listener, NULL);
    tl_toplevel = xdg_surface_get_toplevel(tl_xdg_surface);
    if (!tl_toplevel) return -3;
    xdg_toplevel_add_listener(tl_toplevel, &tl_toplevel_listener, NULL);
    if (min_w > 0 && min_h > 0) xdg_toplevel_set_min_size(tl_toplevel, min_w, min_h);
    tl_w = tl_h = tl_next_w = tl_next_h = 0;
    tl_configure_pending = 0;
    return 0;
}

void helper_toplevel_set_app_id(const char *id) { if (tl_toplevel) xdg_toplevel_set_app_id(tl_toplevel, id); }
void helper_toplevel_set_title(const char *t)   { if (tl_toplevel) xdg_toplevel_set_title(tl_toplevel, t); }

/* The bufferless initial commit; waits one round trip for the first configure. 0 = it arrived. */
int helper_toplevel_commit_initial(void) {
    if (!tl_surface) return -1;
    wl_surface_commit(tl_surface);
    wl_display_roundtrip(display);
    return tl_configure_pending ? 0 : -2;
}

/*
 * Bit 0 a configure awaits its ack, bit 1 the output scale differs from the
 * buffers', bit 2 a buffer was released since the last call (cleared here).
 */
int helper_toplevel_pending(void) {
    int m = 0;
    if (tl_configure_pending) m |= 1;
    if (tl_bufs[0].b && tl_scale != tl_buf_scale) m |= 2;
    if (tl_released) { m |= 4; tl_released = 0; }
    return m;
}

/* ack_configure the pending serial and adopt its size. 1 = the size changed, 0 = same, -1 = none pending. */
int helper_toplevel_ack(void) {
    if (!tl_configure_pending || !tl_xdg_surface) return -1;
    xdg_surface_ack_configure(tl_xdg_surface, tl_serial);
    tl_configure_pending = 0;
    int changed = tl_next_w != tl_w || tl_next_h != tl_h;
    tl_w = tl_next_w;
    tl_h = tl_next_h;
    return changed;
}

int helper_toplevel_width(void)     { return tl_w; }
int helper_toplevel_height(void)    { return tl_h; }
int helper_toplevel_scale(void)     { return tl_scale; }
int helper_toplevel_activated(void) { return tl_activated; }

/*
 * Both buffers at logical w×h × the current scale, set_buffer_scale with
 * it. The old pair is freed only once the new one is mapped. 0 = ok.
 */
int helper_toplevel_alloc(int32_t w, int32_t h) {
    if (!tl_surface) return -1;
    struct tl_buffer nb[2] = { { 0 }, { 0 } };
    int32_t dw = w * tl_scale, dh = h * tl_scale;
    for (int i = 0; i < 2; i++) {
        int rc = alloc_shm(dw, dh, &nb[i].b, &nb[i].px, &nb[i].len);
        if (rc != 0) {
            if (i == 1) { wl_buffer_destroy(nb[0].b); munmap(nb[0].px, nb[0].len); }
            return rc;
        }
    }
    tl_free_buffers();
    for (int i = 0; i < 2; i++) {
        tl_bufs[i] = nb[i];
        wl_buffer_add_listener(tl_bufs[i].b, &tl_buffer_listener, &tl_bufs[i]);
    }
    tl_buf_w = dw;
    tl_buf_h = dh;
    tl_buf_scale = tl_scale;
    wl_surface_set_buffer_scale(tl_surface, tl_scale);
    return 0;
}

/* A released buffer to paint into (it stays acquired until present); NULL = both held by the compositor. */
uint8_t *helper_toplevel_acquire(void) {
    if (tl_cur >= 0) return tl_bufs[tl_cur].px;
    for (int i = 0; i < 2; i++)
        if (tl_bufs[i].b && !tl_bufs[i].busy) { tl_cur = i; return tl_bufs[i].px; }
    return NULL;
}

/* The acquired buffer's pixels (stride = width * 4), NULL when none is acquired: Paint.raster's sink. */
uint8_t *helper_toplevel_pixels(void) { return tl_cur >= 0 ? tl_bufs[tl_cur].px : NULL; }
int helper_toplevel_buffer_width(void)  { return tl_buf_w; }
int helper_toplevel_buffer_height(void) { return tl_buf_h; }

/* Attach the acquired buffer, damage all of it, commit; it is busy until its release. */
void helper_toplevel_present(void) {
    if (!tl_surface || tl_cur < 0) return;
    wl_surface_attach(tl_surface, tl_bufs[tl_cur].b, 0, 0);
    wl_surface_damage_buffer(tl_surface, 0, 0, tl_buf_w, tl_buf_h);
    wl_surface_commit(tl_surface);
    tl_bufs[tl_cur].busy = 1;
    tl_cur = -1;
    wl_display_flush(display);
}

/* The acquired buffer's index in the pair (BufferAge's `acquired`), -1 when none is. */
int helper_toplevel_acquired(void) { return tl_cur; }

/*
 * Damage (x, y, w, h) of the acquired buffer, in buffer pixels. Any number of
 * these, then one helper_toplevel_commit: the surface's damage is their union.
 */
void helper_toplevel_present_damage(int32_t x, int32_t y, int32_t w, int32_t h) {
    if (!tl_surface || tl_cur < 0) return;
    wl_surface_damage_buffer(tl_surface, x, y, w, h);
}

/* Attach the acquired buffer and commit with the damage added so far; it is busy until its release. */
void helper_toplevel_commit(void) {
    if (!tl_surface || tl_cur < 0) return;
    wl_surface_attach(tl_surface, tl_bufs[tl_cur].b, 0, 0);
    wl_surface_commit(tl_surface);
    tl_bufs[tl_cur].busy = 1;
    tl_cur = -1;
    wl_display_flush(display);
}

/*
 * Agentica-window design §4 Pointer: swc does not reset the
 * cursor image when the pointer enters a client, so the toplevel sets the
 * theme's default cursor ($XCURSOR_THEME / $XCURSOR_SIZE, else the default
 * theme at 24) at the surface's integer scale. No theme or no cursor in it
 * → nothing is set (the compositor's image stays); the layer surface keeps
 * its old behaviour.
 */
static struct wl_cursor_theme *tl_cursor_theme;
static int                     tl_cursor_theme_scale;
static struct wl_surface      *tl_cursor_surface;

static void tl_set_cursor(struct wl_pointer *p, uint32_t serial) {
    int scale = helper_toplevel_scale();
    if (scale < 1) scale = 1;
    if (tl_cursor_theme && tl_cursor_theme_scale != scale) {
        wl_cursor_theme_destroy(tl_cursor_theme);
        tl_cursor_theme = NULL;
    }
    if (!tl_cursor_theme) {
        const char *sz = getenv("XCURSOR_SIZE");
        int size = sz ? atoi(sz) : 0;
        if (size <= 0) size = 24;
        tl_cursor_theme = wl_cursor_theme_load(getenv("XCURSOR_THEME"), size * scale, shm);
        tl_cursor_theme_scale = scale;
        if (!tl_cursor_theme) return;
    }
    struct wl_cursor *c = wl_cursor_theme_get_cursor(tl_cursor_theme, "default");
    if (!c) c = wl_cursor_theme_get_cursor(tl_cursor_theme, "left_ptr");
    if (!c || c->image_count == 0) return;
    struct wl_cursor_image *img = c->images[0];
    struct wl_buffer *b = wl_cursor_image_get_buffer(img);
    if (!b) return;
    if (!tl_cursor_surface) tl_cursor_surface = wl_compositor_create_surface(compositor);
    if (!tl_cursor_surface) return;
    wl_surface_set_buffer_scale(tl_cursor_surface, scale);
    wl_surface_attach(tl_cursor_surface, b, 0, 0);
    wl_surface_damage_buffer(tl_cursor_surface, 0, 0, (int32_t)img->width, (int32_t)img->height);
    wl_surface_commit(tl_cursor_surface);
    wl_pointer_set_cursor(p, serial, tl_cursor_surface,
                          (int32_t)img->hotspot_x / scale, (int32_t)img->hotspot_y / scale);
}

void helper_toplevel_destroy(void) {
    if (tl_cursor_surface) { wl_surface_destroy(tl_cursor_surface); tl_cursor_surface = NULL; }
    if (tl_cursor_theme)   { wl_cursor_theme_destroy(tl_cursor_theme); tl_cursor_theme = NULL; }
    tl_free_buffers();
    if (tl_toplevel)    { xdg_toplevel_destroy(tl_toplevel); tl_toplevel = NULL; }
    if (tl_xdg_surface) { xdg_surface_destroy(tl_xdg_surface); tl_xdg_surface = NULL; }
    if (tl_surface)     {
        wl_surface_destroy(tl_surface); tl_surface = NULL;
        if (ptr_surface == TOPLEVEL_SURFACE) ptr_surface = -1;
    }
    tl_configure_pending = 0;
}

/* ── Event loop ─────────────────────────────────────────────────────── */

/*
 * Periodic CLOCK_MONOTONIC timerfd. Returns the fd (TFD_NONBLOCK|TFD_CLOEXEC)
 * or -1.
 */
int strut_timer_create(int interval_ms) {
    int fd = timerfd_create(CLOCK_MONOTONIC, TFD_NONBLOCK | TFD_CLOEXEC);
    if (fd < 0) return -1;

    struct itimerspec its;
    its.it_value.tv_sec     = interval_ms / 1000;
    its.it_value.tv_nsec    = (long)(interval_ms % 1000) * 1000000L;
    its.it_interval         = its.it_value;

    if (timerfd_settime(fd, 0, &its, NULL) < 0) { close(fd); return -1; }
    return fd;
}

/* Expiration count since the last read; 0 on EAGAIN (nothing pending). */
int64_t strut_timer_read(int fd) {
    uint64_t n = 0;
    ssize_t r = read(fd, &n, sizeof n);
    if (r == (ssize_t)sizeof n) return (int64_t)n;
    return 0;
}

/*
 * The auto-hide grace timer. Unlike strut_timer_create's tick
 * (periodic, `it_interval == it_value`), this one is one-shot and created
 * disarmed (`it_value` left zero fires never) — `core.panel.PanelVisibility`
 * arms it on `Leave`, disarms it on re-`Enter`/`Toggle`/`Pin`, and a fired
 * expiration reads via the same strut_timer_read above.
 */
int strut_grace_timer_create(void) {
    return timerfd_create(CLOCK_MONOTONIC, TFD_NONBLOCK | TFD_CLOEXEC);
}

/* One-shot: `it_interval` stays zero, so it fires exactly once per arm. */
void strut_grace_timer_arm(int fd, int ms) {
    struct itimerspec its;
    memset(&its, 0, sizeof its);
    its.it_value.tv_sec  = ms / 1000;
    its.it_value.tv_nsec = (long)(ms % 1000) * 1000000L;
    timerfd_settime(fd, 0, &its, NULL);
}

/* Zeroing it_value disarms a timerfd (timerfd_settime(2)) without closing it. */
void strut_grace_timer_disarm(int fd) {
    struct itimerspec its;
    memset(&its, 0, sizeof its);
    timerfd_settime(fd, 0, &its, NULL);
}

/*
 * SIGUSR1/SIGUSR2 self-pipe (same pattern as the compositor's
 * helper_install_signal_pipe: signalfd's mask is per-thread and the
 * Scala Native runtime is multithreaded, so a process-directed signal can be
 * delivered to a thread that never blocked it — sigaction's disposition is
 * process-wide instead). Idempotent; returns the read end or -1.
 */
static int strut_signal_pipe[2] = { -1, -1 };

static void strut_signal_handler(int signum) {
    /* async-signal-safe: write() only. */
    unsigned char b = (unsigned char)signum;
    ssize_t n = write(strut_signal_pipe[1], &b, 1);
    (void)n;
}

int strut_install_signal_pipe(void) {
    struct sigaction sa;

    if (strut_signal_pipe[0] != -1)
        return strut_signal_pipe[0];

    if (pipe(strut_signal_pipe) != 0)
        return -1;
    for (int i = 0; i < 2; i++) {
        int fl = fcntl(strut_signal_pipe[i], F_GETFL, 0);
        if (fl != -1) fcntl(strut_signal_pipe[i], F_SETFL, fl | O_NONBLOCK);
        fl = fcntl(strut_signal_pipe[i], F_GETFD, 0);
        if (fl != -1) fcntl(strut_signal_pipe[i], F_SETFD, fl | FD_CLOEXEC);
    }

    memset(&sa, 0, sizeof sa);
    sa.sa_handler = strut_signal_handler;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = SA_RESTART;   /* does not restart poll(2); EINTR there is normal */

    if (sigaction(SIGUSR1, &sa, NULL) != 0) return -1;
    if (sigaction(SIGUSR2, &sa, NULL) != 0) return -1;

    return strut_signal_pipe[0];
}

/*
 * Route SIGTERM through the self-pipe too, so the loop ends
 * (strut_closed() != 0) and the client exits 0 instead of dying on the
 * default action. Opt-in: the panel keeps SIGTERM's default. After
 * strut_install_signal_pipe. 0 = ok.
 */
int strut_catch_sigterm(void) {
    struct sigaction sa;
    if (strut_signal_pipe[0] == -1) return -1;
    memset(&sa, 0, sizeof sa);
    sa.sa_handler = strut_signal_handler;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = SA_RESTART;
    return sigaction(SIGTERM, &sa, NULL);
}

/*
 * Route SIGHUP through the self-pipe too: the agentica window's lock
 * cue, sent by swc on every session lock. Opt-in like SIGTERM (the panel keeps
 * SIGHUP's default). The drain counts it into `strut_hangups`, which
 * strut_take_hangups returns and clears, so the loop's signature is unchanged.
 * After strut_install_signal_pipe. 0 = ok.
 */
static int strut_hangups = 0;

int strut_catch_sighup(void) {
    struct sigaction sa;
    if (strut_signal_pipe[0] == -1) return -1;
    memset(&sa, 0, sizeof sa);
    sa.sa_handler = strut_signal_handler;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = SA_RESTART;
    return sigaction(SIGHUP, &sa, NULL);
}

int strut_take_hangups(void) {
    int n = strut_hangups;
    strut_hangups = 0;
    return n;
}

/*
 * Drain the pipe, counting SIGUSR1 and SIGUSR2 separately — unlike the
 * compositor's helper_drain_signal_pipe, which returns only the last signal
 * seen and would lose a USR1 that arrives in the same batch as a USR2.
 */
int strut_drain_signal_pipe(int fd, int *usr1, int *usr2) {
    unsigned char b;
    int n1 = 0, n2 = 0;
    while (read(fd, &b, 1) == 1) {
        if ((int)b == SIGUSR1) n1++;
        else if ((int)b == SIGUSR2) n2++;
        else if ((int)b == SIGTERM) closed = 1;   /* strut_catch_sigterm */
        else if ((int)b == SIGHUP) strut_hangups++;   /* strut_catch_sighup */
    }
    if (usr1) *usr1 = n1;
    if (usr2) *usr2 = n2;
    return n1 + n2;
}

/*
 * poll(2) over the Wayland display fd plus the timer, signal-pipe, IPC and
 * grace-timer fds, using the standard wl_display reader dance so no other
 * thread's dispatch can race ours. Bit 0 = timer readable, bit 1 = signal
 * pipe readable, bit 2 = the swc IPC subscription readable or
 * hung up, bit 3 = the auto-hide grace timer readable. The
 * key-repeat timerfd is polled too and drained here into the key
 * queue, so it wakes the loop without a bit of its own. Returns
 * 0 on EINTR (the loop just polls again), -1 on POLLHUP/POLLERR on the
 * display fd or a failed read.
 */
int strut_poll(int timer_fd, int signal_fd, int ipc_fd, int grace_fd, int timeout_ms) {
    if (!display) return -1;

    while (wl_display_prepare_read(display) != 0) {
        if (wl_display_dispatch_pending(display) < 0) return -1;
    }

    if (wl_display_flush(display) < 0 && errno != EAGAIN) {
        wl_display_cancel_read(display);
        return -1;
    }

    /* ipc_fd/grace_fd < 0: poll(2) ignores that entry. */
    struct pollfd fds[6];
    fds[0].fd = wl_display_get_fd(display); fds[0].events = POLLIN; fds[0].revents = 0;
    fds[1].fd = timer_fd;                   fds[1].events = POLLIN; fds[1].revents = 0;
    fds[2].fd = signal_fd;                  fds[2].events = POLLIN; fds[2].revents = 0;
    fds[3].fd = ipc_fd;                     fds[3].events = POLLIN; fds[3].revents = 0;
    fds[4].fd = grace_fd;                   fds[4].events = POLLIN; fds[4].revents = 0;
    fds[5].fd = repeat_fd;                  fds[5].events = POLLIN; fds[5].revents = 0;

    int n = poll(fds, 6, timeout_ms);
    if (n < 0) {
        wl_display_cancel_read(display);
        return (errno == EINTR) ? 0 : -1;
    }

    if (fds[0].revents & (POLLHUP | POLLERR)) {
        wl_display_cancel_read(display);
        return -1;
    }

    if (fds[0].revents & POLLIN) {
        if (wl_display_read_events(display) < 0) return -1;
    } else {
        wl_display_cancel_read(display);
    }

    if (wl_display_dispatch_pending(display) < 0) return -1;
    if (fds[5].revents & POLLIN) repeat_drain();   /* queued like a key; the caller drains keys every wake */

    int result = 0;
    if (fds[1].revents & POLLIN) result |= 1;
    if (fds[2].revents & POLLIN) result |= 2;
    /* HUP/ERR too: the reader sees EOF and drops the connection. */
    if (fds[3].revents & (POLLIN | POLLHUP | POLLERR)) result |= 4;
    if (fds[4].revents & POLLIN) result |= 8;
    return result;
}

/* Wait for a one-shot IPC reply (SwcControl). >0 readable, 0 timeout, <0 error. */
int strut_wait_readable(int fd, int timeout_ms) {
    struct pollfd p = { .fd = fd, .events = POLLIN, .revents = 0 };
    int n;
    do n = poll(&p, 1, timeout_ms); while (n < 0 && errno == EINTR);
    return n;
}

void strut_finish(void) {
    for (int i = 1; i < POPUPS; i++) strut_popup_close(i);
    if (keyboard) {
        if (seat_version >= 3) wl_keyboard_release(keyboard);
        else wl_keyboard_destroy(keyboard);
        keyboard = NULL;
    }
    if (pointer)       {
        if (seat_version >= 3) wl_pointer_release(pointer);
        else wl_pointer_destroy(pointer);
        pointer = NULL;
    }
    repeat_stop();
    if (repeat_fd >= 0) { close(repeat_fd); repeat_fd = -1; }
    if (xkb_st)  { xkb_state_unref(xkb_st); xkb_st = NULL; }
    if (xkb_map) { xkb_keymap_unref(xkb_map); xkb_map = NULL; }
    if (xkb_ctx) { xkb_context_unref(xkb_ctx); xkb_ctx = NULL; }
    helper_toplevel_destroy();
    if (seat)          { wl_seat_destroy(seat); seat = NULL; }
    if (buffer)        { wl_buffer_destroy(buffer); buffer = NULL; }
    if (pixels)        { munmap(pixels, pixels_len); pixels = NULL; }
    if (layer_surface) { zwlr_layer_surface_v1_destroy(layer_surface); layer_surface = NULL; }
    if (surface)       { wl_surface_destroy(surface); surface = NULL; }
    if (display)       { wl_display_disconnect(display); display = NULL; }
}
