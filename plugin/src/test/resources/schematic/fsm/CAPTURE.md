# FSM fixtures (M23-A2)

Generated 2026-11-05 with `Yosys 0.70+post (git sha1 0c11ea098be065e585a90a06e7b7da49936cf231)`.
CI runs yosys 0.33; these files were not re-captured with it.

For each `<name>.sv` (top module `<top>`):

    yosys -q -p "read_verilog -sv <name>.sv; hierarchy -top <top>; proc; opt -nosdff -nodffe; fsm_detect; fsm_extract; write_json <name>.json; tee -o <name>.info.txt fsm_info"

`<name>.info.txt` is the `fsm_info` output of the same run. It is the reference the decoder test compares against.
Without `opt -nosdff -nodffe` the synchronous-reset FSMs are not detected.

| fixture | top | what it covers |
|---|---|---|
| enum_fsm | fsm | copy of logs/m23/smoke/top.sv (3 enum states, sync reset, don't-care rows) |
| localparam_fsm | lp_fsm | `localparam` states, no enum names (decoder falls back to the Verilog constant `<STATE_BITS>'b<code>`, e.g. `2'b10`), 3 inputs |
| arst_fsm | arst_fsm | `always_ff @(posedge clk or posedge rst)`: `ARST` wired to net `rst` |
| two_fsm | two_fsm | two FSMs (`sa`, `sb`) in one module, different row counts |
| multibit_fsm | mb_fsm | 5 states, 3-bit input `cmd` (only `cmd[2]` used) and a compare result as ctrl_in |
| wide_fsm | wide | `logic [7:0] st`, 3 states: STATE_BITS=8 differs from STATE_NUM_LOG2=2 |
| syncdone_fsm | syncdone | sync reset to `DONE` (state index 1, not 0) |
| alias_fsm | alias | `wire go = cmd[3]`; `cmd` is a port, so the input is named `cmd[3]` |

The first five were detected, and so were the last three (sources copied from logs/m23/review-files/A2/). No fixture needed a rewrite.
