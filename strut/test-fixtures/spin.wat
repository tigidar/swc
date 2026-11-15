;; Fixture: `widget-pure` guest whose `poll-interval-ms` never
;; returns. The host's epoch deadline must trap it (spike exit 3).
;; Same lowering as pure.wat.
(module
  (memory (export "memory") 1)
  (func (export "strut:widget/widget@0.1.0#init") (param $w i32) (param $h i32) (result i32)
    (i32.store8 (i32.const 1024) (i32.const 0))
    (i32.const 1024))
  (func (export "strut:widget/widget@0.1.0#poll-interval-ms") (result i32)
    (loop $forever (br $forever))
    (unreachable))
  ;; `handle` and `render` complete the `widget` interface (wit-component
  ;; requires every export); the spike never calls them.
  ;; handle(ev: input): variant → (disc i32, joined i64 i32 i32 i32) -> bool.
  (func (export "strut:widget/widget@0.1.0#handle") (param i32 i64 i32 i32 i32) (result i32)
    (i32.const 0))
  ;; render() -> frame: 4 flat values (size w,h; list ptr,len) → by pointer.
  ;; Offset 1536 is zero: size 0x0, empty draw list.
  (func (export "strut:widget/widget@0.1.0#render") (result i32)
    (i32.const 1536)))
