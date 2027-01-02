'use strict';
/* Test offline ML Stalker (Node, tanpa jaringan ke Moonton/API). */
const test = require('node:test');
const assert = require('node:assert/strict');

const mlbb = require('../lib/mlbb');
const nickname = require('../lib/nickname');
const format = require('../lib/format');
const stalk = require('../lib/stalk');

// Fixture sintetis (bentuk field sama dengan contoh di test bot,
// nama/ID diganti) — bukan data pemain asli.
const exampleProfile = {
  roleId: 12345678, zoneId: 2201, name: 'ContohPemain', level: 60,
  signature: 'halo dunia', creditScore: 107,
  lastLoginAt: '2027-01-01T00:00:00.000Z',
  rankLevel: 153, rankPoints: 153, highestRankPoints: 381,
  historyRankLevel: 160,
  nameDisplay: { title: 'Contoh Title', tag: 'TAG' },
  totalMatches: 1000, likes: 500, battleLikes: 300,
  followers: 300, following: 10, watcherNum: 5,
  heroCount: 80, skinCount: 120, countryCode: 'id',
  collection: {
    level: 30, points: 151040, nextLevelPoints: 177960,
    qualities: { common: 224, exceptional: 130, deluxe: 70, exquisite: 19, grand: 9, legend: 2 }
  },
  affinity: [
    { roleId: '87654321', zoneId: 2201, name: 'PasanganContoh', relationType: 1 },
    { roleId: '76543210', zoneId: 2168, name: 'BestieContoh', relationType: 3 }
  ],
  tags: { 99: 'rahasia' }, raw: [{ tag: 1 }]
};
const exampleStats = {
  roleId: 12345678, zoneId: 2201, name: 'ContohPemain',
  totalMatches: 1000, wins: 550, losses: 450, winRate: 55,
  mvp: 100, loseMvp: 20, reputation: 107,
  kills: { double: 10, triple: 2, quadra: 1, penta: 0, overFive: 0 },
  avg: { kda: 3.25, join: 65.5, money: 12000, damage: 80000, taken: 60000, tower: 3000 },
  heroes: [
    { heroId: 1, matches: 100, wins: 60 },
    { heroId: 2, matches: 300, wins: 150 }
  ],
  matches: [{
    duration: 754, time: 1780000000, winCamp: 1, pvpType: 2, valid: true,
    detail: { camp: 1, heroId: 2, kills: 10, deaths: 2, assists: 8, money: 13000, heroDamage: 90000, towerDamage: 4000 }
  }],
  byType: { 2: { matches: 1000, wins: 550, mvp: 100, avg: { kda: 3.1, join: 60, money: 11000, damage: 70000, taken: 50000, tower: 2000 } } },
  raw: 'rahasia'
};
const exampleRawResult = () => ({
  roleId: 12345678, zoneId: 2201,
  profile: structuredClone(exampleProfile),
  stats: structuredClone(exampleStats),
  errors: {}
});

test('parser profil: rank/collection/affinity ternormalisasi, raw/tags dibuang', () => {
  const result = stalk.normalizeResult(exampleRawResult(), { roleId: 12345678, zoneId: 2201 });
  const p = result.profile;
  assert.equal(p.name, 'ContohPemain');
  assert.equal(p.rank.fullName, 'Mythic');
  assert.equal(p.rank.stars, 17);
  assert.equal(p.creditScore, 107);
  assert.equal(p.collection.qualities.legend, 2);
  assert.equal(p.affinity[0].relation, 'partner');
  assert.equal(p.affinity[1].relation, 'besties');
  assert.equal(p.historyRankLevel, 160);
  assert.equal(p.raw, undefined);
  assert.equal(p.tags, undefined);
  assert.equal(result.stats.raw, undefined);
  assert.equal(result.stats.heroes[0].winRate, 60);
  assert.equal(result.stats.matches[0].win, true);
});

test('format profil/statistik/hero/match menampilkan field parser', () => {
  const result = stalk.normalizeResult(exampleRawResult(), { roleId: 12345678, zoneId: 2201 });
  const profile = format.formatProfile(result);
  for (const needle of ['ContohPemain', 'Contoh Title', '[TAG]', 'Mythic', 'Credit score: 107',
    'halo dunia', 'ID', '80 hero', '120 skin', 'Pasangan: PasanganContoh', 'Terakhir login']) {
    assert.ok(profile.includes(needle), 'profil memuat: ' + needle);
  }
  assert.ok(format.formatStats(result).includes('WR 55,00%'));
  assert.ok(format.formatHeroes(result).includes('1. Hero #2'));
  assert.ok(format.formatMatches(result).includes('Menang'));
});

test('format input: tempel kurung/pipe/spasi, dua field, format salah', () => {
  assert.deepEqual(stalk.parseInput('12345678 (2201)', ''),
    { roleId: 12345678, zoneId: 2201, userId: '12345678' });
  assert.deepEqual(stalk.parseInput('12345678|2201', '').zoneId, 2201);
  assert.deepEqual(stalk.parseInput('12345678 2201', '').roleId, 12345678);
  assert.deepEqual(stalk.parseInput('12345678', '2201').zoneId, 2201);
  assert.throws(() => stalk.parseInput('12345678', ''), { code: 'BAD_INPUT' });
  assert.throws(() => stalk.parseInput('', ''), { code: 'BAD_INPUT' });
});

test('rank mapping sama dengan bot', () => {
  assert.equal(mlbb.mlbbRankOf(160).stars, 24);
  assert.equal(mlbb.mlbbRankOf(236).fullName, 'Glorious Mythic');
  assert.equal(mlbb.parseMlbbTarget('12345678 (2201)').zoneId, 2201);
});

test('stalk sukses: tombol cache tidak koneksi ulang', async () => {
  let stalkCalls = 0;
  const stalker = stalk.createStalker({
    stalkImpl: async () => { stalkCalls++; return exampleRawResult(); },
    nicknameImpl: async () => { throw new Error('tidak boleh dipanggil'); }
  });
  const ids = { roleId: 12345678, zoneId: 2201 };
  const outcome = await stalker.check(ids, {});
  assert.equal(outcome.kind, 'full');
  assert.equal(stalkCalls, 1);
  for (const sub of ['profile', 'stats', 'hero', 'match']) {
    assert.ok(stalker.view(ids, sub), 'view ' + sub);
  }
  const again = await stalker.check(ids, {});
  assert.equal(again.cached, true);
  assert.equal(stalkCalls, 1, 'cek ulang dari cache tanpa koneksi baru');
  await stalker.check(ids, { force: true });
  assert.equal(stalkCalls, 2, 'force = stalk baru');
});

test('stalk gagal kode 3600 -> fallback nickname tampil, error jujur', async () => {
  const progress = [];
  const stalker = stalk.createStalker({
    stalkImpl: async () => {
      const err = new Error('Server zone MLBB menolak sesi guest (kode 3600); protokol/versi klien mungkin berubah.');
      err.code = 'MLBB_ZONE_REJECTED';
      throw err;
    },
    nicknameImpl: async (ids) => ({
      nickname: 'ContohPemain', country: 'Indonesia',
      userId: ids.userId, zoneId: ids.zoneId, source: 'api'
    })
  });
  const outcome = await stalker.check(
    { roleId: 12345678, zoneId: 2201 },
    { onProgress: (t) => progress.push(t) });
  assert.equal(outcome.kind, 'fallback');
  assert.equal(outcome.stalkError.code, 'MLBB_ZONE_REJECTED');
  assert.ok(outcome.stalkError.message.includes('3600'));
  assert.equal(outcome.nickname.nickname, 'ContohPemain');
  assert.equal(outcome.nickname.country, 'Indonesia');
  assert.ok(progress.some((t) => t.includes('3600')));
});

test('stalk + fallback sama-sama gagal -> error gabungan menyebut keduanya', async () => {
  const stalker = stalk.createStalker({
    stalkImpl: async () => {
      const err = new Error('Server zone MLBB menolak sesi guest (kode 3600).');
      err.code = 'MLBB_ZONE_REJECTED';
      throw err;
    },
    nicknameImpl: async () => { throw new Error('API down'); }
  });
  await assert.rejects(
    stalker.check({ roleId: 12345678, zoneId: 2201 }, {}),
    (err) => err.code === 'ALL_FAILED' &&
      err.message.includes('3600') && err.message.includes('API down'));
});

test('fallback nickname: API sukses, NOT_FOUND tidak lanjut WebView', async () => {
  const ok = await nickname.checkAccount(
    { userId: '12345678', zoneId: '2201' },
    { fetchAsync: async () => ({ status: 200, body: JSON.stringify({
      success: true, id: '12345678', server: '2201',
      name: 'ContohPemain', country: 'Indonesia' }) }) });
  assert.equal(ok.nickname, 'ContohPemain');
  assert.equal(ok.source, 'api');

  await assert.rejects(nickname.checkAccount(
    { userId: '12345678', zoneId: '2201' },
    { fetchAsync: async () => ({ status: 200, body: JSON.stringify({
      success: false, message: 'not found' }) }) }),
    { code: 'NOT_FOUND' });
});
