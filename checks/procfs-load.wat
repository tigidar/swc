;; Fixture of checks/strut-procfs-plugin-rendered-test.nix: a WAT
;; stand-in for the SDK's Load (../strut-widget-example/load),
;; which is built by sbt outside any Nix derivation. Same contract as Load:
;; a `strut:widget@0.2.0` `widget-readonly` guest that reads `loadavg`
;; through the `procfs` host import, renders `load <first field>` in `fg`
;; at (8, 0), and fails `init` with `procfs loadavg: <host error>` when the
;; first read does (the host's `!load` placeholder). Polls every 5 s.
;;
;; Canonical ABI lowering:
;;   procfs.read: func(f: file) -> result<string, string>
;;     → (enum i32, retptr i32) -> (); { u8 disc @0, i32 ptr @4, i32 len @8 },
;;     the string lowered into the guest through `cabi_realloc`.
;;   init / render: results by pointer, as in strut/test-fixtures/pure.wat.
;;   frame { size { w, h } @0, list<draw> { ptr @8, len @12 } };
;;   draw = variant: u8 disc @0 (1 = text), text-cmd { x @4, y @8,
;;     text ptr @12, len @16, slot u8 @20 (0 = fg) }, 24 bytes.
(module
  (import "strut:widget/procfs@0.2.0" "read" (func $read (param i32 i32)))
  (memory (export "memory") 1)
  (data (i32.const 128) "load ")
  (data (i32.const 256) "procfs loadavg: ")
  (global $bump (mut i32) (i32.const 4096))
  (global $maxw (mut i32) (i32.const 0))
  (global $maxh (mut i32) (i32.const 0))
  (global $len (mut i32) (i32.const 0))
  (func (export "cabi_realloc") (param i32 i32 i32 i32) (result i32)
    (local $p i32)
    (local.set $p (global.get $bump))
    (global.set $bump (i32.add (global.get $bump) (local.get 3)))
    (local.get $p))

  ;; read(loadavg) into 64; copies its first field after "load " at 128 on
  ;; ok. Returns the discriminant (0 = ok).
  (func $refresh (result i32)
    (local $src i32) (local $n i32) (local $i i32) (local $c i32)
    (global.set $bump (i32.const 4096))
    (call $read (i32.const 2) (i32.const 64))
    (if (i32.ne (i32.load8_u (i32.const 64)) (i32.const 0))
      (then (return (i32.const 1))))
    (local.set $src (i32.load (i32.const 68)))
    (local.set $n (i32.load (i32.const 72)))
    (block $done
      (loop $copy
        (br_if $done (i32.ge_u (local.get $i) (local.get $n)))
        (br_if $done (i32.ge_u (local.get $i) (i32.const 8)))
        (local.set $c (i32.load8_u (i32.add (local.get $src) (local.get $i))))
        (br_if $done (i32.le_u (local.get $c) (i32.const 32)))
        (i32.store8 (i32.add (i32.const 133) (local.get $i)) (local.get $c))
        (local.set $i (i32.add (local.get $i) (i32.const 1)))
        (br $copy)))
    (global.set $len (i32.add (i32.const 5) (local.get $i)))
    (i32.const 0))

  ;; init(max) -> result<_, string> at 1024.
  (func (export "strut:widget/widget@0.2.0#init") (param $w i32) (param $h i32) (result i32)
    (local $n i32)
    (global.set $maxw (local.get $w))
    (global.set $maxh (local.get $h))
    (if (i32.eqz (call $refresh))
      (then
        (i32.store8 (i32.const 1024) (i32.const 0))
        (return (i32.const 1024))))
    ;; err: "procfs loadavg: " ++ the host's message, built at 512.
    (local.set $n (i32.load (i32.const 72)))
    (memory.copy (i32.const 512) (i32.const 256) (i32.const 16))
    (memory.copy (i32.const 528) (i32.load (i32.const 68)) (local.get $n))
    (i32.store8 (i32.const 1024) (i32.const 1))
    (i32.store (i32.const 1028) (i32.const 512))
    (i32.store (i32.const 1032) (i32.add (i32.const 16) (local.get $n)))
    (i32.const 1024))
  (func (export "strut:widget/widget@0.2.0#poll-interval-ms") (result i32)
    (i32.const 5000))
  ;; handle(ev): a tick (disc 0) re-reads; a failed re-read keeps the last text.
  (func (export "strut:widget/widget@0.2.0#handle") (param $d i32) (param i64 i32 i32 i32) (result i32)
    (if (result i32) (i32.eqz (local.get $d))
      (then (drop (call $refresh)) (i32.const 1))
      (else (i32.const 0))))
  ;; render() -> frame at 1536, one text draw at 1600.
  (func (export "strut:widget/widget@0.2.0#render") (result i32)
    (local $w i32)
    (local.set $w (i32.mul (i32.const 16) (i32.add (global.get $len) (i32.const 1))))
    (if (i32.gt_u (local.get $w) (global.get $maxw)) (then (local.set $w (global.get $maxw))))
    (i32.store (i32.const 1536) (local.get $w))
    (i32.store (i32.const 1540) (global.get $maxh))
    (i32.store (i32.const 1544) (i32.const 1600))
    (i32.store (i32.const 1548) (i32.const 1))
    (i32.store8 (i32.const 1600) (i32.const 1))
    (i32.store (i32.const 1604) (i32.const 8))
    (i32.store (i32.const 1608) (i32.const 0))
    (i32.store (i32.const 1612) (i32.const 128))
    (i32.store (i32.const 1616) (global.get $len))
    (i32.store8 (i32.const 1620) (i32.const 0))
    (i32.const 1536)))
