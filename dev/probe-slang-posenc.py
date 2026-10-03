#!/usr/bin/env python3
"""Probe which column unit slang-server uses for LSP Position.character.

Usage: timeout 60 python3 probe-slang-posenc.py [path-to-slang-server] [client-encodings]
  client-encodings: comma list for general.positionEncodings, or "none" (default)
Speaks LSP over stdio to one slang-server child it starts itself, and kills
only that child (never by name) before exiting.
"""
import json, os, queue, subprocess, sys, tempfile, threading, time

SERVER = sys.argv[1] if len(sys.argv) > 1 else os.path.expanduser("~/.local/bin/slang-server")
ENCS = sys.argv[2] if len(sys.argv) > 2 else "none"

# Each case line: a prefix with non-ASCII, then an undeclared identifier.
CASES = [
    ("ascii-baseline", '  initial $display("temp %d", undef_ascii);', "undef_ascii"),
    ("cjk-in-string", '  initial $display("溫度 %d", undef_cjk_str);', "undef_cjk_str"),
    ("cjk-in-block-comment", '  /* 註解 */ wire w_cjk = undef_cjk_cmt;', "undef_cjk_cmt"),
    ("emoji-in-string", '  initial $display("😀 %d", undef_emoji_str);', "undef_emoji_str"),
    ("emoji-in-block-comment", '  /* 😀😀 */ wire w_emo = undef_emoji_cmt;', "undef_emoji_cmt"),
    ("mixed", '  /* 溫😀度 */ initial $display("é%d", undef_mixed);', "undef_mixed"),
]
DECL_LINE = '  /* 溫度😀 */ logic target_sig;'   # declaration after non-ASCII
USE_LINE = '  /* 溫度溫度溫度 */ assign w_use = aaaaaaaaaaaaaaaaaaaa + target_sig;'


class Lsp:
    def __init__(self, cmd, log):
        self.p = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                  stderr=open(log + ".stderr", "wb"))
        self.q = queue.Queue()
        self.log = open(log, "w")
        self.nid = 0
        threading.Thread(target=self._reader, daemon=True).start()

    def _reader(self):
        f = self.p.stdout
        while True:
            hdr = {}
            while True:
                line = f.readline()
                if not line:
                    return
                line = line.decode("ascii").strip()
                if not line:
                    break
                k, v = line.split(":", 1)
                hdr[k.lower()] = v.strip()

            body = f.read(int(hdr["content-length"]))
            msg = json.loads(body.decode("utf-8"))
            self.log.write("S2C " + json.dumps(msg, ensure_ascii=False) + "\n")
            self.log.flush()
            if "method" in msg and "id" in msg:   # server-to-client request: answer null
                self.send(dict(jsonrpc="2.0", id=msg["id"], result=None))
            self.q.put(msg)

    def send(self, msg):
        data = json.dumps(msg, ensure_ascii=False).encode("utf-8")
        self.log.write("C2S " + json.dumps(msg, ensure_ascii=False) + "\n")
        self.log.flush()
        self.p.stdin.write(b"Content-Length: %d\r\n\r\n" % len(data) + data)
        self.p.stdin.flush()

    def request(self, method, params, wait=15):
        self.nid += 1
        rid = self.nid
        self.send(dict(jsonrpc="2.0", id=rid, method=method, params=params))
        return self.wait(lambda m: m.get("id") == rid and "method" not in m, wait)

    def notify(self, method, params):
        self.send(dict(jsonrpc="2.0", method=method, params=params))

    def wait(self, pred, timeout):
        """Return the first queued message matching pred; drop non-matching ones."""
        end = time.time() + timeout
        while time.time() < end:
            try:
                m = self.q.get(timeout=max(0.05, end - time.time()))
            except queue.Empty:
                break
            if pred(m):
                return m
        return None

    def close(self):
        try:
            self.request("shutdown", None, wait=5)
            self.notify("exit", None)
            self.p.wait(timeout=5)
        except Exception:
            pass
        if self.p.poll() is None:
            self.p.kill()          # only our own child, by PID
            self.p.wait(timeout=5)


def build_text():
    lines = ["module probe_top;", "  wire w_use;", DECL_LINE]
    lines += [text for _, text, _ in CASES]
    lines += [USE_LINE, "  logic aaaaaaaaaaaaaaaaaaaa;", "endmodule"]
    return "\n".join(lines) + "\n"


def cols(line, substr):
    """Column of substr in the three candidate units."""
    i = line.index(substr)
    prefix = line[:i]
    return dict(codepoint=i,
                utf16=int(len(prefix.encode("utf-16-le")) / 2),
                utf8=len(prefix.encode("utf-8")))


def classify(got, c):
    hits = [k for k in ("utf8", "utf16", "codepoint") if c[k] == got]
    return "/".join(hits) if hits else "none"


def pos(line, character):
    return dict(line=line, character=character)


def is_diag(uri):
    return lambda m: (m.get("method") == "textDocument/publishDiagnostics"
                      and m["params"]["uri"] == uri and m["params"]["diagnostics"])


def run_diagnostics(lsp, uri, lines):
    diag = lsp.wait(is_diag(uri), 30)
    diags = diag["params"]["diagnostics"] if diag else []
    print("\n== server-to-client: publishDiagnostics ==")
    print("case, utf8, utf16, cp, server start.char, end.char, verdict")
    for label, line_text, ident in CASES:
        ln = lines.index(line_text)
        c = cols(line_text, ident)
        d = [x for x in diags if x["range"]["start"]["line"] == ln]
        if not d:
            print(label, c["utf8"], c["utf16"], c["codepoint"], "NO DIAG", sep=", ")
            continue
        s = d[0]["range"]["start"]["character"]
        e = d[0]["range"]["end"]["character"]
        print(label, c["utf8"], c["utf16"], c["codepoint"], s, e, classify(s, c), sep=", ")


def run_navigation(lsp, uri, lines):
    print("\n== client-to-server: definition / hover on target_sig in USE_LINE ==")
    ln = lines.index(USE_LINE)
    c = cols(USE_LINE, "target_sig")
    decl_ln = lines.index(DECL_LINE)
    dc = cols(DECL_LINE, "target_sig")
    print("use line", ln, "cols", c, "decl line", decl_ln, "cols", dc)
    doc = dict(uri=uri)
    for unit in ("utf16", "utf8"):
        p = pos(ln, c[unit] + 1)
        r = lsp.request("textDocument/definition", dict(textDocument=doc, position=p))
        res = r.get("result") if r else "TIMEOUT"
        summary = []
        for loc in (res if isinstance(res, list) else ([res] if res else [])):
            rng = loc.get("targetSelectionRange") or loc.get("range")
            summary.append((rng["start"]["line"], rng["start"]["character"], rng["end"]["character"]))
        h = lsp.request("textDocument/hover", dict(textDocument=doc, position=p))
        hres = h.get("result") if h else "TIMEOUT"
        verdict = [classify(s, dc) if l == decl_ln else "other-line" for (l, s, e) in summary]
        print("request char", p["character"], "(" + unit + "+1) definition", summary, "decl-verdict", verdict)
        print("    hover:", json.dumps(hres, ensure_ascii=False)[:160])


def run_did_change(lsp, uri, lines):
    print("\n== client-to-server: incremental didChange, UTF-16 range, cjk-in-block-comment line ==")
    line_text = CASES[2][1]
    ln = lines.index(line_text)
    c = cols(line_text, "undef_cjk_cmt")
    rng = dict(start=pos(ln, c["utf16"]), end=pos(ln, c["utf16"] + len("undef_cjk_cmt")))
    print("  replace", rng, "(utf8 col would be", c["utf8"], ") with target_sig")
    change = dict(range=rng, text="target_sig")
    lsp.notify("textDocument/didChange", dict(textDocument=dict(uri=uri, version=2),
                                              contentChanges=[change]))
    d = lsp.wait(lambda m: m.get("method") == "textDocument/publishDiagnostics"
                 and m["params"]["uri"] == uri, 20)
    d2 = d["params"]["diagnostics"] if d else []
    print("  diags after change:")
    for x in d2:
        print("    line", x["range"]["start"]["line"], "char", x["range"]["start"]["character"],
              "-", x["range"]["end"]["character"], repr(x["message"][:70]))
    doc = dict(uri=uri)
    for k in ("utf8", "utf16"):
        h = lsp.request("textDocument/hover", dict(textDocument=doc, position=pos(ln, c[k] + 1)))
        print("  hover at", k, "col of intended edit site:",
              json.dumps(h.get("result") if h else None, ensure_ascii=False)[:160])


def main():
    with tempfile.TemporaryDirectory(prefix="posenc-") as work:
        run(work)


def run(work):
    path = os.path.join(work, "probe_top.sv")
    text = build_text()
    with open(path, "w", encoding="utf-8") as f:
        f.write(text)
    uri = "file://" + path
    lines = text.split("\n")
    lsp = Lsp([SERVER], os.path.join(work, "lsp.log"))
    print("workdir", work)
    try:
        td = dict(publishDiagnostics=dict(), hover=dict(contentFormat=["plaintext", "markdown"]))
        caps = dict(textDocument=td)
        if ENCS != "none":
            caps["general"] = dict(positionEncodings=ENCS.split(","))
        folder = dict(uri="file://" + work, name="w")
        init = lsp.request("initialize", dict(processId=os.getpid(), rootUri=folder["uri"],
                                              workspaceFolders=[folder], capabilities=caps), wait=20)
        pe = init["result"]["capabilities"].get("positionEncoding", "ABSENT")
        print("client positionEncodings =", ENCS, "=> server capabilities.positionEncoding =", pe)
        lsp.notify("initialized", dict())
        lsp.notify("textDocument/didOpen", dict(textDocument=dict(
            uri=uri, languageId="systemverilog", version=1, text=text)))
        run_diagnostics(lsp, uri, lines)
        run_navigation(lsp, uri, lines)
        run_did_change(lsp, uri, lines)
    finally:
        lsp.close()
        print("\nserver exit code", lsp.p.returncode)


if __name__ == "__main__":
    main()
