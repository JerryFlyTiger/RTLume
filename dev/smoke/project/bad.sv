// Deliberately broken module (dev/smoke-ide.sh): the missing closing paren on
// the always_ff sensitivity list is a parser-level syntax error, so opening
// this file in the IDE must make slang-server publish a non-empty
// textDocument/publishDiagnostics for it -- that is the signal this fixture
// exists to produce. Do not "fix" this file; a clean parse here is a smoke
// test regression, not an improvement.
module bad_counter (
    input  logic       clk,
    input  logic       rst_n,
    output logic [3:0] count
);

  always_ff @(posedge clk or negedge rst_n begin
    if (!rst_n) count <= 4'd0;
    else count <= count + 4'd1;
  end

endmodule
