;; Fixture: `pure.wat` without `render` (and without `host.log`),
;; embedded against `no-render-wit` — a component exporting
;; `strut:widget/widget@0.1.0` with no `render` function.
(module
  (memory (export "memory") 1)
  (func (export "strut:widget/widget@0.1.0#init") (param $w i32) (param $h i32) (result i32)
    (i32.store8 (i32.const 1024) (i32.const 0))
    (i32.const 1024))
  (func (export "strut:widget/widget@0.1.0#poll-interval-ms") (result i32)
    (i32.const 1000))
  (func (export "strut:widget/widget@0.1.0#handle") (param i32 i64 i32 i32 i32) (result i32)
    (i32.const 0)))
