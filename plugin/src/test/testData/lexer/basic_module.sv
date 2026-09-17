// basic module, exercises keywords/identifiers/numbers/strings/comments
module top #(parameter int W = 8) (
    input logic clk,
    input logic [W-1:0] data,
    output logic [W-1:0] q
);
    /* block
       comment */
    logic [W-1:0] \escaped+name ;
    int unsized = 'x;
    logic [7:0] sized = 8'hFF;
    logic [7:0] neg = -8'sd1;
    real r = 1.5e2;
    time t = 10ns;
    string s = "hello\nworld";

    always_ff @(posedge clk) begin
        if (data == q)
            q <= data + 1'b1;
        else
            q <= data;
    end

    initial begin
        $display("top");
    end
endmodule
