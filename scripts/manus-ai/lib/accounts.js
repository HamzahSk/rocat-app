'use strict';
/*
 * Penyimpanan multi-akun Manus + cooldown buat-akun + ekspor session.
 *
 * Rahasia (email, password, cookie session_id) HANYA di secureStorage
 * RoCat (terenkripsi oleh app), satu kunci per akun:
 *   manus.account.<id>  -> JSON { email, password, cookie, provider, createdAt }
 * Storage biasa hanya metadata non-rahasia + cooldown:
 *   manus.meta.v1 -> { activeId, accounts: [{id,email,name,provider,
 *     createdAt,lastCredits,needsRelogin,hasPassword}], cooldown:
 *     { lastSuccessCreateAt, lastAttemptAt } }
 *
 * Cooldown (pola roccky_bot lib/deeparena-session.js): 1 jam HANYA
 * setelah akun benar-benar tercipta; percobaan gagal hanya jeda
 * anti-spam 1 menit. Cooldown bertahan melewati logout/hapus akun.
 *
 * Ekspor session untuk roccky_bot: kode pairing teks JSON
 *   { type:"rocat.manus.session", version:1, exportedAt,
 *     account:{email,name}, salt, data, mac }
 * sessionId dienkripsi keystream SHA-256(passphrase||salt||counter)
 * XOR + HMAC-SHA-256 integritas; salt/data/mac base64url. Password
 * tidak ikut. Format persis didokumentasikan di README paket.
 *
 * DI: createAccountStore({ storage, secureStorage, now, cryptoImpl }).
 * Default: RoCat.storage / RoCat.secureStorage global. Storage dianggap
 * sinkron get/set/remove dengan nilai string (JSON di-encode di sini).
 */

var META_KEY = 'manus.meta.v1';
var SUCCESS_COOLDOWN_MS = 60 * 60 * 1000;
var ATTEMPT_GAP_MS = 60 * 1000;

function AccountsError(code, message) {
  var err = new Error(message);
  err.name = 'AccountsError';
  err.code = code;
  return err;
}
function fail(code, message) { throw AccountsError(code, message); }

/* ---------- byte helpers (tanpa bergantung Buffer shim) ---------- */

function utf8Encode(str) {
  var bytes = [];
  var s = String(str);
  for (var i = 0; i < s.length; i++) {
    var cp = s.charCodeAt(i);
    if (cp >= 0xd800 && cp <= 0xdbff && i + 1 < s.length) {
      var lo = s.charCodeAt(i + 1);
      if (lo >= 0xdc00 && lo <= 0xdfff) { cp = 0x10000 + ((cp - 0xd800) << 10) + (lo - 0xdc00); i++; }
    }
    if (cp < 0x80) bytes.push(cp);
    else if (cp < 0x800) bytes.push(0xc0 | (cp >> 6), 0x80 | (cp & 63));
    else if (cp < 0x10000) bytes.push(0xe0 | (cp >> 12), 0x80 | ((cp >> 6) & 63), 0x80 | (cp & 63));
    else bytes.push(0xf0 | (cp >> 18), 0x80 | ((cp >> 12) & 63), 0x80 | ((cp >> 6) & 63), 0x80 | (cp & 63));
  }
  return bytes;
}
function utf8Decode(bytes) {
  var out = '';
  for (var i = 0; i < bytes.length;) {
    var b0 = bytes[i];
    if (b0 < 0x80) { out += String.fromCharCode(b0); i += 1; }
    else if (b0 >= 0xc2 && b0 < 0xe0 && i + 1 < bytes.length) { out += String.fromCharCode(((b0 & 31) << 6) | (bytes[i + 1] & 63)); i += 2; }
    else if (b0 >= 0xe0 && b0 < 0xf0 && i + 2 < bytes.length) { out += String.fromCharCode(((b0 & 15) << 12) | ((bytes[i + 1] & 63) << 6) | (bytes[i + 2] & 63)); i += 3; }
    else if (b0 >= 0xf0 && i + 3 < bytes.length) {
      var cp = ((b0 & 7) << 18) | ((bytes[i + 1] & 63) << 12) | ((bytes[i + 2] & 63) << 6) | (bytes[i + 3] & 63);
      cp -= 0x10000;
      out += String.fromCharCode(0xd800 + (cp >> 10), 0xdc00 + (cp & 1023)); i += 4;
    } else { out += '�'; i += 1; }
  }
  return out;
}
var B64 = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_';
function base64UrlEncode(bytes) {
  var out = '';
  for (var i = 0; i < bytes.length; i += 3) {
    var a = bytes[i], b = i + 1 < bytes.length ? bytes[i + 1] : 0, c = i + 2 < bytes.length ? bytes[i + 2] : 0;
    out += B64[a >> 2] + B64[((a & 3) << 4) | (b >> 4)];
    if (i + 1 < bytes.length) out += B64[((b & 15) << 2) | (c >> 6)];
    if (i + 2 < bytes.length) out += B64[c & 63];
  }
  return out;
}
function base64UrlDecode(str) {
  var s = String(str || '').replace(/=+$/, '');
  if (!/^[A-Za-z0-9_-]*$/.test(s)) fail('EXPORT_INVALID', 'Kode pairing mengandung karakter tidak valid.');
  var bytes = [];
  for (var i = 0; i < s.length; i += 4) {
    var a = B64.indexOf(s[i]), b = B64.indexOf(s[i + 1] || 'A');
    var c = i + 2 < s.length ? B64.indexOf(s[i + 2]) : -1;
    var d = i + 3 < s.length ? B64.indexOf(s[i + 3]) : -1;
    bytes.push((a << 2) | (b >> 4));
    if (c >= 0) bytes.push(((b & 15) << 4) | (c >> 2));
    if (d >= 0) bytes.push(((c & 3) << 6) | d);
  }
  return bytes;
}
function toBytes(value) {
  if (Array.isArray(value)) return value.slice();
  if (value && typeof value.length === 'number') { // Buffer / Uint8Array
    var out = [];
    for (var i = 0; i < value.length; i++) out.push(value[i] & 255);
    return out;
  }
  if (typeof value === 'string') { // hex?
    if (/^[0-9a-fA-F]+$/.test(value) && value.length % 2 === 0) {
      var hex = [];
      for (var j = 0; j < value.length; j += 2) hex.push(parseInt(value.slice(j, j + 2), 16));
      return hex;
    }
    return utf8Encode(value);
  }
  return [];
}
function bytesToBufferLike(bytes) {
  if (typeof Buffer !== 'undefined' && Buffer.from) return Buffer.from(bytes);
  return bytes;
}

/* ---------- crypto adapter ---------- */

// cryptoImpl: { createHash, createHmac, randomBytes } gaya Node / shim
// RoCat require('crypto'). Default: require('crypto') bila tersedia.
function resolveCrypto(deps) {
  if (deps && deps.cryptoImpl) return deps.cryptoImpl;
  try { return require('crypto'); } catch (e) { return null; }
}
function sha256(cryptoImpl, bytes) {
  if (!cryptoImpl || typeof cryptoImpl.createHash !== 'function') {
    fail('CRYPTO_UNAVAILABLE', 'Modul crypto tidak tersedia di runtime ini, ekspor session tidak bisa dibuat.');
  }
  var hash = cryptoImpl.createHash('sha256');
  hash.update(bytesToBufferLike(bytes));
  return toBytes(hash.digest());
}
function hmacSha256(cryptoImpl, keyBytes, bytes) {
  if (!cryptoImpl || typeof cryptoImpl.createHmac !== 'function') {
    fail('CRYPTO_UNAVAILABLE', 'Modul crypto tidak tersedia di runtime ini, ekspor session tidak bisa dibuat.');
  }
  var mac = cryptoImpl.createHmac('sha256', bytesToBufferLike(keyBytes));
  mac.update(bytesToBufferLike(bytes));
  return toBytes(mac.digest());
}
function randomBytes(cryptoImpl, n) {
  if (cryptoImpl && typeof cryptoImpl.randomBytes === 'function') return toBytes(cryptoImpl.randomBytes(n));
  var out = [];
  for (var i = 0; i < n; i++) out.push(Math.floor(Math.random() * 256));
  return out;
}
function timingSafeEqual(a, b) {
  if (a.length !== b.length) return false;
  var diff = 0;
  for (var i = 0; i < a.length; i++) diff |= a[i] ^ b[i];
  return diff === 0;
}

/*
 * Skema ekspor v1 (persis, untuk importer roccky_bot nanti):
 *   salt      = 16 byte acak
 *   keystream block i (i=0,1,…) = SHA-256( utf8(passphrase) || salt || utf8(":" + i) )
 *   data      = utf8(sessionId) XOR keystream[0..len)
 *   macKey    = SHA-256( utf8(passphrase) || salt || utf8(":hmac") )
 *   mac       = HMAC-SHA-256( macKey, salt || data )
 * salt/data/mac di-encode base64url tanpa padding.
 */
function exportSessionCode(input, deps) {
  deps = deps || {};
  var sessionId = String(input && input.sessionId || '').trim();
  var passphrase = String(input && input.passphrase || '');
  if (!sessionId) fail('EXPORT_INVALID', 'Tidak ada session_id aktif untuk diekspor. Login dulu.');
  if (passphrase.length < 8) fail('EXPORT_PASSPHRASE', 'Passphrase ekspor minimal 8 karakter.');
  var cryptoImpl = resolveCrypto(deps);
  var salt = deps.salt ? toBytes(deps.salt) : randomBytes(cryptoImpl, 16);
  var passBytes = utf8Encode(passphrase);
  var plain = utf8Encode(sessionId);
  var data = [];
  for (var offset = 0, block = 0; offset < plain.length; offset += 32, block++) {
    var stream = sha256(cryptoImpl, passBytes.concat(salt, utf8Encode(':' + block)));
    for (var i = 0; i < 32 && offset + i < plain.length; i++) data.push(plain[offset + i] ^ stream[i]);
  }
  var macKey = sha256(cryptoImpl, passBytes.concat(salt, utf8Encode(':hmac')));
  var mac = hmacSha256(cryptoImpl, macKey, salt.concat(data));
  var payload = {
    type: 'rocat.manus.session',
    version: 1,
    exportedAt: new Date((deps.now || Date.now)()).toISOString(),
    account: {
      email: input.email || null,
      name: input.name || null
    },
    salt: base64UrlEncode(salt),
    data: base64UrlEncode(data),
    mac: base64UrlEncode(mac)
  };
  return JSON.stringify(payload);
}

// Kebalikan exportSessionCode (dipakai test + calon importer bot).
function importSessionCode(code, passphrase, deps) {
  deps = deps || {};
  var payload;
  try { payload = JSON.parse(String(code || '').trim()); }
  catch (e) { fail('EXPORT_INVALID', 'Kode pairing bukan JSON yang valid.'); }
  if (!payload || payload.type !== 'rocat.manus.session' || payload.version !== 1) {
    fail('EXPORT_INVALID', 'Kode pairing bukan ekspor session Manus RoCat versi 1.');
  }
  var cryptoImpl = resolveCrypto(deps);
  var salt = base64UrlDecode(payload.salt);
  var data = base64UrlDecode(payload.data);
  var mac = base64UrlDecode(payload.mac);
  if (!salt.length || !data.length || mac.length !== 32) fail('EXPORT_INVALID', 'Kode pairing rusak (salt/data/mac tidak lengkap).');
  var passBytes = utf8Encode(String(passphrase || ''));
  var macKey = sha256(cryptoImpl, passBytes.concat(salt, utf8Encode(':hmac')));
  var expected = hmacSha256(cryptoImpl, macKey, salt.concat(data));
  if (!timingSafeEqual(expected, mac)) {
    fail('EXPORT_PASSPHRASE', 'Passphrase salah atau kode pairing rusak (HMAC tidak cocok).');
  }
  var plain = [];
  for (var offset = 0, block = 0; offset < data.length; offset += 32, block++) {
    var stream = sha256(cryptoImpl, passBytes.concat(salt, utf8Encode(':' + block)));
    for (var i = 0; i < 32 && offset + i < data.length; i++) plain.push(data[offset + i] ^ stream[i]);
  }
  return {
    sessionId: utf8Decode(plain),
    account: payload.account || {},
    exportedAt: payload.exportedAt || null
  };
}

/* ---------- account store ---------- */

function defaultStorage(kind) {
  if (typeof RoCat !== 'undefined' && RoCat && RoCat[kind]) return RoCat[kind];
  return null;
}
function readJson(store, key) {
  if (!store) return null;
  var raw;
  try { raw = store.get(key); } catch (e) { return null; }
  if (raw == null || raw === '') return null;
  if (typeof raw === 'object') return raw;
  try { return JSON.parse(String(raw)); } catch (e) { return null; }
}
function writeJson(store, key, value) {
  if (!store) fail('STORAGE_UNAVAILABLE', 'Penyimpanan RoCat tidak tersedia di runtime ini.');
  store.set(key, JSON.stringify(value));
}

function createAccountStore(deps) {
  deps = deps || {};
  var storage = deps.storage || defaultStorage('storage');
  var secureStorage = deps.secureStorage || defaultStorage('secureStorage');
  var now = deps.now || Date.now;
  var cryptoImpl = resolveCrypto(deps);

  function readMeta() {
    var meta = readJson(storage, META_KEY) || {};
    return {
      activeId: typeof meta.activeId === 'string' ? meta.activeId : null,
      accounts: Array.isArray(meta.accounts) ? meta.accounts.filter(function (a) { return a && a.id; }) : [],
      cooldown: {
        lastSuccessCreateAt: meta.cooldown && Number.isFinite(meta.cooldown.lastSuccessCreateAt) ? meta.cooldown.lastSuccessCreateAt : null,
        lastAttemptAt: meta.cooldown && Number.isFinite(meta.cooldown.lastAttemptAt) ? meta.cooldown.lastAttemptAt : null
      }
    };
  }
  function writeMeta(meta) { writeJson(storage, META_KEY, meta); }
  function secretKey(id) { return 'manus.account.' + id; }

  function list() { return readMeta().accounts.slice(); }
  function activeMeta() {
    var meta = readMeta();
    var found = meta.accounts.filter(function (a) { return a.id === meta.activeId; })[0];
    return found || meta.accounts[0] || null;
  }
  function getSecret(id) {
    var target = id || (activeMeta() && activeMeta().id);
    if (!target) return null;
    return readJson(secureStorage, secretKey(target));
  }
  function activeAccount() {
    var meta = activeMeta();
    if (!meta) return null;
    return { meta: meta, secret: getSecret(meta.id) };
  }

  function newId() {
    if (cryptoImpl && typeof cryptoImpl.randomUUID === 'function') {
      try { return String(cryptoImpl.randomUUID()).replace(/[^A-Za-z0-9_-]/g, '').slice(0, 24); } catch (e) { /* lanjut */ }
    }
    return base64UrlEncode(randomBytes(cryptoImpl, 12));
  }

  // Simpan/perbarui akun (cocokkan email yang sama bila ada) + jadikan aktif.
  function saveAccount(input) {
    input = input || {};
    var email = input.email ? String(input.email).trim().toLowerCase() : null;
    var meta = readMeta();
    var existing = email ? meta.accounts.filter(function (a) { return a.email === email; })[0] : null;
    var id = existing ? existing.id : newId();
    var previousSecret = existing ? getSecret(id) : null;
    var secret = {
      email: email,
      password: input.password != null ? String(input.password) : (previousSecret && previousSecret.password) || null,
      cookie: input.cookie != null ? String(input.cookie) : (previousSecret && previousSecret.cookie) || null,
      provider: input.provider || (previousSecret && previousSecret.provider) || null,
      createdAt: (previousSecret && previousSecret.createdAt) || input.createdAt || now()
    };
    writeJson(secureStorage, secretKey(id), secret);
    var entry = {
      id: id,
      email: email,
      name: input.name || (existing && existing.name) || null,
      provider: secret.provider,
      createdAt: secret.createdAt,
      lastCredits: input.lastCredits != null ? input.lastCredits : (existing && existing.lastCredits != null ? existing.lastCredits : null),
      needsRelogin: !secret.cookie,
      hasPassword: Boolean(secret.password)
    };
    meta.accounts = meta.accounts.filter(function (a) { return a.id !== id; }).concat([entry]);
    meta.activeId = id;
    writeMeta(meta);
    return entry;
  }

  function switchTo(id) {
    var meta = readMeta();
    var found = meta.accounts.filter(function (a) { return a.id === id; })[0];
    if (!found) fail('ACCOUNT_NOT_FOUND', 'Akun tidak ditemukan di daftar tersimpan.');
    meta.activeId = id;
    writeMeta(meta);
    return found;
  }

  function remove(id) {
    var meta = readMeta();
    var found = meta.accounts.filter(function (a) { return a.id === id; })[0];
    if (!found) return false;
    meta.accounts = meta.accounts.filter(function (a) { return a.id !== id; });
    if (meta.activeId === id) meta.activeId = meta.accounts.length ? meta.accounts[0].id : null;
    writeMeta(meta);
    if (secureStorage) { try { secureStorage.remove(secretKey(id)); } catch (e) { /* abaikan */ } }
    return true;
  }

  // Logout: hapus cookie tersimpan saja. Password akun temp-mail tetap
  // tersimpan (terenkripsi) agar bisa login lagi tanpa membuat akun baru.
  function logout(id) {
    var target = id || (activeMeta() && activeMeta().id);
    if (!target) return false;
    var secret = getSecret(target);
    if (secret) {
      secret.cookie = null;
      writeJson(secureStorage, secretKey(target), secret);
    }
    var meta = readMeta();
    meta.accounts = meta.accounts.map(function (a) {
      return a.id === target ? Object.assign({}, a, { needsRelogin: true }) : a;
    });
    writeMeta(meta);
    return true;
  }

  function markNeedsRelogin(id) {
    var target = id || (activeMeta() && activeMeta().id);
    if (!target) return;
    var meta = readMeta();
    meta.accounts = meta.accounts.map(function (a) {
      return a.id === target ? Object.assign({}, a, { needsRelogin: true }) : a;
    });
    writeMeta(meta);
  }

  function updateCredits(id, credits, name) {
    var target = id || (activeMeta() && activeMeta().id);
    if (!target) return;
    var meta = readMeta();
    meta.accounts = meta.accounts.map(function (a) {
      if (a.id !== target) return a;
      return Object.assign({}, a, {
        lastCredits: credits != null ? credits : a.lastCredits,
        name: name || a.name,
        needsRelogin: false
      });
    });
    writeMeta(meta);
  }

  /* cooldown buat akun */
  function checkCreateCooldown(at) {
    var t = at != null ? at : now();
    var cooldown = readMeta().cooldown;
    if (cooldown.lastSuccessCreateAt && t - cooldown.lastSuccessCreateAt < SUCCESS_COOLDOWN_MS) {
      return { allowed: false, reason: 'success', retryAfterMs: SUCCESS_COOLDOWN_MS - (t - cooldown.lastSuccessCreateAt) };
    }
    if (cooldown.lastAttemptAt && t - cooldown.lastAttemptAt < ATTEMPT_GAP_MS) {
      return { allowed: false, reason: 'attempt', retryAfterMs: ATTEMPT_GAP_MS - (t - cooldown.lastAttemptAt) };
    }
    return { allowed: true, reason: null, retryAfterMs: 0 };
  }
  function recordAttempt(at) {
    var meta = readMeta();
    meta.cooldown.lastAttemptAt = at != null ? at : now();
    writeMeta(meta);
  }
  // HANYA setelah akun benar-benar tercipta + session terverifikasi.
  function recordSuccessCreate(at) {
    var meta = readMeta();
    meta.cooldown.lastSuccessCreateAt = at != null ? at : now();
    meta.cooldown.lastAttemptAt = meta.cooldown.lastSuccessCreateAt;
    writeMeta(meta);
  }
  function cooldownState() { return readMeta().cooldown; }

  return {
    list: list,
    activeMeta: activeMeta,
    activeAccount: activeAccount,
    getSecret: getSecret,
    saveAccount: saveAccount,
    switchTo: switchTo,
    remove: remove,
    logout: logout,
    markNeedsRelogin: markNeedsRelogin,
    updateCredits: updateCredits,
    checkCreateCooldown: checkCreateCooldown,
    recordAttempt: recordAttempt,
    recordSuccessCreate: recordSuccessCreate,
    cooldownState: cooldownState
  };
}

module.exports = {
  META_KEY: META_KEY,
  SUCCESS_COOLDOWN_MS: SUCCESS_COOLDOWN_MS,
  ATTEMPT_GAP_MS: ATTEMPT_GAP_MS,
  AccountsError: AccountsError,
  createAccountStore: createAccountStore,
  exportSessionCode: exportSessionCode,
  importSessionCode: importSessionCode,
  _utf8Encode: utf8Encode,
  _utf8Decode: utf8Decode,
  _base64UrlEncode: base64UrlEncode,
  _base64UrlDecode: base64UrlDecode
};
