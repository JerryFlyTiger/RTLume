# Viewer fixtures (M23 D1)

Captured 2026-11-06 with `dot - graphviz version 16.1.0 (20260904.0139)`.
CI has no graphviz; the tests only read these files.

| name | graph | dot source |
|---|---|---|
| schem | module `seq` of `../seq.json`, `SchematicDot.generate(..., DotPalette.LIGHT)` | `pad=0.2`, svg root `translate(14.4 179.4)` |
| fsm | `$fsm` of module `fsm` in `../fsm/enum_fsm.json`, `FsmDot.generate(..., DotPalette.LIGHT)` | default pad, svg root `translate(4 101.5)` |

The dot text was written out by a throwaway test, then:

    dot -Tsvg <name>.dot -o <name>.svg
    dot -Tjson <name>.dot -o <name>.json

If a generator changes, re-capture; the "every node found at its centre" tests compare against the generated node table.
