module lp(input s, input a, output y);
  wire w;
  assign w = s ? a : w;
  assign y = w;
endmodule
