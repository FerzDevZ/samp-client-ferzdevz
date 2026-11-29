# Game data

The client renders GTA San Andreas. The assets are Rockstar's, so they are not in
this repo and cannot be downloaded from it. Every player supplies them from a copy
they already own; this repo ships the client that reads them and the tool that
normalises them.

## Where the client reads from

| Path | Contents |
|---|---|
| `/storage/emulated/0/GTA/` | the asset tree |
| `/storage/emulated/0/GTA/SAMP/` | `settings.ini`, `fonts/`, logs |

Hardcoded in `client/app/src/main/cpp/samp/main.cpp:36` and
`client/app/src/main/cpp/samp/game/hooks.cpp:1385`. There is no setting for it.

## Getting the assets legitimately

From a purchased install:

```bash
adb shell pm path com.rockstargames.gtasa                 # the split APKs
adb pull /sdcard/Android/obb/com.rockstargames.gtasa/ ./obb/
```

From a single APK + OBB pair you dumped yourself, same thing: you need the two
files, not a download link.

## Normalising them

```bash
bin/build-cache.sh --apk GTA.apk --obb main.8.com.rockstargames.gtasa.obb --out cache
bin/build-cache.sh --out cache --verify
adb push cache/full/. /storage/emulated/0/GTA/
```

Inputs it accepts: `--apk` (assets are read from `assets/`), `--obb` (the
expansion file), or `--dir` (an already-extracted tree).

## Texture databases (`texdb/`)

`texdb/` holds the compiled texture databases the client draws from: one
directory per database, each with its entries already converted to a GPU encoding
at build time.

`CGame::InitialiseRenderWare` loads seven of them, in this order
(`client/app/src/main/cpp/samp/game/game.cpp:772`):

| Database | Requested format |
|---|---|
| `samp` | `DF_Default` |
| `mobile` | `DF_Default` |
| `txd` | `DF_Default` |
| `gta3` | `DF_Default` |
| `gta_int` | `DF_Default` |
| `player` | `DF_PVR` |
| `menu` | `DF_PVR` |

`texdb/cutscene/` also has to be there: the crash log described below shows it
loading, and `bin/data-check.py:64` requires it, so an install needs eight
directories.

`TextureDatabaseFormat` (`client/app/src/main/cpp/samp/game/Textures/TextureDatabase.h:18`)
lists the compiled encodings: `unc` (raw), `dxt`, `360`, `ps3`, `pvr`, `etc`.
`DF_PVR` is a request, not a guarantee: the engine falls back across encodings and
opens whichever thumbs file the phone can decode.

So each database is a directory holding one thumbs file per encoding, named after
the directory:

```
texdb/<db>/<db>.unc.tmb    raw, no compression
texdb/<db>/<db>.dxt.tmb    DXT
texdb/<db>/<db>.pvr.tmb    PVRTC
texdb/<db>/<db>.etc.tmb    ETC
```

The scheme is mirrored from the engine in
`client/app/src/main/cpp/samp/game/Textures/TextureDatabase.cpp:12`; the `src/`
directory beside it holds loose PNGs the engine can fall back on. `texdb/` is not
optional and is not a cache the client rebuilds — a tree without it is incomplete,
however healthy the rest looks.

### When a database is missing

Up to `0.5.0` the loads ran with no existence check: a database directory with no
thumbs file reached `TextureDatabaseRuntime::SortEntries` with nothing to sort and
the client died there. That is the shape of the crash reported from a phone with an
incomplete tree — `samp`, `mobile`, `txd`, `gta3`, `gta_int` and `cutscene` loaded,
`texdb/player/player.dxt.tmb` was absent, and the process took a `SIGSEGV` at
`0xee6` inside `TextureDatabaseRuntime::SortEntries`. The loading screen gives no
hint that a directory is missing; the only signal is the crash address.

`0.5.1` adds the guard. `IsTextureDatabasePresent` (`game.cpp:741`) probes
`texdb/<db>/<db>.pvr.tmb`, `.etc.tmb`, `.dxt.tmb`, `.unc.tmb` and `.tmb`, and
`LoadTextureDatabaseIfPresent` (`game.cpp:755`) skips the load when none of them
exists, logging one line:

```
TextureDB player missing, skipped
```

The client then boots and the textures that database holds never appear. A skipped
`player` database means no ped textures rather than a second crash, so "it starts
but the peds are untextured" is the post-`0.5.1` symptom of the same missing
directory.

Both variants carry the same `texdb/`; `bin/build-cache.sh` only strips `audio/`
and `movies/` (`bin/build-cache.sh:126`), so `lite` never explains a missing
database.

### Checking a tree with `bin/data-check.py`

```bash
bin/data-check.py --root /storage/emulated/0/GTA --variant lite
bin/data-check.py --root cache/full --variant full --json
```

| Flag | Meaning |
|---|---|
| `--root <dir>` | the tree to inspect; default `/storage/emulated/0/GTA` |
| `--variant full\|lite` | `full` also requires the audio banks, `lite` does not; default `full` |
| `--json` | a machine-readable document on stdout instead of the table |

For each `texdb/<db>/` it needs at least one `<db>.*.tmb`, which matches what the
client itself probes, and it names every absent or empty file it found:

```
data-check: /storage/emulated/0/GTA (variant lite)

GROUP                STATUS      FILES         SIZE
---------------------------------------------------
SAMP/                OK             12       1.8 MB
...
texdb/samp           OK              1       2.4 MB
...
texdb/player         EMPTY           0          0 B
...

MISSING (0)
  none

EMPTY (1)
  /storage/emulated/0/GTA/texdb/player/player.*.tmb  (no .tmb file in texdb/player)

verdict: NOT READY (texdb/player/player.*.tmb empty)
```

The counts and sizes are whatever the tree holds; only the columns and the two
list headings are fixed.

| Exit | Meaning |
|---|---|
| `0` | `READY`, or `READY (audio disabled)` for a `lite` tree |
| `1` | `NOT READY`: something required is absent or empty, each item named |
| `2` | the check could not run: bad arguments, or `--root` does not exist / is not a directory |

It answers the question the crash log cannot: whether `texdb/player/` was never in
the tree at all, or is there and empty. Run it on the cache before `adb push` and
on the phone's tree after, and let the exit code decide in scripts; `--json` gives
`root`, `variant`, `ready`, `verdict`, `groups`, `totals` and `warnings` for
anything that has to parse the result.

## full and lite

| Variant | Contents | Rough size | Trade-off |
|---|---|---|---|
| `full` | everything: radio audio, cutscene movies, textures, models | ~1.5–2.5 GB | radio works, cutscenes play |
| `lite` | `audio/` and `movies/` removed | ~0.4–0.9 GB | no radio, no cutscenes; needs a client built with the audio guard (see below) |

Both sizes are community ballpark, no GTA SA install exists on the machine this
was written on, so they were not measured here. The tool prints the real numbers
for your files and writes them into the manifests.

Stripping is a size change, not a licensing change. `lite` is exactly as much
Rockstar's data as `full` is.

### Audio guard (why `lite` needs a current build)

Without `audio/`, the engine's audio hardware init and the per-ped weapon audio
entity still run, and older builds crashed there: `SIGSEGV` at `0x28` inside
`CAEMP3BankLoader::LoadSoundBank`, reached from
`CAEPedWeaponAudioEntity::Initialise` during `CGame::Initialise`. The client now
probes the audio bank directory at startup and, when it is missing, skips
`CAudioEngine::Initialise`, `CAEAudioHardware::Initialise`,
`CAEPedWeaponAudioEntity::Initialise` and `CAEMP3BankLoader::LoadSoundBank`, so a
`lite` install boots with no sound instead of dying on the loading screen.

`SAMP/settings.ini` carries the switch:

```ini
[client]
audio = 1        ; 0 forces the audio subsystem off even with a full install
```

Set it to `0` if a phone hangs while opening the audio device.

`audio/` is optional for `lite` and mandatory for `full` in `bin/data-check.py`.
The tree may spell it either way: the client probes `audio`, `AUDIO`, `audio/sfx`
and `AUDIO/SFX` (`client/app/src/main/cpp/samp/settings.cpp:19`). When none of
those exists it writes two lines to the log, in this order:

```
Audio data not found under /storage/emulated/0/GTA/, audio disabled
Audio guard: disabled
```

`Audio guard: disabled` in a `lite` install is the expected outcome, not a fault:
the rest of the game runs, only radio and ped weapon sounds are gone. The same
line appears on a `full` install where `[client] audio = 0`.

## Manifests

Every build writes `manifest-full.json` and `manifest-lite.json`:

```json
{
 "variant": "lite",
 "target_path": "/storage/emulated/0/GTA/",
 "file_count": 1187,
 "total_bytes": 812345678,
 "files": [{"path": "models/gta3.img", "size": 1234567, "sha256": "…"}]
}
```

`--verify` recomputes size and SHA-256 for every entry and names each file that
does not match:

```
== verifying lite ==
  CORRUPT  data/handling.cfg
FAIL: lite: 1 file(s) do not match the manifest
```

That is the point: a manifest can be shared, the bytes behind it cannot. Send
someone `manifest-lite.json` and their cache can be proven identical without
transferring a single Rockstar file.

## Downloading it in the app

The upstream `DownloaderActivity` used Play Asset Delivery, which does nothing for a
sideloaded APK. That activity and the `com.google.android.play:asset-delivery` dependency
are gone: 824 lines of Java, two layouts, four strings and a manifest entry, with no
`com/google/android/play/core` class left in the dex. In their place, a sideloaded build
opens `DataSetupActivity` when `/storage/emulated/0/GTA/data` is missing:

| Step | What happens |
|---|---|
| Pick a variant | `full` or `lite`, chosen on the screen, not at build time |
| Read the manifest | `GTA/manifest-<variant>.json`, produced by `bin/build-cache.sh` |
| Verify the tree | size and SHA-256 for every entry, nothing trusted by name alone |
| Download the gaps | only files that are missing or wrong; `Range` resume from `.part` |
| Verify again | the tree must match the manifest before the screen says done |

Point it at a server that hosts the tree **you** built:

```ini
; /storage/emulated/0/GTA/SAMP/settings.ini
[download]
url = https://your-host/gtasa/
```

The client then asks for `https://your-host/gtasa/<relative path>`. It retries a
transfer three times with exponential backoff and a little jitter, deletes a file
whose hash does not match instead of keeping it, and refuses manifest paths that
escape the target directory (`..`, leading `/`).

## Why not hosted here

| Blocker | Detail |
|---|---|
| GitHub file limit | 100 MB per file, hard |
| Release asset limit | 2 GB per asset; `full` is one 1.5–2.5 GB blob |
| Repo soft cap | ~2 GB, and git keeps every historic copy of a blob |
| DMCA | Rockstar issues takedowns for redistributed GTA assets; a takedown takes the source repo with it |

`lite` dodges none of these.

The legal way to give players a one-tap install is to host a cache **you built
from your own copy** on your own server and point the client's downloader at it
(see *Downloading it in the app* above). That is your call, your server, your
risk, not something this repo does.
