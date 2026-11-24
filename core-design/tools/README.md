# Bundled Studio typography and symbols

Geist and Geist Mono use the exact supplied TTF files, unmodified. Android resource
filenames are `res/font/geist.ttf` and `res/font/geist_mono.ttf`; font name tables
are unchanged. Compose explicitly selects the variable `wght` axis at 400, 500,
600 and 700. Both SIL OFL 1.1 notices ship in `assets/licenses/`.

- Geist SHA256: `39fb61a385b9bbac6ff86c03a948d32f6d5626cd993e4a7e1a62d73d3a54bc79`
- Geist Mono SHA256: `e8acfc9d5331733427582e4c906174dde5fe57af8f82cdaf906e80d729ff2b18`
- Both OFL notices SHA256: `1781d2806a07d91c4edf4740b88449fab7d0eadad53f7c351b94cd4d4eb8c00f`

Material Symbols Outlined is an Apache-2.0 source dependency vendored from
[Google's material-design-icons repository](https://github.com/google/material-design-icons).
`material-symbols-source.json` retains each official SVG path and Git blob SHA.
All glyphs are optical size 24, weight 300; mic, error and check-circle additionally
include FILL=1 variants. No new icon geometry is designed here.

`python3 core-design/tools/build_symbols.py` packages those quadratic outlines into
the small TrueType font `res/font/material_symbols_outlined.ttf`, without runtime
network access or third-party Python packages. The font is intentionally named
“Companion Material Symbols Subset” to distinguish this packaging from Google's
complete font. It uses a contiguous private-use cmap starting at U+E000; order is
shared with `MaterialSymbol.kt`. Glyph semantics belong to parent controls. The
Apache-2.0 notice ships as `assets/licenses/Apache-2.0-MaterialSymbols.txt`.

The generated icon font is a shipped runtime asset, not a build cache. Its source
and deterministic packager are retained for auditability. The robot placeholder
is intentionally separate and unchanged.
