/*
 * strut — wasmtime component-model helpers (host spike).
 *
 * Kept apart from strut_helpers.c so the Wayland shim does not include
 * <wasmtime.h>. The wasmtime calls themselves are `@extern` in
 * strut/src/strut/ffi/Wasmtime.scala; this file holds only what Scala Native
 * handles badly: layout facts of the tagged union, building a record value
 * with wasmtime-owned field names, and the epoch ticker thread.
 */

#define _GNU_SOURCE

#include <wasmtime.h>

#include <pthread.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>
#include <time.h>

/* The hand-written mirror `Wasmtime.ComponentFunc`: a wasmtime bump that moves this fails the link, not the heap. */
_Static_assert(sizeof(wasmtime_component_func_t) == 32, "Wasmtime.ComponentFunc mirror is stale");

/* ── wasmtime_component_val_t layout ────────────────────────────────── */

/* Scala's `Wasmtime.ComponentVal` mirror must be at least this large. */
size_t strut_wasm_val_sizeof(void) { return sizeof(wasmtime_component_val_t); }

/* Offset of the `of` union; the Scala mirror reads the arms from here. */
size_t strut_wasm_val_of_offset(void) { return offsetof(wasmtime_component_val_t, of); }

/*
 * `out` ← the WIT record `size { w: u32, h: u32 }`. The field names are
 * wasmtime-allocated, so `wasmtime_component_val_delete(out)` frees all of it.
 */
void strut_wasm_val_size_record(wasmtime_component_val_t *out, uint32_t w, uint32_t h) {
    wasmtime_component_valrecord_entry_t fields[2];
    memset(fields, 0, sizeof fields);
    wasm_name_new_from_string(&fields[0].name, "w");
    fields[0].val.kind = WASMTIME_COMPONENT_U32;
    fields[0].val.of.u32 = w;
    wasm_name_new_from_string(&fields[1].name, "h");
    fields[1].val.kind = WASMTIME_COMPONENT_U32;
    fields[1].val.of.u32 = h;
    memset(out, 0, sizeof *out);
    out->kind = WASMTIME_COMPONENT_RECORD;
    /* Moves the entries (names included) into a wasmtime-owned vec. */
    wasmtime_component_valrecord_new(&out->of.record, 2, fields);
}

/* The reader's record-entry stride and the variant payload slot. */
size_t strut_wasm_record_entry_sizeof(void) { return sizeof(wasmtime_component_valrecord_entry_t); }
size_t strut_wasm_record_entry_val_offset(void) { return offsetof(wasmtime_component_valrecord_entry_t, val); }
size_t strut_wasm_variant_val_offset(void) { return offsetof(wasmtime_component_val_t, of.variant.val); }

/*
 * `out` ← the WIT `input::tick(u64)`. The case name and the
 * heap payload are wasmtime-owned: `wasmtime_component_val_delete(out)`
 * frees both.
 */
void strut_wasm_val_tick(wasmtime_component_val_t *out, uint64_t now_ms) {
    wasmtime_component_val_t payload;
    memset(&payload, 0, sizeof payload);
    payload.kind = WASMTIME_COMPONENT_U64;
    payload.of.u64 = now_ms;
    memset(out, 0, sizeof *out);
    out->kind = WASMTIME_COMPONENT_VARIANT;
    wasm_name_new_from_string(&out->of.variant.discriminant, "tick");
    out->of.variant.val = wasmtime_component_val_new(&payload);
}

/*
 * `out` ← the WIT `result<string, string>`: `ok(text)` when `is_ok`, else
 * `err(text)` (the `procfs.read` host import's answer). The
 * `len` bytes at `buf` are copied; the payload is wasmtime-owned, so the
 * host function's result slot hands all of it to wasmtime.
 */
void strut_wasm_val_result_string(wasmtime_component_val_t *out, bool is_ok, const char *buf, size_t len) {
    wasmtime_component_val_t payload;
    memset(&payload, 0, sizeof payload);
    payload.kind = WASMTIME_COMPONENT_STRING;
    wasm_name_new(&payload.of.string, len, buf);
    memset(out, 0, sizeof *out);
    out->kind = WASMTIME_COMPONENT_RESULT;
    out->of.result.is_ok = is_ok;
    out->of.result.val = wasmtime_component_val_new(&payload);
}

/* ── Epoch ticker (design §3) ───────────────────────────────────────── */

/*
 * One host thread calls `wasmtime_engine_increment_epoch` every `period_ms`
 * while running. The store's deadline (`wasmtime_context_set_epoch_deadline`,
 * in ticks) then bounds every guest call.
 */
static pthread_t           ticker;
static const wasm_engine_t *ticker_engine;
static long                ticker_period_ms;
static volatile int        ticker_running;

static void *ticker_main(void *arg) {
    (void)arg;
    struct timespec ts = { ticker_period_ms / 1000, (ticker_period_ms % 1000) * 1000000L };
    while (__atomic_load_n(&ticker_running, __ATOMIC_ACQUIRE)) {
        nanosleep(&ts, NULL);
        wasmtime_engine_increment_epoch(ticker_engine);
    }
    return NULL;
}

/* 0 = started; -1 = already running or pthread_create failed. */
int strut_wasm_epoch_ticker_start(const wasm_engine_t *engine, int period_ms) {
    if (ticker_running) return -1;
    ticker_engine = engine;
    ticker_period_ms = period_ms > 0 ? period_ms : 10;
    __atomic_store_n(&ticker_running, 1, __ATOMIC_RELEASE);
    if (pthread_create(&ticker, NULL, ticker_main, NULL) != 0) {
        ticker_running = 0;
        return -1;
    }
    return 0;
}

/* Joins the thread; must run before the engine is deleted. */
void strut_wasm_epoch_ticker_stop(void) {
    if (!ticker_running) return;
    __atomic_store_n(&ticker_running, 0, __ATOMIC_RELEASE);
    pthread_join(ticker, NULL);
}
