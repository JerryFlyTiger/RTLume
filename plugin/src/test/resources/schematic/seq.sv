module seq(input logic clk, input logic rst_n, input logic [3:0] d, output logic [3:0] q, output logic [3:0] qa);
  always_ff @(posedge clk) q <= d;
  always_ff @(posedge clk or negedge rst_n)
    if (!rst_n) qa <= 4'd0;
    else qa <= d;
endmodule
