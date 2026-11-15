;; Fixture: a widget that imports `wasi:cli/environment@0.2.0`
;; (world `strut:fixture/needs-cli`, needs-cli-wit/). Against the pure-tier
;; linker (`host` only) instantiation must fail naming the missing import,
;; before any guest code runs (spike exit 2).
;;
;; initial-cwd: func() -> option<string> lowers to (retptr i32) -> (); the
;; string is lowered *into* the guest, so a `cabi_realloc` is required — a
;; bump allocator that is never reached.
(module
  (import "wasi:cli/environment@0.2.0" "initial-cwd" (func $cwd (param i32)))
  (memory (export "memory") 1)
  (global $bump (mut i32) (i32.const 4096))
  (func (export "cabi_realloc") (param i32 i32 i32 i32) (result i32)
    (local $p i32)
    (local.set $p (global.get $bump))
    (global.set $bump (i32.add (global.get $bump) (local.get 3)))
    (local.get $p))
  (func (export "strut:widget/widget@0.1.0#init") (param $w i32) (param $h i32) (result i32)
    (call $cwd (i32.const 2048))
    (i32.store8 (i32.const 1024) (i32.const 0))
    (i32.const 1024))
  (func (export "strut:widget/widget@0.1.0#poll-interval-ms") (result i32)
    (i32.const 1000))
  ;; `handle` and `render` complete the `widget` interface (wit-component
  ;; requires every export); the spike never calls them.
  ;; handle(ev: input): variant → (disc i32, joined i64 i32 i32 i32) -> bool.
  (func (export "strut:widget/widget@0.1.0#handle") (param i32 i64 i32 i32 i32) (result i32)
    (i32.const 0))
  ;; render() -> frame: 4 flat values (size w,h; list ptr,len) → by pointer.
  ;; Offset 1536 is zero: size 0x0, empty draw list.
  (func (export "strut:widget/widget@0.1.0#render") (result i32)
    (i32.const 1536)))
