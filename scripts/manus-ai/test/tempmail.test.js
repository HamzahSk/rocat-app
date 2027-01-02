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
      // Bentuk fetch RoCat baru: SEMUA set-cookie digabung satu string,
      // urutan asli server (XSRF-TOKEN dulu, lalu tmail_session).
      return resp(200, tmidPage(createdEmail), {
        'set-cookie': 'XSRF-TOKEN=tok; Expires=Wed, 21 Oct 2027 07:28:00 GMT; Path=/, tmail_session=sess1; Path=/'
      });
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
  assert.equal(inbox.state.cookies['XSRF-TOKEN'], 'tok');
  const livewireCall = fake.calls.find(c => c.url.endsWith('/livewire/update'));
  assert.match(livewireCall.init.headers.cookie, /tmail_session=sess1/);
  assert.match(livewireCall.init.headers.cookie, /XSRF-TOKEN=tok/);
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

/* --- regresi bug live 2027-01-02 (screenshot: TempMail.id "data komponen
 * tidak dikenali" -> fallback generator.email macet Running) --- */

// Fake TempMail.id yang livewire-nya menjawab varian sesi-hilang:
// components kosong + effects.redirect ke halaman utama.
function fakeTempMailIdSessionRedirect({ redirectTimes = Infinity } = {}) {
  const calls = [];
  let createdEmail = null;
  let redirects = 0;
  const fetchAsync = async (url, init) => {
    calls.push({ url, init });
    if (url === 'https://temp-mail.id/') {
      return resp(200, tmidPage(createdEmail), {
        'set-cookie': 'XSRF-TOKEN=tok; Path=/, tmail_session=sess1; Path=/'
      });
    }
    if (url === 'https://temp-mail.id/livewire/update') {
      const body = JSON.parse(init.body);
      const call = body.components[0].calls[0];
      if (call && call.method === 'create') {
        if (redirects < redirectTimes) {
          redirects++;
          return resp(200, { components: [], effects: { redirect: 'https://temp-mail.id/' } });
        }
        const updates = body.components[0].updates;
        createdEmail = updates.user + '@' + updates.domain;
        return resp(200, { components: [{ snapshot: snapshot('frontend.actions', { email: createdEmail }) }] });
      }
    }
    return resp(404, 'tidak ada');
  };
  return { fetchAsync, calls };
}

test('screenshot: livewire tanpa components (redirect sesi) -> retry sekali -> fallback generator sukses', async () => {
  const tmid = fakeTempMailIdSessionRedirect();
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
  // openHome awal + satu retry segar setelah redirect sesi, tidak lebih.
  assert.equal(tmid.calls.filter(c => c.url === 'https://temp-mail.id/').length, 2);
  assert.ok(progress.some(t => /sesi TempMail\.id \(temp-mail\.id\) hilang/i.test(t) && /mencoba generator-email/.test(t)));
});

test('redirect sesi sekali lalu pulih: retry openHome membuat inbox TempMail.id', async () => {
  const tmid = fakeTempMailIdSessionRedirect({ redirectTimes: 1 });
  const inbox = await tempmail.createTempMailIdInbox({
    fetchAsync: tmid.fetchAsync, sleep: noSleep, randomHex: () => 'abcdef0123'
  });
  assert.equal(inbox.provider, 'temp-mail-id');
  assert.equal(tmid.calls.filter(c => c.url === 'https://temp-mail.id/').length, 3); // awal + retry + verifikasi mailbox
});

test('livewire snapshot berupa objek diterima', async () => {
  const tmid = fakeTempMailId({});
  const fetchAsync = async (url, init) => {
    const r = await tmid.fetchAsync(url, init);
    if (url.endsWith('/livewire/update')) {
      const parsed = JSON.parse(r.body);
      parsed.components[0].snapshot = JSON.parse(parsed.components[0].snapshot);
      return resp(200, parsed);
    }
    return r;
  };
  const inbox = await tempmail.createTempMailIdInbox({
    fetchAsync, sleep: noSleep, randomHex: () => 'abcdef0123'
  });
  assert.equal(inbox.provider, 'temp-mail-id');
});

test('livewire components kosong tanpa redirect: error menyebut status + bentuk', async () => {
  const fetchAsync = async (url) => {
    if (url === 'https://temp-mail.id/') return resp(200, tmidPage(null));
    return resp(200, { components: [] });
  };
  await assert.rejects(
    tempmail.createTempMailIdInbox({ fetchAsync, sleep: noSleep, randomHex: () => 'abcdef0123' }),
    e => e.code === 'TEMPMAIL_API_ERROR' && /HTTP 200/.test(e.message) &&
      /components kosong/.test(e.message) && /temp-mail\.id/.test(e.message)
  );
});

test('provider fallback menggantung: timeout jelas dalam batas, bukan Running selamanya', async () => {
  const tmid = fakeTempMailId({ failCreate: true });
  const fetchAsync = (url, init) =>
    url.startsWith('https://temp-mail.id') ? tmid.fetchAsync(url, init) : new Promise(() => {});
  const started = Date.now();
  await assert.rejects(
    tempmail.createInboxWithFallback({
      fetchAsync, sleep: noSleep, randomHex: () => 'aabbccddeeff0011',
      requestTimeoutMs: 80, createTimeoutMs: 5000
    }),
    e => e.code === 'TEMPMAIL_REQUEST_TIMEOUT' &&
      /Generator\.email \(generator\.email\) tidak menjawab/.test(e.message)
  );
  assert.ok(Date.now() - started < 2000, 'timeout harus jauh di bawah batas OkHttp 30 dtk');
});

test('budget total pembuatan inbox membatasi lintas provider', async () => {
  const fetchAsync = () => new Promise(() => {}); // kedua provider menggantung
  const started = Date.now();
  await assert.rejects(
    tempmail.createInboxWithFallback({
      fetchAsync, sleep: noSleep, randomHex: () => 'aabbccddeeff0011',
      requestTimeoutMs: 5000, createTimeoutMs: 120
    }),
    e => e.code === 'TEMPMAIL_REQUEST_TIMEOUT' && /budget total pembuatan inbox/.test(e.message)
  );
  assert.ok(Date.now() - started < 2000);
});

test('requestSleep DI mengendalikan balapan timeout', async () => {
  await assert.rejects(
    tempmail.createGeneratorInbox({
      fetchAsync: () => new Promise(() => {}),
      requestSleep: () => Promise.resolve(),
      randomHex: () => '0123456789abcdef'
    }),
    e => e.code === 'TEMPMAIL_REQUEST_TIMEOUT' && /generator\.email/.test(e.message)
  );
});

test('status 0 + error host tidak lolos ke parser: provider+host+status+sebab', async () => {
  const hostDown = async () => ({
    status: 0, ok: false, headers: {}, body: '',
    error: 'Unable to resolve host', text: () => ''
  });
  await assert.rejects(
    tempmail.createTempMailIdInbox({ fetchAsync: hostDown, sleep: noSleep }),
    e => e.code === 'TEMPMAIL_NETWORK' && e.status === 0 &&
      /TempMail\.id \(temp-mail\.id\)/.test(e.message) &&
      /status 0: Unable to resolve host/.test(e.message)
  );
  await assert.rejects(
    tempmail.generatorDomains({ fetchAsync: hostDown }),
    e => e.code === 'TEMPMAIL_NETWORK' && e.status === 0 &&
      /Generator\.email \(generator\.email\)/.test(e.message)
  );
  // Status 0 tanpa field error pun error jaringan, bukan body kosong.
  await assert.rejects(
    tempmail.generatorDomains({ fetchAsync: async () => resp(0, '') }),
    e => e.code === 'TEMPMAIL_NETWORK' && /status 0/.test(e.message)
  );
});

test('generator pageToken/domains error menyebut host + status', async () => {
  await assert.rejects(
    tempmail.generatorDomains({ fetchAsync: async () => resp(503, 'down') }),
    e => /Generator\.email \(generator\.email\) menjawab HTTP 503/.test(e.message) && e.status === 503
  );
  const fetchAsync = async (url) => url === 'https://generator.email/'
    ? resp(200, '<html><head><meta name="api-token" content="tok-1"></head></html>')
    : resp(500, 'err');
  await assert.rejects(
    tempmail.generatorDomains({ fetchAsync }),
    e => /generator\.email\) menjawab HTTP 500 saat mengambil daftar domain/.test(e.message) && e.status === 500
  );
});

/* --- regresi akar bug HP 2027-01-02: x-livewire kosong dibuang transport
 * lama -> Livewire menjawab HTML 200 penuh, bukan JSON components --- */

const HTML_SECRETS = '<html><head><meta name="csrf-token" content="csrf-rahasia-1234567890abcdef">' +
  '</head><body>halo user.rahasia@example.com ' +
  '<div wire:snapshot="{&quot;token&quot;:&quot;snapshot-rahasia-0987654321&quot;}"></div>' +
  'session=cookie-rahasia-abcdef1234567890</body></html>';

function fakeTempMailIdHtml({ htmlTimes = Infinity } = {}) {
  const base = fakeTempMailId({});
  let htmls = 0;
  const updates = [];
  const fetchAsync = async (url, init) => {
    if (url.endsWith('/livewire/update')) updates.push({ url, init });
    if (url.endsWith('/livewire/update')) {
      const call = JSON.parse(init.body).components[0].calls[0];
      if (call && call.method === 'create' && htmls < htmlTimes) {
        htmls++;
        return resp(200, HTML_SECRETS, { 'content-type': 'text/html; charset=UTF-8' });
      }
    }
    return base.fetchAsync(url, init);
  };
  return { fetchAsync, calls: base.calls, updates };
}

test('livewire HTML 200 sekali: retry sesi segar total lalu inbox TempMail.id jadi', async () => {
  const tmid = fakeTempMailIdHtml({ htmlTimes: 1 });
  const inbox = await tempmail.createTempMailIdInbox({
    fetchAsync: tmid.fetchAsync, sleep: noSleep, randomHex: () => 'abcdef0123'
  });
  assert.equal(inbox.provider, 'temp-mail-id');
  const homes = tmid.calls.filter(c => c.url === 'https://temp-mail.id/');
  assert.equal(homes.length, 3); // awal + retry segar + verifikasi mailbox
  // Sesi segar total: openHome retry tidak membawa cookie script lama.
  assert.equal(homes[1].init.headers.cookie, undefined);
  // Header Livewire selalu bernilai agar transport lama tidak membuangnya.
  const updates = tmid.updates;
  assert.ok(updates.length >= 2);
  updates.forEach(c => assert.equal(c.init.headers['x-livewire'], 'true'));
});

test('urutan screenshot: HTML 200 terus -> fallback generator-email sukses', async () => {
  const tmid = fakeTempMailIdHtml();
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
  // Satu retry segar saja sebelum menyerah ke provider berikut.
  assert.equal(tmid.calls.filter(c => c.url === 'https://temp-mail.id/').length, 2);
  assert.ok(progress.some(t => /body bukan JSON \(HTML\)/.test(t) && /mencoba generator-email/.test(t)));
});

test('urutan screenshot + generator menggantung: error akhir dalam budget', async () => {
  const tmid = fakeTempMailIdHtml();
  const fetchAsync = (url, init) =>
    url.startsWith('https://temp-mail.id') ? tmid.fetchAsync(url, init) : new Promise(() => {});
  const started = Date.now();
  await assert.rejects(
    tempmail.createInboxWithFallback({
      fetchAsync, sleep: noSleep, randomHex: () => 'aabbccddeeff0011',
      requestTimeoutMs: 80, createTimeoutMs: 5000
    }),
    e => e.code === 'TEMPMAIL_REQUEST_TIMEOUT' &&
      /Generator\.email \(generator\.email\) tidak menjawab/.test(e.message)
  );
  assert.ok(Date.now() - started < 2000);
});

test('onDiagnostic: bentuk event, nama cookie saja, snippet teredaksi', async () => {
  const tmid = fakeTempMailIdHtml({ htmlTimes: 1 });
  const events = [];
  const inbox = await tempmail.createTempMailIdInbox({
    fetchAsync: tmid.fetchAsync, sleep: noSleep, randomHex: () => 'abcdef0123',
    onDiagnostic: e => events.push(e)
  });
  assert.equal(inbox.provider, 'temp-mail-id');
  assert.ok(events.length >= 4);
  events.forEach(e => {
    assert.equal(e.type, 'tempmail.http');
    assert.equal(e.provider, 'temp-mail-id');
    assert.equal(e.host, 'temp-mail.id');
    assert.ok(['/', '/livewire/update'].includes(e.path));
    assert.equal(typeof e.durationMs, 'number');
    assert.ok(Array.isArray(e.requestCookieNames));
    assert.ok(Array.isArray(e.responseCookieNames));
  });
  const htmlEvent = events.find(e => e.path === '/livewire/update' && e.bodySnippet);
  assert.ok(htmlEvent, 'respons HTML saat expectJson harus membawa snippet');
  assert.equal(htmlEvent.status, 200);
  assert.match(htmlEvent.contentType, /text\/html/);
  assert.ok(htmlEvent.bodySnippet.length <= 301);
  const serialized = JSON.stringify(events);
  ['csrf-rahasia', 'snapshot-rahasia', 'cookie-rahasia', 'user.rahasia@example.com', 'sess1']
    .forEach(secret => assert.ok(!serialized.includes(secret), 'diagnostik bocor: ' + secret));
  // Nama cookie boleh, nilainya tidak.
  assert.ok(events.some(e => e.responseCookieNames.includes('tmail_session')));
  assert.ok(events.some(e => e.requestCookieNames.includes('XSRF-TOKEN')));
});

test('onDiagnostic melempar tidak menggagalkan; redaksi snippet langsung', async () => {
  const tmid = fakeTempMailId({});
  const inbox = await tempmail.createTempMailIdInbox({
    fetchAsync: tmid.fetchAsync, sleep: noSleep, randomHex: () => 'abcdef0123',
    onDiagnostic: () => { throw new Error('sink rusak'); }
  });
  assert.equal(inbox.provider, 'temp-mail-id');
  const snippet = tempmail._redactDiagnosticSnippet(
    'api-token="tok-rahasia-123" email a@b.co.id ' + 'x'.repeat(400));
  assert.ok(!snippet.includes('tok-rahasia'));
  assert.ok(!snippet.includes('a@b.co.id'));
  assert.ok(snippet.length <= 301);
});
