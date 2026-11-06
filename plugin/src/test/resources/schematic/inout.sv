module pad(inout io, input oe, input d);
  assign io = oe ? d : 1'bz;
endmodule
module t4(inout b, input oe, input d, output y);
  wire bus;
  pad p0(.io(bus), .oe(oe), .d(d));
  assign y = ~bus;
endmodule
