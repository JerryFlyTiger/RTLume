// Deliberately mis-indented / extra-whitespace module (dev/smoke-ide.sh): a
// real verible-verilog-format run must report this file as needing changes.
// The platform's own no-op formatter would leave plain text alone, so a
// "needs formatting" verdict here is only possible if RtlumeFormattingService
// really invoked verible. Do not reformat this file by hand.
module   counter(
input logic clk,
      input logic rst_n,
  output logic [3:0] count
    );
        always_ff @(posedge clk or negedge rst_n) begin
    if (!rst_n) count <= 4'd0;
        else count <= count + 4'd1;
end
endmodule
