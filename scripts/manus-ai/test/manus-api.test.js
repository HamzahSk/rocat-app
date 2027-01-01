'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const api = require('../lib/manus-api');

function b64url(obj) {
  return Buffer.from(JSON.stringify(obj), 'utf8').toString('base64url');
}
const JWT = b64url({ alg: 'none' }) + '.' + b64url({ name: 'Rocky Tést', email: 'rocky@example.com', type: 'user', exp: 2000000000 }) + '.sig';

function rocatResponse(status, body, headers) {
  const text = typeof body === 'string' ? body : JSON.stringify(body);
  return {
    status, ok: status >= 200 && status < 300, headers: headers || {}, body: text,
    text: () => text, json: () => JSON.parse(text)
  };
}

test('parseCookies: JWT polos, header lengkap, array, tanpa session_id gagal', () => {
  assert.equal(api.parseCookies(JWT).session_id, JWT);
  const jar = api.parseCookies('foo=bar; session_id=' + JWT + '; manus_client_platform=web');
  assert.equal(jar.session_id, JWT);
  assert.equal(jar.manus_client_platform, 'web');
  assert.equal(api.parseCookies([{ name: 'session_id', value: JWT }]).session_id, JWT);
  assert.equal(api.parseCookies({ session_id: JWT }).session_id, JWT);
  assert.throws(() => api.parseCookies('foo=bar'), e => e.code === 'MANUS_COOKIE');
  assert.throws(() => api.parseCookies(''), e => e.code === 'MANUS_COOKIE');
});

test('decodeSession: klaim nama/email/exp, token rusak -> null', () => {
  const claims = api.decodeSession(JWT);
  assert.equal(claims.name, 'Rocky Tést');
  assert.equal(claims.email, 'rocky@example.com');
  assert.equal(claims.expiresAt, 2000000000000);
  assert.equal(api.decodeSession('bukan-jwt'), null);
  assert.equal(api.decodeSession(''), null);
});

test('normalizer kredit/model/sesi/task', () => {
  assert.deepEqual(
    api.normalizeCredits({ totalCredits: '120', freeCredits: 20, nextRefreshTime: 'besok' }),
    { totalCredits: 120, freeCredits: 20, periodicCredits: null, proMonthlyCredits: null, refreshCredits: null, maxRefreshCredits: null, nextRefreshTime: 'besok' });
  assert.deepEqual(
    api.normalizeModels({ candidates: [{ id: 'm1', name: 'Manus 1' }, 'lite', { description: 'tanpa nama' }] }),
    [{ id: 'm1', name: 'Manus 1', description: null }, { id: 'lite', name: 'lite', description: null }]);
  assert.deepEqual(
    api.normalizeSessions({ sessions: [{ sessionId: 'abc123', title: 'Task A', status: 'running' }, { title: 'tanpa id' }] }),
    [{ id: 'abc123', title: 'Task A', status: 'running', updatedAt: null }]);
  const task = api.normalizeTask(
    { session: { title: 'Riset', status: 'completed', messages: [{ content: 'Hasil riset yang cukup panjang untuk lolos filter teks.' }] } },
    { title: 'Outline' },
    { files: [{ name: 'laporan.md', url: 'https://files.example.com/laporan.md' }, 'catatan.txt', { name: 'jahat', url: 'http://tidak-aman.example.com/x' }] });
  assert.equal(task.title, 'Riset');
  assert.equal(task.status, 'completed');
  assert.equal(task.texts.length, 1);
  assert.deepEqual(task.files, [
    { name: 'laporan.md', url: 'https://files.example.com/laporan.md' },
    { name: 'catatan.txt', url: null },
    { name: 'jahat', url: null }
  ]);
  assert.equal(api.isTerminalStatus('completed'), true);
  assert.equal(api.isTerminalStatus('running'), false);
});

test('client account: header cookie+Bearer, kredit+model, sesi kedaluwarsa 401', async () => {
  const calls = [];
  const fetchAsync = async (url, init) => {
    calls.push({ url, init });
    if (url.includes('GetAvailableCredits')) return rocatResponse(200, { totalCredits: 55, freeCredits: 5 });
    if (url.includes('listMainModelCandidates')) return rocatResponse(200, { candidates: [{ id: 'm1', name: 'Manus 1' }] });
    return rocatResponse(404, { message: 'tidak ada' });
  };
  const client = api.createClient({ fetchAsync });
  const account = await client.account('session_id=' + JWT);
  assert.equal(account.totalCredits, 55);
  assert.equal(account.email, 'rocky@example.com');
  assert.equal(account.models[0].name, 'Manus 1');
  assert.equal(calls[0].init.method, 'POST');
  assert.match(calls[0].init.headers.cookie, /session_id=/);
  assert.equal(calls[0].init.headers.authorization, 'Bearer ' + JWT);

  const dead = api.createClient({ fetchAsync: async () => rocatResponse(401, { code: 'unauthenticated', message: 'nope' }) });
  await assert.rejects(dead.account(JWT), e => e.code === 'MANUS_SESSION');
  const limited = api.createClient({ fetchAsync: async () => rocatResponse(429, { message: 'slow down' }) });
  await assert.rejects(limited.sessions(JWT), e => e.code === 'MANUS_RATE');
  const captcha = api.createClient({ fetchAsync: async () => rocatResponse(403, { code: 'CAPTCHA_REQUIRED', message: 'captcha' }) });
  await assert.rejects(captcha.models(JWT), e => e.code === 'MANUS_CAPTCHA');
});

test('client sessions/task: bentuk data + ID tidak valid', async () => {
  const fetchAsync = async (url) => {
    if (url.includes('ListSessions')) return rocatResponse(200, { sessions: [{ sessionId: 'task123', title: 'T', status: 'completed' }] });
    if (url.includes('getSessionV2')) return rocatResponse(200, { session: { title: 'T', status: 'completed' } });
    if (url.includes('getSessionOutline')) return rocatResponse(200, { title: 'T' });
    if (url.includes('getSessionFilesV2')) return rocatResponse(200, { files: [{ name: 'a.txt', url: 'https://x.example.com/a.txt' }] });
    return rocatResponse(404, {});
  };
  const client = api.createClient({ fetchAsync });
  assert.equal((await client.sessions(JWT))[0].id, 'task123');
  const task = await client.task(JWT, 'task123');
  assert.equal(task.files[0].name, 'a.txt');
  await assert.rejects(client.task(JWT, '!!'), e => e.code === 'MANUS_INPUT');
});
