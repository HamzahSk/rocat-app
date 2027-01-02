'use strict';
/*
 * Manus AI untuk RoCat — UI (entry paket ZIP, engine QuickJS).
 * Handler UI adalah fungsi global; tombol memanggilnya dengan objek
 * input { id: value }. Semua logika ada di lib/ (bisa ditest Node).
 *
 * Keamanan: password & kode OTP tidak pernah ditampilkan/dilog.
 * Rahasia hanya di RoCat.secureStorage; storage biasa hanya metadata.
 */

var manusApi = require('./lib/manus-api');
var accountsModule = require('./lib/accounts');
var authModule = require('./lib/manus-auth');

function ui() { return typeof RoCatUI !== 'undefined' ? RoCatUI : null; }
function log(text) { var u = ui(); if (u && u.log) u.log(String(text)); }
function alertBox(text, type) { var u = ui(); if (u && u.addAlert) u.addAlert(String(text), type || 'info'); }

var store = null;
var api = null;
var auth = null;
var lastTaskFiles = [];

function deps() {
  if (!store) {
    store = accountsModule.createAccountStore({
      storage: typeof RoCat !== 'undefined' ? RoCat.storage : null,
      secureStorage: typeof RoCat !== 'undefined' ? RoCat.secureStorage : null
    });
    api = manusApi.createClient({});
    auth = authModule.createAuth({
      api: api,
      accounts: store,
      onProgress: function (text) { log(text); },
      onDiagnostic: function (event) {
        if (typeof RoCat === 'undefined' || !RoCat.diagnostic) return;
        // Event tempmail.http -> tag TempMail; langkah auth/task
        // manus.step -> tag Manus. Keduanya tanpa rahasia.
        var tag = event && event.type === 'manus.step' ? 'Manus' : 'TempMail';
        RoCat.diagnostic(tag, event);
      }
    });
  }
  return { store: store, api: api, auth: auth };
}

function fmtCredits(v) { return v == null ? '-' : String(v); }
function errorText(e) {
  var msg = e && e.message ? e.message : String(e);
  if (e && e.screenshot) msg += '\nScreenshot: ' + e.screenshot;
  return msg;
}
function busy(promise, done) {
  return Promise.resolve(promise).then(done, function (e) {
    alertBox(errorText(e), 'error');
    log('Gagal: ' + errorText(e));
    renderDashboard(null);
  });
}

/* ---------- dashboard ---------- */

function renderDashboard(info) {
  var d = deps();
  var u = ui();
  if (!u) return;
  u.clear();
  u.addText('Manus AI', 'heading');
  var active = d.store.activeAccount();
  if (!active) {
    u.addAlert('Belum ada akun Manus tersimpan. Buat akun baru via temp-mail, atau login akun yang sudah ada.', 'info');
  } else {
    var meta = active.meta;
    var claims = active.secret && active.secret.cookie ? manusApi.decodeSession(active.secret.cookie) : null;
    var name = (info && info.name) || meta.name || (claims && claims.name) || '-';
    var email = meta.email || (claims && claims.email) || '-';
    u.addText('Akun aktif: ' + name, 'title');
    u.addText('Email: ' + email, 'body');
    if (meta.provider) u.addText('Sumber: ' + meta.provider, 'body');
    if (meta.needsRelogin || !(active.secret && active.secret.cookie)) {
      u.addAlert('Session akun ini tidak tersimpan/kedaluwarsa — perlu login ulang. Akun temp-mail bisa login lagi dengan password tersimpan (tombol Login).', 'warning');
    }
    var credits = info ? info.totalCredits : meta.lastCredits;
    u.addBadgeGroup(['Kredit: ' + fmtCredits(credits),
      'Gratis: ' + fmtCredits(info && info.freeCredits),
      'Periodik: ' + fmtCredits(info && info.periodicCredits)]);
    if (info && info.models && info.models.length) {
      u.addText('Model: ' + info.models.map(function (m) { return m.name; }).join(', '), 'body');
    }
    if (info && info.sessions && info.sessions.length) {
      u.addText('Task terakhir:', 'title');
      info.sessions.slice(0, 5).forEach(function (s) {
        u.addText('• ' + (s.title || s.id) + (s.status ? ' [' + s.status + ']' : ''), 'body');
      });
    }
  }
  var cooldown = d.store.checkCreateCooldown();
  if (!cooldown.allowed && cooldown.reason === 'success') {
    u.addAlert('Cooldown buat akun aktif (±' + Math.ceil(cooldown.retryAfterMs / 60000) + ' menit lagi). Login akun yang ada tetap bisa.', 'warning');
  }
  u.addButton('Buat Akun', 'onCreateAccount', { variant: 'primary', icon: 'add', width: 'full' });
  u.addButton('Login', 'onLoginMenu', { variant: 'tonal', icon: 'login', width: 'half' });
  u.addButton('Ganti Akun', 'onAccountsMenu', { variant: 'tonal', icon: 'swap', width: 'half' });
  u.addButton('Buat Task', 'onCreateTaskMenu', { variant: 'primary', icon: 'task', width: 'full' });
  u.addButton('Ekspor Session', 'onExportMenu', { variant: 'outlined', icon: 'share', width: 'half' });
  u.addButton('Logout', 'onLogout', { variant: 'destructive-outlined', icon: 'logout', width: 'half' });
  u.addButton('Muat Ulang', 'onLaunch', { variant: 'text', icon: 'refresh', width: 'full' });
}

function onLaunch() {
  var d = deps();
  renderDashboard(null);
  var active = d.store.activeAccount();
  if (!active || !active.secret || !active.secret.cookie) return Promise.resolve();
  log('Memuat kredit, model, dan task terakhir dari api.manus.im…');
  return api.account(active.secret.cookie).then(function (account) {
    d.store.updateCredits(active.meta.id, account.totalCredits, account.name);
    return api.sessions(active.secret.cookie).catch(function () { return []; }).then(function (sessions) {
      account.sessions = sessions;
      renderDashboard(account);
    });
  }, function (e) {
    if (e && e.code === 'MANUS_SESSION') {
      d.store.markNeedsRelogin(active.meta.id);
      alertBox('Session Manus kedaluwarsa. Login ulang untuk akun ini.', 'warning');
    } else {
      alertBox(errorText(e), 'error');
    }
    renderDashboard(null);
  });
}

/* ---------- buat akun / login ---------- */

function onCreateAccount() {
  var d = deps();
  var u = ui();
  u.clear();
  u.addText('Buat Akun Manus', 'heading');
  u.addAlert('Alur latar: inbox temp-mail (TempMail.id → generator.email) → daftar Manus di latar (email/password/OTP otomatis, tanpa popup). Popup WebView hanya muncul bila ada captcha/Cloudflare/verifikasi nomor HP untuk kamu selesaikan sendiri — setelah selesai popup menutup sendiri dan proses lanjut otomatis. Script tidak membypass tantangan apa pun. Inbox generator.email bersifat publik, jadi akun hasil buat-akun cocok untuk task ringan, bukan data sensitif.', 'info');
  log('Memulai pembuatan akun…');
  return busy(d.auth.createAccount(), function (result) {
    alertBox('Akun Manus berhasil dibuat & terverifikasi: ' + (result.email || result.entry.email) + ' (kredit: ' + fmtCredits(result.account.totalCredits) + '). Password tersimpan terenkripsi di perangkat.', 'success');
    renderDashboard(result.account);
  });
}

function onLoginMenu() {
  var d = deps();
  var u = ui();
  u.clear();
  u.addText('Login Manus', 'heading');
  var active = d.store.activeAccount();
  if (active && active.secret && active.secret.password) {
    u.addAlert('Akun aktif (' + (active.meta.email || '-') + ') punya password tersimpan. Tombol "Login Akun Tersimpan" memakainya tanpa menampilkan password.', 'info');
    u.addButton('Login Akun Tersimpan', 'onLoginStored', { variant: 'primary', icon: 'login', width: 'full' });
  }
  u.addText('Login email + password (di latar; popup hanya bila ada captcha):', 'title');
  u.addInput('login_email', 'Email Manus');
  u.addInput('login_password', 'Password Manus');
  u.addButton('Login Email + Password', 'onLoginPassword', { variant: 'primary', icon: 'login', width: 'full' });
  u.addText('Login paste cookie (header Cookie lengkap atau session_id saja):', 'title');
  u.addInput('login_cookie', 'session_id=… atau nilai session_id');
  u.addButton('Login via Cookie', 'onLoginCookie', { variant: 'tonal', icon: 'key', width: 'half' });
  u.addButton('Login Manual', 'onLoginManual', { variant: 'tonal', icon: 'account', width: 'half' });
  u.addButton('Kembali', 'onLaunch', { variant: 'text', icon: 'back', width: 'auto' });
}

function onLoginStored() {
  var d = deps();
  var active = d.store.activeAccount();
  if (!active || !active.secret || !active.secret.password || !active.secret.email) {
    alertBox('Tidak ada password tersimpan untuk akun aktif.', 'error');
    return Promise.resolve();
  }
  return busy(d.auth.loginWithPassword(active.secret.email, active.secret.password), function (result) {
    alertBox('Login berhasil: ' + (result.entry.email || '-') + ' (kredit: ' + fmtCredits(result.account.totalCredits) + ').', 'success');
    renderDashboard(result.account);
  });
}

function onLoginPassword(inputs) {
  inputs = inputs || {};
  var d = deps();
  return busy(d.auth.loginWithPassword(inputs.login_email, inputs.login_password), function (result) {
    alertBox('Login berhasil: ' + (result.entry.email || '-') + ' (kredit: ' + fmtCredits(result.account.totalCredits) + ').', 'success');
    renderDashboard(result.account);
  });
}

function onLoginCookie(inputs) {
  inputs = inputs || {};
  var d = deps();
  return busy(d.auth.loginWithCookie(inputs.login_cookie), function (result) {
    alertBox('Cookie terverifikasi. Akun aktif: ' + (result.entry.email || result.account.email || '-') + ' (kredit: ' + fmtCredits(result.account.totalCredits) + ').', 'success');
    renderDashboard(result.account);
  });
}

function onLoginManual() {
  var d = deps();
  return busy(d.auth.loginManual(), function (result) {
    alertBox('Login manual berhasil: ' + (result.entry.email || '-') + ' (kredit: ' + fmtCredits(result.account.totalCredits) + ').', 'success');
    renderDashboard(result.account);
  });
}

/* ---------- task ---------- */

function onCreateTaskMenu() {
  var u = ui();
  u.clear();
  u.addText('Buat Task Manus', 'heading');
  u.addAlert('Task dibuat lewat otomasi UI manus.im/app di latar (API task creation Manus tidak terdokumentasi), lalu dipantau via API sampai selesai/berhenti berubah. Popup hanya muncul bila WebView belum login, untuk login manual — setelah itu task lanjut otomatis.', 'info');
  u.addInput('task_prompt', 'Prompt task untuk Manus…');
  u.addButton('Kirim Task', 'onCreateTask', { variant: 'primary', icon: 'send', width: 'full' });
  u.addButton('Kembali', 'onLaunch', { variant: 'text', icon: 'back', width: 'auto' });
}

function renderTaskResult(task) {
  var u = ui();
  u.clear();
  u.addText('Hasil Task', 'heading');
  if (task.title) u.addText(task.title, 'title');
  u.addBadgeGroup(['Status: ' + (task.status || (task.timedOut ? 'timeout pantau' : task.stalled ? 'berhenti berubah' : '-'))]);
  if (task.timedOut) u.addAlert('Batas waktu pemantauan tercapai; task mungkin masih berjalan di Manus. Cek daftar task di dashboard.', 'warning');
  if (task.stalled) u.addAlert('Task berhenti berubah selama beberapa kali pengecekan; ringkasan terakhir ditampilkan. Cek manus.im/app untuk kepastian.', 'warning');
  (task.texts || []).forEach(function (t) { u.addText(t, 'body'); });
  lastTaskFiles = task.files || [];
  if (lastTaskFiles.length) {
    u.addText('File hasil:', 'title');
    lastTaskFiles.forEach(function (file, index) {
      u.addText('• ' + (file.name || file.url), 'body');
      if (file.url) {
        var handler = 'onDownloadFile_' + index;
        globalThis[handler] = function () { return downloadFile(index); };
        u.addButton('Unduh ' + (file.name || 'file ' + (index + 1)), handler, { variant: 'tonal', icon: 'download', width: 'full' });
      }
    });
  }
  u.addButton('Dashboard', 'onLaunch', { variant: 'text', icon: 'home', width: 'auto' });
}

function downloadFile(index) {
  var file = lastTaskFiles[index];
  if (!file || !file.url) { alertBox('URL file tidak tersedia.', 'error'); return Promise.resolve(); }
  log('Mengunduh ' + (file.name || file.url) + '…');
  var fetchImpl = typeof fetchAsync === 'function' ? fetchAsync : (typeof fetch === 'function' ? fetch : null);
  if (!fetchImpl) { alertBox('fetchAsync tidak tersedia.', 'error'); return Promise.resolve(); }
  return Promise.resolve(fetchImpl(file.url, { method: 'GET', headers: {} })).then(function (res) {
    var bodyPromise = res && typeof res.text === 'function'
      ? Promise.resolve(res.text()) : Promise.resolve(res && res.body != null ? String(res.body) : '');
    return bodyPromise.then(function (body) {
      var u = ui();
      var name = (file.name || 'manus-file').replace(/[^\w.\- ]/g, '_');
      if (u && u.save) {
        var uri = u.save(name, body, 'application/octet-stream');
        alertBox('File disimpan' + (uri ? ': ' + uri : '') + '. Catatan: unduhan lewat fetch teks; file biner besar lebih aman diunduh dari manus.im/app.', 'success');
      } else {
        alertBox('RoCatUI.save tidak tersedia; buka URL ini manual: ' + file.url, 'warning');
      }
    });
  }, function (e) { alertBox('Unduh gagal: ' + errorText(e), 'error'); });
}

function onCreateTask(inputs) {
  inputs = inputs || {};
  var d = deps();
  log('Membuat task…');
  return busy(d.auth.createTask(inputs.task_prompt), function (task) {
    renderTaskResult(task);
  });
}

/* ---------- multi-akun ---------- */

function onAccountsMenu() {
  var d = deps();
  var u = ui();
  u.clear();
  u.addText('Akun Tersimpan', 'heading');
  var accounts = d.store.list();
  var active = d.store.activeMeta();
  if (!accounts.length) u.addAlert('Belum ada akun tersimpan.', 'info');
  accounts.forEach(function (account) {
    var isActive = active && account.id === active.id;
    u.addText((isActive ? '● ' : '○ ') + (account.email || account.name || account.id) +
      ' — kredit terakhir: ' + fmtCredits(account.lastCredits) +
      (account.needsRelogin ? ' (perlu login ulang)' : ''), 'body');
    var switchHandler = 'onSwitchAccount_' + account.id;
    var deleteHandler = 'onDeleteAccount_' + account.id;
    globalThis[switchHandler] = function () {
      d.store.switchTo(account.id);
      alertBox('Akun aktif diganti ke ' + (account.email || account.id) + '.', 'success');
      return onLaunch();
    };
    globalThis[deleteHandler] = function () { return confirmDelete(account); };
    if (!isActive) u.addButton('Pakai Akun Ini', switchHandler, { variant: 'tonal', icon: 'check', width: 'half' });
    u.addButton('Hapus Akun', deleteHandler, { variant: 'destructive-outlined', icon: 'delete', width: isActive ? 'full' : 'half' });
  });
  u.addButton('Kembali', 'onLaunch', { variant: 'text', icon: 'back', width: 'auto' });
}

function confirmDelete(account) {
  var d = deps();
  var u = ui();
  u.clear();
  u.addText('Hapus Akun', 'heading');
  u.addAlert('Hapus akun ' + (account.email || account.id) + ' dari perangkat? Email, password, dan cookie tersimpan ikut terhapus permanen. Akun Manus-nya sendiri tidak terhapus.', 'warning');
  var handler = 'onConfirmDelete_' + account.id;
  globalThis[handler] = function () {
    d.store.remove(account.id);
    alertBox('Akun dihapus dari perangkat.', 'success');
    return onAccountsMenu();
  };
  u.addButton('Ya, Hapus Permanen', handler, { variant: 'destructive', icon: 'delete', width: 'full' });
  u.addButton('Batal', 'onAccountsMenu', { variant: 'outlined', width: 'full' });
  return Promise.resolve();
}

function onLogout() {
  var d = deps();
  var active = d.store.activeMeta();
  if (!active) { alertBox('Tidak ada akun aktif.', 'info'); return Promise.resolve(); }
  d.store.logout(active.id);
  alertBox('Logout: cookie session akun ' + (active.email || '') + ' dihapus dari perangkat. Password akun temp-mail tetap tersimpan terenkripsi, jadi bisa login lagi lewat menu Login tanpa membuat akun baru. Hapus akun dari menu Ganti Akun bila ingin menghapus semuanya.', 'success');
  renderDashboard(null);
  return Promise.resolve();
}

/* ---------- ekspor session ---------- */

function onExportMenu() {
  var d = deps();
  var u = ui();
  u.clear();
  u.addText('Ekspor Session untuk roccky_bot', 'heading');
  var active = d.store.activeAccount();
  if (!active || !active.secret || !active.secret.cookie) {
    u.addAlert('Tidak ada session aktif untuk diekspor. Login dulu.', 'warning');
  } else {
    u.addAlert('Kode pairing berisi session_id terenkripsi passphrase (SHA-256 keystream XOR + HMAC-SHA-256). Password tidak ikut. Kode ditampilkan sekali untuk disalin — perlakukan seperti password dan jangan bagikan passphrase-nya lewat jalur yang sama.', 'info');
    u.addInput('export_passphrase', 'Passphrase ekspor (min. 8 karakter)');
    u.addButton('Buat Kode Pairing', 'onExportSession', { variant: 'primary', icon: 'key', width: 'full' });
  }
  u.addButton('Kembali', 'onLaunch', { variant: 'text', icon: 'back', width: 'auto' });
}

function onExportSession(inputs) {
  inputs = inputs || {};
  var d = deps();
  var u = ui();
  var active = d.store.activeAccount();
  if (!active || !active.secret || !active.secret.cookie) {
    alertBox('Tidak ada session aktif untuk diekspor. Login dulu.', 'error');
    return Promise.resolve();
  }
  var jar;
  try { jar = manusApi.parseCookies(active.secret.cookie); }
  catch (e) { alertBox(errorText(e), 'error'); return Promise.resolve(); }
  var claims = manusApi.decodeSession(jar);
  var code;
  try {
    code = accountsModule.exportSessionCode({
      sessionId: jar.session_id,
      passphrase: inputs.export_passphrase,
      email: active.meta.email || (claims && claims.email),
      name: active.meta.name || (claims && claims.name)
    });
  } catch (e) {
    alertBox(errorText(e), 'error');
    return Promise.resolve();
  }
  u.clear();
  u.addText('Kode Pairing (sekali tampil)', 'heading');
  u.addAlert('Salin kode ini sekarang dan impor di roccky_bot dengan passphrase yang sama. Kode tidak disimpan dan tidak akan ditampilkan lagi.', 'warning');
  if (u.addJsonLog) u.addJsonLog(code, 'Kode pairing Manus', true);
  else u.addText(code, 'body');
  u.addButton('Dashboard', 'onLaunch', { variant: 'text', icon: 'home', width: 'auto' });
  return Promise.resolve();
}

/* ---------- registrasi handler global ---------- */

globalThis.onLaunch = onLaunch;
globalThis.onCreateAccount = onCreateAccount;
globalThis.onLoginMenu = onLoginMenu;
globalThis.onLoginStored = onLoginStored;
globalThis.onLoginPassword = onLoginPassword;
globalThis.onLoginCookie = onLoginCookie;
globalThis.onLoginManual = onLoginManual;
globalThis.onCreateTaskMenu = onCreateTaskMenu;
globalThis.onCreateTask = onCreateTask;
globalThis.onAccountsMenu = onAccountsMenu;
globalThis.onLogout = onLogout;
globalThis.onExportMenu = onExportMenu;
globalThis.onExportSession = onExportSession;

module.exports = {
  onLaunch: onLaunch,
  renderDashboard: renderDashboard,
  _resetDeps: function () { store = null; api = null; auth = null; }
};
