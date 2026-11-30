# Data game

Klien ini merender GTA San Andreas. Asetnya milik Rockstar, jadi tidak ada di repo
ini dan tidak bisa diunduh dari sini. Setiap pemain menyediakan asetnya dari
salinan yang mereka miliki; repo ini mengirim klien yang membacanya beserta tool
yang menormalkannya.

## Dari mana klien membaca

| Path | Isi |
|---|---|
| `/storage/emulated/0/GTA/` | tree aset |
| `/storage/emulated/0/GTA/SAMP/` | `settings.ini`, `fonts/`, log |

Hardcoded di `client/app/src/main/cpp/samp/main.cpp:36` dan
`client/app/src/main/cpp/samp/game/hooks.cpp:1385`. Tidak ada setting untuk ini.

## Mendapatkan aset secara sah

Dari instalasi yang dibeli:

```bash
adb shell pm path com.rockstargames.gtasa                 # split APK-nya
adb pull /sdcard/Android/obb/com.rockstargames.gtasa/ ./obb/
```

Dari pasangan APK + OBB yang kamu dump sendiri, sama saja: yang dibutuhkan dua
file itu, bukan tautan unduhan.

## Menormalkannya

```bash
bin/build-cache.sh --apk GTA.apk --obb main.8.com.rockstargames.gtasa.obb --out cache
bin/build-cache.sh --out cache --verify
adb push cache/full/. /storage/emulated/0/GTA/
```

Input yang diterima: `--apk` (aset dibaca dari `assets/`), `--obb` (file expansion),
atau `--dir` (tree yang sudah diekstrak).

## Database tekstur (`texdb/`)

`texdb/` menyimpan database tekstur hasil kompilasi yang dibaca klien: satu
direktori per database, isinya sudah dikonversi ke encoding GPU saat build.

`CGame::InitialiseRenderWare` memuat tujuh di antaranya, dengan urutan ini
(`client/app/src/main/cpp/samp/game/game.cpp:772`):

| Database | Format yang diminta |
|---|---|
| `samp` | `DF_Default` |
| `mobile` | `DF_Default` |
| `txd` | `DF_Default` |
| `gta3` | `DF_Default` |
| `gta_int` | `DF_Default` |
| `player` | `DF_PVR` |
| `menu` | `DF_PVR` |

`texdb/cutscene/` juga harus ada: log crash yang diuraikan di bawah menunjukkan
direktori itu ikut dimuat, dan `bin/data-check.py:64` mewajibkannya, jadi satu
instalasi butuh delapan direktori.

`TextureDatabaseFormat` (`client/app/src/main/cpp/samp/game/Textures/TextureDatabase.h:18`)
mendaftar encoding hasil kompilasi: `unc` (mentah), `dxt`, `360`, `ps3`, `pvr`,
`etc`. `DF_PVR` itu permintaan, bukan jaminan: mesin jatuh ke encoding lain dan
membuka file thumbs mana pun yang bisa didekode HP-nya.

Jadi tiap database adalah direktori berisi satu file thumbs per encoding, dinamai
mengikuti direktorinya:

```
texdb/<db>/<db>.unc.tmb    mentah, tanpa kompresi
texdb/<db>/<db>.dxt.tmb    DXT
texdb/<db>/<db>.pvr.tmb    PVRTC
texdb/<db>/<db>.etc.tmb    ETC
```

Skemanya dicerminkan dari mesin di
`client/app/src/main/cpp/samp/game/Textures/TextureDatabase.cpp:12`; direktori
`src/` di sebelahnya menyimpan PNG lepas yang bisa dipakai mesin sebagai
cadangan. `texdb/` bukan opsional dan bukan cache yang dibangun ulang klien:
tree tanpa folder itu tidak lengkap, seberapa sehat pun sisa isinya.

### Kalau satu database hilang

Sampai `0.5.0` pemuatan berjalan tanpa cek keberadaan: direktori database tanpa
file thumbs masuk ke `TextureDatabaseRuntime::SortEntries` tanpa apa pun untuk
diurutkan, dan klien mati di situ. Itulah bentuk crash yang dilaporkan dari HP
dengan tree tidak lengkap, `samp`, `mobile`, `txd`, `gta3`, `gta_int` dan
`cutscene` termuat, `texdb/player/player.dxt.tmb` tidak ada, dan proses kena
`SIGSEGV` di `0xee6` dalam `TextureDatabaseRuntime::SortEntries`. Layar loading
tidak memberi petunjuk ada direktori yang hilang; satu-satunya tanda adalah
alamat crash-nya.

`0.5.1` menambah guard. `IsTextureDatabasePresent` (`game.cpp:741`) memeriksa
`texdb/<db>/<db>.pvr.tmb`, `.etc.tmb`, `.dxt.tmb`, `.unc.tmb` dan `.tmb`, lalu
`LoadTextureDatabaseIfPresent` (`game.cpp:755`) melewati pemuatan kalau tidak ada
satu pun, dengan satu baris log:

```
TextureDB player missing, skipped
```

Klien tetap masuk, dan tekstur milik database itu tidak pernah muncul. Database
`player` yang dilewati berarti tidak ada tekstur ped, bukan crash kedua, jadi
"masuk tapi ped-nya tanpa tekstur" adalah gejala pasca-`0.5.1` untuk direktori
hilang yang sama.

Kedua varian membawa `texdb/` yang sama; `bin/build-cache.sh` hanya membuang
`audio/` dan `movies/` (`bin/build-cache.sh:126`), jadi `lite` tidak pernah
menjelaskan database yang hilang.

### Memeriksa tree dengan `bin/data-check.py`

```bash
bin/data-check.py --root /storage/emulated/0/GTA --variant lite
bin/data-check.py --root cache/full --variant full --json
```

| Flag | Arti |
|---|---|
| `--root <dir>` | tree yang diperiksa; default `/storage/emulated/0/GTA` |
| `--variant full\|lite` | `full` juga mewajibkan bank audio, `lite` tidak; default `full` |
| `--json` | dokumen machine-readable di stdout, bukan tabel |

Untuk tiap `texdb/<db>/` ia butuh minimal satu `<db>.*.tmb`, sama dengan yang
diperiksa klien sendiri, dan ia menyebut tiap file yang tidak ada atau kosong:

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

Angka jumlah dan ukuran mengikuti isi tree; yang tetap hanya kolom dan judul dua
daftar itu.

| Exit | Arti |
|---|---|
| `0` | `READY`, atau `READY (audio disabled)` untuk tree `lite` |
| `1` | `NOT READY`: ada yang wajib hilang atau kosong, tiap item disebut |
| `2` | pemeriksaan tidak bisa jalan: argumen salah, atau `--root` tidak ada / bukan direktori |

Tool ini menjawab pertanyaan yang tidak bisa dijawab log crash: apakah
`texdb/player/` memang tidak pernah ada di tree, atau ada tapi kosong. Jalankan
pada cache sebelum `adb push` dan pada tree HP sesudahnya, lalu biarkan exit code
yang memutuskan di script; `--json` mengeluarkan `root`, `variant`, `ready`,
`verdict`, `groups`, `totals` dan `warnings` untuk apa pun yang perlu mem-parse
hasilnya.

## full dan lite

| Varian | Isi | Ukuran kasar | Kompromi |
|---|---|---|---|
| `full` | semuanya: audio radio, film cutscene, tekstur, model | ~1,5–2,5 GB | radio jalan, cutscene main |
| `lite` | folder `audio/` dan `movies/` dibuang | ~0,4–0,9 GB | tanpa radio, tanpa cutscene; butuh client yang punya guard audio (lihat di bawah) |

Dua ukuran itu perkiraan komunitas, tidak ada instalasi GTA SA di mesin tempat ini
ditulis, jadi tidak diukur di sini. Tool mencetak angka asli dari file kamu dan
menuliskannya ke manifest.

Menghapus audio mengubah ukuran, bukan status lisensi. `lite` sama-sama milik
Rockstar seperti `full`.

### Guard audio (kenapa `lite` butuh build terbaru)

Tanpa folder `audio/`, inisialisasi audio engine dan entity audio senjata per-ped
tetap jalan, dan build lama crash di situ: `SIGSEGV` di `0x28` dalam
`CAEMP3BankLoader::LoadSoundBank`, dipanggil dari
`CAEPedWeaponAudioEntity::Initialise` saat `CGame::Initialise`. Sekarang client
memeriksa direktori bank audio saat start; kalau tidak ada, ia melewati
`CAudioEngine::Initialise`, `CAEAudioHardware::Initialise`,
`CAEPedWeaponAudioEntity::Initialise` dan `CAEMP3BankLoader::LoadSoundBank`,
jadi instalasi `lite` tetap masuk ke game tanpa suara, bukan mati di layar
loading.

Switch-nya ada di `SAMP/settings.ini`:

```ini
[client]
audio = 1        ; 0 mematikan audio walau data lengkap
```

Set `0` kalau HP menggantung saat membuka device audio.

`audio/` opsional untuk `lite` dan wajib untuk `full` di `bin/data-check.py`.
Tree boleh menulisnya dengan huruf besar atau kecil: klien memeriksa `audio`,
`AUDIO`, `audio/sfx` dan `AUDIO/SFX`
(`client/app/src/main/cpp/samp/settings.cpp:19`). Kalau tidak ada satu pun, ia
menulis dua baris ke log, berurutan:

```
Audio data not found under /storage/emulated/0/GTA/, audio disabled
Audio guard: disabled
```

`Audio guard: disabled` pada instalasi `lite` adalah hasil yang diharapkan, bukan
kesalahan: sisa game tetap jalan, hanya radio dan suara senjata ped yang hilang.
Baris yang sama muncul pada instalasi `full` dengan `[client] audio = 0`.

### Profile: samp-lite

`samp-lite` adalah profil data untuk SA-MP di Android, dibangun dari tree penuh
oleh `bin/cache-profile.py`. Profil ini melangkah lebih jauh dari `lite`: selain
`audio/` ia membuang encoding database tekstur yang tidak pernah dibaca perangkat
ini dan arsip cutscene. Semua ukuran di bawah diukur pada tree 922,8 MB, bukan
perkiraan.

| Yang dibuang | Ukuran | Alasan | Risiko kalau ternyata dibutuhkan |
|---|---|---|---|
| `audio/` (seluruh direktori) | 157,5 MB | klien berjalan dengan audio dimatikan di perangkat ini | tanpa radio dan tanpa sampel senjata/ambience; log menulis `Audio guard: disabled` |
| `*.unc.*` encoding texdb | 31,6 MB (semuanya di `texdb/samp/`) | encoding mentah, tidak pernah diminta selama ETC ada | build yang meminta `DF_Default` tanpa ETC tidak punya fallback: tekstur hilang |
| `*.dxt.*` encoding texdb | 21,1 MB (semuanya di `texdb/samp/`) | DXT jalur desktop, GPU perangkat ini memakai ETC | sama seperti di atas; tooling yang mengharapkan DXT tidak menemukan apa pun |
| `anim/cuts.img` | 15,3 MB | data cutscene saja; tidak ada jalur misi di klien ini yang memutarnya | cutscene tidak akan tampil, sisa permainan tidak terpengaruh |
| `GTASAMP10.b`, `gta_sa.set`, `Adjustable.cfg`, `gtasatelem.set`, `CINFO.BIN` | — | save dan setting milik satu perangkat; cache bersama tidak boleh membawa state satu HP | save, keybind dan setting tampilan yang sudah ada hilang |

Yang disimpan per database: `*.etc.*` untuk `samp`, `gta3`, `gta_int`, `mobile`
dan `txd`; `player` dan `menu` menyimpan **setiap encoding lengkap yang ada di
tree** (di sini `pvr`, ditambah `etc` untuk `menu`). Ini bukan selera.
`CGame::InitialiseRenderWare` meminta `player`/`menu` dengan `DF_PVR` dan sisanya
dengan `DF_Default`, yang di perangkat ini menjadi ETC; database yang hanya punya
encoding sebaliknya itulah yang teksturnya lenyap. `.tmb` tanpa `.dat` di
belakangnya tidak pernah disimpan: justru itu yang membuat probe kehadiran lolos
lalu load berikutnya fault di `0xee6`.

Encoding menentukan nama file, jadi penulisan ulang di dalam `libGame` bisa
mengalahkan tree. `InstallUrezHooks` dulu menulis ulang literal
`texdb/%s/%s.pvr` menjadi `dxt` tanpa syarat, sehingga meminta `player.dxt.dat`
pada tree yang berisi `player.pvr.dat`; sekarang ia hanya menulis ulang bila file
PVR tidak ada dan file DXT ada, dan mencatat cabang mana yang dipakai.

Membangunnya:

```bash
python3 bin/cache-profile.py --src /path/to/tree --out cache --profile samp-lite
python3 bin/cache-profile.py --src /path/to/tree --out cache --profile samp-lite --dry-run
```

`--dry-run` mencetak apa yang akan dibuang beserta ukurannya dan tidak menulis
apa pun; jalankan dulu pada tree yang tidak biasa. Hasilnya mendarat di
`cache/samp-lite/`, dengan `manifest-samp-lite.json` di sebelahnya.

Verifikasi hasilnya dengan varian `lite`, karena profil ini memang tanpa `audio/`:

```bash
python3 bin/data-check.py --root cache/samp-lite --variant lite
```

Jangan dipangkas, sebesar apa pun kelihatannya. Tanda `—` berarti file itu
disimpan tanpa pengukuran terpisah:

| File | Ukuran | Kenapa harus tetap ada |
|---|---|---|
| `models/gta3.img` | 270,4 MB | arsip map, kendaraan dan properti; tanpa ini tidak ada yang dirender |
| `texdb/gta3/gta3.etc.dat` | 177,1 MB | database ETC yang benar-benar dibaca renderer untuk `gta3` |
| `models/gta_int.img` | — | model interior |
| `models/samp.img` | — | objek dan skin kustom SA-MP |
| `models/player.img` | — | model ped dan pakaian CJ |
| `models/SAMPCOL.img` | — | collision objek SA-MP; tanpanya objek bisa ditembus |
| `anim/anim.img` | — | seluruh animasi ped, termasuk berjalan |
| `data/` | — | handling, weapon, vehicle dan IPL yang di-parse saat boot |
| `Text/` | — | string GXT; tanpa ini UI menampilkan teks kosong |
| `Textures/` | — | tekstur lepas yang dipakai sebagai fallback |
| `fonts/` | — | atlas font untuk semua teks |
| `SAMP/` | — | setting dan aset milik klien sendiri |

Nama variannya penting: `samp-lite` bukan `lite`. `bin/build-cache.sh` membangun
`lite` hanya dengan membuang `audio/` dan `movies/`; `samp-lite` juga membuang
encoding texdb ganda dan `anim/cuts.img`, dan direktorinya `<out>/samp-lite/`,
bukan `<out>/lite/`.

## Manifest

Setiap build menulis `manifest-full.json` dan `manifest-lite.json`:

```json
{
 "variant": "lite",
 "target_path": "/storage/emulated/0/GTA/",
 "file_count": 1187,
 "total_bytes": 812345678,
 "files": [{"path": "models/gta3.img", "size": 1234567, "sha256": "…"}]
}
```

`--verify` menghitung ulang ukuran dan SHA-256 tiap entri lalu menyebut file yang
tidak cocok:

```
== verifying lite ==
  CORRUPT  data/handling.cfg
FAIL: lite: 1 file(s) do not match the manifest
```

Itu intinya: manifest boleh dibagikan, byte-nya tidak. Kirim `manifest-lite.json`
ke orang lain dan cache mereka bisa dibuktikan identik tanpa memindahkan satu file
Rockstar pun.

## Mengunduhnya dari dalam aplikasi

`DownloaderActivity` bawaan memakai Play Asset Delivery, yang tidak berbuat apa pun pada
APK hasil sideload. Activity itu dan dependensi `com.google.android.play:asset-delivery`
sudah dihapus: 824 baris Java, dua layout, empat string, dan satu entri manifest, tanpa
satu pun kelas `com/google/android/play/core` tersisa di dex. Sebagai gantinya, build
sideload membuka `DataSetupActivity` saat `/storage/emulated/0/GTA/data` belum ada:

| Langkah | Yang terjadi |
|---|---|
| Pilih varian | `full` atau `lite`, dipilih di layar, bukan saat build |
| Baca manifest | `GTA/manifest-<varian>.json` hasil `bin/build-cache.sh` |
| Periksa isi | ukuran dan SHA-256 tiap entri, tidak ada yang dipercaya dari namanya |
| Unduh sisanya | hanya file yang hilang atau salah; resume `Range` dari `.part` |
| Periksa lagi | isi harus cocok dengan manifest sebelum layar menyatakan selesai |

Arahkan ke server yang menghosting tree buatanmu sendiri:

```ini
; /storage/emulated/0/GTA/SAMP/settings.ini
[download]
url = https://host-kamu/gtasa/
```

Klien lalu meminta `https://host-kamu/gtasa/<path relatif>`. Transfer diulang tiga
kali dengan backoff eksponensial dan sedikit jitter, file yang hash-nya tidak cocok
dihapus (bukan disimpan), dan path manifest yang keluar dari direktori tujuan
(`..`, garis miring di depan) ditolak.

## Kenapa tidak di-host di sini

| Penghalang | Rincian |
|---|---|
| Batas file GitHub | 100 MB per file, keras |
| Batas asset Release | 2 GB per asset; `full` itu satu blob 1,5–2,5 GB |
| Batas lunak repo | ~2 GB, dan git menyimpan setiap salinan historis sebuah blob |
| DMCA | Rockstar rutin menurunkan aset GTA yang didistribusikan ulang; repo source ikut hilang |

`lite` tidak menghindari satu pun dari itu.

Cara legal memberi pemain instalasi sekali klik: host cache yang **kamu bangun dari
salinanmu sendiri** di servermu sendiri, lalu arahkan downloader klien ke sana
(lihat *Mengunduhnya dari dalam aplikasi* di atas). Itu keputusanmu, servermu,
risikomu, bukan sesuatu yang dilakukan repo ini.
