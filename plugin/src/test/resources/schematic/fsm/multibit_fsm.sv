module mb_fsm(input logic clk, input logic rst, input logic [2:0] cmd, input logic ack, output logic [1:0] mode);
  typedef enum logic [2:0] {IDLE, LOAD, EXEC, WAIT, FIN} st_t;
  st_t st;
  always_ff @(posedge clk) begin
    if (rst) st <= IDLE;
    else case (st)
      IDLE: if (cmd[2]) st <= LOAD;
      LOAD: if (cmd == 3'd5) st <= EXEC; else st <= IDLE;
      EXEC: st <= WAIT;
      WAIT: if (ack) st <= FIN;
      FIN:  st <= IDLE;
      default: st <= IDLE;
    endcase
  end
  assign mode = (st == EXEC) ? 2'd1 : (st == WAIT) ? 2'd2 : (st == FIN) ? 2'd3 : 2'd0;
endmodule
