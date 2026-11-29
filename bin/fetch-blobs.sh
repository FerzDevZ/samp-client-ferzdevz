#!/usr/bin/env bash
# Fetch the two binary sets that are deliberately NOT in this repo, from the
# upstream reference tree:
#
#   libGame.so       : Rockstar's game library (copyrighted, not ours to ship)
#   libbass*.so      : BASS audio (un4seen licence forbids redistribution)
#
# Everything else (cpp, java, gradle, resources) is tracked in client/.
#
# Nothing here trusts a branch name. The fetch is pinned to a commit SHA
# (UPSTREAM_REF) and every copied file must match bin/blob-sha256.txt, because a
# branch moves and an upstream account can be re-uploaded. The manifest is the
# authority: files not listed there are not copied, files whose hash is absent or
# wrong make the script remove what it copied and exit 1.
#
# Idempotent: files already present are left alone unless --force is passed.
#
# Usage:
#   bin/fetch-blobs.sh
#   UPSTREAM_REF=<40 hex commit> bin/fetch-blobs.sh --force
#
# Exit codes: 0 blobs fetched and verified, 1 bad ref, bad manifest, hash
# mismatch, or a missing upstream path (nothing is left half-copied).
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CLIENT="$ROOT/client"
UPSTREAM="https://github.com/kuzia15/SAMP-Mobile.git"
MANIFEST="$ROOT/bin/blob-sha256.txt"

# Pinned commit. Captured with:
#   git ls-remote https://github.com/kuzia15/SAMP-Mobile.git refs/heads/GTA-2.11
# A moving branch (GTA-2.11) is what used to be fetched; this SHA freezes the
# tree the hashes in bin/blob-sha256.txt refer to. Bump it on purpose, and refill
# the manifest in the same change.
UPSTREAM_REF="${UPSTREAM_REF:-0a805d4c3d1adbc0baccd02125901f9987cb1ab1}"

FORCE=0

die() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }
log() { printf '  %s\n' "$*"; }
usage() { sed -n '2,/^set -euo pipefail/p' "${BASH_SOURCE[0]}" | sed '$d'; }

for arg in "$@"; do
  case "$arg" in
    --force) FORCE=1 ;;
    -h|--help) usage; exit 0 ;;
    *) die "unknown argument: $arg" ;;
  esac
done

[[ -d "$CLIENT" ]] || die "client/ missing"
[[ -f "$MANIFEST" ]] || die "manifest missing: bin/blob-sha256.txt (it lists the sha256 of every blob)"

BASS_ABIS=(armeabi-v7a arm64-v8a x86 x86_64)

# Every file this script is allowed to copy: client-relative source == destination.
BLOBS=(app/src/main/jniLibs/arm64-v8a/libGame.so)
for abi in "${BASS_ABIS[@]}"; do
  for lib in libbass.so libbass_fx.so libbass_ssl.so; do
    BLOBS+=("app/src/main/cpp/samp/vendor/bass/libs/$abi/$lib")
  done
done

need=0
for rel in "${BLOBS[@]}"; do
  [[ -f "$CLIENT/$rel" ]] || need=1
done

if [[ $need -eq 0 && $FORCE -eq 0 ]]; then
  echo "== blobs already present, nothing to do (use --force to refetch and re-verify) =="
  exit 0
fi

# --- manifest -------------------------------------------------------------
# Read into WANT[<client-relative path>] = <sha256>.
declare -A WANT=()
while IFS= read -r line || [[ -n "$line" ]]; do
  line="${line%%#*}"
  # trim leading/trailing blanks
  line="${line#"${line%%[![:space:]]*}"}"
  line="${line%"${line##*[![:space:]]}"}"
  [[ -z "$line" ]] && continue
  read -r hash path _rest <<<"$line"
  [[ -n "$hash" && -n "$path" ]] || die "unreadable manifest line: '$line' (format: <sha256>  <path>)"
  case "$path" in
    /*|*..*) die "manifest path must be relative to client/ and may not contain ..: $path" ;;
  esac
  WANT["$path"]="$hash"
done <"$MANIFEST"

hash_ok() { [[ "$1" =~ ^[0-9a-f]{64}$ ]]; }

# --- pin ------------------------------------------------------------------
[[ "$UPSTREAM_REF" =~ ^[0-9a-f]{40}$ ]] \
  || die "UPSTREAM_REF must be a full 40-hex commit SHA, got '$UPSTREAM_REF'
  branches move; find a commit with:
    git ls-remote $UPSTREAM refs/heads/GTA-2.11
  then fill bin/blob-sha256.txt for that commit."

TMP="$(mktemp -d)"
INSTALLED=()
on_exit() {
  local rc=$?
  if (( rc != 0 )); then
    for f in ${INSTALLED[@]+"${INSTALLED[@]}"}; do rm -f -- "$f"; done
    if (( ${#INSTALLED[@]} )); then
      printf 'rolled back %d file(s) this run had copied\n' "${#INSTALLED[@]}" >&2
    fi
  fi
  rm -rf "$TMP"
}
trap on_exit EXIT

STAGE="$TMP/stage"
mkdir -p "$STAGE"

echo "== fetching $UPSTREAM at $UPSTREAM_REF"
git init -q "$TMP/ref"
git -C "$TMP/ref" remote add origin "$UPSTREAM"
git -C "$TMP/ref" fetch --depth 1 origin "$UPSTREAM_REF" >/dev/null 2>&1 \
  || die "fetch failed for $UPSTREAM_REF (no network, or the commit is gone upstream)"
git -C "$TMP/ref" checkout -q FETCH_HEAD
got_ref="$(git -C "$TMP/ref" rev-parse HEAD)"
[[ "$got_ref" == "$UPSTREAM_REF" ]] || die "checked out $got_ref, expected $UPSTREAM_REF"
log "pinned commit $UPSTREAM_REF"

# --- stage, hash, then install -------------------------------------------
# Copy into a staging tree first so a hash mismatch never leaves a half-written
# client/ behind. Nothing touches client/ until every file has matched.
for rel in "${BLOBS[@]}"; do
  src="$TMP/ref/$rel"
  if [[ ! -f "$src" ]]; then
    # A path the manifest knows but the pin does not carry: the pin or the
    # manifest is wrong. Either way this is a hard stop, not a skip.
    die "pinned commit does not contain $rel (pin and bin/blob-sha256.txt disagree)"
  fi
  mkdir -p "$STAGE/$(dirname "$rel")"
  cp -p "$src" "$STAGE/$rel"
done

for rel in "${BLOBS[@]}"; do
  want="${WANT[$rel]:-}"
  [[ -n "$want" ]] || die "no sha256 entry for $rel in bin/blob-sha256.txt
  nothing being copied; add the line after reading the file"
  if ! hash_ok "$want"; then
    die "no recorded sha256 for $rel in bin/blob-sha256.txt (found '$want')
  the manifest still holds a placeholder. Compute the hash from the pinned
  commit and put the 64 hex characters there:
    git checkout $UPSTREAM_REF && sha256sum $rel"
  fi
  actual="$(sha256sum -- "$STAGE/$rel")"
  actual="${actual%% *}"
  if [[ "$actual" != "$want" ]]; then
    die "sha256 mismatch for $rel
  manifest: $want
  fetched : $actual
  the upstream tree at $UPSTREAM_REF does not match bin/blob-sha256.txt; not installing anything"
  fi
  log "sha256 ok  $rel"
done

for rel in "${BLOBS[@]}"; do
  install -D -m 0644 "$STAGE/$rel" "$CLIENT/$rel"
  INSTALLED+=("$CLIENT/$rel")
done

# Report anything the pinned tree carries that this script refuses to copy.
for abi in "${BASS_ABIS[@]}"; do
  dir="$TMP/ref/app/src/main/cpp/samp/vendor/bass/libs/$abi"
  [[ -d "$dir" ]] || continue
  for f in "$dir"/*.so; do
    [[ -f "$f" ]] || continue
    rel="app/src/main/cpp/samp/vendor/bass/libs/$abi/$(basename "$f")"
    if [[ -z "${WANT[$rel]:-}" ]]; then
      printf 'WARNING: %s is not in bin/blob-sha256.txt, left uncopied\n' "$rel" >&2
    fi
  done
done

echo
echo "blobs ready and hash-verified ($UPSTREAM_REF)."
echo "NOTE: libGame.so is Rockstar's binary. It stays out of git on purpose:"
echo "      a distributable build must obtain it from the user's own GTA SA"
echo "      install, not from this script."
echo "next: $ROOT/bin/android-build.sh"
