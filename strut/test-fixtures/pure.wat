;; Fixture: the smallest `strut:widget/widget-pure` guest, as a core
;; module that `wasm-tools component embed` + `component new` turn into a
;; component (`make fixture`). No Scala toolchain.
;;
;; Canonical ABI lowering (checked with `wasm-tools component wit`):
;;   init: func(max: size) -> result<_, string>
;;     size flattens to two i32 params; the result flattens to 3 core values
;;     (> 1), so it is returned through linear memory: the export returns an
;;     i32 pointer to { u8 discriminant @0, i32 ptr @4, i32 len @8 }.
;;   poll-interval-ms: func() -> u32   →  () -> i32
;;   host.log: func(msg: string)        →  (ptr i32, len i32) -> ()
;;   handle / render: stubs, see below.
;; No `cabi_realloc`: nothing is lowered *into* the guest.
(module
  (import "strut:widget/host@0.1.0" "log" (func $log (param i32 i32)))
  (memory (export "memory") 1)
  (data (i32.const 16) "pure: init")
  (func (export "strut:widget/widget@0.1.0#init") (param $w i32) (param $h i32) (result i32)
    (call $log (i32.const 16) (i32.const 10))
    ;; result<_, string>::ok — discriminant 0 at offset 1024.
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
