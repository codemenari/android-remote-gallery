# Tutorial: Deploy Server RemoteGallery ke Railway

Panduan menaruh server RemoteGallery ke Railway, menghubungkannya dengan Railway Storage Bucket, dan menguji alur **remote browse** dari dashboard web ke HP Android.

> **Konsep penting:** gambar tidak di-upload ke server. HP pemilik tetap menjadi sumber file. Server hanya menjadi jembatan WebSocket antara viewer dan pemilik. Bucket dipakai hanya untuk metadata sesi.

Paket **Free** Railway cukup untuk belajar: $0/bulan, tanpa kartu, kredit pemakaian $1/bulan, service tidur saat idle.

---

## 1. Persiapan

- Akun Railway: https://railway.com — daftar dengan GitHub (disarankan agar mendapat trial penuh).
- Folder project: `RemoteGallery/`, dengan backend di `server/`.
- Node.js lokal hanya diperlukan jika ingin mencoba server sebelum deploy.

## 2. Buat project dan bucket

1. Railway → **New Project** → **Empty Project**.
2. **New** → **Bucket** → pilih region → deploy.
3. Buka bucket → tab **Credentials**, lalu salin:
   - `BUCKET`
   - `ACCESS_KEY_ID`
   - `SECRET_ACCESS_KEY`
   - `REGION` (biasanya `auto`)
   - `ENDPOINT` (mis. `https://t3.storageapi.dev`)

Bucket bersifat privat. Karena hanya menyimpan metadata sesi (bukan gambar), ukurannya tetap kecil.

## 3. Push kode ke GitHub

Dari folder `RemoteGallery`:

```powershell
git init
git add .
git commit -m "RemoteGallery remote browse"
git remote add origin https://github.com/<user>/<repo>.git
git push -u origin main
```

`.env` dan `node_modules/` sudah masuk `.gitignore`, jadi tidak ikut terpush.

## 4. Buat service API

1. Di project Railway yang sama → **New** → **GitHub Repo** → pilih repo.
2. Set **Root Directory = `server`** agar `package.json` dan `railway.json` yang dipakai.
3. Railway mendeteksi Node lewat NIXPACKS dan menjalankan `npm install` lalu `node index.js`.

## 5. Isi variabel lingkungan

Tab **Variables** pada service:

| Variabel | Nilai |
|---|---|
| `BUCKET` | dari Credentials bucket |
| `ACCESS_KEY_ID` | dari Credentials bucket |
| `SECRET_ACCESS_KEY` | dari Credentials bucket |
| `REGION` | `auto` |
| `ENDPOINT` | dari Credentials bucket |
| `JWT_SECRET` | string acak panjang, wajib diganti |
| `DASHBOARD_TOKEN` | string acak untuk panel Admin |

Untuk 5 variabel bucket, gunakan **Add Variable → Reference** agar nilai diambil langsung dari bucket.

Buat nilai acak di PowerShell:

```powershell
[Convert]::ToHexString([System.Security.Cryptography.RandomNumberGenerator]::GetBytes(32)).ToLowerInvariant()
```

Jangan mengisi `PORT` manual. Railway menyuntik `PORT` sendiri dan kode sudah membacanya lewat `process.env.PORT`.

## 6. Deploy dan cek

1. Tunggu deploy selesai, lalu buka tab **Deployments** untuk melihat log.
2. Settings → **Networking** → **Generate Domain**.
3. Uji di browser:
   - `https://<service>.up.railway.app/health` → `{"ok":true,"service":"remotegallery-api"}`
   - `https://<service>.up.railway.app/` → dashboard
4. Log server saat start harus berbunyi `RemoteGallery API + relay listening on :<port>`.

## 7. Pasang URL di aplikasi Android

1. Buka aplikasi — langsung masuk ke halaman **Pemilik perangkat** (tidak ada menu/tombol pembuka).
2. Isi **URL API Railway** dengan `https://<service>.up.railway.app` jika berbeda dari nilai bawaan.
3. Aplikasi langsung membuat sesi otomatis (tombol **Sambungkan otomatis** tersedia untuk mencoba ulang).
4. URL harus `https://` karena manifest memakai `usesCleartextTraffic="false"`. Alamat WebSocket (`wss://…/ws`) diturunkan otomatis dari URL ini.

## 8. Uji alur lengkap

1. Install APK di HP yang galerinya ingin dilihat (perangkat sumber). Aplikasi Android hanya berperan sebagai pemilik/sumber — viewer ada di browser.
2. Di HP sumber: buka aplikasi (langsung masuk halaman Pemilik), isi URL Railway jika perlu, lalu berikan izin **Foto dan video** jika diminta. Perangkat otomatis terdaftar dengan `deviceId` tetap.
3. Di browser (dashboard web): pilih HP sumber di dropdown **Perangkat**. Dashboard otomatis tersambung ke sesi HP itu — tidak ada kode pairing.
4. Nyalakan toggle **Galeri** di HP. Dashboard langsung menampilkan daftar gambar dari galeri HP sumber beserta thumbnail.
5. Tekan **Download** pada gambar → file dikirim dari HP sumber dan disimpan oleh browser.
6. Pemilik (dari aplikasi) atau viewer (dari dashboard) bisa menekan **Cabut sesi** kapan saja. Hanya perangkat itu yang terpengaruh.

Untuk menambah HP lain, ulangi langkah 1–2 di HP tersebut dengan URL Railway yang sama. Kedua HP muncul sebagai pilihan terpisah di dropdown; toggle Galeri/Ketikan diatur sendiri-sendiri per HP.

Jika HP sumber offline atau aplikasinya tertutup, dashboard menampilkan pesan *menunggu pemilik online*. Tidak ada gambar yang dikirim tanpa sesi aktif dan toggle izin yang dinyalakan.

## 9. Cara kerja remote browse

1. Pemilik membuka koneksi `wss://<domain>/ws` dan mengirim `{type:"auth", role:"owner", token:...}`.
2. Viewer membuka koneksi yang sama dengan `role:"viewer"`.
3. Viewer mengirim `{type:"list"}` → pemilik membaca `MediaStore.Images.Media` dan membalas `listResult`.
4. Untuk tiap item, viewer mengirim `{type:"thumb", fileId}` → pemilik mengecilkan gambar dan membalas `thumbResult` (base64 JPEG).
5. Saat viewer menekan Download, viewer mengirim `{type:"file", fileId}` → pemilik membaca file asli dan membalas `fileResult` (base64).
6. Server mencocokkan permintaan dan balasan memakai `relayId`; klien memakai `id`.

Tidak ada endpoint upload, tidak ada presigned URL, dan tidak ada file gambar di bucket.

## 10. Pengamanan biaya

- Paket **Free** memberi kredit $1/bulan tanpa kartu. Saat kredit habis, service berhenti otomatis sampai siklus berikutnya — sudah ada batas alami.
- Batas **hard limit minimum Railway adalah $10**, jadi tidak bisa dipakai untuk mengunci kredit $1. Untuk paket Free, gunakan **Custom email alert** saja.
- Lokasi pengaturan: https://railway.com/workspace/usage → **Set Usage Limits** → bagian **Compute Usage** → atur *Custom email alert* (atau *Hard limit* setelah naik paket). Perlu role admin workspace. Bisa juga lewat CLI: `railway usage limit status` dan `railway usage limit set --target workspace --soft 75 --hard 125`.
- Hard limit baru relevan setelah naik ke paket **Hobby** ($5/bulan, kartu wajib).
- Byte gambar lewat relay ikut egress service. Unduh gambar secukupnya agar kredit tidak cepat habis.

## 11. Troubleshooting

| Gejala | Penyebab / solusi |
|---|---|
| `401 Token tidak valid` | Token 12 jam kedaluwarsa → aplikasi owner akan menyambung ulang otomatis; jika masih gagal, buka aplikasi |
| `Pemilik belum terhubung` (409) | HP pemilik belum membuat sesi → buka aplikasi RemoteGallery di HP |
| `Pemilik sedang offline` | Aplikasi pemilik tertutup atau notifikasi sesi dihapus → buka lagi halaman Pemilik |
| Daftar gambar kosong | Izin galeri belum diberikan, atau memang tidak ada foto di perangkat |
| `Gambar tidak bisa dibaca` | File sudah dipindah/dihapus dari galeri pemilik → tekan *Muat ulang daftar* |
| `Ukuran gambar melebihi 10 MB` | Batasi ukuran foto atau kompres di perangkat pemilik |
| Panel Admin `503` | `DASHBOARD_TOKEN` kosong di Railway |
| Android gagal konek | Harus `https://`; untuk tes HTTP ubah sementara `usesCleartextTraffic="true"` |

## 12. Uji lokal opsional

```powershell
cd server
npm install
Copy-Item .env.example .env
# isi .env dengan kredensial bucket
npm run dev
```

Cek: `curl http://localhost:3000/health`

Untuk uji WebSocket tanpa bucket, jalankan client Node dengan `ws` dan alur `auth` → `list` → `thumb` → `file` seperti tabel di bagian 9. Endpoint admin hanya aktif jika `DASHBOARD_TOKEN` diisi. Nilai bawaan `JWT_SECRET` akan ditolak saat `NODE_ENV=production`.
