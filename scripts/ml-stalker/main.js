'use strict';
/*
 * ML Stalker untuk RoCat — UI (entry paket ZIP, engine QuickJS).
 * Stalk penuh dulu via protokol TCP guest Moonton (lib/mlbb.js,
 * bridge RoCat.tcp/zlib, izin manifest permissions.tcp). Bila server
 * menolak sesi guest (dikenal sebagai kode 3600) atau jalur penuh
 * gagal lain, error ditampilkan apa adanya lalu otomatis fallback
 * nickname + negara (API publik, lalu WebView Codashop latar/popup
 * captcha). Tombol Statistik/Hero Teratas/Match Terakhir membaca
 * cache hasil stalk, tanpa koneksi baru.
 */

var stalkModule = require('./lib/stalk');
var format = require('./lib/format');
var nicknameModule = require('./lib/nickname');

var HISTORY_KEY = 'ml-stalker.history.v2';
var HISTORY_MAX = 10;

var stalker = stalkModule.createStalker({});
var lastIds = null;      // { roleId, zoneId } hasil penuh terakhir
var lastText = null;     // teks tampilan terakhir (untuk Salin Hasil)
var lastFallback = null; // { stalkError, nickname }

function ui() { return typeof RoCatUI !== 'undefined' ? RoCatUI : null; }
function log(text) { var u = ui(); if (u && u.log) u.log(String(text)); }
function alertBox(text, type) { var u = ui(); if (u && u.addAlert) u.addAlert(String(text), type || 'info'); }
function storage() { return typeof RoCat !== 'undefined' ? RoCat.storage : null; }

function loadHistory() {
  try {
    var raw = storage() && storage().get(HISTORY_KEY);
    var list = raw ? JSON.parse(raw) : [];
    return Array.isArray(list) ? list.slice(0, HISTORY_MAX) : [];
  } catch (e) { return []; }
}
function saveHistory(entry) {
  var list = loadHistory().filter(function (h) {
    return !(String(h.userId) === String(entry.userId) &&
      String(h.zoneId) === String(entry.zoneId));
  });
  list.unshift(entry);
  try {
    storage() && storage().set(HISTORY_KEY, JSON.stringify(list.slice(0, HISTORY_MAX)));
  } catch (e) { /* abaikan */ }
}

function renderInput(u) {
  u.addInput('target', 'User ID, atau tempel "12345678 (1234)" / "12345678|1234"');
  u.addInput('zone', 'Zone ID (kosongkan bila sudah ditempel di atas)');
  u.addButton('Cek Stalk', 'onCheck', { variant: 'primary', icon: 'search', width: 'full' });
}

function renderHistory(u) {
  var history = loadHistory();
  if (!history.length) return;
  u.addText('Riwayat Terakhir', 'title');
  history.forEach(function (h, i) {
    u.addButton(
      (h.nickname || h.userId) + ' — ' + h.userId + ' (' + h.zoneId + ')' +
        (h.source === 'full' ? '' : ' · nickname'),
      'onRecheck' + i,
      { variant: 'tonal', icon: 'refresh', width: 'full' }
    );
  });
  u.addButton('Hapus Riwayat', 'onClearHistory',
    { variant: 'destructive-outlined', icon: 'delete', width: 'full' });
}

function renderHome() {
  var u = ui();
  if (!u) return;
  u.clear();
  u.addText('ML Stalker', 'heading');
  u.addAlert('Stalk penuh akun Mobile Legends dari User ID + Zone ID via protokol ' +
    'game Moonton (guest login, tanpa akun): profil, rank, statistik, hero teratas, ' +
    'match terakhir. Catatan jujur: server Moonton dikenal menolak sesi guest ' +
    '(kode 3600); bila itu terjadi, error ditampilkan apa adanya dan otomatis ' +
    'fallback ke nickname + negara.', 'info');
  renderInput(u);
  renderHistory(u);
}

// Tampilan hasil penuh (profil/statistik/hero/match) dari cache.
function renderFull(sub) {
  var u = ui();
  if (!u || !lastIds) { renderHome(); return; }
  var text = stalker.view(lastIds, sub);
  if (!text) {
    alertBox('Cache hasil stalk sudah kedaluwarsa (5 menit). Cek ulang untuk data baru.', 'warning');
    renderHome();
    return;
  }
  lastText = text;
  lastFallback = null;
  u.clear();
  u.addText('ML Stalker', 'heading');
  text.split('\n').forEach(function (line, i) {
    u.addText(line, i === 0 ? 'title' : 'body');
  });
  u.addButton('Statistik', 'onViewStats', { variant: 'tonal', width: 'half' });
  u.addButton('Hero Teratas', 'onViewHeroes', { variant: 'tonal', width: 'half' });
  u.addButton('Match Terakhir', 'onViewMatches', { variant: 'tonal', width: 'half' });
  u.addButton('Profil', 'onViewProfile', { variant: 'tonal', width: 'half' });
  if (u.addJsonLog) u.addJsonLog(lastText, 'Salin Hasil', true);
  renderInput(u);
  renderHistory(u);
}

function renderFallback(outcome) {
  var u = ui();
  if (!u) return;
  lastFallback = outcome;
  var nick = outcome.nickname;
  lastText = 'Stalk penuh gagal [' + outcome.stalkError.code + ']: ' +
    outcome.stalkError.message + '\n\n' + nicknameModule.formatResult(nick);
  u.clear();
  u.addText('ML Stalker', 'heading');
  u.addAlert('Stalk penuh gagal [' + outcome.stalkError.code + ']: ' +
    outcome.stalkError.message, 'error');
  u.addAlert('Fallback nickname berhasil. Rank/hero/statistik tidak tersedia ' +
    'tanpa sesi guest yang diterima server.', 'warning');
  u.addText('Nickname: ' + nick.nickname, 'title');
  u.addText('ID: ' + nick.userId + ' (' + nick.zoneId + ')', 'body');
  if (nick.country) u.addText('Negara/Region: ' + nick.country, 'body');
  u.addText('Sumber: ' + (nick.source === 'webview' ? 'WebView Codashop' : 'API cek ID'), 'body');
  if (u.addJsonLog) u.addJsonLog(lastText, 'Salin Hasil', true);
  renderInput(u);
  renderHistory(u);
}

function doCheck(ids, force) {
  log('Mengecek ' + ids.roleId + ' (' + ids.zoneId + ')…');
  return stalker.check(ids, { onProgress: log, force: !!force }).then(function (outcome) {
    if (outcome.kind === 'full') {
      lastIds = { roleId: ids.roleId, zoneId: ids.zoneId };
      var p = outcome.result.profile || {};
      saveHistory({
        nickname: p.name || String(ids.roleId), country: p.countryCode || null,
        userId: String(ids.roleId), zoneId: String(ids.zoneId),
        source: 'full', at: Date.now()
      });
      alertBox('Stalk penuh berhasil: ' + (p.name || ids.roleId) +
        (outcome.cached ? ' (dari cache)' : ''), 'success');
      renderFull('profile');
    } else {
      lastIds = null;
      saveHistory({
        nickname: outcome.nickname.nickname, country: outcome.nickname.country,
        userId: outcome.nickname.userId, zoneId: outcome.nickname.zoneId,
        source: outcome.nickname.source, at: Date.now()
      });
      renderFallback(outcome);
    }
  }, function (e) {
    alertBox(e && e.message ? e.message : String(e), 'error');
    log('Gagal: ' + (e && e.message ? e.message : e));
    renderHome();
  });
}

function onLaunch() { renderHome(); }

function onCheck(inputs) {
  inputs = inputs || {};
  var ids;
  try {
    ids = stalkModule.parseInput(inputs.target, inputs.zone);
  } catch (e) {
    alertBox(e.message, 'warning');
    return Promise.resolve();
  }
  return doCheck(ids, false);
}

function onViewStats() { renderFull('stats'); return Promise.resolve(); }
function onViewHeroes() { renderFull('hero'); return Promise.resolve(); }
function onViewMatches() { renderFull('match'); return Promise.resolve(); }
function onViewProfile() { renderFull('profile'); return Promise.resolve(); }

function onClearHistory() {
  try { storage() && storage().remove(HISTORY_KEY); } catch (e) { /* abaikan */ }
  lastIds = null;
  lastText = null;
  lastFallback = null;
  renderHome();
  return Promise.resolve();
}

// Handler cek ulang per riwayat (onRecheck0..9): selalu stalk baru.
for (var i = 0; i < HISTORY_MAX; i++) {
  (function (index) {
    globalThis['onRecheck' + index] = function () {
      var h = loadHistory()[index];
      if (!h) { renderHome(); return Promise.resolve(); }
      return doCheck(
        { roleId: Number(h.userId), zoneId: Number(h.zoneId) }, true);
    };
  })(i);
}

globalThis.onLaunch = onLaunch;
globalThis.onCheck = onCheck;
globalThis.onViewStats = onViewStats;
globalThis.onViewHeroes = onViewHeroes;
globalThis.onViewMatches = onViewMatches;
globalThis.onViewProfile = onViewProfile;
globalThis.onClearHistory = onClearHistory;

module.exports = {
  onLaunch: onLaunch,
  onCheck: onCheck,
  renderHome: renderHome,
  _format: format
};
