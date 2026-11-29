#!/usr/bin/env bash
# One command on the phone: our framework APK plus your own GTA SA install, nothing else.
#
# This is the entry point for Termux. It resolves the two halves, refuses a framework that is
# older than the source you are looking at, reports which tools are missing, and then hands the
# work to bin/patch-termux.sh, which is the only place that knows how to patch.
#
# Why a separate script exists: bin/patch-apk.sh needs the Android SDK (zipalign, aapt2 are
# x86-64), bin/patch-termux.sh needs none, but until now a phone user had to know which one to
# call and had no way to notice they were patching an APK built before their last change.
#
# The framework APK is the code that ends up in the installed app, so a download is
# treated as untrusted transport: https only unless --allow-http is passed on purpose,
# and the bytes must match a sha256 you were given out of band. No hash, no download.
#
# Usage:
#   bin/build-termux.sh --gta-apk ~/storage/downloads/GTA.apk
#   bin/build-termux.sh --gta-split-dir ~/gta-split --out ~/samp-client.apk
#   bin/build-termux.sh --from-url https://host/samp-client-framework.apk \
#       --sha256 <64 hex> --gta-apk GTA.apk
#   bin/build-termux.sh --sha256 <64 hex> --gta-apk GTA.apk
#   bin/build-termux.sh --check-only
#
# Flags:
#   --framework PATH   framework APK (default: dist/samp-client-framework.apk)
#   --from-url URL     download the framework first when it is not on disk.
#                      https:// only; a plain http:// URL is refused unless
#                      --allow-http is also given, and then it warns loudly.
#   --sha256 HASH      sha256 of the framework APK, 64 hex characters. Required
#                      with --from-url; when given for a file already on disk it
#                      is verified too. FRAMEWORK_SHA256 works as well.
#   --allow-http       permit a plain http:// download. Off by default: this APK
#                      is patched and signed, so an on-path replacement is code
#                      execution on the phone that installs it.
#   --gta-apk PATH     a GTA SA APK you own
#   --gta-split-dir D  a directory holding base.apk + split_config.arm64_v8a.apk
#   --out PATH         where the finished APK goes
#   --force            patch even when the framework is older than the source
#   --check-only       report, change nothing
#
# Environment:
#   SAMP_SRC           source tree to compare against the framework (default: client/app/src/main)
#   FRAMEWORK_SHA256   same as --sha256
#
# Exit codes: 0 built and verified, 1 bad input, stale framework, refused URL or
# failed hash/download verification.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
FRAMEWORK="$ROOT/dist/samp-client-framework.apk"
FROM_URL=""
GTA=""
SPLIT_DIR=""
OUT="$ROOT/dist/samp-client.apk"
FORCE=0
CHECK_ONLY=0
FRAMEWORK_SHA256="${FRAMEWORK_SHA256:-}"
ALLOW_HTTP=0
# SAMP_SRC exists for the staleness test and for building against a copy of the tree.
SRC="${SAMP_SRC:-$ROOT/client/app/src/main}"

die() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }
log() { printf '  %s\n' "$*"; }

sha256_of() { sha256sum -- "$1" | cut -d' ' -f1; }

# Accept only a real digest. A placeholder (all zeroes or all f's) is not a pin,
# it is a shape that passes a regex and checks nothing.
require_sha256_shape() {
  local h="$1"
  [[ "$h" =~ ^[0-9a-fA-F]{64}$ ]] \
    || die "not a sha256 digest: '$h' (need 64 hex characters)"
  case "$h" in
    0000000000000000000000000000000000000000000000000000000000000000|\
    ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff)
      die "that is a placeholder, not a digest of any file: '$h'" ;;
  esac
}

usage() { sed -n '2,/^set -euo pipefail/p' "${BASH_SOURCE[0]}" | sed '$d'; }

while [ $# -gt 0 ]; do
  case "$1" in
    --framework)      FRAMEWORK="${2:-}"; shift 2 ;;
    --from-url)       FROM_URL="${2:-}"; shift 2 ;;
    --sha256)         FRAMEWORK_SHA256="${2:-}"; shift 2 ;;
    --allow-http)     ALLOW_HTTP=1; shift ;;
    --gta-apk|--gta)  GTA="${2:-}"; shift 2 ;;
    --gta-split-dir)  SPLIT_DIR="${2:-}"; shift 2 ;;
    --out)            OUT="${2:-}"; shift 2 ;;
    --force)          FORCE=1; shift ;;
    --check-only)     CHECK_ONLY=1; shift ;;
    -h|--help)        usage; exit 0 ;;
    *) die "unknown argument: $1" ;;
  esac
done

echo "== who needs a pc =="
need=0
for tool in apksigner zip unzip keytool python3; do
  if command -v "$tool" >/dev/null 2>&1; then
    log "$tool present"
  else
    log "$tool MISSING (pkg install openjdk-21 apksigner zip unzip python)"
    need=1
  fi
done
if command -v aapt2 >/dev/null 2>&1; then
  log "aapt2 present, but this path never uses it"
else
  log "aapt2 absent, which is expected on a phone and does not matter here"
fi

echo "== framework =="
if [ -n "$FRAMEWORK_SHA256" ] || { [ ! -f "$FRAMEWORK" ] && [ -n "$FROM_URL" ]; }; then
  command -v sha256sum >/dev/null 2>&1 || die "need sha256sum (coreutils) to verify the framework"
fi
# A downloaded framework is code that gets patched and signed, so the transport is
# treated as hostile: https only unless --allow-http says otherwise, and the bytes
# must match a digest. There is no path here that fetches an APK and does not check it.
if [ ! -f "$FRAMEWORK" ] && [ -n "$FROM_URL" ]; then
  case "$FROM_URL" in
    https://*) ;;
    http://*)
      [ "$ALLOW_HTTP" -eq 1 ] || die "refusing a plain http:// framework URL: $FROM_URL
  this APK is patched and signed, so whoever can answer that request can put their
  own code on the phone that installs it. Use https://, or re-run with --allow-http
  if plain http is genuinely your only transport."
      printf 'WARNING: downloading the framework over plain http: %s\n' "$FROM_URL" >&2
      printf 'WARNING: --allow-http was given; the sha256 check below is now the only guard.\n' >&2
      ;;
    *)
      die "unsupported --from-url scheme: $FROM_URL (need https://)" ;;
  esac
  if [ -z "$FRAMEWORK_SHA256" ]; then
    die "refusing to download the framework without a sha256
  without a digest, an on-path swap is indistinguishable from a real build, and this
  APK is patched and signed before it is installed.
  get the digest from whatever produced the framework:
      sha256sum dist/samp-client-framework.apk
  then pass it, either way:
      bin/build-termux.sh --from-url <https url> --sha256 <64 hex> ...
      FRAMEWORK_SHA256=<64 hex> bin/build-termux.sh --from-url <https url> ..."
  fi
  require_sha256_shape "$FRAMEWORK_SHA256"
  wanted="$(printf '%s' "$FRAMEWORK_SHA256" | tr 'A-F' 'a-f')"
  command -v curl >/dev/null 2>&1 || die "need curl to download the framework"
  mkdir -p "$(dirname "$FRAMEWORK")"
  log "downloading $FROM_URL"
  curl -fL --retry 2 -o "$FRAMEWORK.part" "$FROM_URL" || { rm -f "$FRAMEWORK.part"; die "download failed"; }
  actual="$(sha256_of "$FRAMEWORK.part")"
  if [ "$actual" != "$wanted" ]; then
    rm -f "$FRAMEWORK.part"
    die "framework sha256 mismatch, download deleted
  expected: $wanted
  got     : $actual
  the URL served something other than the framework you pinned; do not install it."
  fi
  log "sha256 ok ($wanted)"
  mv "$FRAMEWORK.part" "$FRAMEWORK"
fi
[ -f "$FRAMEWORK" ] || die "no framework APK at $FRAMEWORK (pass --framework or --from-url)"
# A framework already on disk gets the same check when a digest was supplied.
if [ -n "$FRAMEWORK_SHA256" ]; then
  require_sha256_shape "$FRAMEWORK_SHA256"
  wanted="$(printf '%s' "$FRAMEWORK_SHA256" | tr 'A-F' 'a-f')"
  actual="$(sha256_of "$FRAMEWORK")"
  [ "$actual" = "$wanted" ] || die "framework sha256 mismatch for $FRAMEWORK
  expected: $wanted
  got     : $actual"
  log "sha256 ok ($wanted)"
fi
log "framework: $FRAMEWORK ($(wc -c <"$FRAMEWORK" | tr -d ' ') bytes)"

# A framework built before the last edit ships the old UI with a new library inside, and nothing
# during the patch would notice. Compare content, not clocks: a git checkout rewrites every mtime, so
# a time comparison would call a fresh framework stale right after switching branches.
src-fingerprint() {
  ( cd "$1" && find . -type f \( -name '*.java' -o -name '*.xml' -o -name '*.html' \
      -o -name '*.cpp' -o -name '*.h' -o -name '*.c' -o -name '*.gradle' -o -name '*.kts' \) \
      -not -path './build/*' -print0 | sort -z | xargs -0 sha256sum | sha256sum | cut -d' ' -f1 )
}

if [ "$FORCE" -eq 0 ]; then
  now="$(src-fingerprint "$SRC")"
  if [ -f "$FRAMEWORK.src" ]; then
    built="$(tr -d '[:space:]' <"$FRAMEWORK.src")"
    if [ "$now" != "$built" ]; then
      printf 'FAIL: the source tree changed since this framework was built\n' >&2
      printf '  framework built from %s\n  tree is now        %s\n' "${built:0:16}" "${now:0:16}" >&2
      printf '  build the framework again (bin/android-build.sh framework), or pass --force\n' >&2
      exit 1
    fi
    log "framework was built from this exact source tree (${now:0:16})"
  else
    # No sidecar: an older framework, or one copied without it. Fall back to the clock.
    newest="$(find "$SRC" -type f \( -name '*.java' -o -name '*.xml' -o -name '*.html' -o -name '*.cpp' -o -name '*.h' \) -newer "$FRAMEWORK" -print -quit 2>/dev/null || true)"
    if [ -n "$newest" ]; then
      printf 'FAIL: %s is newer than the framework APK, and it has no .src fingerprint\n' "${newest#$ROOT/}" >&2
      printf '  build the framework again (bin/android-build.sh framework), or pass --force\n' >&2
      exit 1
    fi
    log "framework is newer than every source file (no fingerprint to compare)"
  fi
fi

if [ "$CHECK_ONLY" -eq 1 ]; then
  echo "== inputs =="
  [ -n "$GTA" ] && log "gta apk: $GTA"
  [ -n "$SPLIT_DIR" ] && log "gta split dir: $SPLIT_DIR"
  [ -z "$GTA$SPLIT_DIR" ] && log "no GTA install given yet"
  printf 'ok: %d missing tool(s), pc needed: none\n' "$need"
  exit 0
fi

[ "$need" -eq 0 ] || die "install the missing tools first"

echo "== patch =="
args=(--framework "$FRAMEWORK" --out "$OUT")
[ -n "$GTA" ] && args+=(--gta-apk "$GTA")
[ -n "$SPLIT_DIR" ] && args+=(--gta-split-dir "$SPLIT_DIR")
bash "$ROOT/bin/patch-termux.sh" "${args[@]}"
