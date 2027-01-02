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
 * dikembalikan probe evaluate(); handler onWait (dipanggil saat popup
 * show())/onClick mengubah state seperti user menyelesaikan captcha /
 * form terkirim. waitResult menentukan lastUserWaitOutcome setelah
 * popup tampil: 'done' (Selesai), 'cancelled' (Batal), selain itu
 * null (user tidak menekan tombol; script harus mendeteksi sendiri).
 */
function fakeBrowser({ initial = {}, onWait = null, onClick = null, waitResult = 'done' } = {}) {
  const browser = {
    state: Object.assign({ url: 'https://manus.im/login', captcha: false, challenge: null, phone: false, otp: false, email: true, password: true, prompt: false, errorText: '', text: '' }, initial),
    filled: {},
    clicks: [],
    closed: false,
    shown: false,
    showCount: 0,
    hideCount: 0,
    visible: false,
    outcome: null,
    waitForUserCalls: 0,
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
    async show() {
      browser.shown = true;
      browser.visible = true;
      browser.showCount++;
      if (onWait) onWait(browser);
      browser.outcome = (waitResult === 'done' || waitResult === 'cancelled') ? waitResult : null;
      if (browser.outcome) browser.visible = false; // tombol overlay menutup popup
      return true;
    },
    async hide() { browser.visible = false; browser.hideCount++; return true; },
    async isVisible() { return browser.visible; },
    async lastUserWaitOutcome() { return browser.outcome; },
    async waitForUser() {
      browser.waitForUserCalls++;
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
  assert.ok(progress.some(t => /Tantangan .* terdeteksi/.test(t)));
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
  const browser = fakeBrowser({ initial: { phone: true }, waitResult: 'cancelled' });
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

test('alur latar + popup captcha: inbox -> open {show:false} -> fill -> popup sekali -> tutup sendiri -> OTP -> selesai', async () => {
  const accounts = makeAccounts(null);
  const events = [];
  const calls = [];
  let openOptions = null;
  const browser = fakeBrowser({
    initial: { captcha: true, challenge: 'turnstile' },
    // User menyelesaikan captcha di popup TANPA menekan Selesai:
    // outcome null, script mendeteksi sendiri captcha hilang -> OTP.
    waitResult: 'auto',
    onWait: b => { calls.push('popup'); b.state.captcha = false; b.state.challenge = null; b.state.otp = true; b.state.email = false; b.state.password = false; },
    onClick: b => { if (b.state.otp && Object.values(b.filled).includes('123456')) { b.loggedIn = true; b.state.url = 'https://manus.im/app'; } }
  });
  const origFill = browser.fill.bind(browser);
  browser.fill = async (sel, v) => { calls.push('fill:' + sel); return origFill(sel, v); };
  const tempmail = fakeTempmail([inbox0]);
  const origCreate = tempmail.createInboxWithFallback;
  tempmail.createInboxWithFallback = async (deps, i) => { calls.push('inbox'); return origCreate(deps, i); };
  const auth = authModule.createAuth({
    api: fakeApi(), accounts, tempmail,
    openBrowser: async (url, options) => { calls.push('open:' + url); openOptions = options; return browser; },
    sleep: noSleep,
    onDiagnostic: e => events.push(e)
  });
  const result = await auth.createAccount();
  assert.equal(result.account.totalCredits, 42);
  // Urutan operasi nyata: latar dulu, popup hanya saat captcha.
  assert.equal(calls[0], 'inbox');
  assert.equal(calls[1], 'open:https://manus.im/login');
  assert.deepEqual(openOptions, { show: false });
  assert.ok(calls.findIndex(c => c.startsWith('fill:')) > 1);
  assert.ok(calls.indexOf('popup') > calls.findIndex(c => c.startsWith('fill:')));
  assert.equal(browser.showCount, 1);
  assert.equal(browser.hideCount, 1);
  assert.equal(browser.visible, false);
  assert.equal(browser.waitForUserCalls, 0); // tidak parkir di waitForUser
  // Urutan diagnostik langkah persis.
  const steps = events.filter(e => e.type === 'manus.step').map(e => e.step);
  assert.deepEqual(steps, [
    'inbox-ready', 'browser-opening', 'browser-opened',
    'filling-credentials', 'credentials-filled',
    'waiting-captcha', 'popup-shown', 'popup-hidden',
    'waiting-otp', 'otp-received',
    'session-found', 'verifying-api', 'done'
  ]);
  const opening = events.find(e => e.step === 'browser-opening');
  assert.equal(opening.host, 'manus.im');
  assert.equal(opening.purpose, 'signup');
  assert.equal(opening.background, true);
  assert.equal(events.find(e => e.step === 'waiting-captcha').challenge, 'turnstile');
  assert.equal(events.find(e => e.step === 'popup-hidden').result, 'auto');
  assert.equal(events.find(e => e.step === 'inbox-ready').provider, 'temp-mail-id');
  // Tanpa email penuh/password/OTP/cookie di diagnostik.
  const dump = JSON.stringify(events);
  const secret = accounts.activeAccount().secret;
  assert.ok(!dump.includes('tempabc@mail.example.com'));
  assert.ok(!dump.includes(secret.password));
  assert.ok(!dump.includes('123456'));
  assert.ok(!dump.includes(JWT));
});

test('browser.open menggantung -> BROWSER_OPEN_TIMEOUT berkode + diagnostik failed', async () => {
  const events = [];
  const auth = authModule.createAuth({
    api: fakeApi(), accounts: makeAccounts(null), tempmail: fakeTempmail([inbox0]),
    openBrowser: () => new Promise(() => {}), // tidak pernah settle
    sleep: noSleep, browserOpenTimeoutMs: 30,
    onDiagnostic: e => events.push(e)
  });
  await assert.rejects(auth.createAccount(), e => e.code === 'BROWSER_OPEN_TIMEOUT' && /manus\.im/.test(e.message));
  const steps = events.map(e => e.step);
  assert.deepEqual(steps, ['inbox-ready', 'browser-opening', 'failed']);
  assert.equal(events[2].code, 'BROWSER_OPEN_TIMEOUT');
  assert.equal(events[2].purpose, 'signup');
});

test('openBrowser reject/throw -> BROWSER_OPEN_FAILED jelas, bukan diam', async () => {
  const events = [];
  const auth = authModule.createAuth({
    api: fakeApi(), accounts: makeAccounts(null), tempmail: fakeTempmail([inbox0]),
    openBrowser: async () => { throw new Error('WebView sibuk'); },
    sleep: noSleep, onDiagnostic: e => events.push(e)
  });
  await assert.rejects(auth.createAccount(),
    e => e.code === 'BROWSER_OPEN_FAILED' && /WebView sibuk/.test(e.message));
  assert.equal(events[events.length - 1].step, 'failed');
  assert.equal(events[events.length - 1].code, 'BROWSER_OPEN_FAILED');

  // Throw sinkron juga menjadi rejection berkode, tidak lolos ke handler UI.
  const auth2 = authModule.createAuth({
    api: fakeApi(), accounts: makeAccounts(null),
    openBrowser: () => { throw new Error('sinkron'); }, sleep: noSleep
  });
  await assert.rejects(auth2.loginManual(), e => e.code === 'BROWSER_OPEN_FAILED');

  // Objek browser tidak lengkap -> BROWSER_UNAVAILABLE.
  const auth3 = authModule.createAuth({
    api: fakeApi(), accounts: makeAccounts(null),
    openBrowser: async () => ({}), sleep: noSleep
  });
  await assert.rejects(auth3.loginManual(), e => e.code === 'BROWSER_UNAVAILABLE');
});

test('fill resolve false (semantik host) -> SELECTOR_CHANGED, bukan loop diam', async () => {
  const events = [];
  const browser = fakeBrowser({});
  browser.fill = async () => false; // host: elemen tidak ditemukan
  browser.click = async () => false;
  browser.waitForSelector = async () => false;
  const auth = authModule.createAuth({
    api: fakeApi(), accounts: makeAccounts(null), tempmail: fakeTempmail([inbox0]),
    openBrowser: async () => browser, sleep: noSleep, formWaitMs: 1,
    onDiagnostic: e => events.push(e)
  });
  await assert.rejects(auth.createAccount(), e => e.code === 'SELECTOR_CHANGED');
  assert.equal(browser.closed, true);
  const steps = events.map(e => e.step);
  assert.ok(steps.includes('filling-credentials'));
  assert.ok(!steps.includes('credentials-filled'));
  assert.equal(events[events.length - 1].code, 'SELECTOR_CHANGED');
});

test('fill awal menggantung -> FILL_TIMEOUT berkode', async () => {
  const events = [];
  const browser = fakeBrowser({});
  browser.fill = () => new Promise(() => {});
  browser.waitForSelector = async () => true;
  const auth = authModule.createAuth({
    api: fakeApi(), accounts: makeAccounts(null), tempmail: fakeTempmail([inbox0]),
    openBrowser: async () => browser, sleep: noSleep,
    fillTimeoutMs: 25, browserCallTimeoutMs: 40,
    onDiagnostic: e => events.push(e)
  });
  await assert.rejects(auth.createAccount(), e => e.code === 'FILL_TIMEOUT');
  assert.equal(events[events.length - 1].step, 'failed');
  assert.equal(events[events.length - 1].code, 'FILL_TIMEOUT');
});

test('onDiagnostic melempar tidak menggagalkan buat akun', async () => {
  const browser = fakeBrowser({
    initial: { otp: true },
    onClick: b => { if (Object.values(b.filled).includes('123456')) b.loggedIn = true; }
  });
  const auth = authModule.createAuth({
    api: fakeApi(), accounts: makeAccounts(null), tempmail: fakeTempmail([inbox0]),
    openBrowser: async () => browser, sleep: noSleep,
    onDiagnostic: () => { throw new Error('sink rusak'); }
  });
  const result = await auth.createAccount();
  assert.equal(result.account.totalCredits, 42);
});

test('tanpa captcha: signup full latar, popup tidak pernah tampil', async () => {
  const browser = fakeBrowser({
    initial: { otp: true },
    onClick: b => { if (Object.values(b.filled).includes('123456')) b.loggedIn = true; }
  });
  let openOptions = null;
  const auth = authModule.createAuth({
    api: fakeApi(), accounts: makeAccounts(null), tempmail: fakeTempmail([inbox0]),
    openBrowser: async (url, options) => { openOptions = options; return browser; },
    sleep: noSleep
  });
  const result = await auth.createAccount();
  assert.equal(result.account.totalCredits, 42);
  assert.deepEqual(openOptions, { show: false });
  assert.equal(browser.showCount, 0);
  assert.equal(browser.hideCount, 0);
  assert.equal(browser.waitForUserCalls, 0);
});

test('captcha selesai via tombol Selesai (fallback outcome done) tetap lanjut', async () => {
  const events = [];
  const browser = fakeBrowser({
    initial: { captcha: true, challenge: 'hcaptcha' },
    waitResult: 'done',
    // Captcha masih tampil saat Selesai ditekan; submit berikutnya
    // yang memajukan state ke OTP.
    onClick: b => {
      if (b.state.captcha && b.showCount > 0) { b.state.captcha = false; b.state.challenge = null; b.state.otp = true; b.state.email = false; b.state.password = false; }
      else if (b.state.otp && Object.values(b.filled).includes('123456')) b.loggedIn = true;
    }
  });
  const auth = authModule.createAuth({
    api: fakeApi(), accounts: makeAccounts(null), tempmail: fakeTempmail([inbox0]),
    openBrowser: async () => browser, sleep: noSleep,
    onDiagnostic: e => events.push(e)
  });
  const result = await auth.createAccount();
  assert.equal(result.account.totalCredits, 42);
  assert.equal(browser.showCount, 1);
  assert.equal(browser.hideCount, 1);
  assert.equal(events.find(e => e.step === 'popup-hidden').result, 'done');
  assert.equal(events.find(e => e.step === 'waiting-captcha').challenge, 'hcaptcha');
});

test('captcha dibatalkan (outcome cancelled) -> CAPTCHA_CANCELLED + popup ditutup', async () => {
  const events = [];
  const browser = fakeBrowser({
    initial: { captcha: true, challenge: 'cloudflare' },
    waitResult: 'cancelled'
  });
  const auth = authModule.createAuth({
    api: fakeApi(), accounts: makeAccounts(null), tempmail: fakeTempmail([inbox0]),
    openBrowser: async () => browser, sleep: noSleep,
    onDiagnostic: e => events.push(e)
  });
  await assert.rejects(auth.createAccount(), e => e.code === 'CAPTCHA_CANCELLED');
  assert.equal(browser.showCount, 1);
  assert.equal(browser.hideCount, 1);
  assert.equal(events.find(e => e.step === 'popup-hidden').result, 'cancelled');
  assert.equal(events[events.length - 1].code, 'CAPTCHA_CANCELLED');
});

test('popup captcha timeout -> CAPTCHA_TIMEOUT, popup ditutup, log jelas', async () => {
  const browser = fakeBrowser({
    initial: { captcha: true, challenge: 'turnstile' },
    waitResult: 'auto' // user tidak menyelesaikan apa pun
  });
  const auth = authModule.createAuth({
    api: fakeApi(), accounts: makeAccounts(null), tempmail: fakeTempmail([inbox0]),
    openBrowser: async () => browser, sleep: noSleep, captchaWaitMs: 40
  });
  await assert.rejects(auth.createAccount(), e => e.code === 'CAPTCHA_TIMEOUT');
  assert.equal(browser.hideCount, 1);
  assert.equal(browser.visible, false);
});

test('Cloudflare interstitial memblokir form: popup dulu, lalu isi di latar', async () => {
  const browser = fakeBrowser({
    initial: { captcha: true, challenge: 'cloudflare', email: false, password: false },
    waitResult: 'auto',
    onWait: b => { b.state.captcha = false; b.state.challenge = null; b.state.email = true; b.state.password = true; },
    onClick: b => { if (b.state.email) { b.state.otp = true; b.state.email = false; b.state.password = false; }
      else if (b.state.otp && Object.values(b.filled).includes('123456')) b.loggedIn = true; }
  });
  // Setelah submit kredensial state pindah OTP; klik OTP berikutnya login.
  const origClick = browser.click.bind(browser);
  browser.click = async sel => {
    if (browser.state.otp && Object.values(browser.filled).includes('123456')) { browser.loggedIn = true; return; }
    return origClick(sel);
  };
  const auth = authModule.createAuth({
    api: fakeApi(), accounts: makeAccounts(null), tempmail: fakeTempmail([inbox0]),
    openBrowser: async () => browser, sleep: noSleep
  });
  const result = await auth.createAccount();
  assert.equal(result.account.totalCredits, 42);
  assert.equal(browser.showCount, 1);
  assert.equal(browser.hideCount, 1);
});

test('PROBE_JS mengklasifikasikan cloudflare/turnstile/hcaptcha/recaptcha', () => {
  const vm = require('node:vm');
  function runProbe({ title = '', url = 'https://manus.im/login', text = '', present = [], iframes = [] }) {
    const el = src => ({ src, getBoundingClientRect: () => ({ width: 10, height: 10 }) });
    const sandbox = {
      document: {
        title,
        body: { innerText: text },
        querySelectorAll(sel) {
          if (sel === 'iframe') return iframes.map(el);
          return present.some(p => sel.includes(p)) ? [el('')] : [];
        }
      },
      location: { href: url },
      getComputedStyle: () => ({ visibility: 'visible', display: 'block' })
    };
    return JSON.parse(vm.runInNewContext(authModule.PROBE_JS, sandbox));
  }
  assert.equal(runProbe({ title: 'Just a moment...', text: 'Checking your browser before accessing manus.im' }).challenge, 'cloudflare');
  assert.equal(runProbe({ url: 'https://manus.im/cdn-cgi/challenge-platform/h/b' }).challenge, 'cloudflare');
  assert.equal(runProbe({ iframes: ['https://challenges.cloudflare.com/cdn-cgi/challenge-platform/h/b'] }).challenge, 'cloudflare');
  assert.equal(runProbe({ iframes: ['https://challenges.cloudflare.com/cdn-cgi/challenge-platform/h/b/turnstile'] }).challenge, 'turnstile');
  assert.equal(runProbe({ present: ['.cf-turnstile'], iframes: ['https://challenges.cloudflare.com/x'] }).challenge, 'turnstile');
  assert.equal(runProbe({ iframes: ['https://newassets.hcaptcha.com/captcha/v1'] }).challenge, 'hcaptcha');
  assert.equal(runProbe({ iframes: ['https://www.google.com/recaptcha/api2/anchor'] }).challenge, 'recaptcha');
  const clean = runProbe({ present: ['input[type="email"]', 'input[type="password"]'] });
  assert.equal(clean.captcha, false);
  assert.equal(clean.challenge, null);
  assert.equal(clean.email, true);
});
