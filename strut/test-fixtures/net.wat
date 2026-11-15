;; Fixture: a widget built against `widget-net` (strut/wit) that
;; names `wasi:sockets/tcp@0.2.0` — it drops a socket handle it never owns,
;; so the import survives wit-component's pruning but is never reached. The
;; tier gate refuses it as `readonly` (exit 2, before any guest code) and
;; passes it as `net`; the guest itself is pure.wat's widget.
(module
  (import "wasi:sockets/tcp@0.2.0" "[resource-drop]tcp-socket" (func $drop (param i32)))
  (memory (export "memory") 1)
  (global $bump (mut i32) (i32.const 4096))
  (func (export "cabi_realloc") (param i32 i32 i32 i32) (result i32)
    (local $p i32)
    (local.set $p (global.get $bump))
    (global.set $bump (i32.add (global.get $bump) (local.get 3)))
    (local.get $p))
  ;; init(max) -> result<_, string>: offset 1024 is zero → ok.
  (func (export "strut:widget/widget@0.1.0#init") (param $w i32) (param $h i32) (result i32)
    (i32.const 1024))
  (func (export "strut:widget/widget@0.1.0#poll-interval-ms") (result i32)
    (i32.const 1000))
  (func (export "strut:widget/widget@0.1.0#handle") (param i32 i64 i32 i32 i32) (result i32)
    (i32.const 0))
  ;; render() -> frame: offset 1536 is zero — size 0x0, empty draw list.
  (func (export "strut:widget/widget@0.1.0#render") (result i32)
    (i32.const 1536))
  ;; Never exported, never called: keeps the import referenced.
  (func $unused (call $drop (i32.const 0))))
