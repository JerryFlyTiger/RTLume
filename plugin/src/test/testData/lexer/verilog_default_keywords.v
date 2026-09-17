// logic is NOT a keyword under the Verilog default (1364-2005): identifier
module top(input wire clk, output reg logic_reg);
    reg logic;
    always @(posedge clk)
        logic_reg <= logic;
endmodule
