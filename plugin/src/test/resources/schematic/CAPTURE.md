# schematic fixtures

yosys: `yosys -V` -> Yosys 0.70+post (git sha1 0c11ea098be065e585a90a06e7b7da49936cf231)

Per fixture (run in this directory):

    yosys -q -p 'read_verilog -sv X.sv; hierarchy -top T; proc; opt_clean; write_json X.json'

| X     | T     |
|-------|-------|
| top   | top   |
| comb  | comb  |
| seq   | seq   |
| param | ptop  |

Added in M23 fix round 1 (same command; the `mystery` module is deliberately undefined,
so its cells have no `port_directions`):

| X       | T   |
|---------|-----|
| mystery | t2  |
| alias   | al  |

Added in M23 fix round 2 (same command, yosys 0.70+post; `inout` prints a tri-state warning, harmless;
`mystery` is again undefined on purpose; `fb.sv` marks the `mystery` instances `(* keep *)` so `opt_clean` keeps them):

| X     | T   | covers |
|-------|-----|--------|
| inout | t4  | instance `inout` pin as fallback driver |
| chain | t3  | two unknown pins on one net: `dir=none` |
| fb    | fb  | known driver beats unknown pin, unknown pin on a constant, unknown pin tied to itself |
| loop  | lp  | `$mux` Y wired back to its own A (real combinational loop) |
