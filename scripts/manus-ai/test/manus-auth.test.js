'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const authModule = require('../lib/manus-auth');
const accountsModule = require('../lib/accounts');

const noSleep = async () => {};
function fakeStore() {
  const map = new Map();
  return { map, get: k => (map.has(k) ? map.get(k) : null), set: (k, v) => map.set(k, String(v)), remove: k => map.delete(k), clear: () => map.clear() };
}
function makeAccounts(nowRef) {
  return accountsModule.createAccountStore({
    storage: fakeStore(), secureStorage: fakeStore(), now: () => (nowRef ? nowRef.t : Date.now())
  });
}
function b64url(obj) { return Buffer.from(JSON.stringify(obj)).toString('base64url'); }
const JWT = b64url({ alg: 'none' }) + '.' + b64url({ name: 'Rocky', email: 'akun@mail.example.com' }) + '.sig';

/*
 * Fake browser WebView: `state` adalah state halaman saat ini yang
 * dikembalikan probe evaluate(); handler onWait/onClick mengubah state
 * seperti user menyelesaikan captcha / form terkirim.
 */
function fakeBrowser({ initial = {}, onWait = null, onClick = null, waitResult = 'done' } = {}) {
  const browser = {
    state: Object.assign({ url: 'https://manus.im/login', captcha: false, phone: false, otp: false, email: true, password: true, prompt: false, errorText: '', text: '' }, initial),
    filled: {},
    clicks: [],
    closed: false,
    shown: false,
    loggedIn: false,
    async goto(url) { browser.state.url = url; },
    async fill(selector, value) {
      // Selector pertama tiap grup yang "ada" di halaman fake ini.
      if (/email/.test(selector) && !browser.state.email) throw new Error('tidak ada');
      if (/password/.test(selector) && !browser.state.password) throw new Error('tidak ada');
      if (/(code|otp|numeric)/.test(selector) && !browser.state.otp) throw new Error('tidak ada');
      if (/(textarea|textbox|contenteditable)/.test(selector) && !browser.state.prompt) throw new Error('tidak ada');
      browser.filled[selector] = value;
    },
    async type(selector, value) { return browser.fill(selector, value); },
    async click(selector) {
      browser.clicks.push(selector);
      if (onClick) onClick(browser);
    },
    async evaluate() { return JSON.stringify(browser.state); },
    async cookies() { return browser.loggedIn ? [{ name: 'session_id', value: JWT }] : []; },
    async waitForSelector() { return true; },
    async waitForUrl() { return true; },
    async url() { return browser.state.url; },
    async screenshot() { return '/tmp/manus-fake.png'; },
    async show() { browser.shown = true; },
    async hide() {},
    async waitForUser() {
      if (onWait) onWait(browser);
      return waitResult;
    },
    async close() { browser.closed = true; }
  };
  return browser;
}

function fakeApi(overrides = {}) {
  return Object.assign({
    account: async () => ({ totalCredits: 42, freeCredits: 42, name: 'Rocky', email: 'akun@mail.example.com', models: [] }),
    sessions: async () => [],
    task: async () => ({ id: 'task123', title: 'Task', status: 'completed', texts: ['Selesai dengan baik dan cukup panjang.'], files: [] })
  }, overrides);
}
function fakeTempmail(inboxes) {
  return {
    PROVIDERS: ['temp-mail-id', 'generator-email'],
    createInboxWithFallback: async (deps, index) => inboxes[index || 0],
    waitForCode: async () => '123456'
  };
}
const inbox0 = { email: 'tempabc@mail.example.com', provider: 'temp-mail-id', providerIndex: 0, state: {} };
const inbox1 = { email: 'userxyz@casaderta.com', provider: 'generator-email', providerIndex: 1, state: {} };

test('generatePassword: panjang + semua kelas karakter', () => {
  const pw = authModule.generatePassword({ randomBytes: n => Array.from({ length: n }, (_, i) => i * 37 % 256) });
  assert.equal(pw.length, 18);
  assert.match(pw, /[A-Z]/); assert.match(pw, /[a-z]/);
  assert.match(pw, /[0-9]/); assert.match(pw, /[!@#$%^&*_-]/);
});

test('buat akun: captcha tunggu user -> OTP otomatis -> sukses + cooldown 1 jam', async () => {
  const nowRef = { t: 50000000 };
  const accounts = makeAccounts(nowRef);
  const progress = [];
  const browser = fakeBrowser({
    initial: { captcha: true },
    onWait: b => { b.state.captcha = false; b.state.otp = true; b.state.email = false; b.state.password = false; },
    onClick: b => { if (b.state.otp && Object.values(b.filled).includes('123456')) { b.loggedIn = true; b.state.url = 'https://manus.im/app'; } }
  });
  const auth = authModule.createAuth({
    api: fakeApi(), accounts, tempmail: fakeTempmail([inbox0]),
    openBrowser: async () => browser, sleep: noSleep, now: () => nowRef.t,
    onProgress: t => progress.push(t)
  });
  const result = await auth.createAccount();
  assert.equal(result.entry.email, 'tempabc@mail.example.com');
  assert.equal(result.account.totalCredits, 42);
  assert.equal(browser.closed, true);
  assert.ok(progress.some(t => /Captcha terdeteksi/.test(t)));
  // Password & OTP tidak pernah muncul di progress.
  const secret = accounts.activeAccount().secret;
  assert.ok(secret.password && secret.password.length === 18);
  assert.ok(!progress.join(' ').includes(secret.password));
  assert.ok(!progress.join(' ').includes('123456'));
  // Cooldown sukses aktif.
  const check = accounts.checkCreateCooldown();
  assert.equal(check.allowed, false);
  assert.equal(check.reason, 'success');
  await assert.rejects(auth.createAccount(), e => e.code === 'COOLDOWN');
});

test('buat akun: verifikasi HP berhenti jujur, gagal hanya jeda 1 menit', async () => {
  const nowRef = { t: 60000000 };
  const accounts = makeAccounts(nowRef);
  const browser = fakeBrowser({ initial: { phone: true }, waitResult: 'timeout' });
  const auth = authModule.createAuth({
    api: fakeApi(), accounts, tempmail: fakeTempmail([inbox0]),
    openBrowser: async () => browser, sleep: noSleep, now: () => nowRef.t
  });
  await assert.rejects(auth.createAccount(), e => e.code === 'PHONE_VERIFICATION' && e.screenshot === '/tmp/manus-fake.png');
  assert.equal(accounts.list().length, 0);
  assert.equal(accounts.checkCreateCooldown().reason, 'attempt');
  nowRef.t += 61 * 1000;
  assert.equal(accounts.checkCreateCooldown().allowed, true); // bukan kunci 1 jam
});

test('buat akun: domain ditolak -> fallback provider berikut sekali', async () => {
  const accounts = makeAccounts(null);
  const rejected = fakeBrowser({ initial: { errorText: 'Disposable email addresses are not allowed' } });
  const accepted = fakeBrowser({
    initial: { otp: true },
    onClick: b => { if (Object.values(b.filled).includes('123456')) b.loggedIn = true; }
  });
  const browsers = [rejected, accepted];
  const auth = authModule.createAuth({
    api: fakeApi(), accounts, tempmail: fakeTempmail([inbox0, inbox1]),
    openBrowser: async () => browsers.shift(), sleep: noSleep
  });
  const result = await auth.createAccount();
  assert.equal(result.provider, 'generator-email');
  assert.equal(result.entry.email, 'userxyz@casaderta.com');
});

test('login via paste cookie terverifikasi + tersimpan', async () => {
  const accounts = makeAccounts(null);
  const auth = authModule.createAuth({ api: fakeApi(), accounts, sleep: noSleep });
  const result = await auth.loginWithCookie('session_id=' + JWT);
  assert.equal(result.account.totalCredits, 42);
  assert.equal(accounts.activeAccount().secret.cookie, 'session_id=' + JWT);
  await assert.rejects(auth.loginWithCookie('foo=bar'), e => e.code === 'MANUS_COOKIE');
});

test('login manual: user login sendiri, cookie diambil setelah done', async () => {
  const accounts = makeAccounts(null);
  const browser = fakeBrowser({ onWait: b => { b.loggedIn = true; } });
  const auth = authModule.createAuth({
    api: fakeApi(), accounts, openBrowser: async () => browser, sleep: noSleep
  });
  const result = await auth.loginManual();
  assert.equal(result.entry.email, 'akun@mail.example.com');
});

test('pollTask: sampai status terminal; berhenti berubah -> stalled', async () => {
  const statuses = ['running', 'running', 'completed'];
  const auth = authModule.createAuth({
    api: fakeApi({
      task: async () => ({ id: 'task123', title: 'T', status: statuses.shift() || 'completed', texts: [], files: [] })
    }),
    accounts: makeAccounts(null), sleep: noSleep
  });
  const done = await auth.pollTask('session_id=' + JWT, 'task123', { pollIntervalMs: 1 });
  assert.equal(done.status, 'completed');

  const stuck = authModule.createAuth({
    api: fakeApi({ task: async () => ({ id: 'task123', title: 'T', status: 'running', texts: [], files: [] }) }),
    accounts: makeAccounts(null), sleep: noSleep
  });
  const stalled = await stuck.pollTask('session_id=' + JWT, 'task123', { pollIntervalMs: 1, stablePolls: 2 });
  assert.equal(stalled.stalled, true);
});

test('buat task via UI: isi prompt, submit, pantau API sampai selesai', async () => {
  const accounts = makeAccounts(null);
  accounts.saveAccount({ email: 'akun@mail.example.com', password: 'pw', cookie: 'session_id=' + JWT, provider: 'temp-mail-id' });
  const browser = fakeBrowser({
    initial: { url: 'https://manus.im/app', email: false, password: false, prompt: true },
    onClick: b => { b.state.url = 'https://manus.im/app/task123'; }
  });
  const auth = authModule.createAuth({
    api: fakeApi({
      task: async () => ({
        id: 'task123', title: 'Riset pasar', status: 'completed',
        texts: ['Ringkasan hasil riset yang cukup panjang.'],
        files: [{ name: 'laporan.md', url: 'https://files.example.com/laporan.md' }]
      })
    }),
    accounts, openBrowser: async () => browser, sleep: noSleep
  });
  const task = await auth.createTask('Riset pasar kopi Indonesia', { pollIntervalMs: 1 });
  assert.equal(task.status, 'completed');
  assert.equal(task.files[0].name, 'laporan.md');
  assert.ok(Object.values(browser.filled).includes('Riset pasar kopi Indonesia'));
  assert.equal(browser.closed, true);
});

test('buat task tanpa login ditolak jujur', async () => {
  const auth = authModule.createAuth({ api: fakeApi(), accounts: makeAccounts(null), sleep: noSleep });
  await assert.rejects(auth.createTask('halo'), e => e.code === 'NOT_LOGGED_IN');
});
