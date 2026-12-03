#!/usr/bin/env python3
"""Build the iOS5-style UI font: Helvetica-metric Latin + STHeiti (华文黑体) CJK.

Why a merged font instead of two FontFamily entries: Compose's FontFamily only
selects a single font per weight/style; glyphs missing from that font fall back
to the *system* chain, never to the next Font() in the family list. So the only
way to get Helvetica for Latin and STHeiti for Chinese on every API level
(minSdk 23, no Typeface.CustomFallbackBuilder below 29) is one font file that
contains both.

Input:
  app/src/main/res/font/heros_regular.otf   TeX Gyre Heros Regular (Helvetica clone, CFF)
  app/src/main/res/font/heros_bold.otf      TeX Gyre Heros Bold
  scripts/fonts/STHeiti.ttf                 STHeiti / 华文黑体 (TrueType)

Output:
  app/src/main/res/font/ios5_regular.ttf
  app/src/main/res/font/ios5_bold.ttf

Usage (fonttools lives in a throwaway venv under tmp/, which is gitignored):
  python3 -m venv tmp/font-venv
  tmp/font-venv/bin/pip install fonttools
  tmp/font-venv/bin/python scripts/fonts/build_font.py

The outputs are committed; this script is only needed to regenerate them.
"""

from __future__ import annotations

import argparse
from pathlib import Path

from fontTools import subset
from fontTools.merge import Merger
from fontTools.pens.cu2quPen import Cu2QuPen
from fontTools.pens.ttGlyphPen import TTGlyphPen
from fontTools.ttLib import TTFont, newTable

REPO = Path(__file__).resolve().parents[2]
FONT_DIR = REPO / "app/src/main/res/font"

# Everything below U+2E80 (Latin, Greek, Cyrillic, punctuation, symbols) comes
# from Helvetica. Everything from U+2E80 up (CJK radicals, punctuation, kana,
# Ext-A, unified ideographs, compatibility ideographs, fullwidth forms) comes
# from STHeiti. The split is codepoint-based so the two cmaps never collide.
CJK_UNICODES = [
    (0x2E80, 0x9FFF),
    (0xF900, 0xFAFF),
    (0xFE10, 0xFE4F),
    (0xFF00, 0xFFEF),
]

# Tables that belong to STHeiti's own layout/metrics and must not leak into the
# merged font (glyph ids change during the merge; vertical metrics are unused).
DROP_FROM_CJK = ["GSUB", "GPOS", "GDEF", "vhea", "vmtx", "VORG", "FFTM"]


def otf_to_ttf(font: TTFont, max_err: float = 0.5) -> TTFont:
    """Convert a CFF-flavoured OpenType font to TrueType outlines in memory."""
    assert "CFF " in font, "expected a CFF font"
    glyph_order = font.getGlyphOrder()
    glyph_set = font.getGlyphSet()

    quad_glyphs = {}
    for name in glyph_order:
        pen = TTGlyphPen(glyph_set)
        glyph_set[name].draw(Cu2QuPen(pen, max_err, reverse_direction=True))
        quad_glyphs[name] = pen.glyph()

    glyf = newTable("glyf")
    glyf.glyphOrder = glyph_order
    glyf.glyphs = quad_glyphs
    font["glyf"] = glyf
    font["loca"] = newTable("loca")
    del font["CFF "]
    if "VORG" in font:
        del font["VORG"]

    maxp = newTable("maxp")
    maxp.tableVersion = 0x00010000
    maxp.maxZones = 1
    maxp.maxTwilightPoints = 0
    maxp.maxStorage = 0
    maxp.maxFunctionDefs = 0
    maxp.maxInstructionDefs = 0
    maxp.maxStackElements = 0
    maxp.maxSizeOfInstructions = 0
    maxp.maxComponentElements = 0
    maxp.maxComponentDepth = 0
    font["maxp"] = maxp
    glyf.compile(font)  # fills in maxp/head boxes via maxp.compile below
    maxp.compile(font)

    post = font["post"]
    post.formatType = 2.0
    post.extraNames = []
    post.mapping = {}
    post.glyphOrder = glyph_order

    font.sfntVersion = "\x00\x01\x00\x00"
    return font


def subset_cjk(font: TTFont) -> TTFont:
    """Keep only the CJK/fullwidth codepoints, drop STHeiti's own layout tables."""
    options = subset.Options()
    options.name_IDs = ["*"]
    options.name_legacy = True
    options.name_languages = ["*"]
    options.notdef_outline = True
    options.recalc_bounds = True
    options.layout_features = ["*"]
    subsetter = subset.Subsetter(options=options)
    subsetter.populate(unicodes=[
        cp for start, end in CJK_UNICODES for cp in range(start, end + 1)
    ])
    subsetter.subset(font)

    for tag in DROP_FROM_CJK:
        if tag in font:
            del font[tag]
    return font


def rename(font: TTFont, style: str) -> None:
    """Give the merged font a stable, non-TeX name (Android keys off ID 1/2)."""
    family = "NostalgiaPod UI"
    full = f"{family} {style}"
    ps = f"NostalgiaPodUI-{style}"
    name = font["name"]
    for name_id, value in ((1, family), (2, style), (4, full), (6, ps),
                           (16, family), (17, style)):
        name.setName(value, name_id, 3, 1, 0x409)
        name.setName(value, name_id, 1, 0, 0)
    name.names = [n for n in name.names if n.nameID in (0, 1, 2, 3, 4, 5, 6, 16, 17)]


def build(weight: str, heros: Path, cjk: Path, out: Path) -> None:
    latin = otf_to_ttf(TTFont(heros))
    chinese = subset_cjk(TTFont(cjk))
    merged = Merger().merge([latin, chinese])
    rename(merged, "Regular" if weight == "regular" else "Bold")
    merged.save(out, reorderTables=True)
    print(f"{out.relative_to(REPO)}: {out.stat().st_size / 1024 / 1024:.2f} MB, "
          f"{len(merged.getGlyphOrder())} glyphs")


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--cjk", default=str(REPO / "scripts/fonts/STHeiti.ttf"))
    args = ap.parse_args()

    build("regular", FONT_DIR / "heros_regular.otf", Path(args.cjk),
          FONT_DIR / "ios5_regular.ttf")
    build("bold", FONT_DIR / "heros_bold.otf", Path(args.cjk),
          FONT_DIR / "ios5_bold.ttf")


if __name__ == "__main__":
    main()
