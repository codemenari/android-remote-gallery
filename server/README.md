# RemoteGallery API + Relay

Backend untuk aplikasi Android RemoteGallery. Berjalan di Railway dengan Railway Storage Bucket (S3-compatible) yang dipakai **hanya untuk metadata sesi**. Gambar tidak disimpan di server maupun bucket.

Saat membuat service di Railway, set **Root Directory = `server`** agar `package.json` dan `railway.json` di folder ini yang dipakai.

## Variabel lingkungan

Salin `.env.example` menjadi `.env` untuk menjalankan lokal, atau isi variabel di dashboard Railway:

- `BUCKET` — nama bucket unik dari tab Credentials
- `ACCESS_KEY_ID`
- `SECRET_ACCESS_KEY`
- `REGION` — biasanya `auto`
- `ENDPOINT` — mis. `https://t3.storageapi.dev`
- `JWT_SECRET` — string acak panjang; **wajib diganti**
- `DASHBOARD_TOKEN` — token untuk tab Admin; kosongkan untuk menonaktifkan
- `PORT` — default `3000`

Railway menyediakan variabel bucket sebagai *variable reference* ke service.

## Jalankan lokal

```powershell
cd server
npm install
Copy-Item .env.example .env
# isi .env dengan kredensial bucket
npm run dev
```

Cek: `curl http://localhost:3000/health`

## Endpoint HTTP

| Method | Path | Role | Fungsi |
|---|---|---|---|
| GET | `/health` | — | Health check |
| POST | `/api/pair` | — | Viewer minta sesi; dapat kode 6 digit + viewerToken |
| POST | `/api/pair/approve` | — | Owner memasukkan kode; dapat ownerToken |
| GET | `/api/session` | viewer/owner | Status sesi + `ownerOnline` |
| DELETE | `/api/session` | viewer/owner | Cabut sesi |
| GET | `/api/admin/sessions` | `DASHBOARD_TOKEN` | Ringkasan sesi |

## Protokol WebSocket `/ws`

Koneksi dibuka di `wss://<domain>/ws`. Pesan pertama wajib:

```json
{ "type": "auth", "token": "<JWT>", "role": "owner" | "viewer" }
```

Balasan sukses: `{ "type": "authOk", "role": "..." }`.

Viewer mengirim permintaan; server meneruskannya ke owner yang sedang terhubung pada sesi yang sama, lalu meneruskan balasan kembali ke viewer. `relayId` dipakai server untuk mencocokkan balasan, `id` dipakai klien untuk mencocokkan respons.

| Arah | `type` | Isi penting |
|---|---|---|
| viewer → owner | `list` | — |
| owner → viewer | `listResult` | `files: [{id, name, contentType, size}]` |
| viewer → owner | `thumb` | `fileId` |
| owner → viewer | `thumbResult` | `fileId`, `contentType`, `data` (base64 JPEG) |
| viewer → owner | `file` | `fileId` |
| owner → viewer | `fileResult` | `fileId`, `name`, `contentType`, `data` (base64) |
| viewer → owner | `logList` | — (hanya jika toggle Ketikan ON) |
| owner → viewer | `logListResult` | `files: [{id, name, contentType, size}]` |
| viewer → owner | `logFile` | `fileId` (tanggal, mis. `2026-12-01`) |
| owner → viewer | `logFileResult` | `fileId`, `name`, `contentType`, `data` (base64 teks) |
| kedua arah | `error` | `error` |

Jika owner offline, viewer mendapat `{ "type": "error", "id": "...", "error": "Pemilik sedang offline" }`. Batas frame 20 MB; gambar lebih dari 10 MB ditolak owner.

## Dashboard web

Buka URL publik service di browser (`https://<service>.up.railway.app/`). Dashboard ini adalah **viewer**; aplikasi Android hanya berperan sebagai perangkat sumber/pemilik.

- **Viewer**: *Minta akses* → kode 6 digit → pemilik menyetujui di HP → nyalakan toggle **Galeri** → daftar gambar dimuat lewat WebSocket. Tombol **Download** mengambil file dari HP pemilik dan menyimpannya di browser.
- **Log ketikan**: tab tambahan. Hanya aktif jika pemilik menyalakan toggle **Ketikan** dan mengaktifkan Accessibility Service manual. Log demo berisi teks yang diketik di kolom demo aplikasi RemoteGallery, disimpan per tanggal di HP pemilik, dan dikirim ke browser hanya saat tombol **Buka** ditekan. Tidak ada ketikan aplikasi lain yang direkam.
- **Admin**: masukkan `DASHBOARD_TOKEN` untuk melihat status sesi, perangkat, dan apakah pemilik sedang online. Kode pairing sengaja tidak ditampilkan.

Setelah pairing, kedua toggle **default OFF**. Toggle disabled sebelum ada sesi aktif dan dipaksa mati saat sesi dicabut.

## Catatan biaya

Paket Free Railway memberi kredit $1/bulan dan service tidur saat idle. Saat kredit habis, service berhenti otomatis sampai siklus berikutnya. Karena hard limit minimum Railway adalah $10, untuk paket Free gunakan **Custom email alert** di https://railway.com/workspace/usage → **Set Usage Limits** → **Compute Usage**.

Byte gambar lewat relay WebSocket ikut egress service. Untuk pemakaian wajar (beberapa gambar per sesi) kredit Free biasanya cukup; hindari mengunduh galeri besar berulang kali.
