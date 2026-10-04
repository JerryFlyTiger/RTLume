#!/usr/bin/env python3
"""Minimal stdio LSP fake server for RtlumeStdioFakeServerDarkfieldTest.

Scripted by scenario.json next to this file (keys: capabilities, diagnostics, completion).
Every received message is appended to received.jsonl next to this file.
stdout carries LSP messages only. Exits on `exit` or stdin EOF.
"""
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
with open(os.path.join(HERE, "scenario.json"), encoding="utf-8") as f:
    SCENARIO = json.load(f)
LOG = open(os.path.join(HERE, "received.jsonl"), "a", encoding="utf-8")

stdin = sys.stdin.buffer
stdout = sys.stdout.buffer


def read_message():
    length = None
    while True:
        line = stdin.readline()
        if not line:
            return None
        line = line.strip()
        if not line:
            break
        name, _, value = line.decode("ascii", "replace").partition(":")
        if name.lower() == "content-length":
            length = int(value.strip())
    if length is None:
        return None
    body = stdin.read(length)
    if len(body) < length:
        return None
    return json.loads(body.decode("utf-8"))


def send(msg):
    body = json.dumps(msg, ensure_ascii=False).encode("utf-8")
    stdout.write(b"Content-Length: " + str(len(body)).encode("ascii") + b"\r\n\r\n" + body)
    stdout.flush()


def main():
    while True:
        msg = read_message()
        if msg is None:
            return
        LOG.write(json.dumps(msg, ensure_ascii=False) + "\n")
        LOG.flush()
        method = msg.get("method")
        has_id = "id" in msg
        if method == "exit":
            return
        if method == "textDocument/didOpen":
            uri = msg["params"]["textDocument"]["uri"]
            send({"jsonrpc": "2.0", "method": "textDocument/publishDiagnostics",
                  "params": {"uri": uri, "diagnostics": SCENARIO.get("diagnostics", [])}})
        if not has_id or method is None:
            continue
        if method == "initialize":
            result = {"capabilities": SCENARIO.get("capabilities", {})}
        elif method == "textDocument/completion":
            result = SCENARIO.get("completion")
        else:
            result = None  # shutdown and unknown requests
        send({"jsonrpc": "2.0", "id": msg["id"], "result": result})


main()
