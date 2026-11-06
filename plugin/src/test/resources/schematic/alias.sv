module al(input [7:0] a, input [7:4] hi, input [0:3] up, output [2:0] o, output [3:0] oh, output [3:0] ou);
  wire [2:0] sl = a[2:0];
  assign o = ~sl;
  assign oh = ~hi;
  assign ou = ~up;
endmodule
