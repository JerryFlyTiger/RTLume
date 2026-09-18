#!/usr/bin/env python3
"""Raw-stdio probe for slang-server: which conditions produce inlay hints.

Usage: python3 dev/probes/slang_inlay_hint_probe.py <empty-scratch-root> [scenario ...]
Scenarios (default: all): trivial ordered badrange porttypes crossfile param oldrepro.
Each scenario writes its own fresh files under <scratch-root>/ws_<name> and runs its
own slang-server process (killed again at the end of that scenario). Needs
slang-server on PATH.

Confirms (PLAN.md §4 M2 未解決事項 2, inlay hints):
- "badrange" reproduces the root cause: a range whose end is past EOF (what
  IntelliJ's own inlay hints cache always sends - see LspInlayHintsCache.kt)
  makes slang-server log "Invalid range for inlay hints" and return [], even
  though the exact same document with a well-formed range returns hints.
- "ordered"/"trivial" show default config already yields ordered
  instance-port/param-name hints and 2+-arg function-call-argument-name
  hints with no config file at all.
- "porttypes" shows `portTypes` is off by default (must be turned on via
  .slang/server.json) and, per slang-server source
  (InlayHintCollector.cpp:204-207), aborts the WHOLE instance's hints when
  two named ports share one line - an upstream bug, not a plugin one.
- "param"/"oldrepro" show `activeParameterValues` needs a build file
  (`slang.setBuildFile`), and that `slang.setTopLevel` takes a file path,
  not a module name (src/SlangServer.cpp:346-375) - passing a bare module
  name there does not change the inlay hint result.
"""
import json, subprocess, sys, time, threading, os, queue, shutil

ROOT = os.path.realpath(sys.argv[1])

ORDERED = """module adder(
    input logic clk,
    input logic [7:0] a,
    output logic [8:0] sum
);
endmodule

module top;
    logic clk;
    logic [7:0] a;
    logic [8:0] sum;
    adder u_adder(clk, a, sum);
    adder u_named(
        .clk(clk),
        .a(a),
        .sum(sum)
    );
    function int add(int x, int y);
        return x + y;
    endfunction
    initial begin
        int r = add(5, 10);
    end
endmodule
"""

TRIVIAL = "module top(input logic a, output logic y);\n  assign y = a & undeclared_sig;\nendmodule\n"

PARAM = """module top;
    parameter int WIDTH = 8;
    localparam int DEPTH = WIDTH * 2;
    logic [WIDTH-1:0] d;
endmodule
"""

CHILD = "module child(\n    input logic i,\n    output logic o\n);\nendmodule\n"
PARENT = "module parent;\n    logic i, o;\n    child u_child(i, o);\nendmodule\n"


class Server:
    def __init__(self, ws):
        self.ws = ws
        self.p = subprocess.Popen(["slang-server"], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                  stderr=subprocess.PIPE, cwd=ws)
        self.q = queue.Queue()
        self.logs = []
        self.server_requests = []
        self.next_id = 100
        threading.Thread(target=self._reader, daemon=True).start()
        threading.Thread(target=self._err, daemon=True).start()

    def _err(self):
        for line in self.p.stderr:
            self.logs.append("STDERR " + line.decode(errors="replace").rstrip())

    def _reader(self):
        while True:
            hdr = b""
            while not hdr.endswith(b"\r\n\r\n"):
                c = self.p.stdout.read(1)
                if not c:
                    return
                hdr += c
            n = int([l for l in hdr.decode().split("\r\n") if l.lower().startswith("content-length")][0].split(":")[1])
            self.q.put(json.loads(self.p.stdout.read(n)))

    def send(self, m):
        b = json.dumps(m).encode()
        self.p.stdin.write(b"Content-Length: %d\r\n\r\n" % len(b) + b)
        self.p.stdin.flush()

    def pump(self, pred=lambda m: False, t=10):
        end = time.time() + t
        while time.time() < end:
            try:
                m = self.q.get(timeout=0.2)
            except queue.Empty:
                continue
            meth = m.get("method")
            if meth in ("window/logMessage", "window/showMessage"):
                self.logs.append("%s %s" % (meth, m["params"].get("message")))
                continue
            if m.get("id") is not None and meth:
                self.server_requests.append(meth)
                self.send({"jsonrpc": "2.0", "id": m["id"], "result": None})
                continue
            if pred(m):
                return m
        return None

    def request(self, method, params, t=15):
        self.next_id += 1
        i = self.next_id
        self.send({"jsonrpc": "2.0", "id": i, "method": method, "params": params})
        return self.pump(lambda m: m.get("id") == i, t)

    def notify(self, method, params):
        self.send({"jsonrpc": "2.0", "method": method, "params": params})

    def init(self):
        uri = "file://" + self.ws
        r = self.request("initialize", {
            "processId": os.getpid(), "rootUri": uri,
            "workspaceFolders": [{"uri": uri, "name": "ws"}],
            "capabilities": {"textDocument": {"publishDiagnostics": {}, "inlayHint": {}},
                             "workspace": {"workspaceFolders": True, "inlayHint": {"refreshSupport": True}}},
        })
        self.notify("initialized", {})
        return r

    def open(self, name, text):
        self.notify("textDocument/didOpen", {"textDocument": {
            "uri": "file://" + os.path.join(self.ws, name), "languageId": "systemverilog",
            "version": 1, "text": text}})

    def inlay(self, name, rng):
        return self.request("textDocument/inlayHint", {
            "textDocument": {"uri": "file://" + os.path.join(self.ws, name)}, "range": rng})

    def close(self):
        try:
            self.request("shutdown", None, t=5)
            self.notify("exit", None)
            self.p.wait(timeout=5)
        except Exception:
            pass
        finally:
            if self.p.poll() is None:
                self.p.kill()
                self.p.wait(timeout=5)


def full_range(text):
    # Same as IntelliJ getLsp4jRange(document, 0, textLength)
    lines = text.split("\n")
    return {"start": {"line": 0, "character": 0},
            "end": {"line": len(lines) - 1, "character": len(lines[-1])}}


def fresh(name, files, config=None):
    ws = os.path.join(ROOT, "ws_" + name)
    shutil.rmtree(ws, ignore_errors=True)
    os.makedirs(ws)
    for fn, txt in files.items():
        with open(os.path.join(ws, fn), "w") as fh:
            fh.write(txt)
    if config is not None:
        os.makedirs(os.path.join(ws, ".slang"))
        with open(os.path.join(ws, ".slang", "server.json"), "w") as fh:
            json.dump(config, fh)
    return ws


def labels(resp):
    if resp is None:
        return "NO RESPONSE"
    if "error" in resp:
        return "ERROR %s" % resp["error"]
    res = resp.get("result")
    if res is None:
        return "null"
    out = []
    for h in res:
        lab = h["label"] if isinstance(h["label"], str) else "".join(p["value"] for p in h["label"])
        out.append("%d:%d %r kind=%s" % (h["position"]["line"], h["position"]["character"], lab, h.get("kind")))
    return "%d hints %s" % (len(res), out)


def show(title, s, resp):
    print("=== %s: %s" % (title, labels(resp)))
    rel = [l for l in s.logs if "inlay" in l.lower() or "range" in l.lower() or "build file" in l.lower()]
    for l in rel:
        print("    log:", l[:200])
    s.logs.clear()


def scenario(name, fn):
    print("\n##### scenario", name)
    s = None
    try:
        s = fn()
    finally:
        pass


def run(name, files, config, body):
    ws = fresh(name, files, config)
    s = Server(ws)
    try:
        s.init()
        body(s, ws)
        print("    server->client requests:", s.server_requests)
    finally:
        s.close()


which = sys.argv[2:] or ["trivial", "ordered", "badrange", "porttypes", "crossfile", "param"]

if "trivial" in which:
    def b(s, ws):
        s.open("design.sv", TRIVIAL); s.pump(t=1.5)
        show("trivial design, default config", s, s.inlay("design.sv", full_range(TRIVIAL)))
    run("trivial", {"design.sv": TRIVIAL}, {"inlayHints": {"portTypes": True, "activeParameterValues": True}}, b)

if "ordered" in which:
    def b(s, ws):
        s.open("design.sv", ORDERED)
        show("ordered ports + func args, default config, immediately after didOpen", s, s.inlay("design.sv", full_range(ORDERED)))
    run("ordered", {"design.sv": ORDERED}, None, b)

if "badrange" in which:
    def b(s, ws):
        s.open("design.sv", ORDERED); s.pump(t=1)
        n = ORDERED.count("\n")
        show("range end one line past EOF", s, s.inlay("design.sv", {"start": {"line": 0, "character": 0}, "end": {"line": n + 1, "character": 0}}))
        show("range end character past end of line 0", s, s.inlay("design.sv", {"start": {"line": 0, "character": 0}, "end": {"line": 0, "character": 999}}))
        show("range = only line 11 (u_adder line)", s, s.inlay("design.sv", {"start": {"line": 11, "character": 0}, "end": {"line": 11, "character": 30}}))
    run("badrange", {"design.sv": ORDERED}, None, b)

if "porttypes" in which:
    def b(s, ws):
        s.open("design.sv", ORDERED); s.pump(t=1)
        show("portTypes=true via .slang/server.json", s, s.inlay("design.sv", full_range(ORDERED)))
    run("porttypes", {"design.sv": ORDERED}, {"inlayHints": {"portTypes": True}}, b)

if "crossfile" in which:
    def b(s, ws):
        s.open("parent.sv", PARENT)
        show("cross-file child, immediately after didOpen", s, s.inlay("parent.sv", full_range(PARENT)))
        s.pump(t=3)
        show("cross-file child, same analysis 3s later", s, s.inlay("parent.sv", full_range(PARENT)))
        s.notify("textDocument/didChange", {"textDocument": {"uri": "file://" + os.path.join(ws, "parent.sv"), "version": 2},
                                            "contentChanges": [{"text": PARENT}]})
        s.pump(t=1.5)
        show("cross-file child, after didChange (reanalysis)", s, s.inlay("parent.sv", full_range(PARENT)))
    run("crossfile", {"parent.sv": PARENT, "child.sv": CHILD}, None, b)

if "param" in which:
    def b(s, ws):
        s.open("design.sv", PARAM); s.pump(t=1)
        show("parameter, no build file", s, s.inlay("design.sv", full_range(PARAM)))
        with open(os.path.join(ws, "design.f"), "w") as fh:
            fh.write("design.sv\n")
        r = s.request("workspace/executeCommand", {"command": "slang.setBuildFile", "arguments": [os.path.join(ws, "design.f")]})
        print("    setBuildFile ->", r and r.get("result", r.get("error")))
        s.pump(t=3)
        show("parameter, after setBuildFile (path)", s, s.inlay("design.sv", full_range(PARAM)))
    run("param", {"design.sv": PARAM}, None, b)

OLD = "module sub(input logic a, output logic y);\nendmodule\nmodule top;\n  logic a, y;\n  sub inst(a, y);\nendmodule\n"
if "oldrepro" in which:
    def b(s, ws):
        s.open("design.sv", OLD); s.pump(t=1)
        show("previous session's design + its range end line 10 (file has 7 lines incl. empty last)", s,
             s.inlay("design.sv", {"start": {"line": 0, "character": 0}, "end": {"line": 10, "character": 0}}))
        show("same design, IntelliJ-style full range", s, s.inlay("design.sv", full_range(OLD)))
        with open(os.path.join(ws, "design.f"), "w") as fh:
            fh.write("design.sv\n")
        s.request("workspace/executeCommand", {"command": "slang.setBuildFile", "arguments": [os.path.join(ws, "design.f")]})
        s.request("workspace/executeCommand", {"command": "slang.setTopLevel", "arguments": ["top"]})
        s.pump(t=2)
        show("after setBuildFile + setTopLevel('top'), full range", s, s.inlay("design.sv", full_range(OLD)))
        show("after setBuildFile + setTopLevel('top'), end line 10", s,
             s.inlay("design.sv", {"start": {"line": 0, "character": 0}, "end": {"line": 10, "character": 0}}))
    run("oldrepro", {"design.sv": OLD}, {"inlayHints": {"portTypes": True, "activeParameterValues": True}}, b)
