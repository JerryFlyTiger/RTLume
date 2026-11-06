module comb(input logic s, input logic [7:0] a, input logic [7:0] b, input logic [3:0] n,
            output logic [7:0] sum, output logic [7:0] pick, output logic lt, output logic [3:0] pass, output logic [3:0] k);
  assign sum = a + b;
  assign pick = s ? a : b;
  assign lt = a < b;
  assign pass = n;
  assign k = 4'b10x0;
endmodule
