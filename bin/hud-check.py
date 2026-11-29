#!/usr/bin/env python3
"""Gate for the in-game HUD editor.

Checks that the editor is wired, that it writes where the engine reads, that it cannot
silently overwrite an engine key it does not own, and that stored positions are fractions
of the display rather than pixel counts. Every structural check is a text match on files
that must exist; the format itself is proven by compiling the four pure helpers from
`hudeditor.h` and running them against a table of real values, so a bad heuristic fails
here instead of on a phone.

Exit 0 means: the editor has an entry point, is loaded before the first frame, drawn inside the
ImGui frame, saves to its own section, the section name does not collide with `[gui]`, and a
stored position is resolved per display and clamped onto it.
"""

import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

# HUD_CHECK_ROOT exists so the self test can point the same checks at a deliberately broken copy
# and prove the gate fails. Without it the gate would only ever be tested on code that passes.
ROOT = Path(os.environ.get("HUD_CHECK_ROOT") or Path(__file__).resolve().parent.parent)
CPP = ROOT / "client/app/src/main/cpp/samp"
EDITOR = CPP / "gui/hudeditor.cpp"
EDITOR_H = CPP / "gui/hudeditor.h"
GUI = CPP / "gui/gui.cpp"
PANEL = CPP / "gui/samp_widgets/buttonpanel.cpp"
SETTINGS = CPP / "settings.cpp"

FAIL = []


def check(condition, message):
    if condition:
        print("ok   " + message)
    else:
        FAIL.append(message)
        print("FAIL " + message)


def text(path):
    return path.read_text(encoding="utf-8") if path.exists() else ""


editor = text(EDITOR)
header = text(EDITOR_H)
gui = text(GUI)
panel = text(PANEL)
settings = text(SETTINGS)
# The pair format lives in the header so the fixtures below can compile it on its own; the two
# files together are the editor as far as format checks are concerned.
format_unit = header + editor

check(bool(editor), "hudeditor.cpp exists")
check(bool(header), "hudeditor.h exists")

# 1. the editor has to be reachable from the game, not only from code
check("HudEditor" in panel and "HUD" in panel, "button panel opens the editor")
check("HudEditor::Toggle" in panel, "panel calls Toggle, not a second code path")

# 2. positions must apply before the first frame
load_at = gui.find("HudEditor::Load()")
init_at = gui.find("bool UI::initialize()")
render_at = gui.find("void UI::render()")
check(load_at > init_at > -1 and load_at < render_at, "Load runs at the end of UI::initialize")

# 3. drawing must happen inside the ImGui frame (drawList), not after Render
draw_at = gui.find("HudEditor::Draw()")
drawlist_at = gui.find("void UI::drawList()")
touch_at = gui.find("bool UI::OnTouchEvent")
check(drawlist_at < draw_at < touch_at, "Draw is called from UI::drawList, inside the frame")

# 4. touches belong to the editor while it is open
check("HudEditor::Visible()" in gui[touch_at:], "OnTouchEvent defers to the editor")

# 5. one ini path, the same one the engine loads
paths = set(re.findall(r'"(/storage/[^"]*settings\.ini)"', editor + settings))
check(len(paths) == 1, "editor and engine read the same settings.ini (%d path)" % len(paths))

# 6. saving must go to the editor's own section, never elsewhere in the engine's file
section = re.search(r'kSection\s*=\s*"([a-z_]+)"', editor)
check(bool(section), "editor declares a section name")
if section:
    check(section.group(1) != "gui", "editor section is not the engine ui section")
    check('SetValue(kSection,' in editor, "Save writes through kSection")
    check('[gui]' not in editor and '"gui"' not in editor, "editor never names the engine ui section")

# 7. every widget the editor offers is a real getter on UI
getters = re.findall(r'pUI->(\w+)\(\)', editor)
check(len(getters) >= 3, "editor targets at least three widgets")
for name in getters:
    check(("%s()" % name) in text(CPP / "gui/gui.h"), "ui/gui.h exposes %s()" % name)

# 8. the parser and the writer share one format, and that format is a fraction of the display
check("ParsePair" in format_unit and "FormatPair" in format_unit,
      "one pair format for read and write")
check('"%.4f,%.4f"' in format_unit, "FormatPair writes a fraction, not a pixel count")
check("std::stof" in format_unit, "ParsePair parses numbers instead of copying text")
check("std::isfinite" in format_unit, "NaN and inf are refused instead of drawn at 0,0")
check("DecodePair" in format_unit and "EncodePair" in format_unit,
      "a stored pair is resolved per display")
check("> 1.0f" in format_unit and "legacy" in format_unit,
      "a component above 1.0 is read as a legacy pixel pair")

# 9. a drag cannot push a widget off the screen, and neither can a stored line
check("clampToScreen" in editor, "drags are clamped to the display")
check("DisplaySize" in editor, "clamping uses the real display size")

load_start = editor.find("void HudEditor::Load()")
load_end = editor.find("bool HudEditor::Save()")
load_body = editor[load_start:load_end] if 0 <= load_start < load_end else ""
check("DecodePair" in load_body, "Load resolves the stored pair through DecodePair")
check("clampToScreen" in load_body, "Load clamps the position it applies")

save_start = editor.find("bool HudEditor::Save()")
save_end = editor.find("void HudEditor::Reset()")
save_body = editor[save_start:save_end] if 0 <= save_start < save_end else ""
check("EncodePair" in save_body, "Save writes fractions of DisplaySize")
check("FormatPair(pos.x" not in save_body, "Save does not write raw pixels")

# 10. closing the editor restores what was visible before
check("g_savedVisible" in editor, "visibility is restored on close")

# 11. the feature is documented where a newcomer looks
for doc in ("docs/ARCHITECTURE.md", "docs/id/ARCHITECTURE.md"):
    body = text(ROOT / doc)
    check("hudeditor" in body.lower(), "%s names gui/hudeditor.cpp" % doc)


# --------------------------------------------------------------------------------------------
# Format fixtures. `hudeditor.h` carries ParsePair/FormatPair/DecodePair/EncodePair inline and
# depends on nothing but the standard library, so these are compiled and run, not re-implemented
# in Python: a Python copy of the rule would keep passing after the C++ drifted from it.
# --------------------------------------------------------------------------------------------

PHONE_W, PHONE_H = 2340.0, 1080.0

# text, w, h, ok, x, y, legacy, clamped, why
DECODE_CASES = [
    ("0.1234,0.5678", PHONE_W, PHONE_H, True, 0.1234 * PHONE_W, 0.5678 * PHONE_H, False, False,
     "fraction on a 2340x1080 phone"),
    ("0.1234,0.5678", 1280.0, 720.0, True, 0.1234 * 1280.0, 0.5678 * 720.0, False, False,
     "the same fraction on a 1280x720 screen"),
    ("0.5000,0.5000", PHONE_W, PHONE_H, True, 1170.0, 540.0, False, False,
     "middle of the display stays the middle"),
    ("325.0,25.0", PHONE_W, PHONE_H, True, 325.0, 25.0, True, False,
     "legacy pixel pair from the old writer"),
    ("-40.0,300.0", PHONE_W, PHONE_H, True, 0.0, 300.0, True, True,
     "legacy pixel pair with a negative x is pulled onto the display"),
    ("-0.5000,0.2500", PHONE_W, PHONE_H, True, 0.0, 270.0, False, True,
     "negative fraction is clamped to the left edge"),
    ("0.9000,1.4000", PHONE_W, PHONE_H, True, 0.9, 1.4, True, False,
     "a component above 1.0 is a legacy pixel, even when the other one looks like a fraction"),
    ("nan,0.5000", PHONE_W, PHONE_H, False, 0.0, 0.0, False, False, "NaN x is refused"),
    ("0.5000,nan", PHONE_W, PHONE_H, False, 0.0, 0.0, False, False, "NaN y is refused"),
    ("inf,0.5000", PHONE_W, PHONE_H, False, 0.0, 0.0, False, False, "inf is refused"),
    ("0.5000,0.5000", 0.0, 0.0, False, 0.0, 0.0, False, False,
     "no display size keeps the built-in spot instead of dropping the widget at 0,0"),
    ("0.5", PHONE_W, PHONE_H, False, 0.0, 0.0, False, False, "missing separator is refused"),
    ("chat,0.5", PHONE_W, PHONE_H, False, 0.0, 0.0, False, False, "non-numeric text is refused"),
    ("", PHONE_W, PHONE_H, False, 0.0, 0.0, False, False, "empty value is refused"),
]

# x, y, w, h, expected string, why
ENCODE_CASES = [
    (0.1234 * PHONE_W, 0.5678 * PHONE_H, PHONE_W, PHONE_H, "0.1234,0.5678",
     "pixels come back as a fraction"),
    (1170.0, 540.0, PHONE_W, PHONE_H, "0.5000,0.5000", "centre round trip"),
    (3000.0, 1200.0, PHONE_W, PHONE_H, "1.0000,1.0000",
     "a position past the display is clamped before it is written"),
    (-30.0, 2000.0, PHONE_W, PHONE_H, "0.0000,1.0000", "negative pixels are clamped"),
    (0.0, 0.0, 0.0, 0.0, "0.0000,0.0000", "unknown display size cannot produce a fraction"),
]


def c_string(value):
    return '"' + value.replace("\\", "\\\\").replace('"', '\\"') + '"'


def c_float(value):
    # `2340f` is not a floating literal in C++; the suffix needs a decimal point or an exponent.
    body = "%.9g" % float(value)
    if not any(marker in body for marker in (".", "e", "E")):
        body += ".0"
    return body + "f"


def build_harness():
    lines = [
        "#include \"hudeditor.h\"",
        "#include <cmath>",
        "#include <cstdio>",
        "",
        "struct DecCase { const char* text; float w, h; bool ok; float x, y; bool legacy; bool clamped; const char* why; };",
        "struct EncCase { float x, y, w, h; const char* want; const char* why; };",
        "",
        "static const DecCase kDecode[] = {",
    ]
    for case, w, h, ok, x, y, legacy, clamped, why in DECODE_CASES:
        lines.append("    {%s, %s, %s, %s, %s, %s, %s, %s, %s}," % (
            c_string(case), c_float(w), c_float(h), "true" if ok else "false",
            c_float(x), c_float(y), "true" if legacy else "false", "true" if clamped else "false",
            c_string(why)))
    lines += ["", "};", "", "static const EncCase kEncode[] = {"]
    for x, y, w, h, want, why in ENCODE_CASES:
        lines.append("    {%s, %s, %s, %s, %s, %s}," % (
            c_float(x), c_float(y), c_float(w), c_float(h), c_string(want), c_string(why)))
    lines += [
        "",
        "};",
        "",
        "static bool near(float a, float b) { return std::fabs(a - b) <= 0.01f; }",
        "",
        "int main()",
        "{",
        "    int fails = 0;",
        "    int decCount = (int)(sizeof(kDecode) / sizeof(kDecode[0]));",
        "    int encCount = (int)(sizeof(kEncode) / sizeof(kEncode[0]));",
        "    for (int i = 0; i < decCount; i++) {",
        "        const DecCase& c = kDecode[i];",
        "        HudEditor::StoredPos p;",
        "        bool ok = HudEditor::DecodePair(c.text, c.w, c.h, &p);",
        "        if (ok != c.ok) {",
        "            std::printf(\"FAIL decode '%s' (%s): ok=%d want %d\\n\", c.text, c.why, (int)ok, (int)c.ok);",
        "            fails++;",
        "            continue;",
        "        }",
        "        if (!ok) continue;",
        "        if (!near(p.x, c.x) || !near(p.y, c.y) || p.legacy != c.legacy || p.clamped != c.clamped) {",
        "            std::printf(\"FAIL decode '%s' (%s): got %.3f,%.3f legacy=%d clamped=%d want %.3f,%.3f legacy=%d clamped=%d\\n\",",
        "                        c.text, c.why, p.x, p.y, (int)p.legacy, (int)p.clamped, c.x, c.y, (int)c.legacy, (int)c.clamped);",
        "            fails++;",
        "        }",
        "    }",
        "    for (int i = 0; i < encCount; i++) {",
        "        const EncCase& c = kEncode[i];",
        "        std::string got = HudEditor::EncodePair(c.x, c.y, c.w, c.h);",
        "        if (got != c.want) {",
        "            std::printf(\"FAIL encode %.3f,%.3f (%s): got '%s' want '%s'\\n\", c.x, c.y, c.why, got.c_str(), c.want);",
        "            fails++;",
        "        }",
        "    }",
        "    std::printf(\"%d decode and %d encode fixtures\\n\", decCount, encCount);",
        "    return fails ? 1 : 0;",
        "}",
        "",
    ]
    return "\n".join(lines)


def run_fixtures():
    compiler = next((c for c in ("g++", "clang++", "c++") if shutil.which(c)), None)
    if not compiler:
        print("skip format fixtures: no C++ compiler on this host (format checks above still apply)")
        return

    work = Path(tempfile.mkdtemp(prefix="hud-fixtures-"))
    try:
        source = work / "hud_format_fixture.cpp"
        binary = work / "hud_format_fixture"
        source.write_text(build_harness(), encoding="utf-8")
        build = subprocess.run(
            [compiler, "-std=c++17", "-Wall", "-Wextra", "-Werror", "-O0",
             "-I", str(CPP / "gui"), str(source), "-o", str(binary)],
            capture_output=True, text=True)
        if build.returncode != 0:
            lines = (build.stderr or build.stdout).strip().splitlines()[:3]
            detail = " | ".join(line.strip() for line in lines)
            print("FAIL format fixtures do not compile: %s" % detail)
            FAIL.append("format fixtures do not compile")
            return
        run = subprocess.run([str(binary)], capture_output=True, text=True)
        output = (run.stdout or "").strip().splitlines()
        for line in output:
            if line.startswith("FAIL"):
                print(line)
                FAIL.append(line)
        passed = run.returncode == 0
        print(("ok   " if passed else "FAIL ") + "fractions, legacy pixels, negatives, NaN and "
              "over-range values behave as documented (%s)"
              % (output[-1] if output else "no output"))
        if not passed:
            FAIL.append("hud format fixtures")
    finally:
        shutil.rmtree(work, ignore_errors=True)


run_fixtures()

sys.exit(1 if FAIL else 0)
