# Catatan perubahan

Versi Inggris: [CHANGELOG.md](CHANGELOG.md).

## 0.5.6

Crash di menu setelah font diperbaiki: hook audio ada, tapi dipasang terlalu lambat.

### Yang ditunjukkan log

- 0.5.5 menyelesaikan masalah font (`Font: requested arial_bold.ttf, using .../fonts/arial_bold.ttf`).
- Lalu `SIGSEGV 0x1f` di `CAEFrontendAudioEntity::AddAudioEvent` dari `CAudioEngine::Service`
  dari `FrontendIdle`, tepat setelah `CAudioEngine::Initialise skipped (audio disabled)`.

### Kenapa guard-nya terlewat

- Semua hook audio didaftarkan di `InstallMiscHooks()`, yang berjalan dari
  `CGame::StartGame → InstallHooks()`. `FrontendIdle` memanggil audio service di **menu**,
  sebelum `StartGame` ada, jadi saat itu hook belum pernah dipasang. Isi hook-nya benar; ia
  hanya belum ada.
- Hook `Service` juga memakai ABI yang salah: `uintptr(*)(uintptr_t)` untuk `void CAudioEngine::Service(void)`.

### Perbaikan

- Semua guard audio dipindah ke `InstallAudioGuardHooks()` yang dipanggil dari
  `InstallSpecialHooks()` saat library dimuat: `CAudioEngine::Initialise`,
  `CAEAudioHardware::Initialise`, `CAEMP3BankLoader::LoadSoundBank`,
  `CAEPedWeaponAudioEntity::Initialise`, `CAudioEngine::Service`,
  `CAEFrontendAudioEntity::AddAudioEvent`, `CAudioEngine::ReportFrontendAudioEvent`,
  `CAEAudioHardware::Service`, `CAESoundManager::Service`, `CAEMP3BankLoader::Service`,
  `CAEPedAudioEntity::Service`, `CAEPedWeaponAudioEntity::Service`,
  `CAEVehicleAudioEntity::Service`. Masing-masing mencatat `Audio guard: <nama> hook installed`
  atau `FAILED (symbol not found)`, supaya kegagalan senyap tidak lagi lolos sebagai perbaikan.
- Signature dibetulkan sesuai ABI nyata (`thiz` di x0, return `void`), diverifikasi terhadap
  disassembly frame yang crash.
- Saat audio aktif, setiap hook meneruskan ke fungsi aslinya tanpa perubahan.

### Izin

- `READ_MEDIA_AUDIO` dihapus dari manifest dan dari `PlaylistHandler`; izin itu hanya untuk musik
  menu yang tidak pernah diputar klien ini. Dialog "izinkan akses musik dan audio" saat boot
  hilang. `RECORD_AUDIO` tetap ada untuk voice chat dan hanya diminta saat voice diaktifkan.

## 0.5.5

Crash setelah database tekstur mulai dimuat sudah hilang; yang berikutnya adalah font.

### Yang ditunjukkan log

- Guard texdb berjalan: `TextureDB guard: Load hook installed`, `Urez: keeping the stock pvr
  literals`, `TextureDB cutscene missing, skipped (6)`. Tidak ada lagi `SIGSEGV 0xee6`.
- Lalu `SIGABRT` di `ImFontAtlas::AddFontFromFileTTF` dari `ImGuiWrapper::initialize` di dalam
  `InitGui`. Klien meminta `SAMP/fonts/arial_bold.ttf`, sedangkan paket hanya membawa `Arial.ttf`
  dan `arial_rus.ttf`. ImGui melakukan assert pada file font yang tidak terbaca, dan assert itu
  adalah abort sebelum frame pertama.

### Perbaikan

- `ResolveFontPath()` memeriksa font yang diminta, lalu pencocokan tanpa membedakan huruf besar
  kecil di direktori yang sama, lalu `<storage>fonts/<nama>`, dan
  `ImGuiWrapper::initialize` jatuh ke `AddFontDefault()` bila tidak ada yang ditemukan, dengan
  log `Font <nama> missing, using the embedded ImGui font`. `SAMP/fonts/` yang minim tidak bisa
  lagi mematikan klien.
- Kedua paket sekarang membawa `SAMP/fonts/arial_bold.ttf` (352 KB) supaya font yang dimaksud
  benar-benar dipakai.

## 0.5.4

Crash di layar loading setelah data diunduh. Guard yang seharusnya mencegahnya dipasang pada
fungsi yang tidak pernah dijalankan klien ini.

### Yang sebenarnya terjadi

- `CGame__InitialiseRenderWare_hook` memanggil `CGame::InitialiseRenderWare` milik Rockstar, dan
  fungsi itu memuat sendiri kedelapan database tekstur. Guard dari 0.5.1 ada di `game.cpp` pada
  fungsi yang berbeda, jadi tidak ada satu pun baris `TextureDB ... missing` di log dan
  `SIGSEGV 0xee6` di `TextureDatabaseRuntime::SortEntries` tetap terjadi.

### Guard

- `TextureDatabaseRuntime::Load` sekarang dihook lewat simbol. Database yang filenya ada dalam
  encoding yang diminta dimuat persis seperti sebelumnya; yang ada dalam encoding lain dimuat
  dengan format yang cocok; yang tidak ada dalam encoding apa pun dilewati dengan
  `TextureDB <name> missing, skipped` dan `Load` mengembalikan null, sehingga `SortEntries` tidak
  pernah berjalan di atas entry array kosong. Hook mencatat `TextureDB guard: Load hook installed`
  (atau `FAILED`) supaya kegagalan resolve simbol tidak dikira perbaikan.
- `InstallUrezHooks` menulis ulang literal bawaan `texdb/%s/%s.pvr` di libGame menjadi `dxt` tanpa
  syarat. Pada tree yang membawa `player.pvr.dat` itu meminta file yang tidak ada — inilah yang
  terlihat di log HP. Sekarang penulisan ulang hanya terjadi bila file PVR tidak ada dan file DXT
  ada, dan kedua cabang dicatat di log.

### Layar Data

- Varian diingat di `[download] variant` dan layar dibuka pada tree yang ada di disk. Instalasi
  lite tidak lagi dilaporkan "71 dari 327 file perlu diunduh ulang" dan tidak lagi mengundang
  unduhan audio 157 MB yang tidak dipakai.

### samp-lite

- `player` dan `menu` menyimpan setiap encoding lengkap yang ada di tree (di sini `pvr`, ditambah
  `etc` untuk `menu`), bukan satu saja. 259 file, 714.097.258 B, 26,2% lebih kecil dari tree penuh.

## 0.5.3

Unduhan besar akhirnya selesai. Server bisa melanjutkan, dan layar menjelaskan apa yang terjadi.

### Server

- `bin/serve_http.py` menggantikan `python3 -m http.server` di `bin/serve-data.sh`. Ia menjawab
  `Range` dengan `206` + `Content-Range` (`bytes=a-b`, `bytes=a-`, `bytes=-n`), range yang tidak
  valid dengan `416`, dan mengalirkan data per 256 KiB dengan keep-alive. Transfer yang dibatalkan
  hanya menulis satu baris log, bukan traceback. Tanpa ini, setiap percobaan ulang file 177 MB
  dimulai dari byte nol: `SimpleHTTPRequestHandler` mengabaikan `Range` dan selalu mengirim
  seluruh file.

### Pengunduh

- Timeout baca menyesuaikan ukuran file: 60 detik di bawah 32 MiB, 120 detik di atasnya, karena
  arsip besar itulah yang tersendat di jaringan HP.
- Lima percobaan, bukan tiga, dengan backoff dibatasi 8 detik supaya jaringan lambat tetap
  mendapat percobaan berikutnya tanpa menunggu lama.
- `Progress.onOverall(done, total)` melaporkan byte seluruh paket minimal tiap 1 MiB; awalan hasil
  resume langsung dihitung dan file yang gagal dikembalikan ke byte yang benar-benar tersimpan.
- `.part` yang sudah seukuran penuh langsung dipindahkan ke nama akhir tanpa menyentuh jaringan.

### Layar Data

- Satu baris kebenaran: `42% · 283,4 MB / 673,0 MB · 2,4 MB/s`, nama file yang sedang diunduh di
  bawah bar, dan `File x dari y` pada kalimat status.
- Kartu kegagalan yang menyebut filenya: `N file gagal`, lima baris `path: alasan` pertama,
  `… dan N lainnya`, serta `Coba lagi` yang melanjutkan dari file `.part` yang sudah ada.
- Setiap proses menambahkan ringkasan ke `GTA/logcat/data-sync.log`; `Bagikan log` sekarang
  melampirkan `logcat.txt` dan `data-sync.log`.

## 0.5.2

Klien sekarang bisa mengunduh datanya sendiri, dan paket lite lebih kecil dari data game asli.

### Data dari server, bukan salin manual

- `DataEndpoint` (baru) menyimpan mirror default `http://100.89.100.22:8000/`, menormalkan URL,
  dan menyusun `<endpoint>manifest-<variant>.json` serta `<endpoint><variant>/`. Bisa diganti
  lewat `[download] url` di `GTA/SAMP/settings.ini`; nilainya ditulis sekali agar semua tool
  melihat endpoint yang sama.
- Layar Data mengunduh manifest lewat jaringan kalau manifest lokal tidak ada, kosong, atau
  tidak bisa diparse, lalu menampilkan endpoint aktif di bawah baris status. Unduhan melanjutkan
  dari posisi terakhir, memeriksa SHA-256 per file, dan menghapus file yang hash-nya tidak cocok.
- `network_security_config.xml` mengizinkan cleartext hanya untuk mirror default dan tailnet;
  host `http://` lain tetap ditolak.

### samp-lite

- `bin/cache-profile.py` membangun pohon terpangkas dengan tabel aturan yang menyebut alasan tiap
  aturan: membuang `audio/` (157,5 MiB), encoding tekstur ganda (`*.unc.*`, `*.dxt.*`, 54,9 MiB),
  `samp.pvr.*` (13,3 MiB) dan `menu.etc.*` (7,7 MiB) karena klien meminta etc dan pvr, `anim/cuts.img`
  (15,3 MiB), serta lima file save/konfigurasi lokal. 923 MiB → 673 MiB, 27% lebih kecil,
  256 file, manifest terverifikasi byte demi byte.
- `bin/serve-data.sh` memvalidasi cache terhadap manifest sebelum listen dan mencetak endpoint
  yang harus dipakai klien.
- `bin/data-check.py` sekarang memahami layout port ini: `servers.txt` dan `settings.ini` dibuat
  saat runtime, `gta3.img` boleh di `texdb/`, `main.scm` disediakan `SAMP/main.scm`,
  `texdb/cutscene` opsional, dan dua arsip yang disebut gta.dat tapi tidak pernah dikirim port
  ini dicatat sebagai catatan, bukan kegagalan.

## 0.5.1

Crash kedua di layar loading, dan tool yang menjelaskan sebabnya sebelum kamu menjalankan klien.

### Crash texture database

- `CGame::InitialiseRenderWare` memanggil `TextureDatabaseRuntime::Load` untuk tujuh database
  (`samp`, `mobile`, `txd`, `gta3`, `gta_int`, `player`, `menu`) tanpa memeriksa apakah file
  `.tmb`-nya ada. Kalau `texdb/player/player.dxt.tmb` hilang, file gagal dibuka tetapi
  `TextureDatabaseRuntime::SortEntries` tetap dipanggil dan fault di `0xee6` — inilah
  "loading lalu balik ke menu" pada data tree yang hanya punya daftar `.txt`.
- Setiap pemuatan sekarang diperiksa dulu (`<db>.pvr.tmb`, `.etc.tmb`, `.dxt.tmb`, `.unc.tmb`,
  `.tmb`). Database yang hilang dilewati dengan pesan `TextureDB <name> missing, skipped`;
  tekstur dari database itu tidak muncul, tetapi klien tetap jalan.

### Memeriksa data tree sebelum main

- `bin/data-check.py` menelusuri `/storage/emulated/0/GTA` dan melaporkan `OK`/`MISSING`/`EMPTY`/
  `OPTIONAL` per grup, file yang tidak ditemukan beserta path absolutnya, dan verdict
  (`READY`, `READY (audio disabled)`, `NOT READY`). `--variant lite` membuat `audio/` opsional,
  `--json` mengeluarkan data yang sama untuk skrip. Exit `0` siap, `1` belum siap, `2` argumen salah.

### Dokumentasi

- `docs/DATA.md` dan `docs/id/DATA.md` sekarang mendokumentasikan `texdb/`: tujuh database, encoding
  `unc`/`dxt`/`pvr`/`etc`, akibat database yang hilang, dan cara memeriksa tree dengan
  `bin/data-check.py`.

## 0.5.0

Klien bisa masuk game tanpa data suara, kedua lapisan jaringan membatasi setiap id yang dikirim
server, dan gate build benar-benar mengukur, bukan mencetak klaim.

### Crash di layar loading

- `SIGSEGV` di `0x28` yang dilaporkan adalah `CAEMP3BankLoader::LoadSoundBank` membaca bank null dari
  `CAEPedWeaponAudioEntity::Initialise` saat `CGame::Initialise`. Itu terjadi pada data tree tanpa
  folder `audio/`, yaitu persis varian cache `lite`.
- `CAudioEngine::Initialise`, `CAEAudioHardware::Initialise`, `CAEPedWeaponAudioEntity::Initialise`
  dan `CAEMP3BankLoader::LoadSoundBank` sekarang dilewati kalau direktori bank tidak ada, dan
  `CAudioEngine::Service` tidak lagi melayani engine yang belum jadi. `[client] audio = 0` memaksa
  jalur yang sama walau data audio lengkap.
- `docs/DATA.md` menulis `lite` membuat "gameplay dan SA-MP tidak terpengaruh". Itu salah; klaimnya
  sudah dihapus.

### Daftar server

- Paket query-nya 12 byte dengan opcode dobel. SA-MP menjawab 11 byte. Test JVM yang mengunci panjang
  salah itu sekarang membandingkan seluruh paket dengan fixture.

### Apa pun yang dikirim server

- Setiap id yang masuk ke array diperiksa batasnya lebih dulu: pool player, vehicle, actor, gangzone
  dan object, termasuk off-by-one di `GetAt`/`GetSlotState` dan `strcpy` nama pemain.
- 59 pemanggilan `BitStream::Read` yang hasilnya diabaikan sekarang menghentikan handler kalau field
  itu angka yang jadi indeks, panjang, atau alamat.
- Vehicle sync tidak lagi men-dereference ped pemain yang belum ada, marker sync tidak bisa
  menentukan jumlah iterasinya sendiri, dan paket voice yang ditolak di-deallocate, bukan bocor dari
  pool RakNet.
- Id paket tak dikenal dicatat sekali masing-masing, tidak hilang diam-diam.

### Voice

- Pompa render yang menggerakkan `Plugin::MainLoop` dikomentari, jadi capture, playback dan PTT tidak
  pernah jalan. Sekarang hidup lagi, dengan syarat `pNetGame` sudah ada.
- Mikrofon sekarang menghormati `[gui] VoiceChatEnable` saat connect, saat mulai merekam, dan di kedua
  jalur PTT, jadi server tidak bisa membuka mic yang dimatikan pemain.
- Socket voice punya timeout terima 500 ms dan thread-nya di-join, bukan di-detach.

### Gate

- `samp/CMakeLists.txt` tidak lagi memakai `-w` atau `-s`: warning jadi nyata dan debug symbol tidak
  dibuang. Build jujur pertama mengukur **475** diagnostik unik, dicatat sebagai ratchet di
  `client/warn-baseline.txt`; build gagal kalau angkanya naik.
- Setiap APK yang dibangun disejajarkan ke halaman 16384 byte (`zipalign -P 16`, fallback dengan
  peringatan), dan `bin/apk-verify.py` memeriksa nama paket di string pool manifest, bukan di seluruh
  file.
- Guard CI yang selalu merah (`git ls-files` tetap exit 0 walau tidak match) sekarang memeriksa
  output, self-test tidak lagi butuh artefak `dist/` untuk membuktikan kontrak patcher-nya, dan
  seksi yang di-skip dihitung, bukan disembunyikan.
- `bin/fetch-blobs.sh` mem-pin commit upstream dan memeriksa daftar sha256; `bin/build-termux.sh`
  menolak http biasa dan mewajibkan digest sebelum mem-patch APK.

### Aplikasi

- `settings.ini` dan `servers.txt` ditulis lewat file sementara lalu atomic move; impor profil yang
  gagal tidak lagi mengosongkan file yang akan digantinya.
- Diagnostics mengumpulkan data di worker thread dan membaca log sekali dari ekor, jadi layar tidak
  bisa ANR pada `logcat.txt` besar.
- Sakelar voice tidak lagi menyimpan `false` sementara UI menampilkan `true`, dua activity yang
  diekspor tanpa alasan sekarang internal, FileProvider hanya membuka `GTA/` bukan seluruh storage,
  dan dua belas izin tak terpakai dihapus.
- Posisi HUD disimpan sebagai fraksi layar, jadi tata letak dari editor bertahan di resolusi lain;
  nilai piksel lama dikonversi sekali saat load.

## 0.4.0

Widget yang kamu lihat sepanjang game bisa digeser sendiri, daftar model server 0.3.DL bisa diperiksa
sebelum ada yang masuk, dan di HP ada satu perintah build, bukan dua yang harus diingat.

### Editor HUD

- Tombol `HUD` di panel tombol dalam game membuka editor untuk kotak chat, panel tombol dan tombol
  voice. Geser salah satu, tekan `Simpan`, dan posisinya bertahan: `gui/hudeditor.cpp` menulis `[hud]`
  di `settings.ini` dan `HudEditor::Load` menerapkannya sebelum frame pertama.
- Posisi disimpan di ruang koordinat yang sudah dipakai widget, jadi tidak ada konversi 640x480 yang
  diciptakan untuk ini.
- Editor menulis section sendiri, tidak pernah `[gui]`. Bug di dalamnya tidak bisa mengubah ukuran
  chat, font atau saklar FPS, dan `bin/hud-check.py` menggagalkan build kalau editor menyebut section
  gui.
- Satu hal yang ikut diperbaiki: `gui/ChatPosX`, `gui/VoiceChatPosX` dan `gui/SpawnScreenPosX` dibaca
  `settings.cpp` lalu tidak pernah dipakai, jadi menulis key itu tidak mengubah apa pun. Key baru yang
  dipakai sekarang adalah yang benar-benar diterapkan.

### Daftar model 0.3.DL

- `bin/artconfig.py` membaca `models/artconfig.txt` milik server dan menolak yang diterima server saat
  start lalu modelnya hilang: id skin di luar 20000..30000, id object di luar -30000..-1000, base skin
  bawaan di luar 0..311, id dobel, file yang tidak ada di `models/`, nama dengan `../`, baris tanpa
  titik koma.
- `--manifest` menulis inventaris yang dibutuhkan cache: sha256 dan ukuran kedua file per entri,
  dengan total dihitung per file unik karena beberapa skin biasanya memakai satu tekstur.
- Client belum bisa menggambar model ini. Tidak ada bagian engine yang tahu tentang id model kustom
  atau handshake unduhan 0.3.DL. [docs/id/DL.md](docs/id/DL.md) menyebut tiga bagian yang belum ada
  dan urutan pengerjaannya.

### Satu perintah di HP

- `bin/build-termux.sh` adalah pintu masuk di Termux: melaporkan tool yang ada, bisa mengunduh
  framework APK dari URL, menolak framework yang lebih tua dari source di sebelahnya, lalu memanggil
  `bin/patch-termux.sh`.
- Pemeriksaan umur file itu bagian yang penting. APK hasil patch dari framework lama terlihat normal
  dan menjalankan UI lama, dan tidak ada langkah patch yang akan menyadarinya. Yang dibandingkan
  adalah fingerprint source tree, bukan timestamp, karena `git checkout` menulis ulang semua mtime dan
  akan membuat framework baru terlihat kedaluwarsa tepat setelah pindah branch.
- Diukur dengan split GTA buatan di mesin ini: exit 0, `PASS`, package `com.ferzdevzgta.game`,
  `libGame.so` tersimpan di offset kelipatan 4096.

### Gate

`bin/self-test.sh all` mencakup dua pemeriksaan baru: `hud` (tombol pembuka, urutan load, urutan frame,
section ini sendiri, plus kasus negatif yang menulis `[gui]`) dan `artconfig` (file benar plus tujuh
penolakan). `CMakeLists.txt` sekarang memakai `CONFIGURE_DEPENDS`, jadi file native baru ikut
dikompilasi tanpa menghapus cache CMake lebih dulu.

## 0.3.0

Server masuk lewat tautan, voice punya saklar yang benar-benar bisa hidup, dan sesi yang mati
meninggalkan jejak.

### Tautan

- `samp://host:port` membuka launcher dengan server itu sudah terpilih. Parsernya ada di
  `servers/DeepLink.java` dan memakai aturan host dan port yang sama dengan `servers.txt`, jadi
  tautan dan baris di daftar tidak bisa berbeda pendapat soal alamat yang bisa dipakai.
- Tautan hanya memindahkan host dan port. Nama panggilan dan password yang sudah tersimpan tidak
  disentuh, karena tautan dari room chat datang setelah pemain mengetik nama.
- Tekan lama server di browser untuk menyalin tautannya. Itu cara membagikan alamat tanpa mengetik
  ulang angka.

### Voice

- Mesin membaca `gui/VoiceChatEnable` dan hanya menggambar tombol voice kalau key itu true, jadi
  saklarnya sekarang ada di Pengaturan bersama key asli lainnya.
- Android menolak mikrofon tanpa izin runtime, dan saklar sebelumnya cuma janji yang tidak bisa
  ditepati aplikasi. Mencentangnya sekarang meminta `RECORD_AUDIO` lebih dulu, dan launcher
  memeriksa lagi sebelum game dijalankan. Izin ditolak berarti key tetap mati, bukan tombol mati.

### Tangkapan layar

- Tombol kamera 44dp di layar game menyalin surface lewat `PixelCopy` ke
  `GTA/Screenshots/samp-<tanggal>-<jam>.png` lalu membuka menu bagikan. Isi filenya sama dengan
  yang dilihat pemain, termasuk HUD mesin dan TextDraw dari server, dan tidak ada JNI baru.

### Penanda sesi

- Crash native di `libGame.so` tidak pernah sampai ke crash handler Java. Game sekarang menulis
  `SAMP/session.open` saat mulai dan menghapusnya saat ditutup normal, jadi Diagnostik bisa
  mengatakan sesi terakhir tidak ditutup normal. Sesi yang dimatikan sistem terlihat sama dari
  sini, jadi teksnya tidak menyebutnya crash.

### Catatan

- Penghitung FPS ternyata sudah ada: `gui/fps` dibaca `cpp/samp/settings.cpp` dan digambar
  `CDebugInfo`, jadi itu saklar, bukan fitur yang harus ditulis.
- Gate: 351 assertion JVM, 25 suite, 17 pasangan kontras, 38 native JNI dengan 0 ekspor tanpa
  pemakai.

## 0.2.0

Stik sekarang jalan, pengaturan bisa dibawa pindah HP, dan client bisa menjelaskan dirinya sendiri
tanpa internet.

### Gamepad

- `implOnGamepadConnected`, `implOnGamepadDisconnected` dan `implOnGamepadResume` sudah diekspor
  `libGame.so` sejak build pertama tapi tidak pernah dipanggil dari Java, jadi stik cuma jadi
  aksesoris mati. Tanda tangannya dibaca dari binary (`onConnect(int)`, `onDisconnect(int)`,
  `onResume(std::vector<int>)`) sebelum dideklarasikan, dan `bin/jni-pins.py` sekarang melaporkan
  **0 ekspor tanpa pemakai**.
- Stik yang dicolok saat game sudah jalan dikenali lewat `InputManager`, dan daftar id dikirim ulang
  setiap resume, karena mesin menyusun ulang tabelnya dan stik biasanya mati setelah pause pertama.
- Stik punya deadzone 0.15 yang diskalakan lagi ke travel penuh. Trigger dibaca dari
  `AXIS_LTRIGGER` / `AXIS_RTRIGGER`, dan kalau stiknya tidak punya trigger analog dipakai
  `AXIS_Z` / `AXIS_RZ`.
- Semua panggilan stik dibungkus penjaga `UnsatisfiedLinkError`, jadi APK framework-only tetap aman.

### Backup profil

- Di Pengaturan ada **Ekspor** dan **Pulihkan**: satu zip berisi `settings.ini` dan `servers.txt`.
- Arsipnya ditulis dan dibaca `settings/ProfileBackup.java`, yang hanya menerima tiga nama entri
  miliknya sendiri, membatasi tiap entri 512 KiB dan menolak arsip tanpa `settings.ini`. Entri
  berbentuk traversal diabaikan, bukan diekstrak, dan ada tes yang membuktikan tidak ada file yang
  mendarat di luar folder tujuan.

### Panduan offline

- Layar **Panduan** baru, digambar oleh WebView bawaan sistem dari `assets/help/help.html`.
  Tidak menambah ukuran APK karena mesinnya sudah ada di Android, dan ini satu-satunya tempat teks
  bantuan berformat muat: layar app itu Java, HUD itu ImGui, dan TextDraw milik server.
- Halaman itu hanya dapat tiga jembatan: bahasa aktif, versi, dan buka diagnostik atau Discord.
  Akses file dari file URL, akses universal dan DOM storage semuanya dimatikan, dan tautan selain
  aset dibuka di browser.

### Berubah

- `versionName` 0.2.0, `versionCode` 2.
- Layar pengaturan dapat kartu Backup profil dan tombol Panduan.

## 0.1.0

Build pertama yang diberi tag.

- Client native Android arm64 (`libsamp.so`, 3583408 byte) dirilis sebagai aset release, terpisah
  dari APK.
- Rebrand ke `com.ferzdevzgta.game`, telemetri dibuang, source client masuk repo.
- `bin/android-build.sh`, `bin/self-test.sh`, pembangun cache varian `full` dan `lite`.
- Rewrite clean-room `com.rockstargames.oswrapper`, 20 dari 21 file, namanya dipatok
  `tests/pins/oswrapper-pins.txt`.
- Pemilih server yang menulis `settings.ini` untuk pemain, patcher APK di HP untuk Termux.
