/* Widened from 199309L (POSIX.1b) to 200809L: SA_RESTART and the
 * rest of the modern sigaction surface are not exposed at the older level.
 * 200809L is a strict superset, so nothing that compiled before is affected. */
#define _POSIX_C_SOURCE 200809L
/* struct ucred and SO_PEERCRED are Linux/glibc extensions, not
 * POSIX, and stay invisible under plain _POSIX_C_SOURCE. _GNU_SOURCE is a
 * superset that glibc honours alongside it. */
#define _GNU_SOURCE
#define WLR_USE_UNSTABLE
/* Signal self-pipe: sigaction/pipe/fcntl/memset/write. Kept to plain
 * POSIX (no pipe2) so the _POSIX_C_SOURCE level above stays sufficient. */
#include <signal.h>
#include <unistd.h>
#include <fcntl.h>
#include <string.h>
#include <sys/socket.h>
#include <wayland-server-core.h>
#include <wlr/backend.h>
#include <wlr/backend/drm.h>
#include <wlr/backend/headless.h>
#include <wlr/backend/libinput.h>
#include <libinput.h>
#include <wlr/render/allocator.h>
#include <wlr/render/wlr_renderer.h>
#include <wlr/types/wlr_compositor.h>
#include <wlr/types/wlr_cursor.h>
#include <wlr/types/wlr_input_device.h>
#include <wlr/types/wlr_keyboard.h>
#include <wlr/types/wlr_output.h>
#include <wlr/types/wlr_output_layout.h>
#include <wlr/types/wlr_pointer.h>
#include <wlr/types/wlr_scene.h>
#include <wlr/types/wlr_seat.h>
#include <wlr/types/wlr_data_device.h>
#include <wlr/types/wlr_primary_selection.h>
#include <wlr/types/wlr_subcompositor.h>
#include <wlr/types/wlr_xcursor_manager.h>
#include <wlr/types/wlr_xdg_shell.h>
#include <wlr/util/log.h>
#include <wlr/types/wlr_layer_shell_v1.h>
#include <wlr/types/wlr_pointer_constraints_v1.h>
#include <wlr/types/wlr_relative_pointer_v1.h>
#include <wlr/types/wlr_pointer_gestures_v1.h>
#include <wlr/types/wlr_session_lock_v1.h>
#include <wlr/types/wlr_xdg_activation_v1.h>
#include <wlr/types/wlr_virtual_keyboard_v1.h>
#include <wlr/types/wlr_virtual_pointer_v1.h>
#include <wlr/types/wlr_xdg_decoration_v1.h>
#include <wlr/types/wlr_security_context_v1.h>
#include <xkbcommon/xkbcommon.h>
#include <stdlib.h>
#include <stdio.h>
#include <time.h>
#include <pixman.h>

/* ── Logging ────────────────────────────────────────────────────────── */

/* level = enum wlr_log_importance ordinal (core.log.LogLevel.wlr). NULL
 * callback = wlroots' default stderr logger. */
void helper_log_init(int level) {
    wlr_log_init((enum wlr_log_importance)level, NULL);
}

/* ── Listener helpers ───────────────────────────────────────────────── */

struct wl_listener *helper_create_listener(wl_notify_func_t notify) {
    struct wl_listener *l = calloc(1, sizeof(struct wl_listener));
    l->notify = notify;
    return l;
}

void helper_destroy_listener(struct wl_listener *listener) {
    wl_list_remove(&listener->link);
    free(listener);
}

void helper_signal_add(struct wl_signal *signal, struct wl_listener *listener) {
    wl_signal_add(signal, listener);
}

/* ── Backend signal accessors ───────────────────────────────────────── */

struct wl_signal *helper_backend_get_new_output(struct wlr_backend *backend) {
    return &backend->events.new_output;
}

struct wl_signal *helper_backend_get_new_input(struct wlr_backend *backend) {
    return &backend->events.new_input;
}

/* ── Output accessors ───────────────────────────────────────────────── */

struct wl_signal *helper_output_get_frame(struct wlr_output *output) {
    return &output->events.frame;
}

struct wl_signal *helper_output_get_request_state(struct wlr_output *output) {
    return &output->events.request_state;
}

struct wl_signal *helper_output_get_destroy(struct wlr_output *output) {
    return &output->events.destroy;
}

const char *helper_output_get_name(struct wlr_output *output) {
    return output->name;
}

int helper_output_get_width(struct wlr_output *output) {
    return output->width;
}

int helper_output_get_height(struct wlr_output *output) {
    return output->height;
}

int helper_output_get_enabled(struct wlr_output *output) {
    return output->enabled ? 1 : 0;
}

/* 1 if the output is a DRM connector (not headless, wayland, x11). */
int helper_output_is_drm(struct wlr_output *output) {
    return wlr_output_is_drm(output) ? 1 : 0;
}

/* The output's mode list. out[i*3..i*3+2] = width, height, refresh
 * (mHz) for the first `max` modes; returns the number written. */
int helper_output_modes(struct wlr_output *output, int32_t *out, int max) {
    int n = 0;
    struct wlr_output_mode *mode;
    wl_list_for_each(mode, &output->modes, link) {
        if (n >= max) break;
        out[n * 3] = mode->width;
        out[n * 3 + 1] = mode->height;
        out[n * 3 + 2] = mode->refresh;
        n++;
    }
    return n;
}

/* The mode at `index` in the output's mode list, or NULL. */
struct wlr_output_mode *helper_output_mode_at(struct wlr_output *output, int index) {
    int i = 0;
    struct wlr_output_mode *mode;
    wl_list_for_each(mode, &output->modes, link) {
        if (i == index) return mode;
        i++;
    }
    return NULL;
}

/* What a commit asks for. out[0] = enabled (the state's value if it
 * sets one, else the output's current flag); out[1..3] = width, height,
 * refresh (mHz) of the mode it sets. Returns 1 if the state sets a mode. */
int helper_output_state_info(struct wlr_output *output,
        const struct wlr_output_state *state, int *out) {
    out[0] = (state->committed & WLR_OUTPUT_STATE_ENABLED)
        ? (state->enabled ? 1 : 0) : (output->enabled ? 1 : 0);
    if (!(state->committed & WLR_OUTPUT_STATE_MODE)) return 0;
    if (state->mode_type == WLR_OUTPUT_STATE_MODE_FIXED) {
        if (state->mode == NULL) return 0;
        out[1] = state->mode->width;
        out[2] = state->mode->height;
        out[3] = state->mode->refresh;
    } else {
        out[1] = state->custom_mode.width;
        out[2] = state->custom_mode.height;
        out[3] = state->custom_mode.refresh;
    }
    return 1;
}

/* out = [width, height, refresh mHz] of the output's current mode;
 * returns 0 (out untouched) when it has none (headless). */
int helper_output_current_mode(struct wlr_output *output, int *out) {
    if (output->current_mode == NULL) return 0;
    out[0] = output->current_mode->width;
    out[1] = output->current_mode->height;
    out[2] = output->current_mode->refresh;
    return 1;
}

/* out = [width, height, refresh mHz] of `mode`. */
void helper_output_mode_info(const struct wlr_output_mode *mode, int *out) {
    out[0] = mode->width;
    out[1] = mode->height;
    out[2] = mode->refresh;
}

/* The output's current `enum wl_output_transform`. */
int helper_output_get_transform(struct wlr_output *output) {
    return (int)output->transform;
}

/* What a reload compares the configured scale with. */
float helper_output_get_scale(struct wlr_output *output) {
    return output->scale;
}

/* ── Output state helpers ───────────────────────────────────────────── */

struct wlr_output_state *helper_output_state_create(void) {
    struct wlr_output_state *state = calloc(1, sizeof(struct wlr_output_state));
    wlr_output_state_init(state);
    return state;
}

void helper_output_state_destroy(struct wlr_output_state *state) {
    wlr_output_state_finish(state);
    free(state);
}

/* Get the gamma LUT size for an output (typically 256 or 4096) */
int helper_output_get_gamma_size(struct wlr_output *output) {
    return wlr_output_get_gamma_size(output);
}

/* Apply a uniform gamma brightness factor (0.0-1.0) to an output.
 * Builds a linear ramp scaled by the factor and commits it. */
int helper_output_set_gamma_brightness(struct wlr_output *output, float factor) {
    size_t size = wlr_output_get_gamma_size(output);
    if (size == 0) return 0;

    uint16_t *r = calloc(size * 3, sizeof(uint16_t));
    if (!r) return 0;
    uint16_t *g = r + size;
    uint16_t *b = g + size;

    for (size_t i = 0; i < size; i++) {
        uint16_t val = (uint16_t)((float)(i * 65535) / (float)(size - 1) * factor);
        r[i] = val;
        g[i] = val;
        b[i] = val;
    }

    struct wlr_output_state state;
    wlr_output_state_init(&state);
    wlr_output_state_set_gamma_lut(&state, size, r, g, b);
    int ok = wlr_output_commit_state(output, &state);
    wlr_output_state_finish(&state);
    free(r);
    return ok;
}

/* ── Output event request_state accessor ────────────────────────────── */

const struct wlr_output_state *helper_output_event_request_state_get_state(void *event) {
    struct wlr_output_event_request_state *e = event;
    return e->state;
}

struct wlr_output *helper_output_event_request_state_get_output(void *event) {
    struct wlr_output_event_request_state *e = event;
    return e->output;
}

/* ── XDG Shell signal accessors ─────────────────────────────────────── */

struct wl_signal *helper_xdg_shell_get_new_toplevel(struct wlr_xdg_shell *shell) {
    return &shell->events.new_toplevel;
}

struct wl_signal *helper_xdg_shell_get_new_popup(struct wlr_xdg_shell *shell) {
    return &shell->events.new_popup;
}

/* Store an xdg_surface's scene tree on surface->data so child popups can find
 * the tree to parent themselves under (see helper_scene_xdg_popup_create). */
void helper_xdg_surface_set_data(struct wlr_xdg_surface *surface, void *data) {
    surface->data = data;
}

/* Graft a newly-created xdg_popup into the scene graph beneath its parent
 * surface's scene tree (mirrors tinywl's server_new_xdg_popup). wlroots'
 * wlr_scene_xdg_surface_create only adds the surface and its sub-surfaces —
 * NOT popups — so without this a client's menus and right-click context menus
 * never enter the scene graph, and therefore never render or receive pointer
 * input. The parent surface stashes its scene tree in xdg_surface->data; the
 * new popup stashes its own tree there too, so nested popups chain correctly.
 * Returns NULL if the parent is not an xdg_surface or has no scene tree yet. */
struct wlr_scene_tree *helper_scene_xdg_popup_create(struct wlr_xdg_popup *popup) {
    struct wlr_xdg_surface *parent =
        wlr_xdg_surface_try_from_wlr_surface(popup->parent);
    if (parent == NULL) {
        return NULL;
    }
    struct wlr_scene_tree *parent_tree = parent->data;
    if (parent_tree == NULL) {
        return NULL;
    }
    struct wlr_scene_tree *tree =
        wlr_scene_xdg_surface_create(parent_tree, popup->base);
    popup->base->data = tree;
    return tree;
}

/* Grafting a popup into the scene is only half the job: xdg-shell forbids the
 * client from attaching a buffer before it has received a configure, and
 * wlroots 0.19 does not send that configure for us. Without an answer to the
 * popup's initial commit the client waits forever and the popup NEVER MAPS —
 * the surface is in the scene graph but has no buffer to draw. This is the same
 * dance the toplevel path does via helper_xdg_surface_is_initial_commit +
 * helper_xdg_surface_schedule_configure; popups need their own accessors
 * because the argument type differs (wlr_xdg_popup, not wlr_xdg_toplevel).
 *
 * Commit and map hang off popup->base->surface (there is no wlr_xdg_surface
 * commit/map signal); destroy comes off the popup itself, and mixing the two up
 * is a real trap — see helper_xdg_popup_get_destroy below. */
struct wl_signal *helper_xdg_popup_get_surface_commit(struct wlr_xdg_popup *popup) {
    return &popup->base->surface->events.commit;
}

struct wl_signal *helper_xdg_popup_get_surface_map(struct wlr_xdg_popup *popup) {
    return &popup->base->surface->events.map;
}

int helper_xdg_popup_is_initial_commit(struct wlr_xdg_popup *popup) {
    return popup->base->initial_commit ? 1 : 0;
}

uint32_t helper_xdg_popup_schedule_configure(struct wlr_xdg_popup *popup) {
    return wlr_xdg_surface_schedule_configure(popup->base);
}

struct wl_signal *helper_xdg_popup_get_reposition(struct wlr_xdg_popup *popup) {
    return &popup->events.reposition;
}

/* Popup-scoped listeners must be torn down on THIS signal, not on the
 * wlr_surface's destroy: a client may destroy the xdg_popup role object while
 * keeping its wl_surface alive a moment longer, and wlroots' destroy_xdg_popup
 * asserts that the reposition signal has no listeners left by the time it runs.
 * Caught by the unconstrain case in checks/popup-test.sh, which destroys its
 * popups explicitly. */
struct wl_signal *helper_xdg_popup_get_destroy(struct wlr_xdg_popup *popup) {
    return &popup->events.destroy;
}

/* Walk the parent chain to the toplevel this popup ultimately hangs
 * off. wlr_xdg_popup_unconstrain_from_box wants its box in the ROOT toplevel's
 * surface coordinate space, so a submenu three levels deep must still resolve
 * against the same toplevel — not against its immediate parent popup.
 * Returns NULL if the chain does not end at a toplevel (e.g. a layer-shell
 * surface's popup), in which case the caller must skip unconstraining rather
 * than guess. */
struct wlr_xdg_toplevel *helper_xdg_popup_get_root_toplevel(struct wlr_xdg_popup *popup) {
    struct wlr_surface *surface = popup->parent;
    while (surface != NULL) {
        struct wlr_xdg_surface *xdg = wlr_xdg_surface_try_from_wlr_surface(surface);
        if (xdg == NULL) {
            return NULL;
        }
        if (xdg->role == WLR_XDG_SURFACE_ROLE_TOPLEVEL) {
            return xdg->toplevel;
        }
        if (xdg->role == WLR_XDG_SURFACE_ROLE_POPUP && xdg->popup != NULL) {
            surface = xdg->popup->parent;
            continue;
        }
        return NULL;
    }
    return NULL;
}

/* The toplevel's position in layout coordinates, read from the scene graph —
 * the authority on where a window actually is (the pure core carries no window
 * geometry). Relies on onNewToplevel stashing the scene tree on
 * xdg_surface->data. Returns 0 if the position cannot be determined, e.g.
 * because an ancestor node is disabled. */
int helper_xdg_toplevel_scene_coords(struct wlr_xdg_toplevel *toplevel, int *lx, int *ly) {
    struct wlr_scene_tree *tree = toplevel->base->data;
    if (tree == NULL) {
        return 0;
    }
    return wlr_scene_node_coords(&tree->node, lx, ly) ? 1 : 0;
}

void helper_xdg_popup_unconstrain(struct wlr_xdg_popup *popup,
                                  int x, int y, int width, int height) {
    struct wlr_box box = { .x = x, .y = y, .width = width, .height = height };
    wlr_xdg_popup_unconstrain_from_box(popup, &box);
}

/* ── XDG Toplevel accessors ─────────────────────────────────────────── */

struct wl_signal *helper_xdg_toplevel_get_surface_commit(struct wlr_xdg_toplevel *toplevel) {
    return &toplevel->base->surface->events.commit;
}

int helper_xdg_surface_is_initial_commit(struct wlr_xdg_toplevel *toplevel) {
    return toplevel->base->initial_commit ? 1 : 0;
}

struct wl_signal *helper_xdg_toplevel_get_map(struct wlr_xdg_toplevel *toplevel) {
    return &toplevel->base->surface->events.map;
}

struct wl_signal *helper_xdg_toplevel_get_unmap(struct wlr_xdg_toplevel *toplevel) {
    return &toplevel->base->surface->events.unmap;
}

struct wl_signal *helper_xdg_toplevel_get_destroy(struct wlr_xdg_toplevel *toplevel) {
    return &toplevel->events.destroy;
}

struct wl_signal *helper_xdg_toplevel_get_request_move(struct wlr_xdg_toplevel *toplevel) {
    return &toplevel->events.request_move;
}

struct wl_signal *helper_xdg_toplevel_get_request_resize(struct wlr_xdg_toplevel *toplevel) {
    return &toplevel->events.request_resize;
}

struct wl_signal *helper_xdg_toplevel_get_request_maximize(struct wlr_xdg_toplevel *toplevel) {
    return &toplevel->events.request_maximize;
}

struct wl_signal *helper_xdg_toplevel_get_request_fullscreen(struct wlr_xdg_toplevel *toplevel) {
    return &toplevel->events.request_fullscreen;
}

struct wl_signal *helper_xdg_toplevel_get_request_minimize(struct wlr_xdg_toplevel *toplevel) {
    return &toplevel->events.request_minimize;
}

/* The signals carry no data; read toplevel->title / app_id. */
struct wl_signal *helper_xdg_toplevel_get_set_title(struct wlr_xdg_toplevel *toplevel) {
    return &toplevel->events.set_title;
}

struct wl_signal *helper_xdg_toplevel_get_set_app_id(struct wlr_xdg_toplevel *toplevel) {
    return &toplevel->events.set_app_id;
}

/* The client's last set_maximized / unset_maximized (also before map). */
int helper_xdg_toplevel_get_requested_maximized(struct wlr_xdg_toplevel *toplevel) {
    return toplevel->requested.maximized ? 1 : 0;
}

/* The maximized state in the next configure (schedules one). */
uint32_t helper_xdg_toplevel_set_maximized(struct wlr_xdg_toplevel *toplevel, int maximized) {
    return wlr_xdg_toplevel_set_maximized(toplevel, maximized != 0);
}

const char *helper_xdg_toplevel_get_title(struct wlr_xdg_toplevel *toplevel) {
    return toplevel->title;
}

const char *helper_xdg_toplevel_get_app_id(struct wlr_xdg_toplevel *toplevel) {
    return toplevel->app_id;
}

/* The pid of the client owning `surface` (SO_PEERCRED at connect), 0 when it has none. */
int helper_client_pid(struct wlr_surface *surface) {
    pid_t pid = 0;
    wl_client_get_credentials(wl_resource_get_client(surface->resource), &pid, NULL, NULL);
    return (int)pid;
}

struct wlr_surface *helper_xdg_toplevel_get_surface(struct wlr_xdg_toplevel *toplevel) {
    return toplevel->base->surface;
}

struct wlr_xdg_surface *helper_xdg_toplevel_get_xdg_surface(struct wlr_xdg_toplevel *toplevel) {
    return toplevel->base;
}

/* ── Scene accessors ────────────────────────────────────────────────── */

struct wlr_scene_tree *helper_scene_get_tree(struct wlr_scene *scene) {
    return &scene->tree;
}

int helper_scene_output_commit(struct wlr_scene_output *scene_output, void *options) {
    return wlr_scene_output_commit(scene_output, NULL);
}

void helper_scene_output_send_frame_done(struct wlr_scene_output *scene_output) {
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    wlr_scene_output_send_frame_done(scene_output, &now);
}

/* A scene tree marked input-transparent (the focus border) is
 * drawn but never hit: wlr_scene_rect nodes accept every point, so a hit
 * inside such a tree is retried with the tree's `enabled` flag cleared for
 * the lookup only (a plain field write: no damage, restored before return). */
static char swc_input_transparent_marker;

void helper_scene_tree_set_input_transparent(struct wlr_scene_tree *tree) {
    tree->node.data = &swc_input_transparent_marker;
}

static struct wlr_scene_tree *input_transparent_ancestor(struct wlr_scene_node *node) {
    for (struct wlr_scene_tree *t = node->parent; t != NULL; t = t->node.parent) {
        if (t->node.data == &swc_input_transparent_marker) return t;
    }
    return NULL;
}

struct wlr_scene_node *helper_scene_node_at(struct wlr_scene *scene,
                                              double lx, double ly,
                                              double *nx, double *ny) {
    struct wlr_scene_tree *hidden[8];
    int n = 0;
    struct wlr_scene_node *hit;
    for (;;) {
        hit = wlr_scene_node_at(&scene->tree.node, lx, ly, nx, ny);
        if (hit == NULL) break;
        struct wlr_scene_tree *t = input_transparent_ancestor(hit);
        if (t == NULL) break;
        if (n == 8) { hit = NULL; break; }
        t->node.enabled = false;
        hidden[n++] = t;
    }
    while (n > 0) hidden[--n]->node.enabled = true;
    return hit;
}

/* Try to get surface + coordinates from a scene node (for input routing) */
struct wlr_surface *helper_scene_node_get_surface(struct wlr_scene_node *node) {
    if (node->type == WLR_SCENE_NODE_BUFFER) {
        struct wlr_scene_buffer *scene_buffer = wlr_scene_buffer_from_node(node);
        struct wlr_scene_surface *scene_surface =
            wlr_scene_surface_try_from_buffer(scene_buffer);
        if (scene_surface) {
            return scene_surface->surface;
        }
    }
    return NULL;
}

/* Walk up the scene tree to find the toplevel scene_tree that has data set */
void *helper_scene_node_get_toplevel_data(struct wlr_scene_node *node) {
    struct wlr_scene_tree *tree = node->parent;
    while (tree != NULL) {
        if (tree->node.data != NULL) {
            return tree->node.data;
        }
        tree = tree->node.parent;
    }
    return NULL;
}

void helper_scene_tree_set_data(struct wlr_scene_tree *tree, void *data) {
    tree->node.data = data;
}

/* ── Input device accessors ─────────────────────────────────────────── */

enum wlr_input_device_type helper_input_device_get_type(struct wlr_input_device *dev) {
    return dev->type;
}

/* ── Pointer / libinput configuration ──────────────────────────── */

/* Bits of the returned mask, naming which configured setting the
   device actually accepted (core.input.PointerConfig mirrors these). */
#define PCFG_NATURAL_SUPPORTED       (1 << 0)
#define PCFG_ACCEL_PROFILE_SUPPORTED (1 << 1)
#define PCFG_ACCEL_SPEED_SUPPORTED   (1 << 2)
#define PCFG_LEFT_HANDED_SUPPORTED   (1 << 3)
#define PCFG_TAP_SUPPORTED           (1 << 4)
#define PCFG_DWT_SUPPORTED           (1 << 5)

/* natural_scroll is decided by the caller from the
   desktop config (pointer.naturalScroll for mice, touchpad.naturalScroll for
   touchpads) and always applied; accel_profile ("-1" unset, 0 adaptive, 1
   flat), accel_speed (only read when accel_speed_set), left_handed, tapping
   and dwt ("-1" unset, 0 off, 1 on) are applied only when the caller's
   config set them AND the device supports them — unset means libinput's own
   device default is left alone. Previously, tap-to-click and
   disable-while-typing were forced on and the accel profile forced to
   adaptive whenever a device supported them. Returns the bitmask of
   settings actually applied (0 for a non-libinput device). */
int helper_configure_pointer(struct wlr_input_device *dev, int natural_scroll,
        int accel_profile, int accel_speed_set, double accel_speed,
        int left_handed, int tapping, int dwt) {
    if (!wlr_input_device_is_libinput(dev)) return 0;
    struct libinput_device *libinput_dev = wlr_libinput_get_device_handle(dev);
    int supported = 0;

    /* Tap-to-click: 1-finger=left, 2-finger=right, 3-finger=middle */
    if (tapping >= 0 && libinput_device_config_tap_get_finger_count(libinput_dev) > 0) {
        supported |= PCFG_TAP_SUPPORTED;
        libinput_device_config_tap_set_enabled(libinput_dev,
            tapping ? LIBINPUT_CONFIG_TAP_ENABLED : LIBINPUT_CONFIG_TAP_DISABLED);
        if (tapping) {
            libinput_device_config_tap_set_button_map(libinput_dev,
                LIBINPUT_CONFIG_TAP_MAP_LRM);
            /* Tap-and-drag */
            libinput_device_config_tap_set_drag_enabled(libinput_dev,
                LIBINPUT_CONFIG_DRAG_ENABLED);
            libinput_device_config_tap_set_drag_lock_enabled(libinput_dev,
                LIBINPUT_CONFIG_DRAG_LOCK_DISABLED);
        }
    }

    /* Natural scrolling: per device class, from the config */
    if (libinput_device_config_scroll_has_natural_scroll(libinput_dev)) {
        supported |= PCFG_NATURAL_SUPPORTED;
        libinput_device_config_scroll_set_natural_scroll_enabled(libinput_dev,
            natural_scroll ? 1 : 0);
    }

    /* Disable-while-typing */
    if (dwt >= 0 && libinput_device_config_dwt_is_available(libinput_dev)) {
        supported |= PCFG_DWT_SUPPORTED;
        libinput_device_config_dwt_set_enabled(libinput_dev,
            dwt ? LIBINPUT_CONFIG_DWT_ENABLED : LIBINPUT_CONFIG_DWT_DISABLED);
    }

    /* Acceleration profile */
    if (accel_profile >= 0 && libinput_device_config_accel_is_available(libinput_dev)) {
        enum libinput_config_accel_profile want = accel_profile == 1
            ? LIBINPUT_CONFIG_ACCEL_PROFILE_FLAT : LIBINPUT_CONFIG_ACCEL_PROFILE_ADAPTIVE;
        if (libinput_device_config_accel_get_profiles(libinput_dev) & want) {
            supported |= PCFG_ACCEL_PROFILE_SUPPORTED;
            libinput_device_config_accel_set_profile(libinput_dev, want);
        }
    }

    /* Acceleration speed */
    if (accel_speed_set && libinput_device_config_accel_is_available(libinput_dev)) {
        supported |= PCFG_ACCEL_SPEED_SUPPORTED;
        libinput_device_config_accel_set_speed(libinput_dev, accel_speed);
    }

    /* Left-handed */
    if (left_handed >= 0 && libinput_device_config_left_handed_is_available(libinput_dev)) {
        supported |= PCFG_LEFT_HANDED_SUPPORTED;
        libinput_device_config_left_handed_set(libinput_dev, left_handed);
    }

    return supported;
}

int helper_input_device_is_touchpad(struct wlr_input_device *dev) {
    if (!wlr_input_device_is_libinput(dev)) return 0;
    struct libinput_device *libinput_dev = wlr_libinput_get_device_handle(dev);
    return libinput_device_config_tap_get_finger_count(libinput_dev) > 0 ? 1 : 0;
}

/* dev->name may be NULL (the per-device log line). */
const char *helper_input_device_get_name(struct wlr_input_device *dev) {
    return dev->name ? dev->name : "unknown";
}

/* ── Virtual input (headless tests only) ────────────────────────────── */

struct wl_signal *helper_virtual_keyboard_manager_get_new(
        struct wlr_virtual_keyboard_manager_v1 *mgr) {
    return &mgr->events.new_virtual_keyboard;
}

/* new_virtual_keyboard's data is the wlr_virtual_keyboard_v1. */
struct wlr_input_device *helper_virtual_keyboard_get_device(
        struct wlr_virtual_keyboard_v1 *vk) {
    return &vk->keyboard.base;
}

struct wl_signal *helper_virtual_pointer_manager_get_new(
        struct wlr_virtual_pointer_manager_v1 *mgr) {
    return &mgr->events.new_virtual_pointer;
}

/* new_virtual_pointer's data is a wlr_virtual_pointer_v1_new_pointer_event. */
struct wlr_input_device *helper_virtual_pointer_event_get_device(
        struct wlr_virtual_pointer_v1_new_pointer_event *e) {
    return &e->new_pointer->pointer.base;
}

struct wl_signal *helper_input_device_get_destroy(struct wlr_input_device *dev) {
    return &dev->events.destroy;
}

/* ── Keyboard accessors ─────────────────────────────────────────────── */

struct wl_signal *helper_keyboard_get_key(struct wlr_keyboard *kb) {
    return &kb->events.key;
}

struct wl_signal *helper_keyboard_get_modifiers(struct wlr_keyboard *kb) {
    return &kb->events.modifiers;
}

void helper_keyboard_set_keymap(struct wlr_keyboard *kb) {
    struct xkb_context *ctx = xkb_context_new(XKB_CONTEXT_NO_FLAGS);
    struct xkb_keymap *keymap = xkb_keymap_new_from_names(ctx, NULL,
        XKB_KEYMAP_COMPILE_NO_FLAGS);
    wlr_keyboard_set_keymap(kb, keymap);
    xkb_keymap_unref(keymap);
    xkb_context_unref(ctx);
}

/* The keymap named by `keyboard.xkb` of the config file. Returns 1
 * when it compiled and was set, 0 when libxkbcommon rejected the names; the
 * keyboard then keeps whatever keymap it had. */
int helper_keyboard_set_keymap_names(struct wlr_keyboard *kb, const char *layout,
        const char *variant, const char *options) {
    struct xkb_context *ctx = xkb_context_new(XKB_CONTEXT_NO_FLAGS);
    if (ctx == NULL) return 0;
    struct xkb_rule_names names = {
        .rules = NULL,
        .model = NULL,
        .layout = layout,
        .variant = variant,
        .options = options,
    };
    struct xkb_keymap *keymap = xkb_keymap_new_from_names(ctx, &names,
        XKB_KEYMAP_COMPILE_NO_FLAGS);
    int ok = keymap != NULL;
    if (ok) {
        wlr_keyboard_set_keymap(kb, keymap);
        xkb_keymap_unref(keymap);
    }
    xkb_context_unref(ctx);
    return ok;
}

uint32_t *helper_keyboard_get_keycodes(struct wlr_keyboard *kb) {
    return kb->keycodes;
}

uint32_t helper_keyboard_get_num_keycodes(struct wlr_keyboard *kb) {
    return kb->num_keycodes;
}

uint32_t helper_keyboard_get_modifier_mask(struct wlr_keyboard *kb) {
    return wlr_keyboard_get_modifiers(kb);
}

/* Key event accessors */
uint32_t helper_key_event_get_keycode(void *event) {
    struct wlr_keyboard_key_event *e = event;
    return e->keycode;
}

int helper_key_event_get_state(void *event) {
    struct wlr_keyboard_key_event *e = event;
    return e->state;  /* WL_KEYBOARD_KEY_STATE_RELEASED=0, PRESSED=1 */
}

uint32_t helper_key_event_get_time_msec(void *event) {
    struct wlr_keyboard_key_event *e = event;
    return e->time_msec;
}

/* ── Seat helpers ───────────────────────────────────────────────────── */

void helper_seat_keyboard_notify_modifiers(struct wlr_seat *seat,
                                            struct wlr_keyboard *kb) {
    wlr_seat_keyboard_notify_modifiers(seat, &kb->modifiers);
}

void helper_seat_keyboard_notify_enter(struct wlr_seat *seat,
                                        struct wlr_surface *surface,
                                        struct wlr_keyboard *kb) {
    wlr_seat_keyboard_notify_enter(seat, surface,
        kb->keycodes, kb->num_keycodes, &kb->modifiers);
}

struct wl_signal *helper_seat_get_request_set_cursor(struct wlr_seat *seat) {
    return &seat->events.request_set_cursor;
}

/* ── Seat selection (clipboard) helpers ─────────────────────────── */

struct wl_signal *helper_seat_get_request_set_selection(struct wlr_seat *seat) {
    return &seat->events.request_set_selection;
}

struct wl_signal *helper_seat_get_request_set_primary_selection(struct wlr_seat *seat) {
    return &seat->events.request_set_primary_selection;
}

struct wlr_data_source *helper_selection_event_get_source(void *event) {
    struct wlr_seat_request_set_selection_event *e = event;
    return e->source;
}

uint32_t helper_selection_event_get_serial(void *event) {
    struct wlr_seat_request_set_selection_event *e = event;
    return e->serial;
}

struct wlr_primary_selection_source *helper_primary_selection_event_get_source(void *event) {
    struct wlr_seat_request_set_primary_selection_event *e = event;
    return e->source;
}

uint32_t helper_primary_selection_event_get_serial(void *event) {
    struct wlr_seat_request_set_primary_selection_event *e = event;
    return e->serial;
}

/* ── Drag-and-drop helpers ─────────────────────────────────────── */

struct wl_signal *helper_seat_get_start_drag(struct wlr_seat *seat) {
    return &seat->events.start_drag;
}

struct wlr_drag_icon *helper_drag_get_icon(void *drag) {
    struct wlr_drag *d = drag;
    return d->icon;  /* can be NULL */
}

struct wlr_surface *helper_drag_get_focus_surface(void *drag) {
    struct wlr_drag *d = drag;
    return d->focus;
}

int helper_drag_get_is_pointer_drag(void *drag) {
    struct wlr_drag *d = drag;
    return d->grab_type == WLR_DRAG_GRAB_KEYBOARD_POINTER ? 1 : 0;
}

struct wlr_surface *helper_drag_icon_get_surface(void *icon) {
    struct wlr_drag_icon *di = icon;
    return di->surface;
}

struct wl_signal *helper_drag_icon_get_destroy(void *icon) {
    struct wlr_drag_icon *di = icon;
    return &di->events.destroy;
}

struct wlr_scene_tree *helper_scene_drag_icon_create(
    struct wlr_scene_tree *parent, struct wlr_drag_icon *icon) {
    return wlr_scene_drag_icon_create(parent, icon);
}

/* ── Cursor helpers ─────────────────────────────────────────────────── */

struct wl_signal *helper_cursor_get_motion(struct wlr_cursor *cursor) {
    return &cursor->events.motion;
}

struct wl_signal *helper_cursor_get_motion_absolute(struct wlr_cursor *cursor) {
    return &cursor->events.motion_absolute;
}

struct wl_signal *helper_cursor_get_button(struct wlr_cursor *cursor) {
    return &cursor->events.button;
}

struct wl_signal *helper_cursor_get_axis(struct wlr_cursor *cursor) {
    return &cursor->events.axis;
}

struct wl_signal *helper_cursor_get_frame(struct wlr_cursor *cursor) {
    return &cursor->events.frame;
}

double helper_cursor_get_x(struct wlr_cursor *cursor) {
    return cursor->x;
}

double helper_cursor_get_y(struct wlr_cursor *cursor) {
    return cursor->y;
}

/* Cursor set_cursor event accessors */
struct wlr_surface *helper_set_cursor_event_get_surface(void *event) {
    struct wlr_seat_pointer_request_set_cursor_event *e = event;
    return e->surface;
}

int32_t helper_set_cursor_event_get_hotspot_x(void *event) {
    struct wlr_seat_pointer_request_set_cursor_event *e = event;
    return e->hotspot_x;
}

int32_t helper_set_cursor_event_get_hotspot_y(void *event) {
    struct wlr_seat_pointer_request_set_cursor_event *e = event;
    return e->hotspot_y;
}

/* Xcursor manager for default cursor */
void helper_xcursor_manager_set_cursor_image(struct wlr_xcursor_manager *mgr,
                                              const char *name,
                                              struct wlr_cursor *cursor) {
    wlr_cursor_set_xcursor(cursor, mgr, name);
}

/* Pointer event accessors */
double helper_pointer_motion_get_dx(void *event) {
    struct wlr_pointer_motion_event *e = event;
    return e->delta_x;
}

double helper_pointer_motion_get_dy(void *event) {
    struct wlr_pointer_motion_event *e = event;
    return e->delta_y;
}

uint32_t helper_pointer_motion_get_time(void *event) {
    struct wlr_pointer_motion_event *e = event;
    return e->time_msec;
}

struct wlr_input_device *helper_pointer_motion_get_device(void *event) {
    struct wlr_pointer_motion_event *e = event;
    return &e->pointer->base;
}

double helper_pointer_motion_absolute_get_x(void *event) {
    struct wlr_pointer_motion_absolute_event *e = event;
    return e->x;
}

double helper_pointer_motion_absolute_get_y(void *event) {
    struct wlr_pointer_motion_absolute_event *e = event;
    return e->y;
}

uint32_t helper_pointer_motion_absolute_get_time(void *event) {
    struct wlr_pointer_motion_absolute_event *e = event;
    return e->time_msec;
}

struct wlr_input_device *helper_pointer_motion_absolute_get_device(void *event) {
    struct wlr_pointer_motion_absolute_event *e = event;
    return &e->pointer->base;
}

uint32_t helper_pointer_button_get_button(void *event) {
    struct wlr_pointer_button_event *e = event;
    return e->button;
}

uint32_t helper_pointer_button_get_state(void *event) {
    struct wlr_pointer_button_event *e = event;
    return e->state;
}

uint32_t helper_pointer_button_get_time(void *event) {
    struct wlr_pointer_button_event *e = event;
    return e->time_msec;
}

/* ── Pointer axis (scroll) event accessors ─────────────────────────── */

uint32_t helper_pointer_axis_get_time(void *event) {
    struct wlr_pointer_axis_event *e = event;
    return e->time_msec;
}

uint32_t helper_pointer_axis_get_orientation(void *event) {
    struct wlr_pointer_axis_event *e = event;
    return e->orientation;
}

double helper_pointer_axis_get_delta(void *event) {
    struct wlr_pointer_axis_event *e = event;
    return e->delta;
}

int32_t helper_pointer_axis_get_delta_discrete(void *event) {
    struct wlr_pointer_axis_event *e = event;
    return e->delta_discrete;
}

uint32_t helper_pointer_axis_get_source(void *event) {
    struct wlr_pointer_axis_event *e = event;
    return e->source;
}

uint32_t helper_pointer_axis_get_relative_direction(void *event) {
    struct wlr_pointer_axis_event *e = event;
    return e->relative_direction;
}

/* ── Scene background rect ──────────────────────────────────────────── */

struct wlr_scene_rect *helper_scene_rect_create(struct wlr_scene_tree *parent,
                                                  int width, int height,
                                                  float r, float g, float b, float a) {
    float color[4] = { r, g, b, a };
    return wlr_scene_rect_create(parent, width, height, color);
}

void helper_scene_rect_set_color(struct wlr_scene_rect *rect,
                                 float r, float g, float b, float a) {
    float color[4] = { r, g, b, a };
    wlr_scene_rect_set_color(rect, color);
}

/* ── XKB keysym helpers ─────────────────────────────────────────────── */

/* Get keysyms for a key event (modified by current state), returns count */
int helper_keyboard_get_keysyms(struct wlr_keyboard *kb, uint32_t keycode,
                                 const xkb_keysym_t **syms) {
    return xkb_state_key_get_syms(kb->xkb_state, keycode + 8, syms);
}

/* Get the unmodified keysym for a key (layout level 0, ignoring Shift etc.)
 * This is needed for keybinding dispatch: Super+Shift+1 should match '1',
 * not '!' which is the Shift-modified keysym. */
xkb_keysym_t helper_keyboard_get_raw_keysym(struct wlr_keyboard *kb, uint32_t keycode) {
    xkb_keycode_t xkb_keycode = keycode + 8;
    xkb_layout_index_t layout = xkb_state_key_get_layout(kb->xkb_state, xkb_keycode);
    const xkb_keysym_t *syms;
    int count = xkb_keymap_key_get_syms_by_level(kb->keymap, xkb_keycode, layout, 0, &syms);
    if (count > 0) return syms[0];
    return XKB_KEY_NoSymbol;
}

/* Force-send an xdg configure event */
uint32_t helper_xdg_surface_schedule_configure(struct wlr_xdg_toplevel *toplevel) {
    return wlr_xdg_surface_schedule_configure(toplevel->base);
}

/* ── Interactive move/resize helpers ────────────────────────────────── */

uint32_t helper_xdg_toplevel_request_resize_get_edges(void *event) {
    struct wlr_xdg_toplevel_resize_event *e = event;
    return e->edges;
}

int helper_scene_node_get_x(struct wlr_scene_node *node) {
    return node->x;
}

int helper_scene_node_get_y(struct wlr_scene_node *node) {
    return node->y;
}

int helper_xdg_toplevel_get_width(struct wlr_xdg_toplevel *toplevel) {
    return toplevel->base->geometry.width;
}

int helper_xdg_toplevel_get_height(struct wlr_xdg_toplevel *toplevel) {
    return toplevel->base->geometry.height;
}

/* ── Multi-monitor helpers ──────────────────────────────────────────── */

int helper_output_layout_get_x(struct wlr_output_layout *layout,
                                struct wlr_output *output) {
    struct wlr_output_layout_output *lo = wlr_output_layout_get(layout, output);
    return lo ? lo->x : 0;
}

int helper_output_layout_get_y(struct wlr_output_layout *layout,
                                struct wlr_output *output) {
    struct wlr_output_layout_output *lo = wlr_output_layout_get(layout, output);
    return lo ? lo->y : 0;
}

/* ── Layer shell helpers ────────────────────────────────────────────── */

struct wlr_layer_shell_v1 *helper_layer_shell_create(struct wl_display *display) {
    return wlr_layer_shell_v1_create(display, 4);
}

struct wl_signal *helper_layer_shell_get_new_surface(struct wlr_layer_shell_v1 *shell) {
    return &shell->events.new_surface;
}

/* Layer surface state accessors (read from current) */

const char *helper_layer_surface_get_namespace(struct wlr_layer_surface_v1 *ls) {
    return ls->namespace;
}

uint32_t helper_layer_surface_get_layer(struct wlr_layer_surface_v1 *ls) {
    return ls->current.layer;
}

uint32_t helper_layer_surface_get_pending_layer(struct wlr_layer_surface_v1 *ls) {
    return ls->pending.layer;
}

uint32_t helper_layer_surface_get_anchor(struct wlr_layer_surface_v1 *ls) {
    return ls->current.anchor;
}

int32_t helper_layer_surface_get_exclusive_zone(struct wlr_layer_surface_v1 *ls) {
    return ls->current.exclusive_zone;
}

uint32_t helper_layer_surface_get_keyboard_interactive(struct wlr_layer_surface_v1 *ls) {
    return ls->current.keyboard_interactive;
}

struct wlr_output *helper_layer_surface_get_output(struct wlr_layer_surface_v1 *ls) {
    return ls->output;
}

void helper_layer_surface_set_output(struct wlr_layer_surface_v1 *ls,
                                      struct wlr_output *output) {
    ls->output = output;
}

/* Layer surface signals */

struct wl_signal *helper_layer_surface_get_destroy(struct wlr_layer_surface_v1 *ls) {
    return &ls->events.destroy;
}

struct wl_signal *helper_layer_surface_get_surface_commit(struct wlr_layer_surface_v1 *ls) {
    return &ls->surface->events.commit;
}

/* Scene layer surface integration */

void helper_scene_layer_surface_configure(
    struct wlr_scene_layer_surface_v1 *sls,
    int full_x, int full_y, int full_w, int full_h,
    int *usable_x, int *usable_y, int *usable_w, int *usable_h) {
    struct wlr_box full = { full_x, full_y, full_w, full_h };
    struct wlr_box usable = { *usable_x, *usable_y, *usable_w, *usable_h };
    wlr_scene_layer_surface_v1_configure(sls, &full, &usable);
    *usable_x = usable.x;
    *usable_y = usable.y;
    *usable_w = usable.width;
    *usable_h = usable.height;
}

struct wlr_scene_tree *helper_scene_layer_surface_get_tree(
    struct wlr_scene_layer_surface_v1 *sls) {
    return sls->tree;
}

/* ── Wayland event loop fd registration ────────────────────────────── */

struct wl_event_source *helper_event_loop_add_fd(
    struct wl_event_loop *loop,
    int fd,
    wl_event_loop_fd_func_t func,
    void *data)
{
    return wl_event_loop_add_fd(loop, fd, WL_EVENT_READABLE, func, data);
}

/* ── Idle timer ────────────────────────────────────────────────────── */

/* Register a one-shot timer source; arm it with wl_event_source_timer_update.
 * The callback (wl_event_loop_timer_func_t) is `int (*)(void *data)`. */
struct wl_event_source *helper_event_loop_add_timer(
    struct wl_event_loop *loop,
    wl_event_loop_timer_func_t func,
    void *data)
{
    return wl_event_loop_add_timer(loop, func, data);
}

/* ── Signal handling ─────────────────────────────────────────────────────
 *
 * Without this the compositor has NO signal handling at all, so `systemctl
 * stop`, restart, reboot and shutdown kill it with the default SIGTERM
 * disposition — shutdown() never runs, wlr_session_destroy never runs, and the
 * VT is left in VT_PROCESS with logind unable to ack a console switch.
 *
 * NOTE: we deliberately do NOT use wl_event_loop_add_signal here, even though
 * it exists and is the obvious choice. It blocks the signal with sigprocmask(),
 * which on Linux affects ONLY THE CALLING THREAD. Scala Native 0.5 runs a
 * multithreaded runtime, so a process-directed SIGTERM is simply delivered to
 * one of the other threads, which has not blocked it — default action, process
 * dies, teardown skipped. Measured: exit status 143 with no output.
 *
 * sigaction() disposition, by contrast, is process-wide. So we install a real
 * handler that does nothing but write one byte to a self-pipe (the classic
 * async-signal-safe trick), and let the event loop do the actual work on the
 * main thread via wl_event_loop_add_fd. */
static int swc_signal_pipe[2] = { -1, -1 };

static void swc_signal_handler(int signum)
{
    /* async-signal-safe: write() only. errno is preserved by the kernel entry
     * path for us here since we do not inspect it. */
    unsigned char b = (unsigned char)signum;
    ssize_t n = write(swc_signal_pipe[1], &b, 1);
    (void)n;
}

/* Install the handler and return the READ end of the pipe, for registration
 * with helper_event_loop_add_fd. Returns -1 on failure. Idempotent. */
int helper_install_signal_pipe(void)
{
    struct sigaction sa;

    if (swc_signal_pipe[0] != -1)
        return swc_signal_pipe[0];

    if (pipe(swc_signal_pipe) != 0)
        return -1;
    for (int i = 0; i < 2; i++) {
        int fl = fcntl(swc_signal_pipe[i], F_GETFL, 0);
        if (fl != -1) fcntl(swc_signal_pipe[i], F_SETFL, fl | O_NONBLOCK);
        fl = fcntl(swc_signal_pipe[i], F_GETFD, 0);
        if (fl != -1) fcntl(swc_signal_pipe[i], F_SETFD, fl | FD_CLOEXEC);
    }

    memset(&sa, 0, sizeof sa);
    sa.sa_handler = swc_signal_handler;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = SA_RESTART;

    if (sigaction(SIGTERM, &sa, NULL) != 0) return -1;
    if (sigaction(SIGINT,  &sa, NULL) != 0) return -1;
    if (sigaction(SIGHUP,  &sa, NULL) != 0) return -1;

    return swc_signal_pipe[0];
}

/* Drain the pipe and return the last signal number seen (0 if none). */
int helper_drain_signal_pipe(int fd)
{
    unsigned char b = 0;
    int last = 0;
    while (read(fd, &b, 1) == 1)
        last = (int)b;
    return last;
}

/* Current CLOCK_MONOTONIC time in milliseconds, truncated to 32 bits to match
 * wlroots input-event `time_msec` so idle math shares one clock domain. */
uint32_t helper_now_msec(void) {
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    return (uint32_t)(now.tv_sec * 1000 + now.tv_nsec / 1000000);
}

/* ── Pointer constraints helpers ───────────────────────────────── */

struct wl_signal *helper_pointer_constraints_get_new_constraint(
    struct wlr_pointer_constraints_v1 *pc) {
    return &pc->events.new_constraint;
}

struct wlr_surface *helper_pointer_constraint_get_surface(
    struct wlr_pointer_constraint_v1 *constraint) {
    return constraint->surface;
}

uint32_t helper_pointer_constraint_get_type(
    struct wlr_pointer_constraint_v1 *constraint) {
    return constraint->type;
}

struct wl_signal *helper_pointer_constraint_get_set_region(
    struct wlr_pointer_constraint_v1 *constraint) {
    return &constraint->events.set_region;
}

struct wl_signal *helper_pointer_constraint_get_destroy(
    struct wlr_pointer_constraint_v1 *constraint) {
    return &constraint->events.destroy;
}

/* ── Relative pointer helpers ──────────────────────────────────── */

double helper_pointer_motion_get_unaccel_dx(void *event) {
    struct wlr_pointer_motion_event *e = event;
    return e->unaccel_dx;
}

double helper_pointer_motion_get_unaccel_dy(void *event) {
    struct wlr_pointer_motion_event *e = event;
    return e->unaccel_dy;
}

/* ── Pointer gestures helpers ──────────────────────────────────── */

struct wl_signal *helper_cursor_get_swipe_begin(struct wlr_cursor *cursor) {
    return &cursor->events.swipe_begin;
}
struct wl_signal *helper_cursor_get_swipe_update(struct wlr_cursor *cursor) {
    return &cursor->events.swipe_update;
}
struct wl_signal *helper_cursor_get_swipe_end(struct wlr_cursor *cursor) {
    return &cursor->events.swipe_end;
}
struct wl_signal *helper_cursor_get_pinch_begin(struct wlr_cursor *cursor) {
    return &cursor->events.pinch_begin;
}
struct wl_signal *helper_cursor_get_pinch_update(struct wlr_cursor *cursor) {
    return &cursor->events.pinch_update;
}
struct wl_signal *helper_cursor_get_pinch_end(struct wlr_cursor *cursor) {
    return &cursor->events.pinch_end;
}
struct wl_signal *helper_cursor_get_hold_begin(struct wlr_cursor *cursor) {
    return &cursor->events.hold_begin;
}
struct wl_signal *helper_cursor_get_hold_end(struct wlr_cursor *cursor) {
    return &cursor->events.hold_end;
}

uint32_t helper_swipe_begin_get_time(void *event) {
    struct wlr_pointer_swipe_begin_event *e = event;
    return e->time_msec;
}
uint32_t helper_swipe_begin_get_fingers(void *event) {
    struct wlr_pointer_swipe_begin_event *e = event;
    return e->fingers;
}
uint32_t helper_swipe_update_get_time(void *event) {
    struct wlr_pointer_swipe_update_event *e = event;
    return e->time_msec;
}
uint32_t helper_swipe_update_get_fingers(void *event) {
    struct wlr_pointer_swipe_update_event *e = event;
    return e->fingers;
}
double helper_swipe_update_get_dx(void *event) {
    struct wlr_pointer_swipe_update_event *e = event;
    return e->dx;
}
double helper_swipe_update_get_dy(void *event) {
    struct wlr_pointer_swipe_update_event *e = event;
    return e->dy;
}
uint32_t helper_swipe_end_get_time(void *event) {
    struct wlr_pointer_swipe_end_event *e = event;
    return e->time_msec;
}
int helper_swipe_end_get_cancelled(void *event) {
    struct wlr_pointer_swipe_end_event *e = event;
    return e->cancelled ? 1 : 0;
}

uint32_t helper_pinch_begin_get_time(void *event) {
    struct wlr_pointer_pinch_begin_event *e = event;
    return e->time_msec;
}
uint32_t helper_pinch_begin_get_fingers(void *event) {
    struct wlr_pointer_pinch_begin_event *e = event;
    return e->fingers;
}
uint32_t helper_pinch_update_get_time(void *event) {
    struct wlr_pointer_pinch_update_event *e = event;
    return e->time_msec;
}
uint32_t helper_pinch_update_get_fingers(void *event) {
    struct wlr_pointer_pinch_update_event *e = event;
    return e->fingers;
}
double helper_pinch_update_get_dx(void *event) {
    struct wlr_pointer_pinch_update_event *e = event;
    return e->dx;
}
double helper_pinch_update_get_dy(void *event) {
    struct wlr_pointer_pinch_update_event *e = event;
    return e->dy;
}
double helper_pinch_update_get_scale(void *event) {
    struct wlr_pointer_pinch_update_event *e = event;
    return e->scale;
}
double helper_pinch_update_get_rotation(void *event) {
    struct wlr_pointer_pinch_update_event *e = event;
    return e->rotation;
}
uint32_t helper_pinch_end_get_time(void *event) {
    struct wlr_pointer_pinch_end_event *e = event;
    return e->time_msec;
}
int helper_pinch_end_get_cancelled(void *event) {
    struct wlr_pointer_pinch_end_event *e = event;
    return e->cancelled ? 1 : 0;
}

uint32_t helper_hold_begin_get_time(void *event) {
    struct wlr_pointer_hold_begin_event *e = event;
    return e->time_msec;
}
uint32_t helper_hold_begin_get_fingers(void *event) {
    struct wlr_pointer_hold_begin_event *e = event;
    return e->fingers;
}
uint32_t helper_hold_end_get_time(void *event) {
    struct wlr_pointer_hold_end_event *e = event;
    return e->time_msec;
}
int helper_hold_end_get_cancelled(void *event) {
    struct wlr_pointer_hold_end_event *e = event;
    return e->cancelled ? 1 : 0;
}


/* ── Session lock (ext-session-lock-v1) ─────────────────────────────── */

struct wl_signal *helper_session_lock_manager_get_new_lock(struct wlr_session_lock_manager_v1 *m) {
    return &m->events.new_lock;
}

struct wl_signal *helper_session_lock_get_new_surface(struct wlr_session_lock_v1 *lock) {
    return &lock->events.new_surface;
}

struct wl_signal *helper_session_lock_get_unlock(struct wlr_session_lock_v1 *lock) {
    return &lock->events.unlock;
}

struct wl_signal *helper_session_lock_get_destroy(struct wlr_session_lock_v1 *lock) {
    return &lock->events.destroy;
}

struct wlr_output *helper_session_lock_surface_get_output(struct wlr_session_lock_surface_v1 *ls) {
    return ls->output;
}

struct wlr_surface *helper_session_lock_surface_get_surface(struct wlr_session_lock_surface_v1 *ls) {
    return ls->surface;
}

struct wl_signal *helper_session_lock_surface_get_destroy(struct wlr_session_lock_surface_v1 *ls) {
    return &ls->events.destroy;
}

struct wl_signal *helper_session_lock_surface_get_map(struct wlr_session_lock_surface_v1 *ls) {
    return &ls->surface->events.map;
}

/* 1 when `surface` has a live lock-surface role. */
int helper_surface_is_lock_surface(struct wlr_surface *surface) {
    return surface != NULL && wlr_session_lock_surface_v1_try_from_wlr_surface(surface) != NULL;
}

struct wlr_surface *helper_seat_keyboard_get_focused_surface(struct wlr_seat *seat) {
    return seat->keyboard_state.focused_surface;
}

/* ── xdg-activation-v1 ──────────────────────────────────────────────── */

struct wl_signal *helper_xdg_activation_get_request_activate(struct wlr_xdg_activation_v1 *a) {
    return &a->events.request_activate;
}

/* The xdg_toplevel a request_activate event names; NULL for other surfaces. */
struct wlr_xdg_toplevel *helper_xdg_activation_event_get_toplevel(void *event) {
    struct wlr_xdg_activation_v1_request_activate_event *e = event;
    return e->surface != NULL ? wlr_xdg_toplevel_try_from_wlr_surface(e->surface) : NULL;
}

/* ── IPC socket hardening ───────────────────────────────────────────── */

/* The connecting peer's uid via SO_PEERCRED, or -1 on error. Deliberately
 * uid-only: the pid in struct ucred is reusable and a TOCTOU trap, not a
 * sound authorization primitive. */
int helper_peer_uid(int fd) {
    struct ucred cred;
    socklen_t len = sizeof(cred);
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cred, &len) < 0) {
        return -1;
    }
    return (int)cred.uid;
}

/* The connecting peer's pid via SO_PEERCRED, or -1 on error. Used only for
 * alarm reporting, never for authorization — see the uid-only
 * note above. */
int helper_peer_pid(int fd) {
    struct ucred cred;
    socklen_t len = sizeof(cred);
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cred, &len) < 0) {
        return -1;
    }
    return (int)cred.pid;
}

/* ── Server-side decorations (xdg-decoration) ──────────────────────── */

/* Created only under `decorations: on`; `off` leaves the global absent. */
struct wl_signal *helper_xdg_decoration_manager_get_new(
        struct wlr_xdg_decoration_manager_v1 *mgr) {
    return &mgr->events.new_toplevel_decoration;
}

struct wlr_xdg_toplevel *helper_xdg_decoration_get_toplevel(
        struct wlr_xdg_toplevel_decoration_v1 *deco) {
    return deco->toplevel;
}

struct wl_signal *helper_xdg_decoration_get_request_mode(
        struct wlr_xdg_toplevel_decoration_v1 *deco) {
    return &deco->events.request_mode;
}

struct wl_signal *helper_xdg_decoration_get_destroy(
        struct wlr_xdg_toplevel_decoration_v1 *deco) {
    return &deco->events.destroy;
}

/* 0 none (the client left the choice to us), 1 client_side, 2 server_side. */
int helper_xdg_decoration_get_requested_mode(
        struct wlr_xdg_toplevel_decoration_v1 *deco) {
    return (int)deco->requested_mode;
}

/*
 * set_mode schedules a configure, which wlroots 0.19 only allows once the
 * surface is initialized (its first commit): before that this returns 0 and
 * the caller sets the mode at the initial commit.
 *
 * `mode`: 1 client_side, 2 server_side.
 */
int helper_xdg_decoration_set_mode(
        struct wlr_xdg_toplevel_decoration_v1 *deco, int mode) {
    if (deco->toplevel == NULL || deco->toplevel->base == NULL ||
            !deco->toplevel->base->initialized)
        return 0;
    wlr_xdg_toplevel_decoration_v1_set_mode(deco,
        mode == 1 ? WLR_XDG_TOPLEVEL_DECORATION_V1_MODE_CLIENT_SIDE
                  : WLR_XDG_TOPLEVEL_DECORATION_V1_MODE_SERVER_SIDE);
    return 1;
}

struct wl_signal *helper_scene_node_get_destroy(struct wlr_scene_node *node) {
    return &node->events.destroy;
}

/* ── Security context ───────────────────────────────────────────────── */

/* A client that arrived through a wp_security_context_v1 listening socket
 * (Flatpak, a bwrap wrapper) does not see these globals: output capture and
 * gamma, layer surfaces, the session lock, input injection, and nested
 * contexts. Every other global, and every global for an ordinary client, is
 * unchanged. The filter runs inside libwayland's registry dispatch and on
 * bind, so it is C. */
static const char *const swc_sandbox_hidden[] = {
    "zwlr_screencopy_manager_v1",
    "zwlr_gamma_control_manager_v1",
    "zwlr_layer_shell_v1",
    "ext_session_lock_manager_v1",
    "zwp_virtual_keyboard_manager_v1",
    "zwlr_virtual_pointer_manager_v1",
    "wp_security_context_manager_v1",
};

static struct wlr_security_context_manager_v1 *swc_security_context;

/* Printable ASCII only, at most 64 chars; NULL → "-". */
static void swc_sanitise(char *dst, const char *src) {
    size_t n = 0;
    if (src == NULL) src = "-";
    for (; src[n] != '\0' && n < 64; n++) {
        unsigned char c = (unsigned char)src[n];
        dst[n] = (c >= 0x20 && c < 0x7f) ? (char)c : '?';
    }
    dst[n] = '\0';
}

static void swc_sandboxed_client_destroy(struct wl_listener *listener, void *data) {
    (void)data;
    wl_list_remove(&listener->link);
    free(listener);
}

/* One log line per sandboxed client, on its first registry/bind. A destroy
 * listener of ours marks the client as logged (wlroots attaches the security
 * state after client_created fires, so connect time is too early to look it
 * up). */
static void swc_log_sandboxed_client(const struct wl_client *client,
        const struct wlr_security_context_v1_state *state) {
    struct wl_client *c = (struct wl_client *)client;
    if (wl_client_get_destroy_listener(c, swc_sandboxed_client_destroy) != NULL) return;
    struct wl_listener *l = calloc(1, sizeof(*l));
    if (l == NULL) return;
    l->notify = swc_sandboxed_client_destroy;
    wl_client_add_destroy_listener(c, l);
    pid_t pid = 0;
    wl_client_get_credentials(c, &pid, NULL, NULL);
    char engine[65], app[65];
    swc_sanitise(engine, state->sandbox_engine);
    swc_sanitise(app, state->app_id);
    fprintf(stderr, "[security-context] client pid %d engine=%s app=%s: privileged globals hidden\n",
            (int)pid, engine, app);
}

static bool swc_global_filter(const struct wl_client *client,
        const struct wl_global *global, void *data) {
    (void)data;
    const struct wlr_security_context_v1_state *state =
        wlr_security_context_manager_v1_lookup_client(swc_security_context, client);
    if (state == NULL) return true;
    swc_log_sandboxed_client(client, state);
    const char *name = wl_global_get_interface(global)->name;
    for (size_t i = 0; i < sizeof(swc_sandbox_hidden) / sizeof(swc_sandbox_hidden[0]); i++) {
        if (strcmp(name, swc_sandbox_hidden[i]) == 0) return false;
    }
    return true;
}

/* The manager global plus the display-wide filter; 0 on success. */
int helper_security_context_init(struct wl_display *display) {
    swc_security_context = wlr_security_context_manager_v1_create(display);
    if (swc_security_context == NULL) return -1;
    wl_display_set_global_filter(display, swc_global_filter, NULL);
    return 0;
}
