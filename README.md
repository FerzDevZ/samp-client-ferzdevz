# samp-client-ferzdevz

Android SA-MP client. Native code (`libsamp.so`, arm64-v8a) builds from source on
Linux, joins SA-MP servers, and runs the GTA San Andreas engine through hooks into
a game library the device already has.

Source: `client/`, forked from [`kuzia15/SAMP-Mobile`](https://github.com/kuzia15/SAMP-Mobile)
branch `GTA-2.11`, then ported to Linux, rebranded and stripped of telemetry.
Every change is listed in [docs/UPSTREAM.md](docs/UPSTREAM.md).

**Bahasa Indonesia: [README.id.md](README.id.md)**

## Status

Everything below was executed on this machine, not assumed.

| Item | State |
|---|---|
| `libsamp.so` arm64-v8a from source | **yes**, 33 MB debug, 85 diagnostics on an incremental build against a budget of 475 |
| Debug APK | **yes**, 35 MB, `com.ferzdevzgta.game`, label `SA-MP FerzDevZ`, versionName `0.5.4` |
| Clean rebuild, no cache | **yes**, 2m08s, diagnostics counted against `client/warn-baseline.txt` instead of hidden |
| Telemetry | **removed**, Firebase, AppLovin, Splunk; APK 43 MB → 37 MB |
| `libsamp.so` builds without Rockstar binary | **yes**, 10s, that is what CI runs |
| Game data | **not in this repo**, the app downloads it from your own host, see [docs/DATA.md](docs/DATA.md) |
| On-device data setup | **yes**, variant pick, SHA-256 verify, resumable download, share log |
| APK in a GitHub Release | **no**, it embeds Rockstar's `libGame.so`, see [docs/LEGAL.md](docs/LEGAL.md) |
| Wrapper rewrite | **in progress**, 20 of 22 files rewritten (3247 lines), 2 derived files left (`GameThread.java`, `input/GamepadInput.java`, 1353 lines), `bin/oswrapper-audit.sh` reports the rest, `bin/wrapper-pins.sh` and `bin/jni-pins.py` guard the names |
| Patch on the phone | **yes**, `bin/patch-termux.sh` with apksigner, no SDK binaries needed |
| Choosing a server | **yes**, `ServerBrowserActivity` writes `SAMP/settings.ini` from `SAMP/servers.txt`, no hand-editing |
| Language | **yes**, Indonesian or English, chosen in the app, stored in `ui_language`, `bin/self-test.sh strings` refuses to let the two resource files drift apart |
| Live server status | **yes**, ping and player count per listed server, one UDP query per row with a 1200 ms timeout, never on the main thread |
| Diagnostics | **yes**, `DiagnosticsActivity` reads the phone: native libraries, the five JNI entry points, data tree, manifest, target, last 20 log lines, copy and share |
| Crash record | **yes**, an uncaught Java exception is appended to `GTA/logcat.txt` as a marked block with a UTC stamp and the app version, rotated at 2 MiB, then shown in Diagnostics |
| Launcher screen | **redesigned**, shows data, server and nickname state before you press Start, `bin/ui-contrast.py` holds the palette above WCAG AA |
| Gamepad | **yes**, the three pad callbacks that `libGame.so` exported but nothing declared are wired, so a controller connects, reconnects after a pause and is listed in Diagnostics, `bin/jni-pins.py` reports 0 unclaimed exports |
| Profile backup | **yes**, Settings exports one zip with `settings.ini` and `servers.txt` and restores it on a new phone, entry names fixed, 512 KiB cap per entry |
| Offline guide | **yes**, `assets/help/help.html` rendered by the system WebView, two languages, no APK size cost |
| Server links | **yes**, `samp://host:port` opens the launcher with that server selected, long press a server to copy its link |
| Voice chat | **yes**, `gui/VoiceChatEnable` switch in Settings asks for the microphone first, and the launcher checks again before starting |
| Screenshots | **yes**, camera button in the game screen saves to `GTA/Screenshots` and opens the share sheet |
| Session marker | **yes**, Diagnostics says when the last session did not close on purpose, which is the only signal a native crash leaves |
| HUD editor | **yes**, the in-game button panel opens a drag editor for the chat box, the button panel and the voice button, saved to `[hud]` in `settings.ini` |
| 0.3.DL model lists | **checker only**, `bin/artconfig.py` validates `artconfig.txt` and writes a manifest; the client cannot draw custom models yet, see [docs/DL.md](docs/DL.md) |
| Changelog | **yes**, [CHANGELOG.md](CHANGELOG.md) and [CHANGELOG.id.md](CHANGELOG.id.md) |

## Getting an installable APK

There is no published APK. An installable one contains Rockstar's `libGame.so`
(8.5 MB) and cannot be redistributed from this repository, so it is built on your
machine from a game APK you own:

```bash
bin/android-build.sh framework        # 1. publishable half -> dist/samp-client-framework.apk (28 MB)
bin/patch-apk.sh --gta-apk GTA.apk \
                 --out dist/samp-client-0.5.0.apk      # 2. add libGame.so, realign, re-sign (35 MB)
adb install -r dist/samp-client-0.5.0.apk              # 3. install
adb push cache/full/. /storage/emulated/0/GTA/         # 4. assets, or the app closes on launch
```

No PC in the loop, patching on the phone itself:

```bash
pkg install openjdk-21 apksigner zip unzip python     # Termux, once
bin/patch-termux.sh --gta-apk ~/storage/downloads/GTA.apk --out ~/samp-client.apk
```

Full flow, measured timings and the four refusal cases: [docs/PATCHER.md](docs/PATCHER.md).

If you want to compile without any game file at all:

```bash
bin/android-build.sh native     # libsamp.so only, 33 MB debug, that is what CI runs
```

## What each command proves

| Command | Proves |
|---|---|
| `bin/android-build.sh clean` | the whole client compiles and packages; inspects the APK instead of trusting gradle's exit code |
| `bin/android-build.sh framework` | the publishable half: same APK with Rockstar's `libGame.so` removed and re-signed |
| `bin/android-build.sh native` | our C++ compiles to a real ARM64 ELF with no Rockstar file present |
| `bin/build-cache.sh …` | the asset tree is complete and matches a SHA-256 manifest |
| `bin/build-cache.sh --verify` | an existing cache is byte-identical to its manifest |
| `bin/patch-apk.sh` | the completed APK installs: both native libs stored, aligned, signature valid |
| `bin/self-test.sh` | manifest parsing, the downloader against a local HTTP server, log rotation, the INI editor, the cache round trip and the patcher refusals, 37 checks (3 skip with a printed reason on a machine without apksigner, built classes or `libGame.so`), no device |

## Layout

```
client/     the client source (1348 files), see client/README.md
bin/        build, blob-fetch and cache gates, see bin/README.md
docs/       architecture, build, data, legal, operations, upstream delta
.github/    CI: compiles libsamp.so, refuses to ship proprietary binaries
dist/       last APK built here + SHA-256, git-ignored
```

## Documentation

English | Indonesian
---|---
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | [docs/id/ARCHITECTURE.md](docs/id/ARCHITECTURE.md)
[docs/BUILD.md](docs/BUILD.md) | [docs/id/BUILD.md](docs/id/BUILD.md)
[docs/DATA.md](docs/DATA.md) | [docs/id/DATA.md](docs/id/DATA.md)
[docs/OPERATIONS.md](docs/OPERATIONS.md) | [docs/id/OPERATIONS.md](docs/id/OPERATIONS.md)
[docs/LEGAL.md](docs/LEGAL.md) | [docs/id/LEGAL.md](docs/id/LEGAL.md)
[docs/UPSTREAM.md](docs/UPSTREAM.md) | [docs/id/UPSTREAM.md](docs/id/UPSTREAM.md)
[docs/OSWRAPPER.md](docs/OSWRAPPER.md) | [docs/id/OSWRAPPER.md](docs/id/OSWRAPPER.md)

## Requirements

JDK 17, Android SDK with `platforms;android-36`, `build-tools;36.0.0`,
`ndk;26.2.11394342`, `cmake;3.22.1`. Details and failure modes in
[docs/BUILD.md](docs/BUILD.md).

## Legal

No Rockstar code and no Rockstar assets are tracked here. `libGame.so`, the BASS
audio library and the game data stay out of git permanently. Grand Theft Auto and
San Andreas are trademarks of Take-Two Interactive; SA-MP is a separate
multiplayer mod. This project is not affiliated with either.
