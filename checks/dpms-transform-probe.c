/* dpms-transform-probe — does wlroots keep an output's transform across the
 * DPMS off/on commits of swc's `setOutputsEnabled`?
 *
 * One headless output (1920x1080) is enabled with transform 90, then put
 * through the exact commits `Main.setOutputsEnabled` makes: a state with only
 * `enabled = false`, then a state with `enabled = true` and the preferred mode
 * if the output has one. A third cycle sets a 1920x1080 custom mode on
 * re-enable, as a DRM output's preferred mode would. After each step it prints
 * the transform and the effective resolution; exit 0 only if every enabled
 * step reads transform 1 and 1080x1920. swc cannot wake from DPMS headlessly
 * (only real input does), hence a probe against wlroots itself.
 *
 *   cc -o dpms-transform-probe checks/dpms-transform-probe.c -DWLR_USE_UNSTABLE \
 *      $(pkg-config --cflags --libs wlroots-0.19 wayland-server)
 *   WLR_RENDERER=pixman ./dpms-transform-probe
 */
#include <stdio.h>
#include <stdlib.h>
#include <wayland-server-core.h>
#include <wlr/backend.h>
#include <wlr/backend/headless.h>
#include <wlr/render/allocator.h>
#include <wlr/render/wlr_renderer.h>
#include <wlr/types/wlr_output.h>
#include <wlr/util/log.h>

static struct wlr_output *output;
static struct wl_listener new_output;
static int failures;

static void on_new_output(struct wl_listener *l, void *data) { output = data; }

static void commit(struct wlr_output_state *state, const char *step) {
    if (!wlr_output_commit_state(output, state)) {
        printf("%s: commit failed\n", step);
        failures++;
    }
    wlr_output_state_finish(state);
}

static void report(const char *step, int expect_enabled) {
    int w, h;
    wlr_output_effective_resolution(output, &w, &h);
    printf("%s: enabled=%d transform=%d raw=%dx%d effective=%dx%d\n", step,
           output->enabled, output->transform, output->width, output->height, w, h);
    if (output->enabled != expect_enabled) failures++;
    if (expect_enabled && (output->transform != WL_OUTPUT_TRANSFORM_90 || w != 1080 || h != 1920))
        failures++;
}

/* Main.setOutputsEnabled(false), then (true); custom = DRM-like mode on re-enable. */
static void dpms_cycle(const char *name, int custom) {
    struct wlr_output_state off;
    wlr_output_state_init(&off);
    wlr_output_state_set_enabled(&off, false);
    commit(&off, name);
    report(name, 0);

    struct wlr_output_state on;
    wlr_output_state_init(&on);
    wlr_output_state_set_enabled(&on, true);
    struct wlr_output_mode *mode = wlr_output_preferred_mode(output);
    if (mode != NULL) wlr_output_state_set_mode(&on, mode);
    if (custom) wlr_output_state_set_custom_mode(&on, 1920, 1080, 0);
    commit(&on, name);
    report(name, 1);
}

int main(void) {
    wlr_log_init(WLR_ERROR, NULL);
    struct wl_display *display = wl_display_create();
    struct wlr_backend *backend = wlr_headless_backend_create(wl_display_get_event_loop(display));
    struct wlr_renderer *renderer = backend ? wlr_renderer_autocreate(backend) : NULL;
    struct wlr_allocator *allocator = renderer ? wlr_allocator_autocreate(backend, renderer) : NULL;
    if (allocator == NULL) {
        fprintf(stderr, "dpms-transform-probe: no headless backend / renderer / allocator\n");
        return 2;
    }
    new_output.notify = on_new_output;
    wl_signal_add(&backend->events.new_output, &new_output);
    wlr_headless_add_output(backend, 1920, 1080);
    if (!wlr_backend_start(backend) || output == NULL) {
        fprintf(stderr, "dpms-transform-probe: no output\n");
        return 2;
    }
    wlr_output_init_render(output, allocator, renderer);

    /* onNewOutput: enabled + transform on the first commit. */
    struct wlr_output_state first;
    wlr_output_state_init(&first);
    wlr_output_state_set_enabled(&first, true);
    wlr_output_state_set_transform(&first, WL_OUTPUT_TRANSFORM_90);
    commit(&first, "first-commit");
    report("first-commit", 1);

    dpms_cycle("dpms-cycle-1", 0);
    dpms_cycle("dpms-cycle-2-custom-mode", 1);

    printf("dpms-transform-probe: %s\n", failures == 0 ? "PASS" : "FAIL");
    return failures == 0 ? 0 : 1;
}
