module wide(input logic clk, input logic rst, input logic go, output logic busy);
  logic [7:0] st;
  always_ff @(posedge clk) begin
    if (rst) st <= 8'd0;
    else case (st)
      8'd0: if (go) st <= 8'd1;
      8'd1: st <= 8'd2;
      8'd2: st <= 8'd0;
      default: st <= 8'd0;
    endcase
  end
  assign busy = (st == 8'd1);
endmodule
