module t3(input a, output y);
  wire w;
  mystery zsrc(.i(a), .o(w));
  mystery alast(.i(w), .o(y));
endmodule
