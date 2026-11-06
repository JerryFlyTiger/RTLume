module pleaf #(parameter W = 1) (input logic [W-1:0] i, output logic [W-1:0] o);
  assign o = ~i;
endmodule
module ptop(input logic [3:0] x, output logic [3:0] y);
  pleaf #(.W(4)) u_p(.i(x), .o(y));
endmodule
