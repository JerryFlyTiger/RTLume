module lp_fsm(input logic clk, input logic rst, input logic go, input logic stop, output logic busy);
  localparam [1:0] S_IDLE = 2'd0, S_RUN = 2'd1, S_DONE = 2'd2;
  logic [1:0] st;
  always_ff @(posedge clk) begin
    if (rst) st <= S_IDLE;
    else case (st)
      S_IDLE: if (go) st <= S_RUN;
      S_RUN:  if (stop) st <= S_DONE;
      S_DONE: st <= S_IDLE;
      default: st <= S_IDLE;
    endcase
  end
  assign busy = (st == S_RUN);
endmodule
