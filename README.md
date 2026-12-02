# RemoteGallery

Aplikasi Android sebagai **perangkat sumber gambar**, dengan **dashboard web sebagai viewer**. Akses diberikan lewat persetujuan eksplisit, tanpa ikon tersembunyi. Tidak ada pembacaan notifikasi, ketikan lintas aplikasi, atau layar. Modul Accessibility Service yang ada hanya untuk demo dan dibatasi pada kolom input milik aplikasi ini.

## Konsep

Gambar **tidak pernah di-upload** ke server. Server hanya menjadi jembatan (relay WebSocket):

```
dashboard web (viewer) ──wss://──> Railway ──wss://──> HP Android (sumber gambar)
                       <──── list / thumbnail / file asli ────
```

- HP Android berisi galeri yang dilihat. Aplikasinya hanya punya satu peran: **Pemilik/sumber**.
- **Multi-perangkat:** beberapa HP sumber bisa terhubung ke satu dashboard. Setiap HP punya `deviceId` tetap dan sesinya sendiri; viewer memilih HP lewat dropdown **Perangkat** di dashboard.
- Viewer adalah **dashboard web** di `https://<service>.up.railway.app/`, bukan aplikasi Android kedua.
- HP sumber harus online. Setelah tersambung, koneksi dipegang oleh **foreground service** (notifikasi "RemoteGallery session") — menutup layar aplikasi atau menggesernya dari Recents tidak mematikan layanan.
- **Tidak ada kode pairing.** Dashboard web otomatis tersambung ke sesi perangkat yang dipilih. Akses data tetap dikunci toggle **Galeri** dan **Ketikan**; keduanya **OFF** sampai dinyalakan pemilik di HP yang bersangkutan.
- Toggle Ketikan hanya bisa ON jika Accessibility Service diaktifkan manual di Settings. Perekaman demo hanya menangkap teks di kolom input aplikasi ini, bukan aplikasi lain.
- Sesi diperpanjang otomatis oleh aplikasi pemilik tiap 5 menit (maksimal 12 jam), dan token owner diperbarui otomatis bila kedaluwarsa.
- Mencabut sesi memaksa kedua toggle mati.

## Layanan latar & restart

- **Tutup aplikasi (Back/Home) atau geser dari Recents** → Activity tertutup, tetapi `SessionService` tetap berjalan; `onTaskRemoved` langsung menyambungkan ulang relay. Dashboard tetap melihat pemilik online.
- **Setelah HP di-reboot** → `BootReceiver` menjalankan service otomatis begitu `BOOT_COMPLETED` diterima (setelah layar pertama kali dibuka).
- **Setelah aplikasi di-update** → `MY_PACKAGE_REPLACED` juga memicu service kembali.
- **Force Stop dari Settings** → Android memblokir semua broadcast sampai aplikasi dibuka sekali oleh pengguna. Ini kebijakan sistem dan tidak bisa dihindari aplikasi mana pun; setelah dibuka lagi, service hidup kembali sendiri.
- **Layar mati di HP OEM tertentu (itel/Transsion: Hiber)** → sistem membekukan proses dan melepas wake lock. Aplikasi sudah menyediakan alarm reconnect tiap 30 detik, tapi tetap disarankan menambahkan RemoteGallery ke daftar whitelist **Power Saving/Hiber** lewat tombol di aplikasi.

## Struktur

- `app/` — aplikasi Android (Java), package `com.remotegallery`, **khusus perangkat sumber**
- `server/` — API Node/Express + relay WebSocket + dashboard web untuk Railway
- `docs/UPLOAD_SERVER.md` — tutorial deploy lengkap

## Cara kerja

1. Buka dashboard web. Tidak ada kode pairing: pilih HP sumber di dropdown **Perangkat**; dashboard otomatis tersambung ke sesi HP itu.
2. Di aplikasi Android, sesi dibuat otomatis saat aplikasi dibuka dan perangkat didaftarkan dengan ID tetap. Kedua toggle masih OFF.
3. Pemilik menyalakan toggle **Galeri** di HP yang dipilih → dashboard menampilkan daftar gambar beserta thumbnail.
4. Tekan **Download** pada gambar → file dikirim dari HP dan disimpan oleh browser.
5. Untuk belajar Accessibility: aktifkan layanan di Settings, nyalakan toggle **Ketikan**, ketik di kolom demo, lalu buka tab **Log ketikan** di dashboard. File log per tanggal dikirim hanya saat dibuka.
6. Pemilik (dari aplikasi) atau viewer (dari dashboard) bisa mencabut sesi kapan saja. Mencabut satu perangkat tidak memengaruhi perangkat lain.

## Menyiapkan Railway

Panduan lengkap: [`docs/UPLOAD_SERVER.md`](docs/UPLOAD_SERVER.md).

1. Buat project Railway, tambahkan **Bucket** dan service Node dari folder `server/` (set **Root Directory = `server`**).
2. Hubungkan variabel bucket: `BUCKET`, `ACCESS_KEY_ID`, `SECRET_ACCESS_KEY`, `REGION`, `ENDPOINT`. Bucket dipakai hanya untuk metadata sesi — bukan gambar.
3. Isi `JWT_SECRET` (string acak panjang, wajib) dan opsional `DASHBOARD_TOKEN`.
4. Deploy, lalu **Generate Domain** di Settings → Networking.
5. Untuk paket Free, cukup **Custom email alert**; hard limit minimum Railway adalah $10.

Detail endpoint ada di [`server/README.md`](server/README.md).

## Menyiapkan Android

1. Buka folder ini di Android Studio.
2. Jalankan `./gradlew assembleDebug` atau tombol Run. SDK: `D:\0-SDK\Android`, JDK 21 dari Android Studio (diatur di `gradle.properties`).
3. Aplikasi langsung membuka halaman Pemilik (tanpa menu/tombol tambahan). Isi **URL API Railway** dengan domain service jika berbeda dari bawaan.
4. Berikan izin **Foto dan video** saat diminta.
5. Aplikasi membuat sesi otomatis saat dibuka dan mendaftarkan perangkat dengan `deviceId` tetap (tombol **Sambungkan otomatis** tersedia jika perlu ulang). URL disimpan otomatis.
6. Ulangi instalasi di HP lain dengan URL yang sama; semua perangkat muncul di dropdown dashboard.

## Build

Debug APK: `app/build/outputs/apk/debug/app-debug.apk`

## Catatan

- Aplikasi hanya menerima URL `https://`. Untuk uji lokal lewat HTTP, ubah sementara `android:usesCleartextTraffic="true"` di `AndroidManifest.xml`.
- Hubungan `wss://…/ws` diturunkan otomatis dari URL API yang disimpan.
- Sesi diperpanjang tiap 5 menit lewat `POST /api/session/refresh` (maks 12 jam); jika token owner kedaluwarsa, aplikasi menghubungkan ulang otomatis tanpa kode.
- Service hanya hidup selama sesi masih valid; mencabut/menghapus sesi menghentikan service dan alarm reconnect-nya.
- Tanpa pairing, siapa pun yang tahu URL dashboard bisa membuka sesi — data tetap terkunci toggle Galeri/Ketikan di HP.
- Setiap HP menyimpan `deviceId` di prefs privat. ID ini bertahan setelah restart/revoke, jadi dashboard tidak membuat entri ganda. Metadata perangkat disimpan di bucket (hanya label/ID/status), bukan gambar.
- Service sekarang aman saat aplikasi ditutup: URL kosong dari prefs yang rusak jatuh ke URL bawaan, dan alarm reconnect memakai alarm inexact agar tidak memicu `SecurityException` di Android 12+.
- Nilai bawaan `JWT_SECRET` ditolak saat `NODE_ENV=production`.
