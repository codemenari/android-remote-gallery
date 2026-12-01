# RemoteGallery

Aplikasi Android sebagai **perangkat sumber gambar**, dengan **dashboard web sebagai viewer**. Akses diberikan lewat persetujuan eksplisit, tanpa ikon tersembunyi. Tidak ada pembacaan notifikasi, ketikan lintas aplikasi, atau layar. Modul Accessibility Service yang ada hanya untuk demo dan dibatasi pada kolom input milik aplikasi ini.

## Konsep

Gambar **tidak pernah di-upload** ke server. Server hanya menjadi jembatan (relay WebSocket):

```
dashboard web (viewer) ──wss://──> Railway ──wss://──> HP Android (sumber gambar)
                       <──── list / thumbnail / file asli ────
```

- HP Android berisi galeri yang dilihat. Aplikasinya hanya punya satu peran: **Pemilik/sumber**.
- Viewer adalah **dashboard web** di `https://<service>.up.railway.app/`, bukan aplikasi Android kedua.
- HP sumber harus online dan aplikasinya terbuka (notifikasi "Sesi aktif" menandakan koneksi hidup).
- Pairing hanya membuka sesi. Setelah itu, toggle **Galeri** dan **Ketikan** berstatus **OFF**; viewer baru mendapat akses setelah toggle yang bersangkutan dinyalakan pemilik.
- Toggle Ketikan hanya bisa ON jika Accessibility Service diaktifkan manual di Settings. Perekaman demo hanya menangkap teks di kolom input aplikasi ini, bukan aplikasi lain.
- Sesi otomatis kedaluwarsa setelah 30 menit dan bisa dicabut dari kedua sisi; mencabut sesi memaksa kedua toggle mati.

## Struktur

- `app/` — aplikasi Android (Java), package `com.remotegallery`, **khusus perangkat sumber**
- `server/` — API Node/Express + relay WebSocket + dashboard web untuk Railway
- `docs/UPLOAD_SERVER.md` — tutorial deploy lengkap

## Cara kerja

1. Buka dashboard web → tekan **Minta akses** → muncul kode 6 digit.
2. Berikan kode itu ke pemilik HP. Di aplikasi Android: masukkan kode → **Pair & izinkan**. Kedua toggle masih OFF.
3. Pemilik menyalakan toggle **Galeri** → dashboard menampilkan daftar gambar beserta thumbnail.
4. Tekan **Download** pada gambar → file dikirim dari HP dan disimpan oleh browser.
5. Untuk belajar Accessibility: aktifkan layanan di Settings, nyalakan toggle **Ketikan**, ketik di kolom demo, lalu buka tab **Log ketikan** di dashboard. File log per tanggal dikirim hanya saat dibuka.
6. Pemilik (dari aplikasi) atau viewer (dari dashboard) bisa mencabut sesi kapan saja.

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
5. Masukkan kode 6 digit dari dashboard web dan tekan **Pair & izinkan**. URL disimpan otomatis saat menekan tombol ini.

## Build

Debug APK: `app/build/outputs/apk/debug/app-debug.apk`

## Catatan

- Aplikasi hanya menerima URL `https://`. Untuk uji lokal lewat HTTP, ubah sementara `android:usesCleartextTraffic="true"` di `AndroidManifest.xml`.
- Hubungan `wss://…/ws` diturunkan otomatis dari URL API yang disimpan.
- Sesi kedaluwarsa setelah 30 menit; kode pairing berlaku 5 menit.
- Nilai bawaan `JWT_SECRET` ditolak saat `NODE_ENV=production`.
