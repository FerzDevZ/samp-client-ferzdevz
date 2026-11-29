#!/usr/bin/env python3
"""Check a patched APK without the Android SDK.

`zipalign` and `aapt2` are x86-64 SDK binaries and do not run in Termux, so the phone
build is verified by reading the zip structures directly:

  * the native library is present, stored, and starts on a page boundary
    (16384 bytes by default: a 4096-aligned library still fails to mmap on a
    device with 16 KB pages, which is what Android 15/16 hardware uses);
  * its bytes are the ones that were inserted;
  * the package name is a string in AndroidManifest.xml's AXML string pool, not
    merely a substring somewhere in the APK.

Usage:
  apk-verify.py --apk out.apk --entry lib/arm64-v8a/libGame.so --so libGame.so \
                --expect-package com.ferzdevzgta.game

Exit codes: 0 verified, 1 failed.
"""

import argparse
import hashlib
import struct
import sys
import zipfile

LOCAL_SIG = b"PK\x03\x04"
AARCH64 = 0xB7

MANIFEST = "AndroidManifest.xml"
AXML_FILE_TYPE = 0x0003
RES_STRING_POOL_TYPE = 0x0001
UTF8_FLAG = 0x100


def local_header(data, offset):
    """Return (name_len, extra_len, method, data_offset) for a local file record."""
    if data[offset:offset + 4] != LOCAL_SIG:
        raise ValueError("no local header at offset %d" % offset)
    method = struct.unpack_from("<H", data, offset + 8)[0]
    name_len, extra_len = struct.unpack_from("<HH", data, offset + 26)
    return name_len, extra_len, method, offset + 30 + name_len + extra_len


def _varint(data, pos, limit):
    """Return (value, next_pos) for a length prefix in an AXML string pool."""
    if pos >= limit:
        return None
    value = data[pos]
    pos += 1
    if value & 0x80:
        if pos >= limit:
            return None
        value = ((value & 0x7F) << 8) | data[pos]
        pos += 1
    return value, pos


def _pool_string(data, pos, limit, utf8):
    """Decode one string from an AXML string pool, or None if it runs past the chunk."""
    if utf8:
        # Two lengths: UTF-16 code units, then bytes. Only the second one indexes the pool.
        first = _varint(data, pos, limit)
        if first is None:
            return None
        second = _varint(data, first[1], limit)
        if second is None:
            return None
        start = second[1]
        end = start + second[0]
        if end > limit:
            return None
        return data[start:end].decode("utf-8", "replace")
    if pos + 2 > limit:
        return None
    length = struct.unpack_from("<H", data, pos)[0]
    start = pos + 2
    end = start + length * 2
    if end > limit:
        return None
    return data[start:end].decode("utf-16-le", "replace")


def _string_pool(data, start, header_size, size):
    if header_size < 28:
        return None
    count, _styles, flags, strings_start, _styles_start = struct.unpack_from(
        "<IIIII", data, start + 8
    )
    if start + header_size + count * 4 > start + size:
        return None
    base = start + strings_start
    if base > start + size:
        return None
    utf8 = bool(flags & UTF8_FLAG)
    strings = []
    for index in range(count):
        rel = struct.unpack_from("<I", data, start + header_size + index * 4)[0]
        pos = base + rel
        if pos >= start + size:
            strings.append("")
            continue
        value = _pool_string(data, pos, start + size, utf8)
        strings.append(value if value is not None else "")
    return strings


def manifest_strings(manifest):
    """Return the strings of an AXML string pool, or None if the manifest cannot be parsed.

    AndroidManifest.xml inside an APK is binary XML: a file header followed by a
    string-pool chunk and resource chunks. Only the string pool is needed here, and it
    is the part a substring search cannot imitate: every string in the document lives
    in it exactly once.
    """
    if len(manifest) < 8:
        return None
    chunk_type, header_size, chunk_size = struct.unpack_from("<HHI", manifest, 0)
    if chunk_type != AXML_FILE_TYPE or header_size < 8 or chunk_size > len(manifest):
        return None
    offset = header_size
    while offset + 8 <= chunk_size:
        ctype, chead, csize = struct.unpack_from("<HHI", manifest, offset)
        if csize < 8 or offset + csize > chunk_size or chead < 8:
            return None
        if ctype == RES_STRING_POOL_TYPE:
            return _string_pool(manifest, offset, chead, csize)
        offset += csize
    return None


def check_package(apk, expect_package):
    """Prove the package name is declared by the manifest, not merely present in the file.

    Searching the whole APK for the name passes on a resource, a log string, or a second
    package left in the archive. The manifest is the only place that decides which app
    gets installed, so read it: parse the AXML string pool and require an exact string.
    A manifest whose pool will not parse still gets a scoped second check (the name must
    appear inside the manifest entry's own bytes), never the whole-file search.
    """
    try:
        with zipfile.ZipFile(apk) as archive:
            manifest = archive.read(MANIFEST)
    except KeyError:
        return ["%s is missing from %s, so the package name cannot be proven" % (MANIFEST, apk)]

    strings = manifest_strings(manifest)
    if strings is not None:
        if expect_package in strings:
            return []
        return [
            "package name %s is not in the %s string pool (%d strings); this APK declares a "
            "different app" % (expect_package, MANIFEST, len(strings))
        ]

    if expect_package.encode("utf-8") in manifest or expect_package.encode("utf-16-le") in manifest:
        return []
    return [
        "package name %s is not in %s (its string pool could not be parsed, so this is the "
        "weaker in-manifest check)" % (expect_package, MANIFEST)
    ]


def check(apk, entry, so, align, expect_package):
    failures = []
    with zipfile.ZipFile(apk) as archive:
        names = archive.namelist()
        if entry not in names:
            # Same shape as the success path, so the caller never has to guess how many values came
            # back. A missing entry is a failure, not a crash.
            return ["%s is missing from %s" % (entry, apk)], 0, -1
        info = archive.getinfo(entry)
        payload = archive.read(entry)

    with open(apk, "rb") as handle:
        data = handle.read()

    name_len, extra_len, method, data_offset = local_header(data, info.header_offset)
    if method != 0:
        failures.append("%s is deflated (method %d); the loader needs it stored" % (entry, method))
    if data_offset % align:
        failures.append(
            "%s starts at %d, which is %d bytes off a %d-byte boundary%s"
            % (
                entry,
                data_offset,
                data_offset % align,
                align,
                # The common near miss: aligned for 4 KB pages, unusable on a 16 KB device.
                " (looks 4096-aligned, which is the value that fails on 16 KB-page hardware)"
                if data_offset % 4096 == 0
                else "",
            )
        )
    if payload[:4] == b"\x7fELF" and len(payload) > 20:
        machine = struct.unpack_from("<H", payload, 18)[0]
        if machine != AARCH64:
            failures.append("%s is not an aarch64 ELF (e_machine %d)" % (entry, machine))
    if so:
        with open(so, "rb") as handle:
            inserted = handle.read()
        if hashlib.sha256(payload).digest() != hashlib.sha256(inserted).digest():
            failures.append("%s inside the APK is not the file that was inserted" % entry)
        if len(payload) != len(inserted):
            failures.append("%s length %d != %d" % (entry, len(payload), len(inserted)))

    if expect_package:
        failures.extend(check_package(apk, expect_package))

    return failures, data_offset, method


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", required=True)
    parser.add_argument("--entry", default="lib/arm64-v8a/libGame.so")
    parser.add_argument("--so", default="")
    parser.add_argument(
        "--align",
        type=int,
        default=16384,
        help="page size the stored library must be aligned to (default 16384; use 4096 only "
        "for a pre-Android-15 device fleet)",
    )
    parser.add_argument("--expect-package", default="")
    args = parser.parse_args(argv)

    try:
        result = check(args.apk, args.entry, args.so, args.align, args.expect_package)
    except (ValueError, zipfile.BadZipFile, OSError) as error:
        sys.stderr.write("failed: %s\n" % error)
        return 1

    failures, data_offset, method = result
    if failures:
        for failure in failures:
            sys.stderr.write("failed: %s\n" % failure)
        return 1

    print("  %s: stored, offset %d (multiple of %d)" % (args.entry, data_offset, args.align))
    if args.so:
        print("  bytes match the file that was inserted")
    if args.expect_package:
        print("  package %s declared in %s" % (args.expect_package, MANIFEST))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
