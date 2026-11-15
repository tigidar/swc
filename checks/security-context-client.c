/* Security-context probe: prints the globals a client sees, one interface name per
 * line on stdout.
 *
 *   security-context-client              the plain registry of $WAYLAND_DISPLAY
 *   security-context-client --context    creates a wp_security_context_v1 on a
 *                                        fresh listening socket (engine
 *                                        "swc-test", app id "probe"), connects
 *                                        through it and prints that registry
 *
 * Progress and errors go to stderr; exit 0 only when a registry was listed.
 * Built in checks/security-context-test.nix with wayland-scanner from
 * wayland-protocols' staging/security-context/security-context-v1.xml. */
#define _GNU_SOURCE
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <fcntl.h>
#include <unistd.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <wayland-client.h>
#include "security-context-v1-client-protocol.h"

static struct wp_security_context_manager_v1 *manager;

static void global_print(void *data, struct wl_registry *registry, uint32_t name,
                         const char *interface, uint32_t version) {
    (void)data; (void)registry; (void)name; (void)version;
    printf("%s\n", interface);
}

static void global_find_manager(void *data, struct wl_registry *registry, uint32_t name,
                                const char *interface, uint32_t version) {
    (void)data; (void)version;
    if (strcmp(interface, wp_security_context_manager_v1_interface.name) == 0)
        manager = wl_registry_bind(registry, name, &wp_security_context_manager_v1_interface, 1);
}

static void global_remove(void *data, struct wl_registry *registry, uint32_t name) {
    (void)data; (void)registry; (void)name;
}

static const struct wl_registry_listener print_listener = { global_print, global_remove };
static const struct wl_registry_listener find_listener = { global_find_manager, global_remove };

static int list_globals(struct wl_display *display) {
    struct wl_registry *registry = wl_display_get_registry(display);
    wl_registry_add_listener(registry, &print_listener, NULL);
    if (wl_display_roundtrip(display) < 0) {
        fprintf(stderr, "security-context-client: registry roundtrip failed\n");
        return 1;
    }
    fflush(stdout);
    wl_registry_destroy(registry);
    return 0;
}

static int with_context(struct wl_display *parent) {
    struct wl_registry *registry = wl_display_get_registry(parent);
    wl_registry_add_listener(registry, &find_listener, NULL);
    wl_display_roundtrip(parent);
    if (manager == NULL) {
        fprintf(stderr, "security-context-client: no wp_security_context_manager_v1\n");
        return 1;
    }

    const char *dir = getenv("XDG_RUNTIME_DIR");
    if (dir == NULL) dir = "/tmp";
    struct sockaddr_un addr = { .sun_family = AF_UNIX };
    snprintf(addr.sun_path, sizeof(addr.sun_path), "%s/swc-sandbox-%d", dir, (int)getpid());
    unlink(addr.sun_path);
    int listen_fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (listen_fd < 0 || bind(listen_fd, (struct sockaddr *)&addr, sizeof(addr)) < 0
            || listen(listen_fd, 4) < 0) {
        fprintf(stderr, "security-context-client: listening socket %s: %s\n", addr.sun_path, strerror(errno));
        return 1;
    }
    /* The compositor stops accepting on listen_fd once close_fd's peer is closed. */
    int close_pipe[2];
    if (pipe2(close_pipe, O_CLOEXEC) < 0) {
        fprintf(stderr, "security-context-client: pipe: %s\n", strerror(errno));
        return 1;
    }

    struct wp_security_context_v1 *ctx =
        wp_security_context_manager_v1_create_listener(manager, listen_fd, close_pipe[0]);
    wp_security_context_v1_set_sandbox_engine(ctx, "swc-test");
    wp_security_context_v1_set_app_id(ctx, "probe");
    wp_security_context_v1_commit(ctx);
    wp_security_context_v1_destroy(ctx);
    if (wl_display_roundtrip(parent) < 0) {
        fprintf(stderr, "security-context-client: context commit failed (protocol error %d)\n",
                wl_display_get_error(parent));
        return 1;
    }
    close(listen_fd);
    close(close_pipe[0]);
    fprintf(stderr, "security-context-client: context committed on %s\n", addr.sun_path);

    struct wl_display *sandboxed = wl_display_connect(addr.sun_path);
    if (sandboxed == NULL) {
        fprintf(stderr, "security-context-client: connect %s: %s\n", addr.sun_path, strerror(errno));
        return 1;
    }
    int rc = list_globals(sandboxed);
    wl_display_disconnect(sandboxed);
    close(close_pipe[1]);
    unlink(addr.sun_path);
    return rc;
}

int main(int argc, char **argv) {
    struct wl_display *display = wl_display_connect(NULL);
    if (display == NULL) {
        fprintf(stderr, "security-context-client: cannot connect to $WAYLAND_DISPLAY\n");
        return 1;
    }
    int rc = (argc > 1 && strcmp(argv[1], "--context") == 0) ? with_context(display)
                                                             : list_globals(display);
    wl_display_disconnect(display);
    return rc;
}
