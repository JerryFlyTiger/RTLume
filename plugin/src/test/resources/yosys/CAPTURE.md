# yosys fixtures

Captured with yosys 0.70+post (`/opt/homebrew/bin/yosys`), stdout and stderr merged (`> out 2>&1`). The working directory held `src/` and `inc/`, so every path in the output is relative as on the command line. Re-capture with the same layout; the tests create empty files at the paths the output names.

Prefix of every command: `yosys -Q -T`. `-p` is repeated, one per command. The synth chain is `-p 'hierarchy -check -auto-top' -p synth -p stat`.

## syntax-error.txt

Command: `read_verilog -sv "src/syntax.sv"`

`src/syntax.sv`:
```systemverilog
module syn(input logic a, output logic b);
  assign b = a +;
endmodule
```

## include-syntax-error.txt

Command: `read_verilog -sv -Iinc "src/incsyntax.sv"`

Note: the fixture was captured with `-I inc`; the program writes `-Iinc`. Both give the same diagnostics.

`src/incsyntax.sv`:
```systemverilog
module incs;
`include "bad.svh"
endmodule
```
`inc/bad.svh`:
```systemverilog
wire w1 = ;
```

## include-not-found.txt

Command: `read_verilog -sv "src/noinc.sv"`

`src/noinc.sv`:
```systemverilog
module noinc;
`include "defs.svh"
endmodule
```

## implicit-declared.txt

Command: `read_verilog -sv "src/implicit.sv"`

`src/implicit.sv`:
```systemverilog
module impl(input logic a, output logic b);
  assign b = a & undeclared_sig;
endmodule
```

## latch.txt

Command: `read_verilog -sv "src/latch.sv"`, then the synth chain from the prefix above (`hierarchy -check -auto-top`, `synth`, `stat`)

`src/latch.sv`:
```systemverilog
module lat(input logic en, input logic d, output logic q);
  always_comb begin
    if (en) q = d;
  end
endmodule
```

## logic-loop.txt

Command: `read_verilog -sv "src/loop.sv"`, then the synth chain from the prefix above (`hierarchy -check -auto-top`, `synth`, `stat`)

`src/loop.sv`:
```systemverilog
module loopm(input logic a, output logic y);
  logic x;
  assign x = y | a;
  assign y = x & a;
endmodule
```

## interface-port.txt

Command: `read_verilog -sv "src/ifc.sv"`, then the synth chain from the prefix above (`hierarchy -check -auto-top`, `synth`, `stat`)

`src/ifc.sv`:
```systemverilog
interface bus_if;
  logic [7:0] data;
  modport mst(output data);
endinterface
module ifcuser(bus_if.mst b, input logic [7:0] d);
  always_comb b.data = d;
endmodule
```

## top-not-found.txt

Command: `read_verilog -sv "src/top.sv"; then -p 'hierarchy -check -top nope'`

`src/top.sv`:
```systemverilog
module topm(input logic a, output logic b);
  assign b = a;
endmodule
```

## missing-submodule.txt

Command: `read_verilog -sv "src/missingsub.sv"`, then the synth chain from the prefix above (`hierarchy -check -auto-top`, `synth`, `stat`)

`src/missingsub.sv`:
```systemverilog
module parent(input logic a, output logic b);
  child u(.a(a), .b(b));
endmodule
```
