module fb(input a, input b, output y);
  wire w;
  wire u;
  assign w = a & b;
  (* keep *) mystery m1(.i(w));
  (* keep *) mystery m2(.i(1'b1));
  (* keep *) mystery m3(.a(u), .b(u));
  assign y = w;
endmodule
