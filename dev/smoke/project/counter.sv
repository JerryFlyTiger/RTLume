// Valid top-level module used as RtlumeProjectSettings.topFile (dev/smoke-ide.sh):
// slang-server elaborates from this file so hierarchy-dependent features
// (workspace symbols, go-to-definition across files) have something to work
// with. Deliberately simple: this smoke test only needs "elaborates cleanly",
// not real design coverage.
module counter (
    input  logic       clk,
    input  logic       rst_n,
    output logic [3:0] count
);

  always_ff @(posedge clk or negedge rst_n) begin
    if (!rst_n) count <= 4'd0;
    else count <= count + 4'd1;
  end

endmodule
