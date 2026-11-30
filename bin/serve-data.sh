#!/usr/bin/env bash
# Serve the built game cache (manifests + asset tree) over HTTP so DataSetupActivity
# on a phone can download it over the tailnet.
#
#   bin/serve-data.sh                          # cache/, port 8000, tailscale IP or loopback
#   bin/serve-data.sh --dir /srv/cache --port 8080
#   bin/serve-data.sh --bind 100.89.100.22     # listen on one address only
#   bin/serve-data.sh --check-only             # validate the cache, print the URLs, do not listen
#
# Contract the client already speaks, base = http://<bind>:<port>/:
#   manifest   <base>manifest-<variant>.json     variant: full | lite
#   one file   <base><variant>/<path from the manifest>
#
# It does not build anything: bin/build-cache.sh produces cache/manifest-full.json,
# cache/manifest-lite.json, cache/full/ and cache/lite/. This script refuses to listen
# until that cache can honour the contract: a manifest that is not valid JSON, or any
# manifest path with no file under <dir>/<variant>/, fails the run before the socket opens.
#
# Bind address: the first `tailscale ip -4` address, else 127.0.0.1. python3's http.server
# has no authentication and serves every file under --dir, so --bind 0.0.0.0 publishes the
# whole GTA asset tree to every network this host is on; the script warns loudly for that
# and for any address that is neither loopback nor inside the tailnet CGNAT range.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DIR="$ROOT/cache"
PORT=8000
BIND=""
CHECK_ONLY=0

while [ $# -gt 0 ]; do
    case "$1" in
        --dir)
            DIR="${2:-}"
            [ -n "$DIR" ] || { echo "FAIL: --dir needs a path (bin/build-cache.sh writes cache/)" >&2; exit 2; }
            shift 2 ;;
        --port) PORT="${2:-}"; shift 2 ;;
        --bind)
            BIND="${2:-}"
            [ -n "$BIND" ] || { echo "FAIL: --bind needs an address (127.0.0.1, a tailscale IP, or 0.0.0.0)" >&2; exit 2; }
            shift 2 ;;
        --check-only) CHECK_ONLY=1; shift ;;
        -h|--help)
            awk 'NR > 1 { if ($0 !~ /^#/) exit; sub(/^# ?/, ""); print }' "${BASH_SOURCE[0]}"
            exit 0 ;;
        *) echo "unknown argument: $1" >&2; exit 2 ;;
    esac
done

if [ -n "$BIND" ] && [ "$BIND" != "${BIND#-}" ]; then
    echo "FAIL: --bind needs an address, not a flag: $BIND" >&2
    exit 2
fi

case "$PORT" in
    ''|*[!0-9]*) echo "FAIL: --port needs a number" >&2; exit 2 ;;
esac
if [ "$PORT" -lt 1 ] || [ "$PORT" -gt 65535 ]; then
    echo "FAIL: --port out of range: $PORT" >&2
    exit 2
fi

command -v python3 >/dev/null || { echo "FAIL: python3 not found, it is the server and the validator" >&2; exit 1; }

if [ ! -d "$DIR" ]; then
    echo "FAIL: no cache directory: $DIR" >&2
    echo "      build one first: bin/build-cache.sh --apk GTA.apk --obb main.8.com.rockstargames.gtasa.obb --out cache" >&2
    exit 1
fi
DIR="$(cd "$DIR" && pwd)"

# --- bind resolution ---------------------------------------------------------
TS_IP=""
if command -v tailscale >/dev/null; then
    TS_IP="$(tailscale ip -4 2>/dev/null | head -1)"
fi
if [ -z "$BIND" ]; then
    if [ -n "$TS_IP" ]; then
        BIND="$TS_IP"
    else
        BIND=127.0.0.1
    fi
fi

# The address must parse and must belong to this host, or http.server would print the URLs
# and only then die with EADDRNOTAVAIL. Wildcards are exempt: they are not interface addresses.
case "$BIND" in
    0.0.0.0|::|'[::]') ;;
    *)
        LOCAL_ADDRS=""
        if command -v ip >/dev/null; then
            LOCAL_ADDRS="$(ip -o addr show 2>/dev/null \
                | awk '{ for (i = 1; i <= NF; i++) if ($i == "inet" || $i == "inet6") { split($(i+1), p, "/"); print p[1] } }' \
                | tr '\n' ' ')"
        fi
        if ! python3 - "$BIND" "$LOCAL_ADDRS" <<'PY'
import ipaddress, socket, sys

host = sys.argv[1].strip("[]")
local = {a for a in sys.argv[2].split() if a}
numeric = all(ch.isdigit() or ch in ".:" for ch in host) and any(ch.isdigit() for ch in host)

try:
    if numeric:
        targets = {str(ipaddress.ip_address(host))}
    else:
        targets = {info[4][0] for info in socket.getaddrinfo(host, None, type=socket.SOCK_STREAM)}
except (ValueError, OSError) as exc:
    sys.exit(f"FAIL: --bind {sys.argv[1]}: not an address ({exc})")

if local and not (targets & local):
    sys.exit(f"FAIL: --bind {sys.argv[1]} is not on this host ({', '.join(sorted(targets))}). "
             f"Local: {', '.join(sorted(local))}")
PY
        then
            exit 2
        fi
        ;;
esac

is_loopback() {
    case "$1" in
        127.0.0.1|localhost|::1|'[::1]') return 0 ;;
        127.*) return 0 ;;
        *) return 1 ;;
    esac
}

# Tailscale hands out 100.64.0.0/10: 100.64.x.x through 100.127.x.x.
is_tailnet() {
    case "$1" in
        100.*) ;;
        *) return 1 ;;
    esac
    local second="${1#100.}"
    second="${second%%.*}"
    case "$second" in
        ''|*[!0-9]*) return 1 ;;
    esac
    [ "$second" -ge 64 ] && [ "$second" -le 127 ]
}

case "$BIND" in
    0.0.0.0|::|'[::]')
        printf 'WARNING: --bind %s serves %s to every network this host is on, with no\n' "$BIND" "$DIR" >&2
        printf '         authentication. Anything that can reach port %s can download the whole\n' "$PORT" >&2
        printf '         asset tree, and that tree is Rockstar data you do not own the rights to\n' >&2
        printf '         redistribute (docs/LEGAL.md). Prefer 127.0.0.1 or a tailscale address.\n' >&2
        ;;
    *)
        if ! is_loopback "$BIND" && ! is_tailnet "$BIND"; then
            printf 'WARNING: --bind %s is neither loopback nor a tailnet address (100.64.0.0/10).\n' "$BIND" >&2
            printf '         python3 http.server has no authentication: every host that routes to %s\n' "$BIND" >&2
            printf '         can list and download the cache on port %s. Use a tailscale IP unless you\n' "$PORT" >&2
            printf '         really mean to serve this on the LAN.\n' >&2
        fi
        ;;
esac

# --- validation: every manifest path must exist on disk ----------------------
# One variant at a time. Exits 1 on an unreadable manifest, an unsafe path entry, or any
# missing file; prints at most 20 missing paths so a broken cache stays readable.
check_variant() {
    man="$DIR/manifest-$1.json"
    root="$DIR/$1"
    if [ ! -f "$man" ]; then
        echo "FAIL: missing manifest: $man" >&2
        exit 1
    fi
    if [ ! -d "$root" ]; then
        echo "FAIL: missing asset directory: $root (manifest promises files there)" >&2
        exit 1
    fi
    printf '== %s ==\n' "$1"
    python3 - "$man" "$root" <<'PY'
import json, os, sys

man, root = sys.argv[1], sys.argv[2]


def human(n):
    units = ["B", "KiB", "MiB", "GiB", "TiB"]
    value = float(n)
    idx = 0
    while value >= 1024 and idx < len(units) - 1:
        value /= 1024
        idx += 1
    return f"{value:.0f} {units[idx]}" if idx == 0 else f"{value:.1f} {units[idx]}"


def fail(msg):
    print(f"  FAIL: {msg}")
    sys.exit(1)


try:
    with open(man, encoding="utf-8") as fh:
        doc = json.load(fh)
except (OSError, UnicodeDecodeError, json.JSONDecodeError) as exc:
    fail(f"{man}: not valid JSON ({exc})")

if not isinstance(doc, dict):
    fail(f"{man}: top level is {type(doc).__name__}, expected an object")
files = doc.get("files")
if not isinstance(files, list):
    fail(f"{man}: no 'files' list")

missing, unsafe, size_drift = [], [], 0
present = 0
measured = 0
for entry in files:
    if not isinstance(entry, dict) or not isinstance(entry.get("path"), str):
        fail(f"{man}: file entry without a string 'path': {entry!r}")
    rel = entry["path"]
    if not rel or rel.startswith("/") or ".." in rel.split("/") or "\\" in rel:
        unsafe.append(rel)
        continue
    full = os.path.join(root, rel)
    if not os.path.isfile(full):
        missing.append(rel)
        continue
    present += 1
    actual = os.path.getsize(full)
    measured += actual
    declared = entry.get("size")
    if isinstance(declared, int) and declared != actual:
        size_drift += 1
        if size_drift <= 5:
            print(f"  SIZE  {rel}: manifest {declared} bytes, on disk {actual}")

for rel in missing[:20]:
    print(f"  MISSING  {rel}")
if len(missing) > 20:
    print(f"  ... and {len(missing) - 20} more")
for rel in unsafe[:5]:
    print(f"  UNSAFE   {rel!r}: absolute, parent-relative or backslash path")

if unsafe:
    fail(f"{man}: {len(unsafe)} path(s) would escape {root}")
if missing:
    print(f"  {len(missing)} of {len(files)} manifest path(s) have no file under {root}")
    sys.exit(1)

print(f"  {present} files, {human(measured)} ({measured} bytes)")
if doc.get("file_count") not in (None, present):
    print(f"  NOTE: manifest says file_count={doc.get('file_count')}, counted {present}")
if doc.get("total_bytes") not in (None, measured):
    print(f"  NOTE: manifest says total_bytes={doc.get('total_bytes')}, measured {measured}")
if size_drift:
    print(f"  NOTE: {size_drift} file(s) changed size since the manifest was written")
    print("        run: bin/build-cache.sh --out <dir> --verify   (hashes, not just sizes)")
PY
    return $?
}

check_variant full || exit 1
if [ -f "$DIR/manifest-lite.json" ]; then
    check_variant lite || exit 1
else
    echo "== lite =="
    echo "  no manifest-lite.json, only the full variant is served"
fi

# --- advertise what this bind can actually reach -----------------------------
BASE_HOST="$BIND"
case "$BIND" in
    0.0.0.0|::|'[::]')
        if [ -n "$TS_IP" ]; then
            BASE_HOST="$TS_IP"
        else
            BASE_HOST=127.0.0.1
        fi
        ;;
esac
case "$BASE_HOST" in
    *:*) BASE="http://[$BASE_HOST]:$PORT/" ;;
    *)   BASE="http://$BASE_HOST:$PORT/" ;;
esac

printf '\nserving %s\n' "$DIR"
printf 'bound to %s on port %s, no authentication\n\n' "$BIND" "$PORT"
printf 'endpoint for DataSetupActivity:\n  %s\n' "$BASE"
printf 'manifests:\n  %smanifest-full.json\n' "$BASE"
if [ -f "$DIR/manifest-lite.json" ]; then
    printf '  %smanifest-lite.json\n' "$BASE"
fi
printf 'files:\n  %sfull/<path>\n' "$BASE"
if [ -d "$DIR/lite" ]; then
    printf '  %slite/<path>\n' "$BASE"
fi

if [ "$CHECK_ONLY" = "1" ]; then
    printf '\n--check-only: cache honoured the contract, nothing is listening\n'
    exit 0
fi

printf '\nCtrl+C to stop\n'
exec python3 "$ROOT/bin/serve_http.py" --directory "$DIR" --bind "$BIND" --port "$PORT"
