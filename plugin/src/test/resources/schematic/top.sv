module leaf(input logic clk, input logic d, output logic q);
  always_ff @(posedge clk) q <= d;
endmodule
module fsm(input logic clk, input logic rst, input logic go, output logic busy);
  typedef enum logic [1:0] {IDLE, RUN, DONE} st_t;
  st_t st;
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
module top(input logic clk, input logic rst, input logic go, input logic a, input logic b, output logic y, output logic busy);
  logic t;
  assign t = a & b;
  leaf u_leaf(.clk(clk), .d(t), .q(y));
  fsm u_fsm(.clk(clk), .rst(rst), .go(go), .busy(busy));
endmodule
