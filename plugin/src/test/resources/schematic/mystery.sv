module t2(input a, output y, output z);
  mystery m0(.i(a), .o(y));
  assign z = y;
endmodule
