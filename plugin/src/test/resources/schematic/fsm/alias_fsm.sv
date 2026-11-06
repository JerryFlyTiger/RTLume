module alias(input logic clk, input logic rst, input logic [7:0] cmd, output logic busy);
  typedef enum logic [1:0] {IDLE, RUN, DONE} st_t;
  st_t st;
  wire go = cmd[3];
  always_ff @(posedge clk) begin
    if (rst) st <= IDLE;
    else case (st)
      IDLE: if (go) st <= RUN;
      RUN:  st <= DONE;
      DONE: st <= IDLE;
      default: st <= IDLE;
    endcase
  end
  assign busy = (st == RUN);
endmodule
