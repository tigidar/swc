/*
 * agentui — clipboard paste (agentica-window design §4 "Clipboard
 * paste"). strutlib's strut_helpers.c owns the registry, the seat and the
 * wl_data_device_manager bind (one global discovered there like every
 * other); this file only builds the wl_data_device off its handles and
 * tracks the current selection offer. No drag-and-drop (design §4): every
 * data_device drag event is a no-op, like strut's own ptr_axis/ptr_frame.
 *
 * Receiving is a plain pipe, not a Wayland message: once wl_data_offer.receive
 * hands the fd to the source client, the bytes flow directly between the two
 * processes with no further protocol round trip, so a bounded poll+read loop
 * here — decoupled from strutlib's own display poll loop — is enough.
 *
 * Copying is the other way round, and never blocks: Ctrl+C makes one
 * wl_data_source offering the selected lines, set with the key press's serial.
 * Each `send` fd is made non-blocking and joins a transfer table that
 * agentui_copy_pump() writes from the window's poll loop until the bytes are
 * all out or the reader is gone (EPIPE): a slow reader never stalls the window.
 * The bytes are refcounted: a transfer keeps its copy alive after a newer copy
 * replaces the source.
 *
 * The lock wipe covers this copy too. agentui_copy_clear() withdraws
 * the selection, destroys the source, closes the transfers and zeroes the bytes.
 */

#define _GNU_SOURCE

#include <wayland-client.h>

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

/* strut_helpers.c: C-to-C, no Scala FFI of its own. */
extern void *strut_seat_handle(void);
extern void *strut_data_device_manager_handle(void);
extern void  strut_display_flush(void);
extern uint32_t strut_key_press_serial(void);

#define PASTE_MIME "text/plain;charset=utf-8"

static struct wl_data_device *data_device;
static struct wl_data_offer  *selection_offer;
static int                    selection_has_text;

struct offer_data { int has_text; };

static void offer_mime(void *data, struct wl_data_offer *offer, const char *mime_type) {
    (void)offer;
    if (strcmp(mime_type, PASTE_MIME) == 0) ((struct offer_data *)data)->has_text = 1;
}
static void offer_source_actions(void *data, struct wl_data_offer *offer, uint32_t actions) {
    (void)data; (void)offer; (void)actions;
}
static void offer_action(void *data, struct wl_data_offer *offer, uint32_t dnd_action) {
    (void)data; (void)offer; (void)dnd_action;
}

static const struct wl_data_offer_listener offer_listener = {
    .offer          = offer_mime,
    .source_actions = offer_source_actions,
    .action         = offer_action,
};

/* A fresh offer (selection or drag): tag it so its later `.offer` events record whether it has our mime. */
static void ddev_data_offer(void *data, struct wl_data_device *dd, struct wl_data_offer *offer) {
    (void)data; (void)dd;
    struct offer_data *od = calloc(1, sizeof *od);
    wl_data_offer_add_listener(offer, &offer_listener, od);
}

static void ddev_enter(void *data, struct wl_data_device *dd, uint32_t serial, struct wl_surface *surf,
                       wl_fixed_t x, wl_fixed_t y, struct wl_data_offer *offer) {
    (void)data; (void)dd; (void)serial; (void)surf; (void)x; (void)y; (void)offer;
}
static void ddev_leave(void *data, struct wl_data_device *dd) { (void)data; (void)dd; }
static void ddev_motion(void *data, struct wl_data_device *dd, uint32_t time, wl_fixed_t x, wl_fixed_t y) {
    (void)data; (void)dd; (void)time; (void)x; (void)y;
}
static void ddev_drop(void *data, struct wl_data_device *dd) { (void)data; (void)dd; }

/* The clipboard's current offer, or NULL to clear it; the previous one (if any) is destroyed here. */
static void ddev_selection(void *data, struct wl_data_device *dd, struct wl_data_offer *offer) {
    (void)data; (void)dd;
    if (selection_offer && selection_offer != offer) {
        struct offer_data *old = wl_data_offer_get_user_data(selection_offer);
        wl_data_offer_destroy(selection_offer);
        free(old);
    }
    selection_offer = offer;
    selection_has_text = 0;
    if (offer) {
        struct offer_data *od = wl_data_offer_get_user_data(offer);
        if (od) selection_has_text = od->has_text;
    }
}

static const struct wl_data_device_listener ddev_listener = {
    .data_offer = ddev_data_offer,
    .enter      = ddev_enter,
    .leave      = ddev_leave,
    .motion     = ddev_motion,
    .drop       = ddev_drop,
    .selection  = ddev_selection,
};

/* After strut_connect(): the data device off strutlib's manager and seat. 0 = ok, < 0 = no global yet. */
int agentui_data_device_init(void) {
    void *mgr = strut_data_device_manager_handle();
    void *st  = strut_seat_handle();
    if (!mgr || !st) return -1;
    data_device = wl_data_device_manager_get_data_device(
        (struct wl_data_device_manager *)mgr, (struct wl_seat *)st);
    if (!data_device) return -2;
    wl_data_device_add_listener(data_device, &ddev_listener, NULL);
    /* A reader that closes its end mid-transfer is EPIPE in agentui_copy_pump, not a kill. */
    signal(SIGPIPE, SIG_IGN);
    return 0;
}

int agentui_paste_available(void) { return selection_offer && selection_has_text; }

/*
 * Receive the current text selection into buf[0..cap) (design §4/§5, the
 * window's 64 KiB cap): reading stops and the fd is closed as soon as cap
 * is reached, the remainder from the source is never read. Returns the
 * number of bytes read (0..cap), or -1 with no text offer.
 */
int agentui_paste_read(char *buf, int cap) {
    if (!selection_offer || !selection_has_text) return -1;
    int fds[2];
    if (pipe(fds) != 0) return -1;
    wl_data_offer_receive(selection_offer, PASTE_MIME, fds[1]);
    close(fds[1]);
    strut_display_flush();

    int total = 0;
    for (;;) {
        struct pollfd p = { .fd = fds[0], .events = POLLIN };
        if (poll(&p, 1, 2000) <= 0) break;   /* timeout/error: stop with what we have */
        char tmp[4096];
        ssize_t n = read(fds[0], tmp, sizeof tmp);
        if (n <= 0) break;                   /* EOF or error */
        int room = cap - total;
        if (room > 0) {
            int take = n < room ? (int)n : room;
            memcpy(buf + total, tmp, (size_t)take);
            total += take;
        }
        if (total >= cap) break;             /* cap reached: stop, drop the remainder */
    }
    close(fds[0]);
    return total;
}

/* ── Copy ───────────────────────────────────────────────────────────── */

#define COPY_MIME_PLAIN "text/plain"
#define COPY_TRANSFERS  8

struct copy_bytes { char *bytes; size_t len; int refs; };
struct copy_transfer { int fd; struct copy_bytes *data; size_t off; };

static struct wl_data_source *copy_source;
static struct copy_bytes     *copy_current;
static struct copy_transfer   copy_transfers[COPY_TRANSFERS];
static int                    copy_active;

static void copy_unref(struct copy_bytes *b) {
    if (b && --b->refs == 0) {
        explicit_bzero(b->bytes, b->len);   /* No copied text left in freed memory */
        free(b->bytes);
        free(b);
    }
}

static void copy_end(struct copy_transfer *t) {
    close(t->fd);
    copy_unref(t->data);
    t->fd = -1;
    t->data = NULL;
    copy_active--;
}

static void src_target(void *data, struct wl_data_source *src, const char *mime_type) {
    (void)data; (void)src; (void)mime_type;
}

/* A reader asked for the bytes: queue the fd for the poll loop's non-blocking writes; never write here. */
static void src_send(void *data, struct wl_data_source *src, const char *mime_type, int32_t fd) {
    (void)data; (void)mime_type;
    if (src != copy_source || !copy_current) { close(fd); return; }
    for (int i = 0; i < COPY_TRANSFERS; i++) {
        struct copy_transfer *t = &copy_transfers[i];
        if (t->data) continue;
        int fl = fcntl(fd, F_GETFL);
        if (fl < 0 || fcntl(fd, F_SETFL, fl | O_NONBLOCK) < 0) break;
        t->fd = fd;
        t->data = copy_current;
        t->off = 0;
        copy_current->refs++;
        copy_active++;
        return;
    }
    close(fd);   /* every slot busy (or fcntl failed): this reader gets EOF */
}

/* Another client took the clipboard (or ours was replaced): the source and its bytes go. */
static void src_cancelled(void *data, struct wl_data_source *src) {
    (void)data;
    if (src == copy_source) {
        copy_source = NULL;
        copy_unref(copy_current);
        copy_current = NULL;
    }
    wl_data_source_destroy(src);
}

static void src_dnd_drop_performed(void *data, struct wl_data_source *src) { (void)data; (void)src; }
static void src_dnd_finished(void *data, struct wl_data_source *src) { (void)data; (void)src; }
static void src_action(void *data, struct wl_data_source *src, uint32_t dnd_action) {
    (void)data; (void)src; (void)dnd_action;
}

static const struct wl_data_source_listener source_listener = {
    .target             = src_target,
    .send               = src_send,
    .cancelled          = src_cancelled,
    .dnd_drop_performed = src_dnd_drop_performed,
    .dnd_finished       = src_dnd_finished,
    .action             = src_action,
};

/*
 * Offer bytes[0..len) as the clipboard selection, with the serial of the last
 * key press (Ctrl+C's). A previous copy's source is replaced: the compositor
 * sends it `cancelled`, its in-flight transfers finish. 0 = set, < 0 = no data
 * device or no memory.
 */
int agentui_copy_set(const char *bytes, int len) {
    void *mgr = strut_data_device_manager_handle();
    if (!data_device || !mgr || len < 0) return -1;
    struct copy_bytes *b = malloc(sizeof *b);
    char *copy = malloc(len > 0 ? (size_t)len : 1);
    if (!b || !copy) { free(b); free(copy); return -2; }
    memcpy(copy, bytes, (size_t)len);
    b->bytes = copy;
    b->len = (size_t)len;
    b->refs = 1;

    struct wl_data_source *src = wl_data_device_manager_create_data_source((struct wl_data_device_manager *)mgr);
    if (!src) { copy_unref(b); return -2; }
    wl_data_source_add_listener(src, &source_listener, NULL);
    wl_data_source_offer(src, PASTE_MIME);
    wl_data_source_offer(src, COPY_MIME_PLAIN);

    copy_unref(copy_current);   /* the old source keeps no bytes; its `send`s are refused until `cancelled` */
    copy_source = src;
    copy_current = b;
    wl_data_device_set_selection(data_device, src, strut_key_press_serial());
    strut_display_flush();
    return 0;
}

/*
 * Once per loop iteration: write each transfer until EAGAIN, done or an error
 * (EPIPE: the reader went away), closing the finished ones. Returns the
 * transfers still open — the caller polls again soon while it is > 0.
 */
int agentui_copy_pump(void) {
    for (int i = 0; i < COPY_TRANSFERS && copy_active > 0; i++) {
        struct copy_transfer *t = &copy_transfers[i];
        if (!t->data) continue;
        for (;;) {
            if (t->off >= t->data->len) { copy_end(t); break; }
            ssize_t n = write(t->fd, t->data->bytes + t->off, t->data->len - t->off);
            if (n > 0) { t->off += (size_t)n; continue; }
            if (n < 0 && errno == EINTR) continue;
            if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) break;
            copy_end(t);   /* EPIPE or another error */
            break;
        }
    }
    return copy_active;
}

/*
 * The lock wipe. Withdraws the selection when the window owns it
 * (a NULL source with the serial of the last key press, then the source's
 * destruction, which alone clears the seat's selection should the compositor
 * refuse a stale serial), closes every open transfer and drops the bytes,
 * zeroed. Idempotent. 1 = a source or a transfer existed, 0 = nothing to clear.
 */
int agentui_copy_clear(void) {
    int had = copy_source != NULL || copy_active > 0;
    if (copy_source) {
        if (data_device) wl_data_device_set_selection(data_device, NULL, strut_key_press_serial());
        wl_data_source_destroy(copy_source);
        copy_source = NULL;
    }
    for (int i = 0; i < COPY_TRANSFERS && copy_active > 0; i++)
        if (copy_transfers[i].data) copy_end(&copy_transfers[i]);
    copy_unref(copy_current);
    copy_current = NULL;
    if (had) strut_display_flush();
    return had;
}
