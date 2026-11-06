module two_fsm(input logic clk, input logic rst, input logic a, input logic b, output logic ya, output logic yb);
  typedef enum logic [1:0] {A0, A1, A2} sa_t;
  typedef enum logic [1:0] {B0, B1, B2} sb_t;
  sa_t sa;
  sb_t sb;
  always_ff @(posedge clk) begin
    if (rst) sa <= A0;
    else case (sa)
      A0: if (a) sa <= A1;
      A1: sa <= A2;
      A2: sa <= A0;
      default: sa <= A0;
    endcase
  end
  always_ff @(posedge clk) begin
    if (rst) sb <= B0;
    else case (sb)
      B0: if (b) sb <= B1;
      B1: if (!b) sb <= B2;
      B2: sb <= B0;
      default: sb <= B0;
    endcase
  end
  assign ya = (sa == A1);
  assign yb = (sb == B2);
endmodule
