# RemoteGallery API

Backend kecil untuk aplikasi Android RemoteGallery. Berjalan di Railway dengan Railway Storage Bucket (S3-compatible).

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

 Railway akan menyediakan variabel bucket sebagai *variable reference* ke service. Bucket bersifat privat; semua akses file memakai presigned URL berumur 10 menit.

## Jalankan lokal

```powershell
cd server
npm install
Copy-Item .env.example .env
# isi .env
npm run dev
```

Cek: `curl http://localhost:3000/health`

## Endpoint

| Method | Path | Role | Fungsi |
|---|---|---|---|
| GET | `/health` | — | Health check |
| POST | `/api/pair` | — | Viewer minta sesi; dapat kode 6 digit + viewerToken |
| POST | `/api/pair/approve` | — | Owner memasukkan kode; dapat ownerToken |
| GET | `/api/session` | viewer/owner | Status sesi + status permintaan |
| POST | `/api/request` | viewer | Minta daftar gambar |
| POST | `/api/request/respond` | owner | Izinkan / tolak permintaan |
| POST | `/api/upload-url` | owner | Dapat presigned PUT URL |
| POST | `/api/files` | owner | Daftarkan metadata gambar |
| POST | `/api/upload/done` | owner | Tutup izin upload |
| GET | `/api/files` | viewer | Daftar gambar + presigned GET URL |
| GET | `/api/files/:id/url` | viewer | URL segar untuk buka/download |
| DELETE | `/api/session` | viewer/owner | Cabut sesi |

## Dashboard web

Buka URL publik service di browser (`https://<service>.up.railway.app/`). Halaman yang sama melayani dua panel:

- **Viewer**: tekan *Minta akses*, berikan kode 6 digit ke aplikasi pemilik, lalu pemilik menyetujui di HP. Setelah itu tekan *Minta daftar gambar* untuk melihat dan mengunduh gambar. Alurnya tetap sama seperti aplikasi Android — tidak ada akses tanpa persetujuan.
- **Admin**: masukkan `DASHBOARD_TOKEN` untuk melihat ringkasan sesi (status, perangkat, jumlah gambar, waktu kedaluwarsa). Kode pairing sengaja tidak ditampilkan.

Tambahan endpoint:

| Method | Path | Fungsi |
|---|---|---|
| GET | `/api/admin/sessions` | Ringkasan sesi (butuh `Bearer DASHBOARD_TOKEN`) |

## Catatan biaya

Paket Free Railway memberi kredit $1/bulan dan service tidur saat idle. Pasang **Hard Usage Limit** di dashboard agar tidak melebihi kredit. Upload dari HP langsung ke bucket via presigned URL tidak dikenakan *service egress*.
