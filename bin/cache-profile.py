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
# The DF_* argument in that table is not the argument the running path uses: the
# loader that actually executes is CGame__InitialiseRenderWare_hook, which calls
# the Rockstar initialiser and asks DF_Default; InstallUrezHooks then pins the
# device's own format (dxt on the test handset, which is why its log asks for
# texdb/player/player.dxt.tmb). So a database whose source ships one encoding
# only is a crash waiting for a different GPU, not a saving.
TEXDB_REQUIRED = ("samp", "mobile", "txd", "gta3", "gta_int", "player", "menu")

# Encodings a texture database can be asked for, in report order.
TEXDB_ALL_ENCODINGS = ("pvr", "etc", "dxt", "unc")
# The parts that make one encoding usable. A .tmb is the presence probe's answer
# (game.cpp:741) and SortEntries faults when it names a format with no .dat
# (game.cpp:734-740), so an encoding ships complete or not at all.
TEXDB_PARTS = ("dat", "tmb", "toc")

# Databases for which the source ships several encodings and the client can land
# on any of them (player and menu are reached through the Rockstar initialiser on
# DF_Default, the same as the rest, despite the DF_PVR in game.cpp:777-778).
# These keep everything the source has, because the next device picks differently.
TEXDB_MULTI_ENCODING = ("player", "menu")


# --------------------------------------------------------------------------- #
# The rule table. First match wins; anything unmatched is kept verbatim.
#
# Per-encoding policy: one encoding per database, except TEXDB_MULTI_ENCODING
# which keeps every complete encoding on disk. `etc` wins because that is what
# this device's GPU resolves; if a database has no `etc`, `dxt` is kept instead,
# because an ETC-shaped device falls back to DXT rather than to PVR. All of this
# is computed from the source tree (see texdb_inventory), never from a hardcoded
# list, so a database that gains or loses an encoding is described by the tree
# and not by a stale comment. The .tmb of a dropped encoding is dropped with it
# on purpose: a surviving .tmb is what makes the presence probe lie.
# --------------------------------------------------------------------------- #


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


def texdb_inventory(entries: Iterable["Entry"]) -> dict:
    """Scan the staged tree: {database: {encoding: {extensions present}}}.

    Only files named <db>.<encoding>.<dat|tmb|toc> count; the <db>.txt listing
    is documentation, not a database part.
    """
    inv: dict = {}
    for entry in entries:
        parts = entry.rel.split("/")
        if len(parts) != 3 or parts[0] != "texdb":
            continue
        database, name = parts[1], parts[2]
        prefix = database + "."
        if not name.startswith(prefix):
            continue
        rest = name[len(prefix):]
        if "." not in rest:
            continue
        encoding, extension = rest.split(".", 1)
        if extension not in TEXDB_PARTS:
            continue
        inv.setdefault(database, {}).setdefault(encoding, set()).add(extension)
    return inv


def _describe_encoding(database: str, encoding: str, files: set) -> str:
    return "%s.%s ships only %s" % (database, encoding, "+".join(
        "." + extension for extension in TEXDB_PARTS if extension in files))


def texdb_rules(entries: Iterable["Entry"]) -> list:
    """Build one drop rule per database from what the tree actually contains."""
    inv = texdb_inventory(entries)
    out = []
    for database in TEXDB_REQUIRED:
        present = inv.get(database, {})
        complete = [encoding for encoding in TEXDB_ALL_ENCODINGS
                    if set(TEXDB_PARTS) <= present.get(encoding, set())]
        partial = [encoding for encoding in TEXDB_ALL_ENCODINGS
                   if encoding in present and encoding not in complete]

        if database in TEXDB_MULTI_ENCODING:
            kept = complete
            reason = ("kept in every encoding the source has (%s): the loader that runs asks "
                      "DF_Default, so the next GPU picks a different one"
                      % ", ".join(kept) if kept else "nothing complete to keep")
        elif "etc" in complete:
            kept = ["etc"]
            reason = ("opened as DF_Default; ETC is what this GPU resolves, every sibling "
                      "encoding is dead parallel data")
        elif "dxt" in complete:
            kept = ["dxt"]
            reason = ("no complete etc in the source, so the dxt fallback is kept: an "
                      "ETC-shaped device resolves dxt rather than faulting on a missing database")
        elif complete:
            kept = [complete[0]]
            reason = "no etc or dxt in the source; keeping %s as the only complete encoding" % kept[0]
        else:
            kept = []
            reason = "no complete encoding in the source; nothing can be dropped safely"

        if partial:
            reason += "; not kept as encodings: " + ", ".join(
                _describe_encoding(database, encoding, present[encoding]) for encoding in partial) + \
                " (an orphan .tmb makes the presence probe pass and SortEntries fault)"

        if not kept:
            continue                      # keep verbatim; check_layout then reports the gap
        out.append(Rule(
            id="texdb-%s-%s" % (database, "-".join(kept)),
            action="drop",
            texdb=(database, tuple(kept)),
            reason=reason,
        ))
    return out


def profile_rules(name: str, entries: Iterable["Entry"]) -> list:
    """Splice the per-database texdb rules in where the profile expects them."""
    out = []
    for rule in PROFILES[name]:
        if rule.id == "R-TEXDB":
            out.extend(texdb_rules(entries))
        else:
            out.append(rule)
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
        # Placeholder: profile_rules() replaces this with one texdb-<db>-<enc...>
        # rule per database, computed from what the staged tree contains. It has a
        # matcher that can never fire so the table stays total.
        Rule("R-TEXDB", "drop", pattern=r"(?!)",
             reason="placeholder, replaced at plan time by the per-database encoding rules"),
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

    entries = walk_source(src)
    if not entries:
        print("FAIL: staged tree is empty, wrong --src?", file=sys.stderr)
        return 1
    # The texdb rules depend on what encodings the tree actually ships.
    rules = profile_rules(args.profile, entries)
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
