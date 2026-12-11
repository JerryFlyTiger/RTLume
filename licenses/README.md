# licenses/

Note: the Surfer web build's EUPL-1.2 text is not here and not in
`Contents/license/`. It ships in the plugin directory as
`surfer/LICENSE-EUPL-1.2.txt` (source: `third_party/surfer-web/`).
Its third-party notices (Rust crates, fonts, icons compiled into the web build)
are in `surfer/THIRD-PARTY-NOTICES.txt`.

Note: RTLume's own Apache-2.0 `LICENSE` is not here and not in
`Contents/license/` either. It ships in the plugin directory as `LICENSE`
(`RTLume.app/Contents/third-party-plugins/rtlume/LICENSE` in the macOS app,
`third-party-plugins/rtlume/LICENSE` in the Linux tarball; source: the repo root
`LICENSE`).

Third-party license texts bundled into the packaged `RTLume.app` at
`Contents/license/` (see `dev/stage-rtlume-bundle.sh` and
`product/build/src/RTLumeProperties.kt`'s `copyAdditionalFiles`). Every file
below is a verbatim upstream license text or a concatenation of verbatim
upstream license texts — nothing has been reworded.

Fetched 2026-09-28.

- `one-dark-theme-LICENSE.txt` — One Dark Theme plugin, ISC. (Pre-existing,
  fetched for M7e; listed here for completeness.)
- `slang-server-LICENSE.txt` — slang-server v0.3.0's own MIT license.
  Source: `https://raw.githubusercontent.com/hudson-trading/slang-server/v0.3.0/LICENSE`
- `slang-server-THIRD-PARTY.txt` — slang-server's statically-linked
  dependencies, per its REUSE.toml and .gitmodules at tag `v0.3.0`:
  - `slang` (AndrewNolte fork), commit `9d75946e066cdf3d9bc109865e81392cf2892b96`
    (the commit `.gitmodules`/git submodule pins at tag `v0.3.0`), MIT.
    Source: `https://raw.githubusercontent.com/AndrewNolte/slang/9d75946e066cdf3d9bc109865e81392cf2892b96/LICENSE`
  - `reflect-cpp`, commit `a26047a4d3bdbd5cf6b65995cbc5e7862e241c57`, MIT.
    Source: `https://raw.githubusercontent.com/getml/reflect-cpp/a26047a4d3bdbd5cf6b65995cbc5e7862e241c57/LICENSE`
  - `ctre` (compile-time-regular-expressions), commit
    `6225211806c48230e5d17a1e555ef69e7325051c`, Apache-2.0.
    Source: `https://raw.githubusercontent.com/hanickadot/compile-time-regular-expressions/6225211806c48230e5d17a1e555ef69e7325051c/LICENSE`
  - `fmt` 12.2.0 (pinned by `external/CMakeLists.txt`'s `FetchContent_Declare`
    in the slang fork commit above), MIT.
    Source: `https://raw.githubusercontent.com/fmtlib/fmt/12.2.0/LICENSE`
  - `external/boost_unordered.hpp` (vendored header, Boost authors), BSL-1.0.
    Source: `https://raw.githubusercontent.com/hudson-trading/slang-server/v0.3.0/LICENSES/BSL-1.0.txt`
  - `external/expected.hpp` (vendored header, Martin Moene), BSL-1.0.
    Source: same BSL-1.0.txt as above.
  - REUSE manifest consulted:
    `https://raw.githubusercontent.com/hudson-trading/slang-server/v0.3.0/REUSE.toml`
  - Submodule commits looked up via the GitHub Contents API against tag
    `v0.3.0`, e.g.
    `https://api.github.com/repos/hudson-trading/slang-server/contents/external/ctre?ref=v0.3.0`.
- `verible-LICENSE.txt` — verible `v0.0-4126-g2b611e4d`'s own Apache-2.0 license.
  Source: `https://raw.githubusercontent.com/chipsalliance/verible/v0.0-4126-g2b611e4d/LICENSE`
  This file's LICENSE also carries a second, separate grant beyond the
  Apache-2.0 text above: a BSD-style block (from the IETF Trust) covering
  `common/util/sha256*`, which verible vendors from an IETF RFC reference
  implementation.
- `verible-THIRD-PARTY.txt` — 5 of verible's statically-linked non-dev
  dependencies (see below for why not all 13), per its `MODULE.bazel` at tag
  `v0.0-4126-g2b611e4d`, plus the flex/bison code-generation entries below:
  - Abseil (abseil-cpp) 20250814.1, Apache-2.0.
    Source: `https://raw.githubusercontent.com/abseil/abseil-cpp/20250814.1/LICENSE`
  - nlohmann/json 3.12.0, MIT.
    Source: `https://raw.githubusercontent.com/nlohmann/json/v3.12.0/LICENSE.MIT`
  - Protocol Buffers (protobuf) 31.0-rc2, BSD-3-Clause.
    Source: `https://raw.githubusercontent.com/protocolbuffers/protobuf/v31.0-rc2/LICENSE`
  - RE2 2024-07-02, BSD-3-Clause.
    Source: `https://raw.githubusercontent.com/google/re2/2024-07-02/LICENSE`
  - zlib 1.3.1, Zlib license.
    Source: `https://raw.githubusercontent.com/madler/zlib/v1.3.1/LICENSE`
  - Flex 2.6.4 (`rules_flex`'s `DEFAULT_VERSION`, not overridden by verible's
    `MODULE.bazel`), BSD-style. `verible/verilog/parser/BUILD`'s `genlex`
    rule runs flex over `verilog.lex` to produce `verilog.yy.cc`, which is
    compiled into `verible-verilog-lexer` (and transitively into both shipped
    binaries) — so flex's own license, not just the tool's use, travels with
    the generated code.
    Source: `https://raw.githubusercontent.com/westes/flex/v2.6.4/COPYING`
  - Bison 3.3.2 (`rules_bison`'s `DEFAULT_VERSION`, not overridden by
    verible's `MODULE.bazel`) parser-skeleton special exception, GPL-3.0 with
    exception. `verible/verilog/parser/BUILD`'s `genyacc` rule runs bison
    over `verilog.y` to produce `verilog.tab.cc`/`verilog.tab.hh`, compiled
    into `verilog-y-cc` (and transitively into both shipped binaries). Bison
    itself is GPL-3.0, but its generated *output* carries a special exception
    (added in Bison 2.2) permitting the output to be distributed under terms
    of the surrounding project's choice; only that exception text is
    reproduced (not the GPL-3.0 full text), since it is what actually governs
    the generated, shipped code.
    Source: exception text extracted from `data/skeletons/bison.m4` inside
    `https://ftp.gnu.org/gnu/bison/bison-3.3.2.tar.xz` (sha256
    `039ee45b61d95e5003e7e8376f9080001b4066ff357bde271b7faace53b9d804`,
    matching `rules_bison`'s pin).
  - `MODULE.bazel` consulted:
    `https://raw.githubusercontent.com/chipsalliance/verible/v0.0-4126-g2b611e4d/MODULE.bazel`
  - flex/bison BUILD wiring consulted:
    `https://raw.githubusercontent.com/chipsalliance/verible/v0.0-4126-g2b611e4d/verible/verilog/parser/BUILD`,
    `https://raw.githubusercontent.com/chipsalliance/verible/v0.0-4126-g2b611e4d/verible/common/lexer/BUILD`,
    `https://raw.githubusercontent.com/chipsalliance/verible/v0.0-4126-g2b611e4d/bazel/flex.bzl`,
    `https://raw.githubusercontent.com/chipsalliance/verible/v0.0-4126-g2b611e4d/bazel/BUILD`
  - flex/bison version pins consulted:
    `https://raw.githubusercontent.com/jmillikin/rules_flex/v0.4.1/flex/internal/versions.bzl`,
    `https://raw.githubusercontent.com/jmillikin/rules_bison/v0.4/bison/internal/versions.bzl`

## Why libfl (flex's runtime library) is not bundled

verible's `verilog.lex` sets `%option c++`, `%option noyywrap`, and
`%option yyclass="verilog::VerilogLexer"` (a C++ subclass of `yyFlexLexer`,
adapted in `verible/common/lexer/flex-lexer-adapter.h`), and `//bazel:flex`
(the only flex-related `cc_library` dependency of `verilog-lexer`) exists
solely to expose flex's `FlexLexer.h` header — it has no `srcs` and links no
flex runtime library. `noyywrap` means the generated scanner never calls
flex's `yywrap()`, which is the only symbol `libfl` normally supplies. So
verible links no flex runtime code, only flex-*generated* code (covered by
the Flex entry above) and a flex *header* (interface only, not
copyrightable expression bundled into the binary).

## verible's other 6 non-dev bazel_dep entries (not bundled here)

`MODULE.bazel`'s full non-dev `bazel_dep` list has 13 entries. The 5 libraries
above, plus `rules_flex`/`rules_bison` (covered above via their generated
output and code-generation-tool license, not as linked libraries), are
excluded from this list. The remaining 6 are Bazel build-rule / toolchain /
constraint repositories that contribute no code — generated or linked — to
the shipped binaries, so no license text is bundled for them:

`bazel_skylib` 1.8.1, `platforms` 1.0.0, `rules_cc` 0.2.16, `rules_license`
1.0.0, `rules_m4` 0.2.3, `rules_shell` 0.8.0.

If this judgment call turns out to be wrong (e.g. one of these turns out to
link something into the binary after all), re-check `MODULE.bazel` at the
pinned tag and add the missing one.
