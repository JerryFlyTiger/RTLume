# Surfer web build (vendored, unmodified)

Surfer — waveform viewer, https://gitlab.com/surfer-project/surfer
Licensor: the Surfer contributors. Licence: EUPL-1.2 (full text in
`LICENSE-EUPL-1.2.txt`, fetched verbatim from the upstream repository at the
commit below).

- Source code: https://gitlab.com/surfer-project/surfer/-/tree/11bb2e3b966a95190cdb75c36899cccb5889d385
- Built by upstream GitLab CI: pipeline 3022203966, job 17696952165 (`pages_build`).
- Artifact zip sha256: `017e3e1ae473747b9c9e4e6974478e39e683b0ae4fe9f0e02462275e83941dd9`.
- Files copied byte-for-byte from the artifact's `pages_build/` directory
  (example `.vcd` files, `sw.js` and `surfer.d.ts` left out). Checksums in
  `SHA256SUMS`. `index.html` carries SRI hashes for `surfer.js` and
  `surfer_bg.wasm`, so these files must never be re-encoded.

`THIRD-PARTY-NOTICES.txt` carries the licence notices for the Rust crates, fonts
and icons compiled into `surfer_bg.wasm` / `surfer.js`. It was produced by
resolving the upstream commit's `Cargo.lock` for the wasm32 target and
cross-checking against the strings inside the wasm; the crate licence texts come
from the source packages on crates.io, except instruction-decoder, which comes from
its git repository (https://github.com/ics-jku/instruction-decoder, rev
4cd6db5be5d8bb1dc321d98ab93648078ab2b1b6). The font licence texts come from the `fonts/`
directory of the epaint_default_fonts 0.37.0 crate; the Remix Icon licence text comes
from the `License` file of https://github.com/Remix-Design/remixicon. It is not `cargo-about` output.

RTLume does not modify these files on disk. At serve time RTLume's local HTTP
server rewrites `index.html` in memory (removes the goatcounter analytics
script and the service-worker registration, fills the upstream
`/*SURFER_SETUP_HOOKS*/` marker) — see `SurferIndexRewriter.kt`.

The Surfer name is used here only to identify the upstream work; RTLume is not
affiliated with or endorsed by the Surfer project.
