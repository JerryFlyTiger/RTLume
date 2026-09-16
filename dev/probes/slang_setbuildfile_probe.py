#!/usr/bin/env python3
"""Raw-stdio probe for slang-server: slang.setBuildFile with a path vs a URI.

Usage: python3 dev/probes/slang_setbuildfile_probe.py <empty-work-dir> path|uri
Writes design.sv and design.f into <work-dir>, then prints setBuildFile,
slang.getScopes and window/showMessage results. Needs slang-server on PATH.
"""
import json, subprocess, sys, time, threading, os, queue

ws = sys.argv[1]
mode = sys.argv[2]  # "path" or "uri"
p = subprocess.Popen(["slang-server"], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, cwd=ws)
q = queue.Queue()
show_messages = []

def reader():
    while True:
        hdr = b""
        while not hdr.endswith(b"\r\n\r\n"):
            c = p.stdout.read(1)
            if not c:
                return
            hdr += c
        n = int([l for l in hdr.decode().split("\r\n") if l.lower().startswith("content-length")][0].split(":")[1])
        q.put(json.loads(p.stdout.read(n)))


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
        if m.get("method") == "window/logMessage":
            continue
        if m.get("method") == "window/showMessage":
            show_messages.append(m["params"])
            continue
        if m.get("id") is not None and "method" in m:  # server->client request
            send({"jsonrpc": "2.0", "id": m["id"], "result": None})
        if pred(m):
            return m
    return None


design = os.path.join(ws, "design.sv")
buildf = os.path.join(ws, "design.f")
with open(design, "w") as fh:
    fh.write("module top(input logic a, output logic y);\n  assign y = a & undeclared_sig;\nendmodule\n")
with open(buildf, "w") as fh:
    fh.write("design.sv\n")

send({
    "jsonrpc": "2.0", "id": 1, "method": "initialize",
    "params": {
        "processId": os.getpid(), "rootUri": "file://" + ws,
        "workspaceFolders": [{"uri": "file://" + ws, "name": "ws"}],
        "capabilities": {"textDocument": {"publishDiagnostics": {}}, "workspace": {"workspaceFolders": True}},
    },
})
init = wait(lambda m: m.get("id") == 1)
print("initialized:", init is not None)
send({"jsonrpc": "2.0", "method": "initialized", "params": {}})
time.sleep(0.3)

arg = buildf if mode == "path" else "file://" + buildf
print("mode:", mode, "arg:", arg)
send({
    "jsonrpc": "2.0", "id": 2, "method": "workspace/executeCommand",
    "params": {"command": "slang.setBuildFile", "arguments": [arg]},
})
r = wait(lambda m: m.get("id") == 2, t=8)
print("setBuildFile result:", r)
time.sleep(0.5)
print("showMessages so far:", show_messages)

send({
    "jsonrpc": "2.0", "id": 3, "method": "workspace/executeCommand",
    "params": {"command": "slang.getScopes", "arguments": [""]},
})
r = wait(lambda m: m.get("id") == 3, t=8)
print("getScopes result:", r)

send({
    "jsonrpc": "2.0", "id": 4, "method": "workspace/executeCommand",
    "params": {"command": "slang.getScope", "arguments": [""]},
})
r = wait(lambda m: m.get("id") == 4, t=8)
print("getScope('') result:", r)

send({"jsonrpc": "2.0", "id": 5, "method": "shutdown"})
wait(lambda m: m.get("id") == 5, 5)
send({"jsonrpc": "2.0", "method": "exit"})
p.wait(timeout=5)
print("exit code", p.returncode)
print("all showMessages:", show_messages)
