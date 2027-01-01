'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const accounts = require('../lib/accounts');

function fakeStore() {
  const map = new Map();
  return {
    map,
    get: k => (map.has(k) ? map.get(k) : null),
    set: (k, v) => map.set(k, String(v)),
    remove: k => map.delete(k),
    clear: () => map.clear()
  };
}
function makeStore(nowRef) {
  const storage = fakeStore();
  const secureStorage = fakeStore();
  const store = accounts.createAccountStore({
    storage, secureStorage, now: () => nowRef.t
  });
  return { store, storage, secureStorage };
}

test('multi-akun: simpan, switch, hapus, rahasia hanya di secureStorage', () => {
  const nowRef = { t: 1000000 };
  const { store, storage, secureStorage } = makeStore(nowRef);
  const a = store.saveAccount({ email: 'a@mail.example.com', password: 'pw-a-rahasia', cookie: 'session_id=jwt-a', provider: 'temp-mail-id', lastCredits: 10 });
  const b = store.saveAccount({ email: 'b@mail.example.com', password: 'pw-b-rahasia', cookie: 'session_id=jwt-b', provider: 'generator-email', lastCredits: 20 });
  assert.equal(store.list().length, 2);
  assert.equal(store.activeMeta().id, b.id);
  store.switchTo(a.id);
  assert.equal(store.activeAccount().secret.password, 'pw-a-rahasia');
  // Storage biasa tidak boleh memuat password/cookie.
  const plainDump = [...storage.map.values()].join(' ');
  assert.ok(!plainDump.includes('pw-a-rahasia'));
  assert.ok(!plainDump.includes('jwt-a'));
  assert.ok([...secureStorage.map.values()].join(' ').includes('pw-a-rahasia'));
  // Simpan ulang email sama = perbarui, bukan duplikat.
  store.saveAccount({ email: 'a@mail.example.com', cookie: 'session_id=jwt-a2', lastCredits: 99 });
  assert.equal(store.list().length, 2);
  assert.equal(store.activeAccount().secret.password, 'pw-a-rahasia'); // password lama dipertahankan
  assert.equal(store.activeMeta().lastCredits, 99);
  // Hapus akun aktif -> aktif pindah ke sisanya, secret ikut terhapus.
  assert.equal(store.remove(a.id), true);
  assert.equal(store.activeMeta().id, b.id);
  assert.equal(store.getSecret(a.id), null);
  assert.throws(() => store.switchTo('tidak-ada'), e => e.code === 'ACCOUNT_NOT_FOUND');
});

test('logout: cookie hilang, password tetap untuk login lagi', () => {
  const nowRef = { t: 2000000 };
  const { store } = makeStore(nowRef);
  store.saveAccount({ email: 'c@mail.example.com', password: 'pw-c', cookie: 'session_id=jwt-c', provider: 'temp-mail-id' });
  store.logout();
  const active = store.activeAccount();
  assert.equal(active.secret.cookie, null);
  assert.equal(active.secret.password, 'pw-c');
  assert.equal(active.meta.needsRelogin, true);
});

test('cooldown: gagal boleh retry setelah 1 menit, sukses kunci 1 jam', () => {
  const nowRef = { t: 10000000 };
  const { store } = makeStore(nowRef);
  assert.equal(store.checkCreateCooldown().allowed, true);
  store.recordAttempt();
  let check = store.checkCreateCooldown();
  assert.equal(check.allowed, false);
  assert.equal(check.reason, 'attempt');
  nowRef.t += 61 * 1000;
  assert.equal(store.checkCreateCooldown().allowed, true); // gagal -> retry cepat
  store.recordSuccessCreate();
  check = store.checkCreateCooldown();
  assert.equal(check.allowed, false);
  assert.equal(check.reason, 'success');
  nowRef.t += 59 * 60 * 1000;
  assert.equal(store.checkCreateCooldown().allowed, false);
  nowRef.t += 2 * 60 * 1000;
  assert.equal(store.checkCreateCooldown().allowed, true);
});

test('ekspor session: roundtrip, passphrase salah gagal, password tidak ikut', () => {
  const code = accounts.exportSessionCode({
    sessionId: 'header.payload.signature-xyz',
    passphrase: 'passphrase-kuat',
    email: 'a@mail.example.com', name: 'Rocky'
  }, { now: () => 1700000000000 });
  const payload = JSON.parse(code);
  assert.equal(payload.type, 'rocat.manus.session');
  assert.equal(payload.version, 1);
  assert.equal(payload.account.email, 'a@mail.example.com');
  assert.ok(!code.includes('header.payload'));
  assert.ok(!/password/i.test(code));
  const imported = accounts.importSessionCode(code, 'passphrase-kuat');
  assert.equal(imported.sessionId, 'header.payload.signature-xyz');
  assert.equal(imported.account.name, 'Rocky');
  assert.throws(() => accounts.importSessionCode(code, 'passphrase-salah'), e => e.code === 'EXPORT_PASSPHRASE');
  assert.throws(() => accounts.importSessionCode('bukan json', 'passphrase-kuat'), e => e.code === 'EXPORT_INVALID');
  assert.throws(
    () => accounts.exportSessionCode({ sessionId: 'x.y.z', passphrase: 'pendek' }),
    e => e.code === 'EXPORT_PASSPHRASE');
  // Salt acak: dua ekspor session yang sama tidak identik.
  const code2 = accounts.exportSessionCode({ sessionId: 'header.payload.signature-xyz', passphrase: 'passphrase-kuat' });
  assert.notEqual(JSON.parse(code2).data, payload.data);
});
