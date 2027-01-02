# Manus AI — paket script RoCat

Paket ZIP script RoCat (engine QuickJS) untuk memakai [Manus](https://manus.im)
dari aplikasi RoCat: buat akun via temp-mail, login, lihat kredit/model/task,
buat task, kelola multi-akun, dan ekspor session untuk roccky_bot.

## Isi paket

```
manifest.json          id "manus-ai", engine "quickjs", izin domain + browser + storage
main.js                UI (handler global onLaunch, tombol, dll.)
lib/manus-api.js       klien baca api.manus.im (kredit/model/sesi/task)
lib/tempmail.js        TempMail.id (Livewire) → generator.email (fallback)
lib/manus-auth.js      orkestrasi daftar/login/task di latar + popup tantangan
lib/accounts.js        multi-akun + cooldown + ekspor session
assets/icon.svg
README.md              berkas ini (ikut di ZIP)
test/*.test.js         test Node (TIDAK ikut di ZIP)
```

ZIP dibangun dengan `node scripts/build-manus-zip.mjs` dari root repo rocat-app;
manifest berada di root ZIP, `test/` dikecualikan, README disertakan.

## Cara kerja

### API Manus (terverifikasi dari roccky_bot)

Endpoint baca di `api.manus.im`, auth cookie `session_id` (JWT) +
`Authorization: Bearer <session_id>`:

- `POST /user.v1.UserService/GetAvailableCredits` (Connect RPC JSON)
- `POST /session.v1.SessionService/ListSessions` (Connect RPC JSON)
- `GET /api/chat/listMainModelCandidates`
- `GET /api/chat/getSessionV2?sessionId=…`
- `GET /api/chat/getSessionOutline?sessionId=…`
- `GET /api/chat/getSessionFilesV2?sessionId=…`

Membuat task lewat API **tidak** dilakukan: task creation web Manus berjalan
lewat websocket yang protokolnya tidak terdokumentasi. Task dibuat lewat
otomasi UI `manus.im/app` di WebView latar, lalu dipantau via
`ListSessions`/`getSessionV2` sampai status terminal atau berhenti berubah.

### Buat akun

1. Cek cooldown (lihat di bawah).
2. Buat inbox temp-mail: **TempMail.id** dulu, fallback **generator.email**
   bila inbox gagal dibuat.
3. Password kuat acak dibuat (tidak pernah ditampilkan/dilog).
4. Browser membuka halaman login/daftar Manus **di latar** (tanpa popup),
   email+password diisi otomatis (selector multi-kandidat) dan disubmit.
5. **Tantangan** (captcha Turnstile/hCaptcha/reCAPTCHA, Cloudflare):
   popup WebView baru ditampilkan, kamu menyelesaikannya sendiri; script
   mendeteksi tantangan hilang, popup menutup sendiri, dan proses lanjut
   otomatis (tombol Selesai/Batal tetap fallback). Script tidak membypass
   captcha dan tidak retry membabi buta saat rate limit.
6. Kode OTP email ditunggu dari inbox (maks 3 menit) dan diisi otomatis
   di latar (kode tidak ditampilkan/dilog).
7. **Verifikasi nomor HP**: popup WebView ditampilkan untuk kamu
   selesaikan; setelah terdeteksi selesai, popup menutup dan proses
   lanjut otomatis. Tidak ada bypass HP.
8. Cookie `session_id` diambil dari `browser.cookies()`, diverifikasi via
   API kredit, lalu akun disimpan terenkripsi di `RoCat.secureStorage`
   (`email`, `password`, `cookie`, `provider`, `createdAt`).

Bila domain temp-mail ditolak Manus (atau OTP tidak datang), provider
berikutnya dicoba **sekali**. Kegagalan lain dilaporkan spesifik: domain
ditolak / captcha timeout / OTP tidak datang / verifikasi HP / selector
berubah (dengan path screenshot bila browser menyediakannya).

### Cooldown buat akun

Pola yang sama dengan roccky_bot: **1 jam hanya setelah akun benar-benar
tercipta** dan terverifikasi; percobaan gagal hanya jeda anti-spam 1 menit.
Cooldown disimpan di storage biasa dan bertahan melewati logout/hapus akun.

### Login

- **Email + password** di latar (autofill; popup hanya bila ada captcha).
- **Paste cookie**: header Cookie lengkap, baris Netscape, atau nilai
  `session_id` saja; diverifikasi via API sebelum disimpan.
- **Manual di WebView**: popup tampil, kamu login sendiri; script
  mengambil cookie setelah session terdeteksi atau kamu menekan
  Selesai/Done.
- **Akun tersimpan**: memakai password tersimpan akun aktif tanpa
  menampilkannya.

Session kedaluwarsa (HTTP 401/403) menandai akun "perlu login ulang".

### Multi-akun & logout

Daftar akun tersimpan menampilkan email, kredit terakhir, dan status aktif;
bisa ganti akun dan hapus akun (dengan konfirmasi). **Logout** hanya
menghapus cookie tersimpan — password akun temp-mail tetap tersimpan
terenkripsi, jadi bisa login lagi tanpa membuat akun baru. Hapus akun
menghapus semuanya dari perangkat. Semua rahasia hanya di
`RoCat.secureStorage`; storage biasa hanya metadata non-rahasia + cooldown.

### Ekspor session untuk roccky_bot

Tombol **Ekspor Session** meminta passphrase (min. 8 karakter) lalu
menampilkan **sekali** kode pairing teks JSON untuk disalin:

```json
{"type":"rocat.manus.session","version":1,"exportedAt":"2027-01-02T00:00:00.000Z",
 "account":{"email":"…","name":"…"},"salt":"<base64url>","data":"<base64url>","mac":"<base64url>"}
```

Skema persis (untuk importer roccky_bot nanti):

- `salt` = 16 byte acak, base64url tanpa padding.
- Keystream blok `i` (i = 0, 1, …) =
  `SHA-256( utf8(passphrase) || salt || utf8(":" + i) )`.
- `data` = `utf8(sessionId)` XOR keystream sepanjang plaintext, base64url.
- `macKey` = `SHA-256( utf8(passphrase) || salt || utf8(":hmac") )`.
- `mac` = `HMAC-SHA-256( macKey, salt || dataBytes )`, base64url.

Importer: verifikasi `mac` (passphrase salah/rusak → gagal), lalu XOR ulang
`data` dengan keystream yang sama untuk mendapatkan `sessionId`.
**Password tidak ikut diekspor.** Perlakukan kode pairing seperti password;
jangan kirim passphrase lewat jalur yang sama.

## Batas jujur / belum terverifikasi live

- **Selector halaman daftar/login dan UI task Manus belum terverifikasi
  live.** Selector dibuat multi-kandidat + probe state halaman (captcha/HP/
  OTP/error), dan kegagalan dilaporkan apa adanya dengan screenshot bila
  ada. URL awal yang dipakai `https://manus.im/login` dan
  `https://manus.im/app`.
- **`browser.cookies()`** diasumsikan mengembalikan cookie `session_id`
  (termasuk yang httpOnly). Bila tidak, alur gagal jujur dan menyarankan
  login via paste cookie. Contract browser juga tidak punya `setCookie`,
  jadi saat buat task script mencoba `document.cookie` (hanya bekerja bila
  tidak httpOnly) dan bila WebView belum login, kamu diminta login manual.
- **TempMail.id mengikat mailbox ke cookie sesi.** Host fetch RoCat
  menggabung semua `set-cookie` respons menjadi satu string dan
  menggabung header `Cookie` manual script dengan cookie jar bersama
  WebView (nilai manual menang per nama); script memecah `set-cookie`
  gabungan secara heuristik (koma di `Expires=` tidak memecah cookie).
  Pembuatan inbox dibatasi timeout per request 15 detik dan total
  30 detik lintas provider, dan kegagalan jaringan host (status 0 +
  `error`) dilaporkan menyebut provider + host + sebab — provider yang
  menggantung berakhir sebagai error jelas, bukan macet "Running".
  Sesi Livewire yang hilang (redirect ke halaman utama) dicoba pulih
  sekali dengan memuat ulang halaman sebelum fallback generator.email
  (yang tidak bergantung set-cookie karena konteks inbox dibangun dari
  alamatnya).
- **Inbox generator.email bersifat publik**: siapa pun yang tahu alamatnya
  bisa membaca isinya. Alamat acak panjang dipakai, tetapi akun hasil
  buat-akun tetap cocoknya untuk task ringan, bukan data sensitif.
- Unduh file hasil task lewat `fetchAsync` + `RoCatUI.save` bersifat
  teks; file biner besar lebih aman diunduh dari manus.im/app.
- Tidak ada bypass captcha, verifikasi HP, atau rate limit, dan tidak ada
  retry membabi buta. Bila Manus meminta captcha/HP, kamu yang
  menyelesaikannya di WebView.

## Test

```sh
node --test "scripts/manus-ai/test/*.test.js"
```

Test memakai fake `fetchAsync`, fake storage/secureStorage, dan fake
browser; tidak ada jaringan. Cakupan: parse cookie/JWT, normalizer
kredit/model/sesi/task, ekstraksi OTP, fallback provider temp-mail,
cooldown, multi-akun, alur auth fake (captcha → OTP → sukses, verifikasi
HP berhenti jujur, domain ditolak → fallback), polling task, dan roundtrip
ekspor session.
