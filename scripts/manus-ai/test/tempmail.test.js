'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const tempmail = require('../lib/tempmail');

function resp(status, body, headers) {
  const text = typeof body === 'string' ? body : JSON.stringify(body);
  return { status, ok: status >= 200 && status < 300, headers: headers || {}, body: text, text: () => text, json: () => JSON.parse(text) };
}
const noSleep = async () => {};

test('extractCode: konteks kata kunci, unik 6 digit, ambigu tidak ditebak', () => {
  assert.equal(tempmail.extractCode('Kode verifikasi Manus kamu: 483920. Jangan bagikan.'), '483920');
  assert.equal(tempmail.extractCode('Your verification code is 1234'), '1234');
  assert.equal(tempmail.extractCode('Halo 112233, ini satu-satunya angka.'), '112233');
  assert.equal(tempmail.extractCode('Angka 111111 dan 222222 tanpa konteks'), null);
  assert.equal(tempmail.extractCode('Tidak ada kode di sini'), null);
  assert.equal(tempmail.extractCode('<p>Kode OTP: <b>998877</b></p>'), '998877');
});

test('splitSetCookie: koma Expires tidak memecah cookie', () => {
  const parts = tempmail.splitSetCookie('tmail_session=abc; Expires=Wed, 21 Oct 2027 07:28:00 GMT; Path=/, XSRF-TOKEN=xyz; Path=/');
  assert.equal(parts.length, 2);
  assert.match(parts[0], /^tmail_session=abc/);
  assert.match(parts[1], /^XSRF-TOKEN=xyz/);
});

/* --- fake TempMail.id Livewire --- */
function snapshot(name, data) {
  return JSON.stringify({ data: data || {}, memo: { name } });
}
function tmidPage(email) {
  const actions = snapshot('frontend.actions', { domains: [['mail.example.com', 'inbox.example.org']] });
  const app = snapshot('frontend.app', { email: email || null, messages: [] });
  const esc = s => s.replace(/"/g, '&quot;');
  return '<html><head><meta name="csrf-token" content="csrf-123"></head><body>' +
    '<div wire:snapshot="' + esc(actions) + '"></div>' +
    '<div wire:snapshot="' + esc(app) + '"></div></body></html>';
}
function fakeTempMailId({ failCreate = false, otpAfterPolls = 1 } = {}) {
  const calls = [];
  let createdEmail = null;
  let polls = 0;
  const fetchAsync = async (url, init) => {
    calls.push({ url, init });
    if (url === 'https://temp-mail.id/') {
      return resp(200, tmidPage(createdEmail), { 'set-cookie': 'tmail_session=sess1; Path=/, XSRF-TOKEN=tok; Path=/' });
    }
    if (url === 'https://temp-mail.id/livewire/update') {
      const body = JSON.parse(init.body);
      const call = body.components[0].calls[0];
      if (call && call.method === 'create') {
        if (failCreate) return resp(200, { components: [{ snapshot: snapshot('frontend.actions', { error: 'gagal' }) }] });
        const updates = body.components[0].updates;
        createdEmail = updates.user + '@' + updates.domain;
        return resp(200, { components: [{ snapshot: snapshot('frontend.actions', { email: createdEmail }) }] });
      }
      if (call && call.method === '__dispatch') {
        polls++;
        const messages = polls >= otpAfterPolls
          ? [{ id: 1, subject: 'Kode verifikasi Manus', content: 'Kode verifikasi kamu 654321' }]
          : [];
        return resp(200, { components: [{ snapshot: snapshot('frontend.app', { email: createdEmail, messages }) }] });
      }
    }
    return resp(404, 'tidak ada');
  };
  return { fetchAsync, calls };
}

test('TempMail.id: buat inbox (cookie diteruskan) + tunggu OTP', async () => {
  const fake = fakeTempMailId({ otpAfterPolls: 2 });
  const deps = { fetchAsync: fake.fetchAsync, sleep: noSleep, pollIntervalMs: 1, randomHex: () => 'abcdef0123' };
  const inbox = await tempmail.createTempMailIdInbox(deps);
  assert.equal(inbox.provider, 'temp-mail-id');
  assert.match(inbox.email, /^tempabcdef0123@(mail\.example\.com|inbox\.example\.org)$/);
  assert.equal(inbox.state.cookies.tmail_session, 'sess1');
  const livewireCall = fake.calls.find(c => c.url.endsWith('/livewire/update'));
  assert.match(livewireCall.init.headers.cookie, /tmail_session=sess1/);
  const code = await tempmail.waitForCode(inbox, deps);
  assert.equal(code, '654321');
});

/* --- fake generator.email --- */
function fakeGenerator() {
  const fetchAsync = async (url) => {
    if (url === 'https://generator.email/') {
      return resp(200, '<html><head><meta name="api-token" content="tok-1"></head></html>');
    }
    if (url === 'https://generator.email/api/domains.php') {
      return resp(200, [{ ascii: 'casaderta.com' }, { ascii: 'inboxku.com' }]);
    }
    if (url === 'https://generator.email/inbox1/') {
      return resp(200, '<div id="email-table"><div class="list-group-item" onclick="loadInboxClientSide(\'msg1\')">' +
        '<div class="from_div">Manus</div><div class="subj_div">Verifikasi email kamu</div></div></div>');
    }
    if (url.includes('/msg1')) {
      return resp(200, '<div id="mail-summary-head">Subject: Verifikasi</div>' +
        '<div class="mess_bodiyy">Kode verifikasi Manus: 112244</div>');
    }
    return resp(404, 'tidak ada');
  };
  return { fetchAsync };
}

test('generator.email: domain, inbox publik, baca pesan, OTP', async () => {
  const fake = fakeGenerator();
  const deps = { fetchAsync: fake.fetchAsync, sleep: noSleep, pollIntervalMs: 1, randomHex: () => '0123456789abcdef' };
  assert.deepEqual(await tempmail.generatorDomains(deps), ['casaderta.com', 'inboxku.com']);
  const inbox = await tempmail.createGeneratorInbox(deps);
  assert.equal(inbox.provider, 'generator-email');
  assert.match(inbox.email, /^user0123456789abcdef@(casaderta|inboxku)\.com$/);
  assert.equal(await tempmail.waitForCode(inbox, deps), '112244');
});

test('fallback provider: TempMail.id gagal -> generator.email', async () => {
  const tmid = fakeTempMailId({ failCreate: true });
  const gen = fakeGenerator();
  const progress = [];
  const fetchAsync = async (url, init) =>
    url.startsWith('https://temp-mail.id') ? tmid.fetchAsync(url, init) : gen.fetchAsync(url, init);
  const inbox = await tempmail.createInboxWithFallback({
    fetchAsync, sleep: noSleep, randomHex: () => 'aabbccddeeff0011',
    onProgress: t => progress.push(t)
  });
  assert.equal(inbox.provider, 'generator-email');
  assert.equal(inbox.providerIndex, 1);
  assert.ok(progress.some(t => /mencoba generator-email/.test(t)));
});

test('OTP timeout jujur', async () => {
  const fake = fakeTempMailId({ otpAfterPolls: 999999 });
  let t = 0;
  const deps = { fetchAsync: fake.fetchAsync, sleep: noSleep, pollIntervalMs: 50, timeoutMs: 100, now: () => (t += 60), randomHex: () => 'abcdef0123' };
  const inbox = await tempmail.createTempMailIdInbox(deps);
  await assert.rejects(tempmail.waitForCode(inbox, deps), e => e.code === 'TEMPMAIL_TIMEOUT');
});
