'use strict';
/*
 * Orkestrasi ML Stalker: stalk penuh dulu (satu sesi guest TCP,
 * deadline ~20 detik, antre lewat mutex di lib/mlbb.js), sukses ->
 * hasil dinormalisasi allowlist + di-cache agar tombol Statistik/
 * Hero Teratas/Match Terakhir tidak koneksi ulang (seperti bot).
 * Gagal (termasuk penolakan sesi guest kode 3600) -> error jujur
 * menyebut kode/penyebab + fallback nickname+negara (lib/nickname.js:
 * API publik, lalu WebView Codashop).
 */

var mlbb = require('./mlbb');
var nickname = require('./nickname');
var format = require('./format');

var STALK_TIMEOUT_MS = 20000;
var CACHE_TTL_MS = 5 * 60 * 1000;
var CACHE_MAX = 20;

// Terima tempelan "12345678 (1234)" / "12345678|1234" / "12345678 1234"
// di field pertama, atau User ID + Zone ID di dua field terpisah.
function parseInput(text, zoneText) {
  var raw = String(text == null ? '' : text).trim();
  var zone = String(zoneText == null ? '' : zoneText).trim();
  var ids = null;
  try {
    ids = zone ? mlbb.parseMlbbTarget(raw, zone) : mlbb.parseMlbbTarget(raw);
  } catch (e) {
    var parsed = nickname.parseTarget(raw, zone); // melempar BAD_INPUT bila gagal
    ids = { roleId: Number(parsed.userId), zoneId: Number(parsed.zoneId) };
  }
  return {
    roleId: ids.roleId,
    zoneId: ids.zoneId,
    userId: String(ids.roleId)
  };
}

// Profil mentah parser -> allowlist cleanMlbbProfile bot; field yang
// hanya ada di raw (historyRankLevel) dan sign dari stats dipertahankan.
function normalizeResult(result, ids) {
  var rawProfile = result.profile || {};
  var profile = mlbb.cleanMlbbProfile(
    Object.assign({}, rawProfile, {
      signature: rawProfile.signature || rawProfile.sign || null
    }), ids.roleId, ids.zoneId);
  if (profile && rawProfile.historyRankLevel) {
    profile.historyRankLevel = Number(rawProfile.historyRankLevel) || 0;
  }
  var errors = {};
  Object.keys(result.errors || {}).forEach(function (key) {
    var err = result.errors[key];
    if (err) errors[key] = { code: err.code || null, message: err.message || String(err) };
  });
  return {
    roleId: ids.roleId,
    zoneId: ids.zoneId,
    profile: profile,
    stats: result.stats ? mlbb.cleanMlbbStats(result.stats, ids.roleId, ids.zoneId) : null,
    errors: errors
  };
}

function createStalker(deps) {
  deps = deps || {};
  var stalkImpl = deps.stalkImpl || mlbb.mlbbStalk;
  var nicknameImpl = deps.nicknameImpl || nickname.checkAccount;
  var now = deps.now || Date.now;
  var cache = new Map();

  function cacheGet(key) {
    var entry = cache.get(key);
    if (!entry) return null;
    if (now() - entry.at > CACHE_TTL_MS) { cache.delete(key); return null; }
    return entry.result;
  }
  function cacheSet(key, result) {
    cache.set(key, { at: now(), result: result });
    while (cache.size > CACHE_MAX) cache.delete(cache.keys().next().value);
  }

  // -> { kind:'full', result } | { kind:'fallback', stalkError, nickname }
  // Melempar hanya bila stalk penuh DAN fallback nickname sama-sama gagal.
  function check(ids, opts) {
    opts = opts || {};
    var progress = opts.onProgress || function () {};
    var key = ids.roleId + ':' + ids.zoneId;
    if (!opts.force) {
      var cached = cacheGet(key);
      if (cached) {
        progress('Memakai hasil stalk tersimpan (cache 5 menit), tanpa koneksi baru.');
        return Promise.resolve({ kind: 'full', result: cached, cached: true });
      }
    }
    progress('Stalk penuh via protokol game Moonton (guest login TCP, maks ~20 detik)…');
    return Promise.resolve()
      .then(function () {
        return stalkImpl(ids.roleId + ' (' + ids.zoneId + ')', {
          timeoutMs: STALK_TIMEOUT_MS
        });
      })
      .then(function (raw) {
        var result = normalizeResult(raw, ids);
        cacheSet(key, result);
        return { kind: 'full', result: result, cached: false };
      }, function (stalkError) {
        var code = stalkError && stalkError.code ? stalkError.code : 'MLBB_UNAVAILABLE';
        var message = stalkError && stalkError.message
          ? stalkError.message : String(stalkError);
        progress('Stalk penuh gagal [' + code + ']: ' + message);
        progress('Fallback: cek nickname + negara…');
        return Promise.resolve()
          .then(function () {
            return nicknameImpl(
              { userId: String(ids.roleId), zoneId: String(ids.zoneId) },
              { onProgress: progress });
          })
          .then(function (nick) {
            return {
              kind: 'fallback',
              stalkError: { code: code, message: message },
              nickname: nick
            };
          }, function (nickError) {
            var err = new Error(
              'Stalk penuh gagal [' + code + ']: ' + message +
              ' Fallback nickname juga gagal: ' +
              (nickError && nickError.message ? nickError.message : String(nickError)));
            err.code = 'ALL_FAILED';
            err.stalkError = { code: code, message: message };
            throw err;
          });
      });
  }

  // Tampilan dari cache hasil stalk; tidak pernah koneksi baru.
  function view(ids, sub) {
    var result = cacheGet(ids.roleId + ':' + ids.zoneId);
    if (!result) return null;
    if (sub === 'stats') return format.formatStats(result);
    if (sub === 'hero') return format.formatHeroes(result);
    if (sub === 'match') return format.formatMatches(result);
    return format.formatProfile(result);
  }

  return { check: check, view: view, _cache: cache };
}

module.exports = {
  parseInput: parseInput,
  normalizeResult: normalizeResult,
  createStalker: createStalker,
  STALK_TIMEOUT_MS: STALK_TIMEOUT_MS,
  CACHE_TTL_MS: CACHE_TTL_MS
};
