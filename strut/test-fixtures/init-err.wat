;; Fixture: a `widget-pure` guest whose `init` returns
;; `err("no sensor")` — `strut --plugin-check` exits 4. Same lowering as
;; pure.wat: init's result<_, string> is returned by pointer to
;; { u8 discriminant @0, i32 ptr @4, i32 len @8 }; discriminant 1 = err.
(module
  (memory (export "memory") 1)
  (data (i32.const 16) "no sensor")
  (func (export "strut:widget/widget@0.1.0#init") (param $w i32) (param $h i32) (result i32)
    (i32.store8 (i32.const 1024) (i32.const 1))
    (i32.store (i32.const 1028) (i32.const 16))
    (i32.store (i32.const 1032) (i32.const 9))
    (i32.const 1024))
  (func (export "strut:widget/widget@0.1.0#poll-interval-ms") (result i32)
    (i32.const 1000))
  (func (export "strut:widget/widget@0.1.0#handle") (param i32 i64 i32 i32 i32) (result i32)
    (i32.const 0))
  (func (export "strut:widget/widget@0.1.0#render") (result i32)
    (i32.const 1536)))
