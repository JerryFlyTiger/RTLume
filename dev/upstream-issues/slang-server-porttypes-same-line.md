<!-- Draft for https://github.com/hudson-trading/slang-server/issues — NOT filed yet.
     Delete this comment before filing. Reproduced 2026-10-01; src/document/InlayHintCollector.cpp
     has the same blob at v0.3.0 and main (a85abe3). Once filed, record the issue URL in PLAN.md
     and delete this file. -->

**Title:** `portTypes` inlay hints: two named ports on one line drop that instance's hints and every later instance's in the same statement

**Version:** slang-server 0.3.0+34c5373 (macOS release binary, run on arm64), reproduced over raw LSP stdio
without any editor client. The relevant code is unchanged on `main`.

**Config** (`.slang/server.json`):

```json
{ "inlayHints": { "portTypes": true } }
```

Skipping the type hints when *all* named ports of an instance are on one line is intentional
(the code comment says so, and upstream tests include such an instance). This report is only
about the mixed case, where some ports share a line and others don't.

**Repro:**

```systemverilog
module child(input logic clk, input logic rst, input logic [7:0] a, output logic [7:0] b);
endmodule
module top;
  logic clk, rst;
  logic [7:0] a, b, c, d;
  child u0 (.clk(clk), .rst(rst),
            .a(a),
            .b(b)),
        u1 (.clk(clk),
            .rst(rst),
            .a(c),
            .b(d));
endmodule
```

**Expected:** 8 type hints: 4 on `u0` (its ports are not all on one line) and 4 on `u1`.

**Actual:** `textDocument/inlayHint` over the whole file returns `[]`.

Variants, same config:

| Shape | Hints returned |
|---|---|
| single instance `u0`, one port per line | 4 |
| single instance `u0`, `.clk` and `.rst` on one line, rest one per line | 0 |
| the repro above (`u0` mixed, `u1` one per line) | 0 |
| `u0` one per line, `u1` mixed | 4 (`u0` only) |
| single instance, all four ports on one line | 0 (intended) |

**Cause:** `InlayHintCollector::handle(const HierarchyInstantiationSyntax&)`:

```cpp
// Don't show ports if types if theyr'e all on the same line
if (pos.line == lastPortLine) {
    return;
}
```

The comment says "all on the same line", but the check fires as soon as *any two consecutive*
named ports share a line. `return` then leaves the whole handler: the current instance's
`namedPortHints` are discarded before the align-and-push block after the connection loop, and
later instances in the same statement are never visited. Earlier instances, and hints already
pushed straight to `result` (ordered, parameter, wildcard), are kept.

A possible fix: instead of returning, record whether the instance has at least two named ports
and all of them sit on one line, and after the connection loop skip only this instance's
align-and-push block when that holds.
