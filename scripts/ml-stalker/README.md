# ML Stalker 2.0.0 (paket script RoCat)

Stalk penuh akun Mobile Legends dari User ID + Zone ID, langsung dari
HP lewat protokol game resmi Moonton (guest login TCP + SDP/zstd,
tanpa akun/JWT/pihak ketiga). Port dari `lib/scrapers/mlbb.js` +
`plugins/tools/mlstalk.js` roccky_bot; logika frame/enkripsi/SDP/
parser/mutex/deadline sama persis, hanya adaptasi CommonJS
(`require('net')`/`require('zlib')` dari bridge RoCat) + satu
perbaikan `frame.body` → `frame` di `profile()`.

## Cara pakai

1. Impor `ml-stalker.zip` di RoCat (butuh build dengan bridge
   TCP+zlib; manifest meminta izin `permissions.tcp`).
2. Isi User ID + Zone ID, atau tempel format `12345678 (2201)` /
   `12345678|2201`, lalu tekan **Cek Stalk**.
3. Sukses → kartu profil lengkap (nama/title/tag, rank + poin,
   credit score, signature, lokasi, likes/followers, jumlah
   hero/skin, kolektor, afinitas, terakhir login — hanya field yang
   benar-benar dikembalikan server). Tombol **Statistik / Hero
   Teratas / Match Terakhir / Profil** membaca cache hasil stalk
   (5 menit), tanpa koneksi baru. **Salin Hasil** menyalin teks
   tampilan aktif. Riwayat 10 cek terakhir tersimpan di perangkat;
   ketuk untuk cek ulang (stalk baru).

Satu sesi guest pada satu waktu (antre lewat mutex, deadline ~20
detik) karena login guest paralel saling membatalkan.

## Batas jujur: kode 3600

Server zone Moonton dikenal menolak sesi guest protokol ini dengan
**kode 3600** (terbukti di roccky_bot; menaikkan versi klien tidak
memperbaikinya). Paket ini **belum diuji live** — bila penolakan itu
terjadi di HP, error ditampilkan apa adanya (kode + penyebab), lalu
otomatis fallback:

1. API publik cek nickname `api.isan.eu.org` → nickname + negara.
2. Bila API gagal (selain ID tidak ditemukan): WebView latar ke
   halaman top-up Codashop, ID+Zone diisi otomatis, nickname dibaca
   dari DOM. Popup hanya muncul bila ada captcha/Cloudflare untuk
   diselesaikan manual; setelah beres popup menutup sendiri dan
   proses lanjut otomatis. Tidak ada bypass captcha.

Hasil fallback hanya nickname + negara/region + validitas ID;
rank/hero/skin/statistik memang tidak tersedia tanpa sesi guest
yang diterima server.

## Isi paket

- `main.js` — UI Canvas.
- `lib/mlbb.js` — protokol TCP guest (port bot).
- `lib/stalk.js` — orkestrasi stalk → cache → fallback.
- `lib/format.js` — format profil/statistik/hero/match.
- `lib/nickname.js` — fallback nickname (API + WebView Codashop).
- `assets/icon.svg`, `manifest.json` (izin: tcp, browser, storage;
  domain: `login.ml.youngjoygame.com`, `api.isan.eu.org`,
  `codashop.com`. Host server zone dikembalikan server auth saat
  runtime dan divalidasi bukan alamat privat oleh `lib/mlbb.js`).

Bangun ulang zip: `node scripts/build-ml-stalker-zip.mjs`
(deterministik, `test/` dikecualikan). Test offline:
`node --test "scripts/ml-stalker/test/*.test.js"`.
