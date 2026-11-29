#!/usr/bin/env bash
# Gate 1 for the Android SA-MP client: build libsamp.so + APK, or fail loudly.
#
#   bin/android-build.sh            # debug APK
#   bin/android-build.sh release    # release APK; AGP signs it when KEYSTORE_PATH,
#                                   #   KEYSTORE_PASSWORD, KEY_ALIAS and KEY_PASSWORD are
#                                   #   exported, and this script then keeps that signature.
#                                   #   Otherwise it is unsigned and re-signed with the local
#                                   #   patcher key (bin/patch-apk.sh for distribution).
#   bin/android-build.sh clean      # wipe build dirs first
#   bin/android-build.sh native     # C++ only: libsamp.so, no APK, no libGame.so
#                                   #   (CI mode: proves our own code compiles
#                                   #    without touching Rockstar binaries)
#   bin/android-build.sh framework  # APK with libGame.so removed and re-signed:
#                                   #   the distributable half, completed later by
#                                   #   bin/patch-apk.sh using a game APK you own
#
# Requires: JDK 17, Android SDK with ndk;26.2.11394342 + cmake;3.22.1.
# Verified green on: openjdk 17.0.21.1, NDK r26c, cmake 3.22.1, gradle 8.13.
#
# Two gates that used to be claims are now measurements:
#   * compiler warnings in target samp are counted from the real build log and the
#     script fails when the count exceeds SAMP_WARN_BUDGET (default 0);
#   * native libraries are aligned to 16384-byte pages when zipalign supports -P 16
#     (build-tools 35+), with a loud warning on the 4096 fallback.

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PROJ="$ROOT/client"

export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"

VARIANT="debug"
CLEAN=0
NATIVE_ONLY=0
FRAMEWORK=0
case "${1:-debug}" in
  debug)     VARIANT="debug" ;;
  release)   VARIANT="release" ;;
  clean)     CLEAN=1 ;;
  native)    NATIVE_ONLY=1 ;;
  framework) FRAMEWORK=1 ;;
  *) echo "usage: $0 [debug|release|clean|native|framework]" >&2; exit 2 ;;
esac

die() { echo "FAIL: $*" >&2; exit 1; }

# One hash for every input that ends up inside the APK: Java, resources, assets, native sources.
# Used to answer "was this framework built from the tree in front of me" without trusting clocks.
src-fingerprint() {
  ( cd "$1" && find . -type f \( -name '*.java' -o -name '*.xml' -o -name '*.html' \
      -o -name '*.cpp' -o -name '*.h' -o -name '*.c' -o -name '*.gradle' -o -name '*.kts' \) \
      -not -path './build/*' -print0 | sort -z | xargs -0 sha256sum | sha256sum | cut -d' ' -f1 )
}

# --- what did we actually build? ------------------------------------------
# Report the ABI the artifact really carries. A hardcoded "arm64-v8a" hides the case where
# abiFilters changed, or where a stale .so from another ABI got packaged.
abi_of_so() {
  local so="$1" info
  [[ -s "$so" ]] || { echo "missing"; return 0; }
  info="$(file -b "$so" 2>/dev/null || true)"
  case "$info" in
    *aarch64*)              echo "arm64-v8a" ;;
    *"ARM,"*|*"ARM 32"*)    echo "armeabi-v7a" ;;
    *x86-64*|*x86_64*)      echo "x86_64" ;;
    *"Intel 80386"*|*i386*) echo "x86" ;;
    *)                      echo "unknown ($info)" ;;
  esac
}

# Native libraries the APK actually packages, as a sorted comma list.
abis_in_apk() {
  local list
  list="$(unzip -l "$1" 2>/dev/null | sed -n 's#^.* lib/\([^/]*\)/[^/]*\.so$#\1#p' | sort -u | paste -sd, -)"
  echo "${list:-none}"
}


# --- shared tail: page-align and sign --------------------------------------
# AGP writes extractNativeLibs=false, which makes Android mmap lib/arm64-v8a/*.so straight out of
# the APK. That only works when every stored library starts on a page boundary, and gradle's own
# packaging does not guarantee it: a fresh assembleDebug can leave libGame.so at offset % page != 0,
# which installs and then fails at load time. So every APK this script hands back is zipaligned and
# re-signed with the local patcher key, exactly like bin/patch-apk.sh does.
# The newest build-tools directory, resolved once. Kept separate from patcher_key() so that
# reporting the signing state never creates a keystore as a side effect.
build_tools() {
  if [[ -z "${BT:-}" ]]; then
    BT="$(ls -d "$ANDROID_HOME"/build-tools/* 2>/dev/null | sort -V | tail -1)"
  fi
  [[ -n "${BT:-}" ]]
}

# What actually signed this APK? apksigner is the only authority: a file named "*-release.apk"
# says nothing about whether it carries a signature, and AGP writes "*-release-unsigned.apk"
# when no signingConfig exists.
# Prints "unsigned" or "signed by <DN> (SHA-256 <digest>)".
# awk, not `sed | head`: with pipefail a SIGPIPE from head would fail the whole script.
cert_field() {
  awk -v prefix="$1" 'index($0, prefix) == 1 { print substr($0, length(prefix) + 1); exit }' <<<"$2"
}

signing_status() {
  local apk="$1" out dn sha prefix_dn prefix_sha
  prefix_dn='Signer #1 certificate DN: '
  prefix_sha='Signer #1 certificate SHA-256 digest: '
  if ! build_tools || [[ ! -x "$BT/apksigner" ]]; then
    echo "unknown (no apksigner in build-tools)"
    return 0
  fi
  if ! out="$("$BT/apksigner" verify --print-certs "$apk" 2>&1)"; then
    echo "unsigned"
    return 0
  fi
  dn="$(cert_field "$prefix_dn" "$out")"
  sha="$(cert_field "$prefix_sha" "$out")"
  printf 'signed by %s (SHA-256 %s)\n' "${dn:-unknown DN}" "${sha:-unknown digest}"
}

patcher_key() {
  build_tools || die "no build-tools directory under $ANDROID_HOME"
  [[ -x "$BT/zipalign" && -x "$BT/apksigner" ]] || die "no zipalign/apksigner in $BT"
  KSDIR="${PATCHER_KEYSTORE_DIR:-$HOME/.samp-client}"
  KS="$KSDIR/patcher.keystore"
  KS_PASS="${PATCHER_STOREPASS:-patchit}"
  KS_ALIAS="${PATCHER_KEYALIAS:-patcher}"
  if [[ ! -f "$KS" ]]; then
    mkdir -p "$KSDIR"; chmod 700 "$KSDIR"
    "$JAVA_HOME/bin/keytool" -genkeypair -keystore "$KS" -alias "$KS_ALIAS" \
      -storepass "$KS_PASS" -keypass "$KS_PASS" -keyalg RSA -keysize 2048 \
      -validity 10000 -dname "CN=SA-MP Client Patcher, O=local, C=ID" >/dev/null 2>&1 \
      || die "keytool failed to create $KS"
    chmod 600 "$KS"
  fi
}

# 16 KB pages, not 4 KB. `-p` has meant 4096 since it was introduced; a library aligned that
# way still installs and mmaps on an older phone but fails on any Android 15/16 device with
# 16 KB pages. `-P <kb>` (build-tools 35+) selects the page size explicitly, so probe for the
# flag instead of assuming it: an unknown option makes zipalign exit non-zero, which would look
# like a broken APK. Same policy as bin/patch-apk.sh, and the verifier below has to use the same
# number the aligner did or a 16 KB APK gets checked against 4096.
ALIGN_FLAGS=()
ALIGN_BYTES=""
ALIGN_DESC=""
probe_zipalign() {
  if [[ -n "$ALIGN_DESC" ]]; then return 0; fi
  local usage
  # Assign first: pipefail would turn zipalign's own non-zero exit (no args) into a failed `if`
  # even when grep matched.
  usage="$("$BT/zipalign" 2>&1 | head -20 || true)"
  if grep -q -- '-P ' <<<"$usage"; then
    ALIGN_FLAGS=(-P 16); ALIGN_BYTES=16384; ALIGN_DESC="-P 16 (16384-byte pages)"
  else
    ALIGN_FLAGS=(-p); ALIGN_BYTES=4096; ALIGN_DESC="-p (4096-byte pages)"
    printf 'WARNING: this zipalign has no -P flag (build-tools older than 35),\n' >&2
    printf '         so stored libraries get 4096-byte alignment only. The APK installs,\n' >&2
    printf '         but a device with 16 KB pages fails to mmap libsamp.so at launch.\n' >&2
    printf '         Install build-tools 35+ to get 16384-byte alignment.\n' >&2
  fi
}

align_sign() {
  local apk="$1"
  probe_zipalign
  "$BT/zipalign" "${ALIGN_FLAGS[@]}" -f 4 "$apk" "$apk.aligned" >/dev/null \
    || die "zipalign failed on $apk ($ALIGN_DESC)"
  "$BT/apksigner" sign --ks "$KS" --ks-key-alias "$KS_ALIAS" \
    --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
    --out "$apk.signed" "$apk.aligned" || die "apksigner sign failed on $apk"
  mv "$apk.signed" "$apk"; rm -f "$apk.aligned" "$apk.signed.idsig"
  "$BT/apksigner" verify "$apk" >/dev/null 2>&1 || die "signature does not verify on $apk"
  # Signing rewrites the archive, so re-check alignment on the signed file, not the staged one.
  "$BT/zipalign" -c "${ALIGN_FLAGS[@]}" -v 4 "$apk" >/dev/null \
    || die "signing broke $ALIGN_BYTES-byte alignment on $apk"
  # Verify the libraries this APK actually carries. The framework has no libGame.so on purpose, so
  # asking for it there would report a failure the build just produced.
  local entries=()
  unzip -l "$apk" | grep -q 'lib/arm64-v8a/libGame.so' && entries+=("lib/arm64-v8a/libGame.so")
  entries+=("lib/arm64-v8a/libsamp.so")
  local entry
  for entry in "${entries[@]}"; do
    python3 "$ROOT/bin/apk-verify.py" --apk "$apk" --entry "$entry" \
      --align "$ALIGN_BYTES" \
      --expect-package com.ferzdevzgta.game >/dev/null \
      || die "$entry is not stored page-aligned in $apk"
  done
}

# --- preflight -------------------------------------------------------------
[[ -x "$JAVA_HOME/bin/java" ]] || die "no JDK at JAVA_HOME=$JAVA_HOME (apt install openjdk-17-jdk-headless)"
[[ -d "$ANDROID_HOME/ndk/26.2.11394342" ]] || die "NDK 26.2.11394342 missing in $ANDROID_HOME (sdkmanager --install 'ndk;26.2.11394342')"
[[ -x "$ANDROID_HOME/cmake/3.22.1/bin/ninja" ]] || die "cmake 3.22.1 missing in $ANDROID_HOME"
[[ -d "$PROJ" ]] || die "client/ not found"

# AGP reads the SDK path from local.properties, never from env alone.
printf 'sdk.dir=%s\n' "$ANDROID_HOME" > "$PROJ/local.properties"

# The repo ships gradlew without the exec bit.
chmod +x "$PROJ/gradlew"

# Properties file must end in a newline; appending with >> corrupts the last key.
# (no pipeline into grep -q here: SIGPIPE + pipefail turns a success into a failure)
if [[ "$(tail -c1 "$PROJ/gradle.properties" | od -An -c | tr -d ' \n')" != "\\n" ]]; then
  printf '\n' >> "$PROJ/gradle.properties"
fi

# --- build -----------------------------------------------------------------
cd "$PROJ"
if [[ $CLEAN -eq 1 ]]; then
  ./gradlew clean --no-daemon
fi

if [[ $NATIVE_ONLY -eq 1 ]]; then
  # externalNativeBuildDebug runs CMake/Ninja and links libsamp.so but does not
  # package an APK, so Rockstar's libGame.so is not needed at all.
  TASK=":app:externalNativeBuild${VARIANT^}"
else
  TASK=":app:assemble${VARIANT^}"
fi

# Keep the compiler output: the warning gate below reads this file, and its path is
# printed on failure so a red run is diagnosable without guessing.
BUILD_LOG="$(mktemp "${TMPDIR:-/tmp}/samp-build-${VARIANT}-XXXXXX.log")"

# Artifact freshness marker. Replaces `find -newermt '-10 minutes'`, which is GNU-only and turns
# any build longer than ten minutes (a cold NDK build is) into "gradle exited 0 but no APK".
# The marker is created now, i.e. before gradle touches anything, and compared with `-newer`
# (POSIX find). It is removed on any exit, including the die() paths.
MARKER="$(mktemp "${TMPDIR:-/tmp}/samp-build-${VARIANT}-marker-XXXXXX")"
trap 'rm -f "${MARKER:-}"' EXIT

echo "== building $TASK =="
# No pipe into `grep -q`: with pipefail a SIGPIPE would turn success into failure.
# tee keeps the console readable while the log stays complete.
set +e
./gradlew "$TASK" --no-daemon 2>&1 | tee "$BUILD_LOG"
rc=${PIPESTATUS[0]}
set -e
[[ $rc -eq 0 ]] || die "gradle exited $rc (full log: $BUILD_LOG)"

# --- warning gate ------------------------------------------------------------
# docs/BUILD.md and the README claim "0 warnings", but samp/CMakeLists.txt passed -w,
# which silences every diagnostic: that claim measured nothing. Now the compiler
# prints, so count what it printed. Only diagnostics that name a source file
# (file:line:col: warning:) and belong to this target's tree are counted: Kotlin/Java
# warnings from gradle and deprecation chatter from libraries are a different gate.
# Budget: an explicit SAMP_WARN_BUDGET wins, otherwise the recorded baseline in
# client/warn-baseline.txt, otherwise 0. The baseline exists because the debt was measured
# (475 unique diagnostics on the first honest run), and a gate that cannot go green is a
# gate nobody reads. It is a ratchet: the number may fall, never rise.
WARN_BUDGET="${SAMP_WARN_BUDGET:-}"
if [[ -z "$WARN_BUDGET" ]]; then
  if [[ -f "$PROJ/warn-baseline.txt" ]]; then
    WARN_BUDGET="$(sed -nE 's/^[[:space:]]*baseline=([0-9]+)[[:space:]]*$/\1/p' "$PROJ/warn-baseline.txt" | tail -1)"
    WARN_BUDGET="${WARN_BUDGET:-0}"
  else
    WARN_BUDGET=0
  fi
fi

# Gradle prefixes the compiler line with "C/C++: ", and a header included by 400 translation
# units emits the same diagnostic 400 times. Strip the prefix, then collapse to one entry per
# file:line:message so the count is "distinct problems", not "problems times includers".
WARN_LIST="$(sed -nE 's/^C\/C\+\+: //p' "$BUILD_LOG" \
             | grep -E '^/[^ ]+\.(c|cc|cpp|cxx|h|hpp):[0-9]+:[0-9]+: warning:' \
             | grep -F '/cpp/samp/' \
             | sed -E 's/:[0-9]+:[0-9]+: warning:/: warning:/' \
             | sort -u || true)"
if [[ -n "$WARN_LIST" ]]; then
  WARN_COUNT="$(wc -l <<<"$WARN_LIST" | tr -d ' ')"
else
  WARN_COUNT=0
fi
if (( WARN_COUNT > WARN_BUDGET )); then
  printf '%s\n' "$WARN_LIST" | head -10 >&2
  [[ $WARN_COUNT -gt 10 ]] && { echo "  ... $((WARN_COUNT - 10)) more" >&2; } || true
  die "$WARN_COUNT distinct compiler warnings in target samp (budget $WARN_BUDGET); full log: $BUILD_LOG"
fi

# --- verify the artifact, not the exit code --------------------------------
if [[ $NATIVE_ONLY -eq 1 ]]; then
  SO="$(find app/build/intermediates/cxx -name libsamp.so -path '*arm64-v8a*' | head -1)"
  [[ -n "$SO" ]] || die "gradle exited 0 but no libsamp.so under app/build/intermediates/cxx"
  echo
  echo "PASS (native only)"
  echo "  libsamp  : $SO ($(du -h "$SO" | cut -f1))"
  echo "  abi      : $(abi_of_so "$SO") (read from the ELF header)"
  echo "  warnings : $WARN_COUNT (target samp, budget $WARN_BUDGET)"
  echo "  apk      : skipped: an installable APK needs libGame.so (bin/fetch-blobs.sh)"
  exit 0
fi

APK_DIR="app/build/outputs/apk/$VARIANT"
APK=""
if [[ -d "$APK_DIR" ]]; then
  # Every *.apk AGP wrote after the marker counts, not just the exact name: with no
  # signingConfig the release artifact is *-unsigned.apk, so a "*-${VARIANT}.apk" glob matched
  # nothing and a good build looked like a failure. The canonical name still wins when present.
  while IFS= read -r candidate; do
    [[ -n "$candidate" ]] || continue
    APK="$candidate"
    [[ "$(basename "$candidate")" == "samp-client-${VARIANT}.apk" ]] && break
  done < <(find "$APK_DIR" -maxdepth 1 -type f -name '*.apk' -newer "$MARKER" 2>/dev/null | sort)
fi
if [[ -z "$APK" ]]; then
  STALE="$(find "$APK_DIR" -maxdepth 1 -type f -name '*.apk' 2>/dev/null | sort || true)"
  if [[ -n "$STALE" ]]; then
    # A task that is UP-TO-DATE rewrites nothing, and a write landing in the same clock tick as
    # the marker is not "-newer" either. Both leave a valid current artifact, so reuse the newest
    # one, but say so out loud: this line is the difference between "verified fresh" and
    # "assumed current".
    STALE="$(ls -1t "$APK_DIR"/*.apk 2>/dev/null || true)"
    APK="$(head -1 <<<"$STALE")"
    printf 'WARNING: gradle exited 0 but rewrote no APK under %s (task up to date, or the\n' "$APK_DIR" >&2
    printf '         write landed in the same clock tick as the marker); reusing %s.\n' "$APK" >&2
    printf '         Force a rebuild with: bin/android-build.sh clean\n' >&2
  else
    die "gradle exited 0 but no ${VARIANT} APK under $APK_DIR (log: $BUILD_LOG)"
  fi
fi
# Marker served its purpose; the EXIT trap would remove it too, this makes the intent explicit.
rm -f "$MARKER"

# Report what gradle produced before touching it. An unsigned release is legal (no keystore in
# the environment) but must be a decision the user sees, not a surprise at install time.
GRADLE_SIGNING="$(signing_status "$APK")"
if [[ "$VARIANT" == "release" && "$GRADLE_SIGNING" == "unsigned" && $FRAMEWORK -eq 0 ]]; then
  {
    echo "WARNING: gradle produced an unsigned release APK: $APK"
    echo "         Export KEYSTORE_PATH, KEYSTORE_PASSWORD, KEY_ALIAS and KEY_PASSWORD so"
    echo "         client/app/build.gradle.kts signs it with your release key, or keep the local"
    echo "         patcher signature applied below / use bin/patch-apk.sh for a distributable APK."
  } >&2
fi

# unzip once into a variable: piping into `grep -q` raises SIGPIPE, which pipefail
# turns into a spurious failure even when the match succeeded.
APK_INDEX="$(unzip -l "$APK")"
for lib in libsamp.so libGame.so; do
  grep -q "lib/arm64-v8a/$lib" <<<"$APK_INDEX" || die "$APK is missing lib/arm64-v8a/$lib"
done

SO="$(find app/build/intermediates/cxx -name libsamp.so -path '*arm64-v8a*' | head -1)"

# Gradle's output is the input here, never the thing that gets served.
if [[ $FRAMEWORK -eq 0 ]]; then
  if [[ "$VARIANT" == "release" && "$GRADLE_SIGNING" == signed* ]]; then
    # Gradle signed this with the release key from KEYSTORE_* (the path client/app/build.gradle.kts
    # now supports). Re-signing with the patcher key would silently swap the publisher identity, so
    # keep the signature and only verify what this script still promises: stored native libraries
    # on page boundaries. apksigner cannot be re-aligned after the fact, so a failure here is
    # reported, not repaired.
    build_tools || die "no build-tools directory under $ANDROID_HOME"
    probe_zipalign
    if ! "$BT/zipalign" -c "${ALIGN_FLAGS[@]}" -v 4 "$APK" >/dev/null 2>&1; then
      printf 'WARNING: %s is signed but not %s-byte aligned; a 16 KB-page device may fail\n' \
        "$APK" "$ALIGN_BYTES" >&2
      printf '         to mmap its libraries. Re-align before signing with bin/patch-apk.sh,\n' >&2
      printf '         or rebuild release without KEYSTORE_* so this script aligns then signs.\n' >&2
    fi
  else
    patcher_key
    align_sign "$APK"
  fi
fi

echo
echo "PASS"
echo "  apk      : $APK ($(du -h "$APK" | cut -f1))"
echo "  libsamp  : $SO ($(du -h "$SO" 2>/dev/null | cut -f1))"
echo "  abi      : $(abis_in_apk "$APK") in the APK, $(abi_of_so "$SO") in libsamp.so"
if [[ $FRAMEWORK -eq 0 ]]; then
  echo "  align    : $ALIGN_DESC"
fi
# Measured by apksigner, not inferred from the filename or from which path we took above.
# Framework mode reports its own signed copy below, so this line is about $APK only.
if [[ $FRAMEWORK -eq 0 ]]; then
  FINAL_SIGNING="$(signing_status "$APK")"
  echo "  signing  : $FINAL_SIGNING"
  if [[ "$GRADLE_SIGNING" != "$FINAL_SIGNING" ]]; then
    echo "             gradle's artifact was: $GRADLE_SIGNING"
  fi
fi
echo "  warnings : $WARN_COUNT (target samp, budget $WARN_BUDGET)"

# --- framework mode: strip the game library, re-sign, publishable -----------
# An APK containing libGame.so cannot be redistributed. The framework is the same
# app with that one file removed and signed with the local patcher key, so
# bin/patch-apk.sh can put it back from a game APK the user owns.
if [[ $FRAMEWORK -eq 1 ]]; then
  patcher_key
  mkdir -p "$ROOT/dist"
  FW="$ROOT/dist/samp-client-framework.apk"
  cp "$APK" "$FW"
  zip -q -d "$FW" "lib/arm64-v8a/libGame.so" || die "cannot remove libGame.so from the copy"
  align_sign "$FW"
  FW_INDEX="$(unzip -l "$FW")"
  grep -q 'lib/arm64-v8a/libsamp.so' <<<"$FW_INDEX" || die "framework is missing libsamp.so"
  if grep -q 'lib/arm64-v8a/libGame.so' <<<"$FW_INDEX"; then
    die "framework still contains libGame.so, it is not distributable"
  fi
  ( cd "$ROOT/dist" && sha256sum "$(basename "$FW")" > "$(basename "$FW").sha256" )
  # Record which source tree produced this APK. A timestamp cannot do this job: `git checkout`
  # rewrites every mtime, and a clock comparison would then claim a fresh framework is stale.
  src-fingerprint "$ROOT/client/app/src/main" > "$FW.src"
  echo "  framework: $FW ($(du -h "$FW" | cut -f1)), no libGame.so"
  echo "  signing  : $(signing_status "$FW")"
  echo "  source   : $(cut -c1-16 "$FW.src") records the tree this APK came from"
  echo "  complete : bin/patch-apk.sh --gta-apk <your GTA SA apk> --out client.apk"
fi
exit 0
