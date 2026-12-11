# RTLume

Verilog / SystemVerilog support for the IntelliJ Platform, and a standalone
RTLume IDE built from it.

RTLume does not implement its own SystemVerilog front end. Semantic features
come from [slang-server](https://github.com/hudson-trading/slang-server) over
the IntelliJ Platform's built-in LSP client; formatting and lint come from
[Verible](https://github.com/chipsalliance/verible).

> **Status: early preview (0.1.0).** macOS arm64 is the primary platform; the
> plugin gate also runs on Linux CI. Windows is not supported. Only the plugin
> is published; the standalone IDE is not distributed yet (its builds are
> unsigned). Bug reports are welcome in GitHub Issues.

## Install the plugin

1. Use an IntelliJ-based IDE of version 2026.2 (build 262), for
   example IntelliJ IDEA or PyCharm. Newer versions are untested.
2. Download `RTLume-<version>.zip` from the
   [Releases](https://github.com/JerryFlyTiger/RTLume/releases) page. Do not
   unzip it.
3. In the IDE: **Settings → Plugins → ⚙ → Install Plugin from Disk…**, pick the
   zip, and restart the IDE.
4. Install [slang-server](https://github.com/hudson-trading/slang-server/releases)
   (tested with v0.3.0) and [Verible](https://github.com/chipsalliance/verible/releases)
   (tested with v0.0-4126-g2b611e4d). Put them on `PATH`, or set their paths in
   **Settings → Languages & Frameworks → RTLume**. Without slang-server, there are
   no semantic features (slang-server diagnostics, go to definition, hover, completion,
   design hierarchy, and so on). Highlighting, Verible formatting and lint,
   Verilator lint, and run configurations still work.
5. Open a folder with your RTL. A build file (`.f`) or a top file gives
   slang-server the full design; see [Features](#features).

The other tools in [Optional external tools](#optional-external-tools) are
used when they are installed.

## Features

- Syntax highlighting, brace matching, commenting, folding (lexer-based)
- Diagnostics, go to definition, find usages, hover, rename, completion,
  inlay hints, structure view (slang-server)
- Project setup from a build file (`.f`) or a top file
- Formatting (`verible-verilog-format`) and optional lint (`verible-verilog-lint`, off by default)
- Optional Verilator lint over the whole build file (`verilator --lint-only`, off by default; needs a `.f` build file)
- Design hierarchy tool window (slang-server custom commands)
- Icarus Verilog and Verilator run configurations, plus a Yosys synth check
  (`read_verilog -sv`, `synth`, `stat`; yosys reads only a subset of
  SystemVerilog: classes, package imports inside modules and concurrent
  assertions other than a plain `assert property (expr)` are syntax errors,
  and interface/modport ports synthesize wrong with only a warning)
- Show Schematic and Show State Machines: right-click a module instance in the
  design hierarchy panel. Runs yosys `write_json` and Graphviz `dot`, needs a build
  file (`.f`), shows the diagram in an editor tab, and clicking a node jumps
  to its source
- cocotb run configuration: runs `make` in a directory with your own cocotb
  Makefile, streams the console, and shows a test tree (one node per cocotb
  test, one suite per module, failure message and traceback; clicking a node
  jumps to its `def`). cocotb 2.x Makefile flow only, the pytest runner is not
  supported. The `make` and `cocotb-config` paths are settings (empty means
  `PATH`). The Test filter field sets `COCOTB_TEST_FILTER` (a regex), which
  cocotb pastes unquoted into a shell recipe, so it accepts only letters,
  digits and `_ . ^ * + ? [ ] { } , -`, with `$` allowed only at the end.
  Right-clicking a test in the tree offers Run cocotb Test 'module.name', which
  reruns just that test; it is disabled while a cocotb run is active in the
  same directory
- Waveforms: opens Surfer through slang-server (WCP), otherwise an external
  viewer — not yet verified end to end with a real Surfer. The plugin bundles
  the Surfer web build (EUPL-1.2, see `third_party/surfer-web/SOURCE.md`) and
  shows it in an embedded tool window in IDEs with JCEF. The external viewer is
  used instead without JCEF, in external mode (the waveform viewer setting), on
  Windows, with Darkfield, with a custom WCP command, or when the slang-server
  config file cannot be read, when the bundled Surfer files are missing from
  the plugin directory, or when the IDE's embedded browser is not supported on
  this machine

The RTLume IDE bundles slang-server and Verible. The plugin on its own looks
them up in its settings, then on `PATH`.

## Repository layout

| Path | Contents |
|---|---|
| `plugin/` | The RTLume plugin (Gradle, IntelliJ Platform 2026.2 / build 262) |
| `product/` | Standalone IDE product definition, built inside an `intellij-community` clone — see `product/README.md` (Traditional Chinese) |
| `dev/` | Gate, build, fetch, and smoke-test scripts |
| `licenses/` | Third-party license texts bundled into the IDE — see `licenses/README.md` |
| `branding/` | Source artwork for the IDE icons and splash |
| `.github/` | CI: plugin gate on Linux, manually dispatched Linux IDE smoke test |
| `PLAN.md` | Design decisions and milestone log (Traditional Chinese) |

## Building

### Plugin gate

```bash
./dev/gate.sh      # ./gradlew check verifyPlugin buildPlugin
```

Requires JDK 21 and these tools on `PATH`: `slang-server`,
`verible-verilog-format`, `verible-verilog-lint`, `iverilog`, `vvp`, `verilator`, `yosys`, `dot` (Graphviz) and `cocotb-config` (the
real-tool integration tests use them), plus `make` and `c++`
(`verilator --binary` runs them; the cocotb tests also run `make`), `bender` and `fusesoc` (the real
Generate Build File tests run them), and `python3` (the stdio fake server
tests run a Python script). `dev/fetch-slang-server.sh`,
`dev/fetch-verible.sh` and `dev/fetch-bender.sh` download the pinned
slang-server, Verible and Bender releases; FuseSoC is a pip package, pinned by
`dev/fusesoc-constraints.txt` (`pip install -c dev/fusesoc-constraints.txt fusesoc==2.4.7`);
cocotb 2.x likewise (Python 3.10 or newer), `dev/cocotb-constraints.txt`
(`pip install -c dev/cocotb-constraints.txt cocotb==2.1.0`).
The first run also downloads the IDE distributions `verifyPlugin` checks
against.

### Standalone IDE

```bash
bash dev/build-ide.sh
```

- Needs an `intellij-community` clone (default `~/Developer/intellij-community`,
  override with `M7A_IC_ROOT`) at a tag of the 262 line (the repo pins
  `idea/2026.2.3`), plus its `android/` checkout at the same tag. The script
  aborts if the two tags differ or the clone's build number is not 262.
- Build cost was measured on the PyCharm Community reference target, which
  uses the same toolchain, on an Apple Silicon Mac: a near-cold build
  downloaded about 9 GiB (including the `android/` checkout, not the clone
  itself), peaked at about 29 GiB of disk, and took about 49 minutes. A later
  warm RTLume build took about 4 minutes.
- Details (in Traditional Chinese): `product/README.md`.

## Optional external tools

Not bundled. RTLume uses them when they are installed:

- [Icarus Verilog](https://github.com/steveicarus/iverilog) — simulation
- [Surfer](https://surfer-project.org/) — external waveform viewer (launched by slang-server); the plugin already bundles a web build for the embedded viewer
- [Verilator](https://www.veripool.org/verilator/) — lint and simulation
- [Yosys](https://yosyshq.net/yosys/) — synthesis check
- [Graphviz](https://graphviz.org/) — schematic and state machine diagrams (also needs Yosys)
- [cocotb](https://www.cocotb.org/) — Python testbenches (run configuration with a test tree)

## License

RTLume is licensed under the [Apache License 2.0](LICENSE).

The standalone IDE bundles third-party components under their own licenses:
slang-server (MIT), Verible (Apache-2.0, plus BSD-style notices), the One Dark
theme (ISC), the Surfer web build (EUPL-1.2, `third_party/surfer-web/SOURCE.md`),
and their dependencies — see `licenses/`, and inside the IDE
`Contents/license/` (macOS app) or `license/` (Linux tarball). The full
EUPL-1.2 text for Surfer is not in those places: it ships in the plugin
directory as `surfer/LICENSE-EUPL-1.2.txt`. Its third-party notices are in
`surfer/THIRD-PARTY-NOTICES.txt`. RTLume's own `LICENSE` ships at
the root of the plugin zip (`RTLume/LICENSE`) and, inside the IDE, as
`RTLume.app/Contents/third-party-plugins/rtlume/LICENSE` (macOS) or
`third-party-plugins/rtlume/LICENSE` (Linux tarball). The embedded browser is JCEF,
shipped with the IntelliJ Platform's jcef-plugin; its java-cef library (BSD-3-Clause) is listed in the IDE's
`third-party-libraries.json` (seen in `Contents/license/` of the macOS app). That BSD-3-Clause entry covers java-cef only: the licenses of the
CEF / Chromium native packages are still to be confirmed before the IDE is distributed. The IDE is
built on IntelliJ Platform Community Edition (Apache-2.0). RTLume is not affiliated with or endorsed by JetBrains.
