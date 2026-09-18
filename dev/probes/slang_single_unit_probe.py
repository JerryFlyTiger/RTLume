#!/usr/bin/env python3
"""Raw-stdio probe for slang-server: does a `--single-unit` build file remove
cross-file `` `define `` false positives, vs a plain build file (PLAN.md §4
M3a spec 6: "--single-unit 定案")?

Usage: python3 dev/probes/slang_single_unit_probe.py <empty-work-dir> single-unit|plain
Two files: macros.svh defines FOO, design.sv uses `ifdef FOO without `include.
design.f lists both files (optionally with --single-unit). Prints
diagnostics received for design.sv after didOpen.
"""
import json, subprocess, sys, time, threading, os, queue

ws = sys.argv[1]
mode = sys.argv[2]  # "single-unit" or "plain"
p = subprocess.Popen(["slang-server"], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, cwd=ws)
q = queue.Queue()
diags_by_uri = {}


def reader():
    while True:
        hdr = b""
        while not hdr.endswith(b"\r\n\r\n"):
            c = p.stdout.read(1)
            if not c:
                return
            hdr += c
        n = int([l for l in hdr.decode().split("\r\n") if l.lower().startswith("content-length")][0].split(":")[1])
        msg = json.loads(p.stdout.read(n))
        if msg.get("method") == "textDocument/publishDiagnostics":
            diags_by_uri[msg["params"]["uri"]] = msg["params"]["diagnostics"]
        q.put(msg)


threading.Thread(target=reader, daemon=True).start()


def send(m):
    b = json.dumps(m).encode()
    p.stdin.write(b"Content-Length: %d\r\n\r\n" % len(b) + b)
    p.stdin.flush()


def wait(pred, t=15):
    end = time.time() + t
    while time.time() < end:
        try:
            m = q.get(timeout=0.5)
        except queue.Empty:
            continue
        if m.get("id") is not None and "method" in m:
            send({"jsonrpc": "2.0", "id": m["id"], "result": None})
        if pred(m):
            return m
    return None


macros = os.path.join(ws, "macros.svh")
design = os.path.join(ws, "design.sv")
buildf = os.path.join(ws, "design.f")
with open(macros, "w") as fh:
    fh.write("`define FOO 1\n")
with open(design, "w") as fh:
    fh.write("module top;\n  localparam int x = `FOO;\nendmodule\n")
with open(buildf, "w") as fh:
    if mode == "single-unit":
        fh.write("--single-unit\n")
    fh.write("macros.svh\ndesign.sv\n")

design_uri = "file://" + design

send({
    "jsonrpc": "2.0", "id": 1, "method": "initialize",
    "params": {
        "processId": os.getpid(), "rootUri": "file://" + ws,
        "workspaceFolders": [{"uri": "file://" + ws, "name": "ws"}],
        "capabilities": {"textDocument": {"publishDiagnostics": {}}, "workspace": {"workspaceFolders": True}},
    },
})
wait(lambda m: m.get("id") == 1)
send({"jsonrpc": "2.0", "method": "initialized", "params": {}})
time.sleep(0.3)

send({
    "jsonrpc": "2.0", "id": 2, "method": "workspace/executeCommand",
    "params": {"command": "slang.setBuildFile", "arguments": [buildf]},
})
r = wait(lambda m: m.get("id") == 2, t=8)
print("mode:", mode, "setBuildFile result:", r)
time.sleep(0.5)

with open(design) as fh:
    text = fh.read()
send({
    "jsonrpc": "2.0", "method": "textDocument/didOpen",
    "params": {"textDocument": {"uri": design_uri, "languageId": "systemverilog", "version": 1, "text": text}},
})

wait(lambda m: design_uri in diags_by_uri, t=8)
time.sleep(0.5)
print("design.sv diagnostics:", diags_by_uri.get(design_uri))

send({"jsonrpc": "2.0", "id": 5, "method": "shutdown"})
wait(lambda m: m.get("id") == 5, 5)
send({"jsonrpc": "2.0", "method": "exit"})
p.wait(timeout=5)
print("exit code", p.returncode)
