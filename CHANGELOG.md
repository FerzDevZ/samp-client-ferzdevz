# Changelog

Indonesian version: [CHANGELOG.id.md](CHANGELOG.id.md).

## 0.5.6

The menu crash after the font was fixed: audio hooks that existed but were installed too late.

### What the log showed

- 0.5.5 resolved the font (`Font: requested arial_bold.ttf, using .../fonts/arial_bold.ttf`).
- Then `SIGSEGV 0x1f` in `CAEFrontendAudioEntity::AddAudioEvent` from `CAudioEngine::Service`
  from `FrontendIdle`, right after `CAudioEngine::Initialise skipped (audio disabled)`.

### Why the guard missed it

- Every audio hook was registered in `InstallMiscHooks()`, which runs from
  `CGame::StartGame → InstallHooks()`. `FrontendIdle` calls the audio service at the **menu**,
  before `StartGame` exists, so at that moment the hook had never been installed. The hook body
  was fine; it simply was not there yet.
- The `Service` hook also had the wrong ABI: `uintptr(*)(uintptr_t)` for `void CAudioEngine::Service(void)`.

### Fix

- All audio guards moved to `InstallAudioGuardHooks()`, called from `InstallSpecialHooks()` at load
  time: `CAudioEngine::Initialise`, `CAEAudioHardware::Initialise`, `CAEMP3BankLoader::LoadSoundBank`,
  `CAEPedWeaponAudioEntity::Initialise`, `CAudioEngine::Service`,
  `CAEFrontendAudioEntity::AddAudioEvent`, `CAudioEngine::ReportFrontendAudioEvent`,
  `CAEAudioHardware::Service`, `CAESoundManager::Service`, `CAEMP3BankLoader::Service`,
  `CAEPedAudioEntity::Service`, `CAEPedWeaponAudioEntity::Service`,
  `CAEVehicleAudioEntity::Service`. Every one logs `Audio guard: <name> hook installed` or
  `FAILED (symbol not found)`, so a silent resolve failure cannot pass as a fix again.
- Signatures corrected to the real ABI (`thiz` in x0, `void` return), verified against the
  disassembly of the crashing frame.
- With audio on, each hook forwards to the original untouched.

### Permissions

- `READ_MEDIA_AUDIO` is gone from the manifest and from `PlaylistHandler`, which was only there for
  menu music this client never plays. The boot-time "allow access to music and audio" dialog is
  gone. `RECORD_AUDIO` stays for voice chat and is requested only when voice is switched on.

## 0.5.5

The crash after the texture databases started loading is gone; the next one was a font.

### What the log showed

- The texdb guard ran: `TextureDB guard: Load hook installed`, `Urez: keeping the stock pvr
  literals`, `TextureDB cutscene missing, skipped (6)`. No more `SIGSEGV 0xee6`.
- Then `SIGABRT` in `ImFontAtlas::AddFontFromFileTTF` from `ImGuiWrapper::initialize` inside
  `InitGui`. The client asks for `SAMP/fonts/arial_bold.ttf`; the packs ship `Arial.ttf` and
  `arial_rus.ttf`. ImGui asserts on an unreadable font file, and that assert is an abort before
  the first frame.

### Fix

- `ResolveFontPath()` checks the requested font, then a case-insensitive match in the same
  directory, then `<storage>fonts/<name>`, and `ImGuiWrapper::initialize` falls back to
  `AddFontDefault()` when nothing is found, logging `Font <name> missing, using the embedded
  ImGui font`. A thin `SAMP/fonts/` can no longer take the client down.
- Both packs now carry `SAMP/fonts/arial_bold.ttf` (352 KB) so the intended font is used.

## 0.5.4

The loading-screen crash after downloading data. The guard that was supposed to stop it sat on a
function this client never runs.

### What was actually happening

- `CGame__InitialiseRenderWare_hook` calls Rockstar's `CGame::InitialiseRenderWare`, and that
  function loads all eight texture databases itself. The guard added in 0.5.1 lives in `game.cpp`
  on a different function, so no `TextureDB ... missing` line ever reached the log and the
  `SIGSEGV 0xee6` in `TextureDatabaseRuntime::SortEntries` stayed.

### Guards

- `TextureDatabaseRuntime::Load` is now hooked by symbol. A database whose file exists in the
  requested encoding loads exactly as before; one that exists in another encoding is loaded with
  the matching format; one that exists in no encoding is skipped with
  `TextureDB <name> missing, skipped` and `Load` returns null, so `SortEntries` never walks an
  empty entry array. The hook logs `TextureDB guard: Load hook installed` (or `FAILED`) so a
  silent resolve failure cannot be mistaken for a fix.
- `InstallUrezHooks` rewrote libGame's stock `texdb/%s/%s.pvr` literals to `dxt` unconditionally.
  On a tree that ships `player.pvr.dat` that asks for a file nobody has — it is what the phone log
  shows. The rewrite now happens only when the PVR file is absent and a DXT file is present, and
  either branch is logged.

### Data screen

- The variant is remembered in `[download] variant` and the screen opens on the tree that is on
  disk. A lite install is no longer reported as "71 of 327 files missing" and no longer invites a
  157 MB audio download nobody needs.

### samp-lite

- `player` and `menu` keep every complete encoding the tree carries (here `pvr`, plus `etc` for
  `menu`) instead of one. 259 files, 714,097,258 B, 26.2% smaller than the full tree.

## 0.5.3

Large downloads finish. The server can resume, and the screen says what it is doing.

### Server

- `bin/serve_http.py` replaces `python3 -m http.server` in `bin/serve-data.sh`. It answers
  `Range` with `206` and `Content-Range` (`bytes=a-b`, `bytes=a-`, `bytes=-n`), unsupported
  ranges with `416`, and streams in 256 KiB chunks with keep-alive. A cancelled transfer logs
  one line instead of a traceback. Without this, every retry of a 177 MB file restarted at
  byte zero: `SimpleHTTPRequestHandler` ignores `Range` and always sends the whole file.

### Downloader

- Read timeout adapts to the file: 60 s below 32 MiB, 120 s above, because the large archives
  are the ones that stall on a phone network.
- Five attempts instead of three, backoff capped at 8 s so a slow link still gets a retry soon
  after the previous one.
- `Progress.onOverall(done, total)` reports package-wide bytes at least once per MiB; a resumed
  prefix counts immediately and a failed file rolls back to the bytes actually kept.
- A `.part` already at full size is renamed into place without touching the network.

### Data screen

- One line of truth: `42% · 283.4 MB / 673.0 MB · 2.4 MB/s`, the file being transferred under
  the bar, and `File x of y` in the status sentence.
- A failure card that names the files: `N file gagal`, the first five `path: reason` rows,
  `… and N more`, and `Coba lagi` which resumes from the `.part` files already on disk.
- Each run appends a summary to `GTA/logcat/data-sync.log`; `Bagikan log` now attaches both
  `logcat.txt` and `data-sync.log`.

## 0.5.2

The client can now fetch its own data, and the lite pack is smaller than the game's.

### Data from a server, not from a manual copy

- `DataEndpoint` (new) holds the default mirror `http://100.89.100.22:8000/`, normalises the
  URL, and composes `<endpoint>manifest-<variant>.json` and `<endpoint><variant>/`. Override
  it with `[download] url` in `GTA/SAMP/settings.ini`; the value is written there once so every
  tool sees the same endpoint.
- The Data screen fetches the manifest over the network when the local one is missing, empty or
  unparseable, and shows the active endpoint under the status line. Downloads resume, verify
  SHA-256 per file, and delete a file whose hash does not match.
- `network_security_config.xml` allows cleartext for the default mirror and the tailnet only;
  every other `http://` host is still refused.

### samp-lite

- `bin/cache-profile.py` builds a pruned tree with a rule table that states a reason per rule:
  drops `audio/` (157.5 MiB), duplicate texture encodings (`*.unc.*`, `*.dxt.*`, 54.9 MiB),
  `samp.pvr.*` (13.3 MiB) and `menu.etc.*` (7.7 MiB) because the client asks for etc and pvr
  respectively, `anim/cuts.img` (15.3 MiB) and five local save/config files. 923 MiB → 673 MiB,
  27% smaller, 256 files, manifest verified byte for byte.
- `bin/serve-data.sh` validates a cache against its manifests before listening and prints the
  endpoint the client should use.
- `bin/data-check.py` now understands this port's layout: `servers.txt` and `settings.ini` are
  runtime files, `gta3.img` may live under `texdb/`, `main.scm` is supplied by `SAMP/main.scm`,
  `texdb/cutscene` is optional, and the two archives `gta.dat` names but the port never ships
  are notes, not failures.

## 0.5.1

The second crash on the loading screen, and a tool that says why before you launch.

### Texture database crash

- `CGame::InitialiseRenderWare` called `TextureDatabaseRuntime::Load` for seven databases
  (`samp`, `mobile`, `txd`, `gta3`, `gta_int`, `player`, `menu`) without checking that the
  `.tmb` file exists. A missing `texdb/player/player.dxt.tmb` opened a failed file and still
  reached `TextureDatabaseRuntime::SortEntries`, which faulted at `0xee6` — "loading, then back
  to the menu" on a data tree that only has the `.txt` listings.
- Each load is now probed first (`<db>.pvr.tmb`, `.etc.tmb`, `.dxt.tmb`, `.unc.tmb`, `.tmb`).
  A missing database is skipped with `TextureDB <name> missing, skipped`; the textures it would
  have supplied are absent, the client keeps running.

### Checking a data tree before launching

- `bin/data-check.py` walks `/storage/emulated/0/GTA` and reports `OK`/`MISSING`/`EMPTY`/
  `OPTIONAL` per group, the files it could not find by absolute path, and a verdict
  (`READY`, `READY (audio disabled)`, `NOT READY`). `--variant lite` treats `audio/` as optional,
  `--json` emits the same data for scripts. Exit `0` ready, `1` not ready, `2` bad arguments.

### Docs

- `docs/DATA.md` and `docs/id/DATA.md` now document `texdb/`: the seven databases, the
  `unc`/`dxt`/`pvr`/`etc` encodings, what a missing database does, and how to check a tree with
  `bin/data-check.py`.

## 0.5.0

The client boots without sound data, both network layers bound every id a server can send, and the
build gates measure something instead of printing a claim.

### Crash on the loading screen

- The reported `SIGSEGV` at `0x28` was `CAEMP3BankLoader::LoadSoundBank` reading through a null bank
  from `CAEPedWeaponAudioEntity::Initialise` during `CGame::Initialise`. It happens on any data tree
  without `audio/`, which is exactly what the `lite` cache is.
- `CAudioEngine::Initialise`, `CAEAudioHardware::Initialise`, `CAEPedWeaponAudioEntity::Initialise`
  and `CAEMP3BankLoader::LoadSoundBank` are now skipped when the bank directory is missing, and
  `CAudioEngine::Service` no longer services a half-built engine. `[client] audio = 0` forces the
  same path on a full install.
- `docs/DATA.md` said `lite` left "gameplay and SA-MP unaffected". It did not; the claim is gone.

### Server browser

- The query request was twelve bytes with the opcode twice. SA-MP answers eleven. The JVM test that
  locked the wrong length in now compares the whole packet against a fixture.

### Anything a server sends

- Every id that reaches an array is range-checked first: player, vehicle, actor, gangzone and object
  pools, plus `GetAt`/`GetSlotState` off-by-ones and `strcpy` on the player name.
- 59 `BitStream::Read` calls whose result was ignored now abort the handler when the field is a
  number that becomes an index, a length or an address.
- Vehicle sync no longer dereferences a missing player ped, marker sync cannot set its own loop
  count, and a rejected voice packet is deallocated instead of leaking out of the RakNet pool.
- Unknown packet ids are logged once each instead of vanishing.

### Voice

- The render pump that drives `Plugin::MainLoop` was commented out, so capture, playback and
  push-to-talk never ran. It is back, gated on `pNetGame`.
- The microphone now respects `[gui] VoiceChatEnable` at connect, at start-record and on both PTT
  paths, so a server cannot open a mic the player turned off.
- The voice socket has a 500 ms receive timeout and its thread is joined instead of detached.

### Gates

- `samp/CMakeLists.txt` no longer passes `-w` or `-s`: warnings are real and debug symbols survive.
  The first honest build measured **475** distinct diagnostics, recorded as a ratchet in
  `client/warn-baseline.txt`; the build fails when the number rises.
- Every built APK is aligned to 16384-byte pages (`zipalign -P 16`, fallback with a warning), and
  `bin/apk-verify.py` checks the package name in the manifest string pool instead of anywhere in
  the file.
- The CI guard that was always red (`git ls-files` matching nothing still exits 0) now tests the
  output, the self-test no longer needs a `dist/` artefact to prove its own patcher contract, and
  skipped sections are counted instead of hidden.
- `bin/fetch-blobs.sh` pins the upstream commit and checks a sha256 list; `bin/build-termux.sh`
  refuses plain http and requires a digest before it patches an APK.

### App

- `settings.ini` and `servers.txt` are written through a temp file and an atomic move; a failed
  profile import no longer empties the file it was about to replace.
- Diagnostics collects on a worker thread and reads the log once from the tail, so the screen cannot
  ANR on a large `logcat.txt`.
- The voice switch no longer stores `false` while the UI shows `true`, the two activities that were
  exported for no reason are internal now, the FileProvider exposes `GTA/` instead of all storage,
  and twelve unused permissions are gone.
- HUD positions are stored as fractions of the display, so an editor layout survives a different
  resolution; legacy pixel values are converted once on load.

## 0.4.0

The widgets you look at all game can be moved by hand, a 0.3.DL server's model list can be checked
before anyone joins, and the phone has one command to build instead of two to remember.

### HUD editor

- A `HUD` button in the in-game button panel opens an editor for the chat box, the button panel and
  the voice button. Drag one, tap `Simpan`, and it stays there: `gui/hudeditor.cpp` writes `[hud]` in
  `settings.ini` and `HudEditor::Load` applies it before the first frame.
- Positions are stored in the coordinate space the widgets already use, so no 640x480 conversion was
  invented for this.
- The editor writes its own section and never `[gui]`. A bug in it cannot change chat size, font or
  the FPS switch, and `bin/hud-check.py` fails the build if the editor ever names the gui section.
- One thing this fixed: `gui/ChatPosX`, `gui/VoiceChatPosX` and `gui/SpawnScreenPosX` were parsed by
  `settings.cpp` and then never read by anything, so writing them changed nothing. The new keys are
  the ones that work.

### 0.3.DL model lists

- `bin/artconfig.py` reads a server's `models/artconfig.txt` and refuses what a server accepts at
  startup and then loses a model over: skin ids outside 20000..30000, object ids outside
  -30000..-1000, a stock-skin base outside 0..311, a repeated id, a file missing from `models/`, a
  name with `../`, a line without its semicolon.
- `--manifest` writes the inventory a cache needs: sha256 and size for both files per entry, with the
  total counted per unique file because several skins usually share one texture.
- The client cannot draw these models yet. Nothing in the engine knows about custom model ids or the
  0.3.DL download handshake. [docs/DL.md](docs/DL.md) says exactly which three pieces are missing and
  in what order they have to be built.

### One command on the phone

- `bin/build-termux.sh` is the entry point in Termux: it reports which tools are present, can fetch
  the framework APK from a URL, refuses a framework that is older than the source tree it sits next
  to, then calls `bin/patch-termux.sh`.
- The staleness check is the part that matters. A patched APK built from an old framework looks fine
  and runs the old UI, and nothing during a patch would have noticed. It compares a fingerprint of the
  source tree, not timestamps, because `git checkout` rewrites every mtime and would make a fresh
  framework look stale right after a branch switch.
- Measured with a synthetic GTA split on this machine: exit 0, `PASS`, package
  `com.ferzdevzgta.game`, `libGame.so` stored at an offset that is a multiple of 4096.

### Gates

`bin/self-test.sh all` covers the two new checks: `hud` (entry point, load order, frame order, own
ini section, plus a negative case that writes `[gui]`) and `artconfig` (a good file plus seven
refusals). `CMakeLists.txt` now uses `CONFIGURE_DEPENDS`, so a new native file compiles without
deleting the CMake cache first.

## 0.3.0

Servers arrive by link, voice has a switch that can actually work, and a session that died leaves
evidence.

### Links

- `samp://host:port` opens the launcher with that server already selected. The parser lives in
  `servers/DeepLink.java` and reuses the same host and port rules as `servers.txt`, so a link and a
  line in the list cannot disagree about what is joinable.
- A link moves the host and port only. The nickname and password already saved stay untouched,
  because a link opened from a chat room arrives after the player typed a name.
- Long press a server in the browser to copy its link. That is how an address gets passed around
  without anyone retyping digits.

### Voice

- The engine reads `gui/VoiceChatEnable` and only draws its voice button when that key is true, so
  the switch is now in Settings next to the other real keys.
- Android refuses the microphone without a runtime grant, and the switch used to be a promise the
  app could not keep. Ticking it now asks for `RECORD_AUDIO` first, and the launcher checks again
  before starting the game. A refused grant leaves the key off instead of leaving a dead button.

### Screenshots

- A 44dp camera button in the game screen copies the surface with `PixelCopy` into
  `GTA/Screenshots/samp-<date>-<time>.png` and opens the share sheet. What lands in the file is
  what the player saw, including engine HUD and server TextDraw, and no JNI was added.

### Session marker

- A native crash in `libGame.so` never reaches the Java crash handler. The game now writes
  `SAMP/session.open` at start and deletes it on a normal close, so Diagnostics can say the last
  session did not close on purpose. A session killed by the system looks the same from here, so the
  text never calls it a crash.

### Notes

- The FPS counter was already there: `gui/fps` is read by `cpp/samp/settings.cpp` and drawn by
  `CDebugInfo`, so it is a toggle, not a feature to write.
- Gates: 351 JVM assertions, 25 suites, 17 contrast pairs, 38 JNI natives with 0 unclaimed exports.

## 0.2.0

Pads work, settings survive a phone change, and the client can explain itself offline.

### Gamepad

- `implOnGamepadConnected`, `implOnGamepadDisconnected` and `implOnGamepadResume` were exported by
  `libGame.so` from the first build and had no Java caller, so a controller was a dead accessory.
  The signatures were read from the binary (`onConnect(int)`, `onDisconnect(int)`,
  `onResume(std::vector<int>)`) before anything was declared, and `bin/jni-pins.py` now reports
  **0 unclaimed exports**.
- A pad added while the game is already running is reported through `InputManager`, and the id list
  is handed back on every resume, because the engine rebuilds its table and a controller otherwise
  stops working after the first pause.
- Sticks have a 0.15 deadzone rescaled to full travel. Triggers are read from `AXIS_LTRIGGER` /
  `AXIS_RTRIGGER` and fall back to `AXIS_Z` / `AXIS_RZ` on pads without analog triggers.
- Every pad call is guarded against `UnsatisfiedLinkError`, so the framework-only APK keeps working.

### Profile backup

- Settings has **Export** and **Restore**: one zip containing `settings.ini` and `servers.txt`.
- The archive is written and read by `settings/ProfileBackup.java`, which accepts only its own three
  entry names, caps every entry at 512 KiB and refuses an archive without `settings.ini`. A
  traversal-shaped entry is ignored instead of extracted, and a test proves nothing lands outside
  the destination.

### Offline guide

- New **Guide** screen rendered by the system WebView from `assets/help/help.html`. It adds nothing
  to the APK because Android ships the engine, and it is the only place formatted help text fits:
  the app screens are Java, the HUD is ImGui, and TextDraw belongs to the server.
- The page gets three bridge methods: current language, version, and open diagnostics or Discord.
  File access from file URLs, universal access and DOM storage are all off, and any link that is not
  the asset opens in the browser.

### Changed

- `versionName` 0.2.0, `versionCode` 2.
- Settings screen gained a Profile backup card and a Guide entry.

## 0.1.0

First tagged build.

- Native client for Android arm64 (`libsamp.so`, 3583408 bytes) published as a release asset,
  separate from the APK.
- Rebrand to `com.ferzdevzgta.game`, telemetry removed, client source in the repository.
- `bin/android-build.sh`, `bin/self-test.sh`, cache builder for the `full` and `lite` variants.
- Clean-room rewrite of `com.rockstargames.oswrapper`, 20 of 21 files, names pinned by
  `tests/pins/oswrapper-pins.txt`.
- Server picker that writes `settings.ini` for the player, on-device APK patcher for Termux.
