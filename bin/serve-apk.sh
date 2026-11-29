#!/usr/bin/env bash
# Serve the newest built APK over HTTP so a phone on the same Tailscale tailnet can install it.
#
#   bin/serve-apk.sh                 # newest APK, port 8000, bound to loopback or the first tailscale IP
#   bin/serve-apk.sh --port 8080 --apk path/to/app.apk
#   bin/serve-apk.sh --bind 100.85.1.2   # listen on one address only
#   bin/serve-apk.sh --dir-only      # stage the files and print the URLs, do not listen
#
# What it does NOT do: it does not build, sign or patch anything. Point it at an APK you
# already have, and remember that an APK containing libGame.so is for your own devices only.
#
# Bind address: 127.0.0.1 unless this machine has a tailscale address, in which case the
# first one is used so the phone can reach it. python3's http.server has no authentication
# and this serves the whole staging directory, so --bind 0.0.0.0 publishes it to every
# network the host is on; the script warns loudly when you ask for that.
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PORT=8000
APK=""
DIR_ONLY=0
BIND=""

while [ $# -gt 0 ]; do
    case "$1" in
        --port) PORT="${2:-}"; shift 2 ;;
        --apk)  APK="${2:-}"; shift 2 ;;
        --bind)
            BIND="${2:-}"
            [ -n "$BIND" ] || { echo "FAIL: --bind needs an address (127.0.0.1, a tailscale IP, or 0.0.0.0)" >&2; exit 2; }
            shift 2 ;;
        --dir-only) DIR_ONLY=1; shift ;;
        -h|--help)
            sed -n '2,15p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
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

# Newest APK across the build output and dist/, unless one was named.
if [ -z "$APK" ]; then
    APK="$(find "$ROOT/client/app/build/outputs/apk" "$ROOT/dist" -name '*.apk' -type f -printf '%T@ %p\n' 2>/dev/null \
        | sort -rn | head -1 | cut -d' ' -f2-)"
fi
if [ -z "$APK" ] || [ ! -f "$APK" ]; then
    echo "FAIL: no APK found. Build one first: bin/android-build.sh debug" >&2
    exit 1
fi

STAGE="$HOME/samp-download"
mkdir -p "$STAGE"
NAME="$(basename "$APK")"
cp -f "$APK" "$STAGE/$NAME"
(cd "$STAGE" && sha256sum "$NAME" > "$NAME.sha256")

SIZE_BYTES="$(stat -c %s "$STAGE/$NAME")"
SIZE_HUMAN="$(awk -v b="$SIZE_BYTES" 'BEGIN { printf "%.1f MB", b / 1048576 }')"
SHA="$(cut -d' ' -f1 "$STAGE/$NAME.sha256")"

# Every address the phone could reach, Tailscale first because it works away from the house.
TS_IPS=()
while read -r ip; do
    [ -n "$ip" ] && TS_IPS+=("$ip")
done < <(tailscale ip 2>/dev/null)
ADDRESSES=("${TS_IPS[@]}")
if command -v hostname >/dev/null; then
    while read -r ip; do
        case "$ip" in
            ''|127.*|100.*) continue ;;
        esac
        ADDRESSES+=("$ip")
    done < <(hostname -I 2>/dev/null | tr ' ' '\n')
fi

# Bind to loopback unless there is a tailnet address to reach from the phone. A wildcard
# bind is opt-in only: python3's http.server has no auth and this publishes the whole
# staging directory, including any APK that embeds libGame.so.
if [ -z "$BIND" ]; then
    if [ "${#TS_IPS[@]}" -gt 0 ]; then
        BIND="${TS_IPS[0]}"
    else
        BIND=127.0.0.1
    fi
fi

case "$BIND" in
    0.0.0.0|::|'[::]')
        printf 'WARNING: --bind %s serves %s to every network this host is on, with no\n' "$BIND" "$STAGE" >&2
        printf '         authentication. Anything that can reach port %s can download these APKs,\n' "$PORT" >&2
        printf '         and an APK embedding libGame.so is for your own devices only (docs/LEGAL.md).\n' >&2
        printf '         Prefer --bind 127.0.0.1 or a tailscale address.\n' >&2
        ;;
esac

# Only advertise addresses this bind actually accepts. Printing the LAN IPs while bound to
# loopback sends the phone at a port nothing is listening on.
URLS=()
case "$BIND" in
    0.0.0.0|::|'[::]')
        URLS=("${ADDRESSES[@]}")
        [ "${#URLS[@]}" -gt 0 ] || URLS=(127.0.0.1)
        ;;
    127.0.0.1|localhost|::1) URLS=(127.0.0.1) ;;
    *) URLS=("$BIND") ;;
esac

printf 'staged  %s\n' "$STAGE/$NAME"
printf 'size    %s bytes (%s)\n' "$SIZE_BYTES" "$SIZE_HUMAN"
printf 'sha256  %s\n\n' "$SHA"
printf 'download from the phone (bound to %s):\n' "$BIND"
for ip in "${URLS[@]}"; do
    case "$ip" in
        *:*) printf '  http://[%s]:%s/%s\n' "$ip" "$PORT" "$NAME" ;;
        *)   printf '  http://%s:%s/%s\n' "$ip" "$PORT" "$NAME" ;;
    esac
done
printf '\nverify after download (Termux):\n'
printf '  sha256sum ~/storage/downloads/%s\n  # must print %s\n' "$NAME" "$SHA"

if [ "$DIR_ONLY" = "1" ]; then
    printf '\n--dir-only: nothing is listening. Files are in %s\n' "$STAGE"
    exit 0
fi

printf '\nserving %s on port %s, bound to %s, Ctrl+C to stop\n' "$STAGE" "$PORT" "$BIND"
exec python3 -m http.server "$PORT" --bind "$BIND" --directory "$STAGE"
