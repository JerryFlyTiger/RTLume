int a = '0;
int b = '1;
int c = 'x;
int d = 'z;
int e = 'X;
int f = 'Z;
logic [7:0] g = 8'hFF;
logic [7:0] h = 'hDEAD_beef;
logic [7:0] i = 8 'h FF;
int j = int'(a);
int k = 8'(a);
int l = a'(b);
int arr[2] = '{0, 1};

(* full_case, parallel_case *)
always_comb begin
    case (a)
        default: b = 0;
    endcase
end

always_ff @(*) begin
    a <= b;
end

always_comb @( * ) begin
    a = b;
end
