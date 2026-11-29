#!/usr/bin/env python3
"""Build a trimmed data profile for the SA-MP Android client tree.

`bin/build-cache.sh` ships two whole trees: full, and "lite" which is full minus
`audio/` and `movies/`. Neither is tuned to what the client actually opens, so a
device pays for texture encodings it will never read. This tool builds a named
profile: a rule TABLE that decides, path by path, what the tree keeps and what it
drops, with a one-line reason per rule so the decision can be audited later.

Why a table and not a list of rm: a texture database that is present but
incomplete is worse than one that is absent. `IsTextureDatabasePresent()`
(game.cpp:741-753) passes as soon as *any* of `.pvr.tmb`, `.etc.tmb`, `.dxt.tmb`,
`.unc.tmb`, `.tmb` exists, and the Load that follows faults inside
`TextureDatabaseRuntime::SortEntries` when the format it picks has no `.dat`
(game.cpp:734-740). So every rule here is either a whole-encoding decision
(.dat + .tmb + .toc together) or a keep. The build fails if it would leave an
orphan `.tmb`, a `.dat` without its `.tmb`, or a texdb directory the engine loads
with no database in it.

Usage
  bin/cache-profile.py --src ~/gta-data/files --out ~/gta-lite --profile samp-lite
  bin/cache-profile.py --src ~/gta-data/files --out ~/gta-lite --profile samp-lite --dry-run

Output
  <out>/<profile>/                 the trimmed tree
  <out>/manifest-<profile>.json    per-file path/size/sha256, same schema as
                                   bin/build-cache.sh writes for full/lite

Exit codes: 0 built (or planned), 1 refused / failed, 2 bad arguments.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import sys
import time
from dataclasses import dataclass
from typing import Iterable, Optional, Sequence

TARGET_PATH = "/storage/emulated/0/GTA/"

# The engine opens exactly these, in this order (client/.../game/game.cpp:772-778).
# player and menu are requested as DF_PVR; everything else as DF_Default, which
# this device resolves to ETC ("using etc" in its log).
TEXDB_REQUIRED = ("samp", "mobile", "txd", "gta3", "gta_int", "player", "menu")


# --------------------------------------------------------------------------- #
# The rule table. First match wins; anything unmatched is kept verbatim.
#
# Per-encoding policy: DF_Default is resolved by the GPU at runtime, so a
# database keeps exactly the one encoding this device resolves to and loses the
# siblings. The .tmb of a dropped encoding is dropped with it on purpose: a
# surviving .tmb is what makes the presence probe lie (game.cpp:741).
# --------------------------------------------------------------------------- #
TEXDB_ENCODINGS = (
    # (database, encodings kept, why this encoding and not the others)
    ("samp", ("etc",),
     "opened as DF_Default (game.cpp:772); this device resolves ETC, so .pvr is 13.9 MiB of dead parallel data"),
    ("gta3", ("etc",),
     "opened as DF_Default (game.cpp:775); 185.7 MiB of ETC is what the GPU reads, .unc is the uncompressed master"),
    ("gta_int", ("etc",),
     "opened as DF_Default (game.cpp:776); ETC only, .unc is the uncompressed master of the same entries"),
    ("mobile", ("etc",),
     "opened as DF_Default (game.cpp:773); ETC only, .unc is its uncompressed master"),
    ("txd", ("etc",),
     "opened as DF_Default (game.cpp:774); ETC only, .unc is its uncompressed master"),
    ("player", ("pvr",),
     "forced DF_PVR (game.cpp:777); this tree has no other encoding for player"),
    ("menu", ("pvr",),
     "forced DF_PVR (game.cpp:778), so menu.etc.* is never opened by the client"),
)


@dataclass(frozen=True)
class Rule:
    """One row of the policy table. Exactly one matcher is set."""

    id: str
    action: str                      # "keep" | "drop"
    reason: str
    path: Optional[str] = None       # exact root-relative file
    paths: tuple = ()                # several exact root-relative files
    directory: Optional[str] = None  # root-relative directory, recursively
    pattern: Optional[str] = None    # regex, fullmatch, on the posix relative path
    texdb: Optional[tuple] = None    # (database, encodings kept)

    def matches(self, rel: str) -> bool:
        if self.path is not None:
            return rel == self.path
        if self.paths:
            return rel in self.paths
        if self.directory is not None:
            return rel == self.directory or rel.startswith(self.directory + "/")
        if self.pattern is not None:
            return re.fullmatch(self.pattern, rel) is not None
        if self.texdb is not None:
            database, kept = self.texdb
            parts = rel.split("/")
            if len(parts) != 3 or parts[0] != "texdb" or parts[1] != database:
                return False
            name = parts[2]
            prefix = database + "."
            if not name.startswith(prefix):
                return False            # <db>.txt listing: not a database file
            rest = name[len(prefix):]
            if "." not in rest:
                return False
            encoding, extension = rest.split(".", 1)
            if extension not in ("dat", "tmb", "toc"):
                return False
            return encoding not in kept
        raise AssertionError("rule %s has no matcher" % self.id)


def _encoding_rules() -> list:
    out = []
    for database, kept, reason in TEXDB_ENCODINGS:
        out.append(Rule(
            id="texdb-%s-%s" % (database, "-".join(kept)),
            action="drop",
            texdb=(database, tuple(kept)),
            reason=reason,
        ))
    return out


PROFILES = {
    "samp-lite": (
        # --- what leaves the tree, most specific first ---------------------
        Rule("R-CUTSCENE", "drop", path="anim/cuts.img",
             reason="cutscene movie archive; the client plays no cutscenes and only anim/anim.img is required"),
        Rule("R-LOCAL-STATE", "drop",
             paths=("GTASAMP10.b", "gta_sa.set", "Adjustable.cfg", "gtasatelem.set", "CINFO.BIN"),
             reason="install-local state the client rewrites on first run (save slot, engine settings, cached content info), not assets"),
        Rule("R-AUDIO", "drop", directory="audio",
             reason="audio is disabled on this device (client logs 'audio disabled', docs/DATA.md) and costs 157.5 MiB"),
        Rule("R-TEXDB-UNC-DXT", "drop",
             pattern=r"texdb/[^/]+/[^/]+\.(?:unc|dxt)\.(?:dat|tmb|toc)",
             reason="UNC/DXT are never selected on this device; the .tmb goes too, a stray .tmb makes the presence probe pass with no .dat"),
        *_encoding_rules(),
        # --- what is pinned, so the drop rules above can never widen -------
        Rule("R-IMG", "keep", pattern=r".*\.img",
             reason="model/texture archives the engine opens directly (gta3, gta_int, samp, player, SAMPCOL, anim)"),
        Rule("R-DATA", "keep", directory="data",
             reason="ide/ipl/col/timecyc that the gta.dat the engine loads names"),
        Rule("R-MODELS", "keep", directory="models",
             reason="stream archives referenced by the loaded gta.dat"),
        Rule("R-TEXT", "keep", directory="Text",
             reason="american.gxt: every string the client displays"),
        Rule("R-TEXTURES", "keep", directory="Textures",
             reason="loose textures referenced by data/; small and load-bearing"),
        Rule("R-FONTS", "keep", directory="fonts",
             reason="font atlases for the renderer"),
        Rule("R-SAMP", "keep", directory="SAMP",
             reason="servers.txt plus main.scm, gta.dat, handling.cfg, weapon.dat and the other NvFOpen redirects"),
        Rule("R-STREAMINI", "keep", path="stream.ini",
             reason="streaming budget the engine reads at boot"),
        Rule("R-TEXDB-LISTING", "keep", pattern=r"texdb/[^/]+/[^/]+\.txt",
             reason="per-database entry listing (1.1 MiB total): documents what the surviving .dat holds"),
    ),
}


# --------------------------------------------------------------------------- #
# Planning
# --------------------------------------------------------------------------- #
@dataclass
class Entry:
    rel: str
    size: int
    rule: Rule


def walk_source(src: str) -> list:
    entries = []
    for dirpath, dirnames, filenames in os.walk(src):
        dirnames.sort()
        for name in sorted(filenames):
            full = os.path.join(dirpath, name)
            if os.path.islink(full) and not os.path.exists(full):
                print("WARN: dangling symlink skipped: %s" % full, file=sys.stderr)
                continue
            rel = os.path.relpath(full, src).replace(os.sep, "/")
            try:
                size = os.stat(full).st_size
            except OSError as error:
                print("WARN: cannot stat %s: %s" % (rel, error), file=sys.stderr)
                continue
            entries.append(Entry(rel, size, Rule("R-DEFAULT", "keep", "unmatched paths are kept verbatim")))
    return entries


def decide(entries: Iterable[Entry], rules: Sequence[Rule]) -> None:
    for entry in entries:
        for rule in rules:
            if rule.matches(entry.rel):
                entry.rule = rule
                break


def group_of(rel: str) -> str:
    parts = rel.split("/")
    if parts[0] == "texdb" and len(parts) > 2:
        return "texdb/" + parts[1] + "/"
    if len(parts) > 1:
        return parts[0] + "/"
    return "(root files)"


def human(count: int) -> str:
    value = float(count)
    for unit in ("B", "KiB", "MiB", "GiB"):
        if value < 1024 or unit == "GiB":
            return "%d B" % int(value) if unit == "B" else "%.1f %s" % (value, unit)
        value /= 1024
    return "%.1f GiB" % value


# --------------------------------------------------------------------------- #
# Gates: the layout contract, checked before anything is written
# --------------------------------------------------------------------------- #
def check_layout(kept: Sequence[Entry]) -> list:
    """Return a list of hard errors. Empty list means the tree is loadable."""
    errors = []
    kept_paths = {e.rel for e in kept}

    for database in TEXDB_REQUIRED:
        tmbs = [p for p in kept_paths if p.startswith("texdb/%s/" % database) and p.endswith(".tmb")]
        if not tmbs:
            errors.append("texdb/%s/ has no .tmb: the engine would fault in SortEntries" % database)

    # A .tmb is the file the presence probe tests; without its .dat it turns a
    # clean "missing, skipped" into a crash (game.cpp:734-753).
    by_dir = {}
    for path in kept_paths:
        if path.startswith("texdb/"):
            by_dir.setdefault(os.path.dirname(path), set()).add(os.path.basename(path))
    for directory, names in sorted(by_dir.items()):
        database = os.path.basename(directory)
        for name in sorted(names):
            if not name.endswith(".tmb"):
                continue
            stem = name[: -len(".tmb")]
            if stem == database:
                continue                      # legacy <db>.tmb, no paired .dat by design
            if stem + ".dat" not in names:
                errors.append("%s/%s has no %s.dat: orphan index faults SortEntries" % (directory, name, stem))
    return errors


# --------------------------------------------------------------------------- #
# Reporting
# --------------------------------------------------------------------------- #
def print_group_table(entries: Sequence[Entry]) -> None:
    rows = {}
    for entry in entries:
        group = group_of(entry.rel)
        row = rows.setdefault(group, [0, 0, 0, 0])  # files_before, files_after, before, after
        row[0] += 1
        row[2] += entry.size
        if entry.rule.action == "keep":
            row[1] += 1
            row[3] += entry.size

    width = max([len("group")] + [len(g) for g in rows])
    print()
    print("== per group ==")
    print("%-*s %6s %6s %12s %12s %12s %7s" % (width, "group", "files", "kept", "before", "after", "saved", "cut"))
    for group in sorted(rows):
        files, kept, before, after = rows[group]
        saved = before - after
        share = (100.0 * saved / before) if before else 0.0
        print("%-*s %6d %6d %12s %12s %12s %6.1f%%"
              % (width, group, files, kept, human(before), human(after), human(saved), share))


def print_rule_table(entries: Sequence[Entry], rules: Sequence[Rule]) -> None:
    usage = {}
    for rule in rules:
        usage[rule.id] = [0, 0]
    for entry in entries:
        usage.setdefault(entry.rule.id, [0, 0])
        usage[entry.rule.id][0] += 1
        usage[entry.rule.id][1] += entry.size

    width = max([len("rule")] + [len(r.id) for r in rules]) + 2
    print()
    print("== per rule ==")
    print("%-*s %-5s %5s %12s  %s" % (width, "rule", "act", "files", "size", "reason"))
    for rule in rules:
        files, size = usage[rule.id]
        if files == 0 and rule.action == "keep":
            continue                          # a keep rule that matched nothing is noise
        print("%-*s %-5s %5d %12s  %s" % (width, rule.id, rule.action, files, human(size), rule.reason))


def print_dropped(entries: Sequence[Entry], rules: Sequence[Rule]) -> None:
    print()
    print("== dropped files, by rule ==")
    for rule in rules:
        if rule.action != "drop":
            continue
        files = sorted((e for e in entries if e.rule is rule), key=lambda e: e.rel)
        if not files:
            print("\n%s: no match (source has no such path)" % rule.id)
            continue
        print("\n%s  (%d files, %s)" % (rule.id, len(files), human(sum(e.size for e in files))))
        print("  %s" % rule.reason)
        for entry in files:
            print("  - %-46s %12s" % (entry.rel, human(entry.size)))


# --------------------------------------------------------------------------- #
# Build
# --------------------------------------------------------------------------- #
def copy_kept(entries: Sequence[Entry], src: str, dest: str) -> None:
    for entry in entries:
        if entry.rule.action != "keep":
            continue
        target = os.path.join(dest, entry.rel.replace("/", os.sep))
        os.makedirs(os.path.dirname(target), exist_ok=True)
        shutil.copy2(os.path.join(src, entry.rel.replace("/", os.sep)), target)


def emit_manifest(root: str, manifest: str, variant: str) -> tuple:
    """Same document bin/build-cache.sh writes: sorted keys, indent 1, sha256 per file."""
    files = []
    total = 0
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames.sort()
        for name in sorted(filenames):
            path = os.path.join(dirpath, name)
            rel = os.path.relpath(path, root).replace(os.sep, "/")
            digest = hashlib.sha256()
            size = 0
            with open(path, "rb") as handle:
                while True:
                    chunk = handle.read(1 << 20)
                    if not chunk:
                        break
                    digest.update(chunk)
                    size += len(chunk)
            files.append({"path": rel, "size": size, "sha256": digest.hexdigest()})
            total += size
    doc = {
        "variant": variant,
        "generated_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
        "target_path": TARGET_PATH,
        "source": {"apk": None, "obb": None},
        "file_count": len(files),
        "total_bytes": total,
        "files": files,
    }
    with open(manifest, "w") as handle:
        json.dump(doc, handle, indent=1, sort_keys=True)
    return len(files), total


def main(argv: Optional[Sequence[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        description="Build a trimmed, rule-audited data profile for the SA-MP Android client.",
        epilog="profiles: " + ", ".join(sorted(PROFILES)),
    )
    parser.add_argument("--src", required=True, help="full asset tree (files/ from the APK/OBB dump)")
    parser.add_argument("--out", required=True, help="output root; the tree lands in <out>/<profile>/")
    parser.add_argument("--profile", required=True, choices=sorted(PROFILES))
    parser.add_argument("--dry-run", action="store_true", help="print the plan, write nothing")
    args = parser.parse_args(argv)

    src = os.path.abspath(args.src)
    out = os.path.abspath(args.out)
    if not os.path.isdir(src):
        print("FAIL: --src is not a directory: %s" % src, file=sys.stderr)
        return 2
    if src == out or out.startswith(src + os.sep):
        print("FAIL: --out must be outside --src", file=sys.stderr)
        return 2

    rules = list(PROFILES[args.profile])
    entries = walk_source(src)
    if not entries:
        print("FAIL: staged tree is empty, wrong --src?", file=sys.stderr)
        return 1
    decide(entries, rules)

    kept = [e for e in entries if e.rule.action == "keep"]
    dropped = [e for e in entries if e.rule.action == "drop"]
    before = sum(e.size for e in entries)
    after = sum(e.size for e in kept)

    errors = check_layout(kept)
    print("== profile %s ==" % args.profile)
    print("  src        %s" % src)
    print("  files      %d (%d kept, %d dropped)" % (len(entries), len(kept), len(dropped)))
    print("  texdb      %s" % ", ".join(TEXDB_REQUIRED))
    if errors:
        print("\nFAIL: the trimmed tree would not load:", file=sys.stderr)
        for error in errors:
            print("  - %s" % error, file=sys.stderr)
        return 1

    print_group_table(entries)
    print_rule_table(entries, rules)
    print_dropped(entries, rules)

    print()
    print("== totals ==")
    print("  before  %10s  %d bytes  %d files" % (human(before), before, len(entries)))
    print("  after   %10s  %d bytes  %d files" % (human(after), after, len(kept)))
    saved = before - after
    print("  saved   %10s  %d bytes  %.1f%%" % (human(saved), saved, 100.0 * saved / before if before else 0.0))

    tree = os.path.join(out, args.profile)
    manifest = os.path.join(out, "manifest-%s.json" % args.profile)
    if args.dry_run:
        print("\nDRY RUN: nothing written. Would create %s and %s" % (tree, manifest))
        return 0

    staging = os.path.join(out, ".%s.partial" % args.profile)
    os.makedirs(out, exist_ok=True)
    if os.path.exists(staging):
        shutil.rmtree(staging)
    os.makedirs(staging)
    print("\n== writing %s ==" % tree)
    copy_kept(entries, src, staging)
    if os.path.exists(tree):
        print("  replacing existing tree")
        shutil.rmtree(tree)
    os.replace(staging, tree)

    count, total = emit_manifest(tree, manifest, args.profile)
    print("  %s: %d files, %d bytes -> %s" % (args.profile, count, total, manifest))
    if count != len(kept) or total != after:
        print("FAIL: written tree (%d files, %d bytes) != plan (%d, %d)" % (count, total, len(kept), after),
              file=sys.stderr)
        return 1
    print("PASS: %s built, manifest matches the plan" % args.profile)
    return 0


if __name__ == "__main__":
    sys.exit(main())
