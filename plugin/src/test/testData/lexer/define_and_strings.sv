`define ADD(a, b) \
    ((a) + (b))
`define WIDTH 8

logic [`WIDTH-1:0] \bus+idx ;

string ok = "a\"b\nc";
string triple = """line one
line two""";
string bad = "unterminated
module after_bad; endmodule
/* also unterminated at eof
