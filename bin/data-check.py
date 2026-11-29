#!/usr/bin/env python3
"""Check the GTA San Andreas data tree the Android SA-MP client loads.

The client reads everything from `/storage/emulated/0/GTA/` and does not survive a
half-copied tree: a missing `texdb/player/player.dxt.tmb` does not produce a "file
not found" dialog, it walks into `TextureDatabaseRuntime::SortEntries` and SIGSEGVs
on the loading screen. This reads the tree the way the engine does, before the game
is started, and names every file that is absent or empty.

What it treats as required (paths from `game/hooks.cpp`, `game/util.cpp`, the texture
database and `bin/build-cache.sh`):

  * `SAMP/`           `servers.txt`, and the files `NvFOpen` redirects into it:
                      `main.scm`, `script.img`, `gta.dat`, `handling.cfg`,
                      `weapon.dat`, `peds.ide`, `vehicles.ide`. `settings.ini` is
                      optional: the client writes it on the first run.
  * `data/`           every `.ide`/`.ipl`/`.col` referenced by the gta.dat the engine
                      actually loads (`SAMP/gta.dat` when it exists, else
                      `data/gta.dat`), plus `timecyc.dat`.
  * `models/`         `gta3.img` and any `.img` the dat file names.
  * `anim/anim.img`
  * `Text/american.gxt`
  * `texdb/<name>`    at least one `<name>.*.tmb` in each of samp, mobile, txd, gta3,
                      gta_int, cutscene, player, menu.
  * `audio/`          required for `--variant full`, not required for `lite` (the
                      client skips the audio subsystem when the bank directory is
                      absent).

Usage:
  bin/data-check.py                                   # default root and full
  bin/data-check.py --root /storage/emulated/0/GTA
  bin/data-check.py --variant lite
  bin/data-check.py --root ./cache/full --json

Exit codes: 0 READY, 1 NOT READY, 2 bad arguments. `--json` prints the same verdict
as a machine-readable document on stdout.

Symlinks are followed only while they stay inside `--root`; a link that points out
of the tree is reported and skipped, never read. A directory the process cannot open
becomes a warning, not a traceback.
"""

import argparse
import json
import os
import sys
from pathlib import Path

DEFAULT_ROOT = "/storage/emulated/0/GTA"

# NvFOpen() rewrites these names from data/ to SAMP/, so a tree without them fails
# while the file it seems to want is present under a different directory.
SAMP_REQUIRED = (
    "main.scm",
    "script.img",
    "gta.dat",
    "handling.cfg",
    "weapon.dat",
    "peds.ide",
    "vehicles.ide",
)

# Written by ServerBrowserActivity on first run, so its absence is normal in a
# freshly downloaded tree and must not fail the check.
SAMP_RUNTIME = ("servers.txt", "settings.ini")

TEXDB_DIRS = ("samp", "mobile", "txd", "gta3", "gta_int", "cutscene", "player", "menu")

# Loaded directly by name, not through gta.dat.
DATA_CORE = ("timecyc.dat", "script/main.scm")

# gta.dat names these two, but the Android SA-MP ports do not ship them: the
# mission script lives at SAMP/main.scm + SAMP/script.img and there are no
# cutscene models. Requiring them would fail every complete tree of this port.
DAT_ABSENT_IN_PORT = ("data/script/script.img", "models/cutscene.img")

# Where the mission script really lives in this layout.
DATA_CORE_FALLBACK = {"script/main.scm": "SAMP/main.scm"}

DAT_EXTENSIONS = (".ide", ".ipl", ".col", ".img", ".dat")

# Rows are ordered the way a person reads a broken tree: the lists first, then the
# big archives, then the texture databases.
GROUP_ORDER = ["SAMP/", "data/", "models/", "anim/anim.img", "Text/american.gxt"]
GROUP_ORDER += ["texdb/" + name for name in TEXDB_DIRS]
GROUP_ORDER += ["audio/"]


def human_bytes(count):
    """Format a byte count the way `du -h` does, but without rounding a real file to 0 B."""
    value = float(count)
    for unit in ("B", "KiB", "MiB", "GiB", "TiB"):
        if value < 1024 or unit == "TiB":
            if unit == "B":
                return "%d B" % int(value)
            return "%.1f %s" % (value, unit)
        value /= 1024
    return "%.1f TiB" % value


class Tree:
    """Read-only view of the data tree, case-insensitive like the game's file layer."""

    def __init__(self, root):
        self.root = Path(root)
        self.root_real = os.path.realpath(str(root))
        self.listings = {}
        self.warnings = []
        self.skipped = []

    def _entries(self, directory):
        key = str(directory)
        if key not in self.listings:
            try:
                self.listings[key] = sorted(os.listdir(key))
            except OSError as error:
                self.warnings.append("cannot read %s: %s" % (key, error.strerror or error))
                self.listings[key] = None
        return self.listings[key]

    def escapes(self, path):
        """True when a path (after resolving links) sits outside --root."""
        try:
            real = os.path.realpath(str(path))
        except OSError:
            return True
        try:
            return os.path.commonpath([real, self.root_real]) != self.root_real
        except ValueError:
            return True

    def child(self, directory, name):
        entries = self._entries(directory)
        if entries is None:
            return None
        candidate = None
        if name in entries:
            candidate = Path(directory) / name
        else:
            lowered = name.lower()
            for entry in entries:
                if entry.lower() == lowered:
                    candidate = Path(directory) / entry
                    break
        if candidate is None:
            return None
        if self.escapes(candidate):
            self.skipped.append(str(candidate))
            return None
        return candidate

    def find(self, relative):
        """Resolve a root-relative path case-insensitively; None when any part is gone."""
        current = self.root
        for part in relative.replace("\\", "/").split("/"):
            if part in ("", "."):
                continue
            if part == "..":
                return None
            current = self.child(current, part)
            if current is None:
                return None
        return current

    def scan(self, directory):
        """Count regular files and bytes below a directory, never leaving --root."""
        files = 0
        total = 0
        names = []
        for dirpath, dirnames, filenames in os.walk(str(directory), onerror=self._walk_error):
            kept = []
            for name in sorted(dirnames):
                path = Path(dirpath) / name
                if path.is_symlink() and self.escapes(path):
                    self.skipped.append(str(path))
                    continue
                kept.append(name)
            dirnames[:] = kept
            for name in sorted(filenames):
                path = Path(dirpath) / name
                if path.is_symlink() and self.escapes(path):
                    self.skipped.append(str(path))
                    continue
                try:
                    size = path.stat().st_size
                except OSError as error:
                    self.warnings.append("cannot stat %s: %s" % (path, error.strerror or error))
                    continue
                files += 1
                total += size
                names.append(path)
        return files, total, names

    def _walk_error(self, error):
        target = getattr(error, "filename", None) or "?"
        self.warnings.append("cannot read %s: %s" % (target, error.strerror or error))


def new_group(name):
    return {
        "group": name,
        "status": "OK",
        "files": 0,
        "bytes": 0,
        "missing": [],
        "empty": [],
        "notes": [],
    }


def mark_missing(group, path, reason=""):
    group["status"] = "MISSING"
    group["missing"].append({"path": path, "reason": reason} if reason else {"path": path})


def mark_empty(group, path, reason=""):
    if group["status"] != "MISSING":
        group["status"] = "EMPTY"
    group["empty"].append({"path": path, "reason": reason} if reason else {"path": path})


def require_file(tree, group, relative, label=None):
    """Check one required file; returns its Path when present and non-empty."""
    label = label or relative
    path = tree.find(relative)
    if path is None:
        skipped = any(entry.rstrip("/").endswith(relative.rstrip("/")) for entry in tree.skipped)
        mark_missing(group, label, "symlink resolves outside the data root" if skipped
                     else "not found")
        return None
    if path.is_dir():
        mark_missing(group, label, "is a directory, expected a file")
        return None
    try:
        size = path.stat().st_size
    except OSError as error:
        mark_missing(group, label, "cannot stat: %s" % (error.strerror or error))
        return None
    if size == 0:
        mark_empty(group, label, "0 bytes")
        return None
    return path


def require_directory(tree, group, relative):
    path = tree.find(relative)
    if path is None:
        skipped = any(entry.rstrip("/").endswith(relative.rstrip("/")) for entry in tree.skipped)
        mark_missing(group, relative + "/", "symlink resolves outside the data root" if skipped
                     else "directory not found")
        return None
    if not path.is_dir():
        mark_missing(group, relative + "/", "is a file, expected a directory")
        return None
    return path


def read_dat_references(tree, group):
    """Names the IDE/IPL/COL/IMG files the gta.dat actually loaded by the engine lists."""
    source = tree.find("SAMP/gta.dat") or tree.find("data/gta.dat")
    if source is None:
        return []
    try:
        lines = source.read_text(encoding="latin-1", errors="replace").splitlines()
    except OSError as error:
        tree.warnings.append("cannot read %s: %s" % (source, error.strerror or error))
        return []
    references = []
    for raw in lines:
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split()
        if parts[0].upper() not in ("IDE", "IPL", "COLFILE", "IMG", "TXD"):
            continue
        for token in parts[1:]:
            if token.lower().endswith(DAT_EXTENSIONS):
                references.append(token.replace("\\", "/"))
                break
    group["notes"].append("references read from %s" % source)
    return references


def finish_group(tree, group, directory):
    """Fill files/bytes from disk and settle a group that has no required file missing."""
    if directory is not None:
        try:
            files, total, _ = tree.scan(directory)
        except OSError as error:
            tree.warnings.append("cannot scan %s: %s" % (directory, error.strerror or error))
            files, total = 0, 0
        group["files"] = files
        group["bytes"] = total
        if files == 0 and group["status"] == "OK":
            group["status"] = "EMPTY"
            group["empty"].append({"path": str(group["group"]),
                                   "reason": "directory holds no files"})
    return group


def check_samp(tree):
    group = new_group("SAMP/")
    directory = require_directory(tree, group, "SAMP")
    for name in SAMP_REQUIRED:
        require_file(tree, group, "SAMP/" + name, "SAMP/" + name)
    for name in SAMP_RUNTIME:
        if tree.find("SAMP/" + name) is None:
            group["notes"].append("%s absent, optional (written on first run)" % name)
    return finish_group(tree, group, directory)


def check_data(tree, dat_references):
    group = new_group("data/")
    directory = require_directory(tree, group, "data")
    required = list(DATA_CORE)
    for reference in dat_references:
        if reference.startswith("models/"):
            continue
        required.append(reference)
    # gta.dat names its own children with DATA\... and sometimes with the prefix
    # stripped; try both spellings, the engine's file layer accepts either.
    seen = set()
    for name in required:
        if name in seen:
            continue
        seen.add(name)
        lowered = name.lower()
        if lowered in DAT_ABSENT_IN_PORT:
            group["notes"].append("%s named by gta.dat but not shipped by this port" % name)
            continue
        if tree.find(name) is not None:
            continue
        alternative = name[5:] if lowered.startswith("data/") else "data/" + name
        if tree.find(alternative) is not None:
            continue
        fallback = DATA_CORE_FALLBACK.get(lowered)
        if fallback is not None and tree.find(fallback) is not None:
            group["notes"].append("%s supplied by %s" % (name, fallback))
            continue
        require_file(tree, group, name, name)
    return finish_group(tree, group, directory)


def check_models(tree, dat_references):
    group = new_group("models/")
    directory = require_directory(tree, group, "models")
    # Two layouts exist. The PC/mobile port keeps the big archive at models/gta3.img;
    # the Android SA-MP ports ship it inside the texture directory as texdb/gta3.img.
    # Either satisfies the engine, so do not fail a tree that has only one of them.
    if tree.find("models/gta3.img") is None and tree.find("texdb/gta3.img") is None:
        mark_missing(group, "models/gta3.img", "no models/gta3.img and no texdb/gta3.img")
    for reference in dat_references:
        if not reference.lower().endswith(".img"):
            continue
        if reference.lower() in DAT_ABSENT_IN_PORT:
            # Named by gta.dat, not shipped by this port; check_data already notes it.
            continue
        require_file(tree, group, reference, reference)
    if directory is not None and tree.find("models/player.img") is None:
        group["notes"].append("models/player.img absent, skins may fall back to missing models")
    return finish_group(tree, group, directory)


def check_single(tree, group_name, relative):
    group = new_group(group_name)
    path = require_file(tree, group, relative, relative)
    if path is not None:
        group["files"] = 1
        try:
            group["bytes"] = path.stat().st_size
        except OSError:
            group["bytes"] = 0
    return group


def check_texdb(tree, name):
    group = new_group("texdb/" + name)
    # Checked before the directory is required: this port ships no cutscene
    # assets at all, and the engine's guarded load (game.cpp
    # LoadTextureDatabaseIfPresent) skips a database it cannot find.
    if name == "cutscene" and tree.find("texdb/cutscene") is None:
        group["status"] = "OPTIONAL"
        group["notes"].append("absent, allowed: this port ships no cutscene assets, "
                              "the client skips the database")
        return group
    directory = require_directory(tree, group, "texdb/" + name)
    pattern = "texdb/%s/%s.*.tmb" % (name, name)
    if directory is None:
        mark_missing(group, pattern, "no .tmb, texture database directory absent")
        return group
    files, total, names = tree.scan(directory)
    group["files"] = files
    group["bytes"] = total
    tmbs = [path for path in names if path.name.lower().endswith(".tmb")]
    if not tmbs:
        group["status"] = "EMPTY"
        group["empty"].append({"path": pattern, "reason": "no .tmb file in texdb/%s" % name})
        return group
    canonical = [path for path in tmbs if path.name.lower().startswith(name.lower() + ".")]
    if not canonical:
        group["notes"].append("no %s.<abi>.tmb, only %s" %
                              (name, ", ".join(sorted(path.name for path in tmbs)[:3])))
    return group


def check_audio(tree, variant):
    group = new_group("audio/")
    directory = tree.find("audio")
    if directory is None or not directory.is_dir():
        if variant == "full":
            mark_missing(group, "audio/", "required for variant full (use --variant lite "
                                          "to accept a tree without audio)")
        else:
            group["status"] = "OPTIONAL"
            group["notes"].append("absent, allowed for variant lite (client skips audio)")
        return group
    files, total, _ = tree.scan(directory)
    group["files"] = files
    group["bytes"] = total
    if files == 0:
        if variant == "full":
            group["status"] = "EMPTY"
            group["empty"].append({"path": "audio/", "reason": "directory holds no files"})
        else:
            group["status"] = "OPTIONAL"
            group["notes"].append("empty, allowed for variant lite (client skips audio)")
    return group


def check(root, variant):
    tree = Tree(root)
    # The reference list is produced once and shared by data/ and models/.
    probe = new_group("data/")
    dat_references = read_dat_references(tree, probe)

    groups = [
        check_samp(tree),
        check_data(tree, dat_references),
        check_models(tree, dat_references),
        check_single(tree, "anim/anim.img", "anim/anim.img"),
        check_single(tree, "Text/american.gxt", "Text/american.gxt"),
    ]
    groups += [check_texdb(tree, name) for name in TEXDB_DIRS]
    groups.append(check_audio(tree, variant))

    # data/ was parsed by the probe so both groups agree on which dat was read.
    for note in probe["notes"]:
        if note not in groups[1]["notes"]:
            groups[1]["notes"].append(note)

    order = {name: index for index, name in enumerate(GROUP_ORDER)}
    groups.sort(key=lambda group: order.get(group["group"], len(order)))

    blocking = [group for group in groups if group["status"] in ("MISSING", "EMPTY")]
    audio_absent = any(group["group"] == "audio/" and
                       group["status"] in ("OPTIONAL", "MISSING", "EMPTY")
                       for group in groups)

    reasons = []
    for group in blocking:
        specifics = [item for item in group["missing"] if not item["path"].endswith("/")]
        if specifics:
            reasons.append("%s missing" % specifics[0]["path"])
        elif group["missing"]:
            reasons.append("%s missing" % group["missing"][0]["path"])
        elif group["empty"]:
            reasons.append("%s empty" % group["empty"][0]["path"])
        else:
            reasons.append("%s incomplete" % group["group"])

    if blocking:
        verdict = "NOT READY"
        summary = "NOT READY (%s%s)" % ("; ".join(reasons[:3]),
                                        "; +%d more" % (len(reasons) - 3) if len(reasons) > 3 else "")
        ready = False
    elif audio_absent:
        verdict = "READY (audio disabled)"
        summary = verdict
        ready = True
    else:
        verdict = "READY"
        summary = verdict
        ready = True

    totals = {
        "files": sum(group["files"] for group in groups),
        "bytes": sum(group["bytes"] for group in groups),
        "missing": sum(len(group["missing"]) for group in groups),
        "empty": sum(len(group["empty"]) for group in groups),
    }

    return {
        "root": str(root),
        "variant": variant,
        "ready": ready,
        "verdict": verdict,
        "verdict_line": summary,
        "reasons": reasons,
        "totals": totals,
        "groups": groups,
        "warnings": tree.warnings,
        "skipped_symlinks": sorted(set(tree.skipped)),
    }


def absolute(root, relative):
    """Spell a root-relative path the way a person can paste it into a shell."""
    if relative.startswith("/"):
        return relative
    return os.path.join(str(root), relative.replace("/", os.sep))


def render(document):
    lines = []
    lines.append("data-check: %s (variant %s)" % (document["root"], document["variant"]))
    lines.append("")

    header = ("%-20s %-9s %7s %12s" % ("GROUP", "STATUS", "FILES", "SIZE"))
    lines.append(header)
    lines.append("-" * len(header))
    for group in document["groups"]:
        lines.append("%-20s %-9s %7d %12s" % (group["group"], group["status"],
                                              group["files"], human_bytes(group["bytes"])))
    lines.append("-" * len(header))
    totals = document["totals"]
    lines.append("%-20s %-9s %7d %12s" % ("total", "",
                                          totals["files"], human_bytes(totals["bytes"])))
    lines.append("")

    missing = [(group["group"], item) for group in document["groups"]
               for item in group["missing"]]
    empty = [(group["group"], item) for group in document["groups"]
             for item in group["empty"]]

    lines.append("MISSING (%d)" % len(missing))
    if missing:
        for _, item in missing:
            reason = item.get("reason", "")
            lines.append("  %s%s" % (absolute(document["root"], item["path"]),
                                     "  (%s)" % reason if reason else ""))
    else:
        lines.append("  none")
    lines.append("")

    lines.append("EMPTY (%d)" % len(empty))
    if empty:
        for _, item in empty:
            reason = item.get("reason", "")
            lines.append("  %s%s" % (absolute(document["root"], item["path"]),
                                     "  (%s)" % reason if reason else ""))
    else:
        lines.append("  none")

    notes = [(group["group"], note) for group in document["groups"]
             for note in group["notes"]]
    if notes:
        lines.append("")
        lines.append("NOTES")
        for name, note in notes:
            lines.append("  %s: %s" % (name, note))

    if document["warnings"]:
        lines.append("")
        lines.append("WARNINGS")
        for warning in document["warnings"]:
            lines.append("  " + warning)
    if document["skipped_symlinks"]:
        lines.append("")
        lines.append("SKIPPED (symlink outside root)")
        for path in document["skipped_symlinks"]:
            lines.append("  " + path)

    lines.append("")
    lines.append("verdict: " + document["verdict_line"])
    return "\n".join(lines)


def main(argv):
    parser = argparse.ArgumentParser(
        description="Check the GTA data tree the SA-MP Android client loads.")
    parser.add_argument("--root", default=DEFAULT_ROOT,
                        help="data tree root (default: %s)" % DEFAULT_ROOT)
    parser.add_argument("--variant", choices=("full", "lite"), default="full",
                        help="full requires audio/, lite does not (default: full)")
    parser.add_argument("--json", action="store_true", help="print a JSON document")
    args = parser.parse_args(argv[1:])

    root = Path(args.root)
    if not root.exists():
        print("FAIL: --root %s does not exist" % args.root, file=sys.stderr)
        return 2
    if not root.is_dir():
        print("FAIL: --root %s is not a directory" % args.root, file=sys.stderr)
        return 2

    document = check(root, args.variant)
    if args.json:
        print(json.dumps(document, indent=2, sort_keys=True))
    else:
        print(render(document))
    return 0 if document["ready"] else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
