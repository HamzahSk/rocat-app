'use strict';
/*
 * ML Stalker — fallback nickname + negara (CommonJS, bisa ditest Node).
 * Dipakai hanya bila stalk penuh via protokol TCP Moonton (lib/mlbb.js)
 * gagal, termasuk penolakan sesi guest kode 3600.
 *
 * Jalur 1 (cepat): API publik cek nickname https://api.isan.eu.org
 *   GET /nickname/ml?id=<userId>&server=<zoneId>
 *   -> {success, game, id, server, name, country}.
 * Jalur 2 (fallback): WebView latar ke halaman top-up Codashop ML,
 *   isi ID+Zone, baca nickname dari DOM; popup hanya bila captcha/
 *   Cloudflare, tertutup sendiri + lanjut otomatis setelah selesai.
 */

var API_BASE = 'https://api.isan.eu.org';
var CODASHOP_URL = 'https://www.codashop.com/id-id/mobile-legends';
var DEFAULT_TIMEOUT_MS = 15000;

function MlError(code, message) {
  var err = new Error(message);
  err.name = 'MlError';
  err.code = code;
  return err;
}
function fail(code, message) { throw MlError(code, message); }

/* ---------- parser input ---------- */

// Terima "12345678 (1234)", "12345678|1234", "12345678,1234",
// "12345678 1234", "[12345678] (1234)", atau dua field terpisah.
function parseTarget(text, zoneText) {
  var raw = String(text == null ? '' : text).trim();
  var zone = String(zoneText == null ? '' : zoneText).trim();
  var userId = null;
  var zoneId = null;
  if (zone) {
    var m1 = raw.match(/(\d{3,})/);
    var m2 = zone.match(/(\d{2,})/);
    if (m1) userId = m1[1];
    if (m2) zoneId = m2[1];
  } else {
    var m = raw.match(/(\d{3,})\s*(?:[\(\[]\s*(\d{2,})\s*[\)\]]|[,|:\/\-\s]\s*(\d{2,}))/);
    if (m) { userId = m[1]; zoneId = m[2] || m[3]; }
  }
  if (!userId || !zoneId) {
    fail('BAD_INPUT', 'Format ID tidak dikenali. Isi User ID + Zone ID, atau tempel format "12345678 (1234)" / "12345678|1234".');
  }
  return { userId: userId, zoneId: zoneId };
}

/* ---------- jalur API publik ---------- */

function parseApiResponse(status, text) {
  var data = null;
  try { data = JSON.parse(String(text || '')); } catch (e) { /* bukan JSON */ }
  if (data && data.success && data.name) {
    return {
      nickname: String(data.name),
      country: data.country ? String(data.country) : null,
      userId: String(data.id),
      zoneId: String(data.server),
      source: 'api'
    };
  }
  if (data && data.success === false) {
    fail('NOT_FOUND', 'ID tidak ditemukan' + (data.message ? ': ' + data.message : '. Periksa User ID dan Zone ID.'));
  }
  if (status === 404) fail('NOT_FOUND', 'ID tidak ditemukan. Periksa User ID dan Zone ID.');
  if (status === 0) fail('TIMEOUT', 'Server cek ID tidak merespons (timeout/jaringan). Coba lagi.');
  fail('API_ERROR', 'Server cek ID menolak/gangguan (HTTP ' + status + '). ID mungkin tidak ada, atau server sedang bermasalah.');
}

function defaultFetch() {
  if (typeof fetchAsync === 'function') return fetchAsync;
  if (typeof fetch === 'function') return fetch;
  return null;
}

function normalizeResponse(res) {
  if (!res) return Promise.resolve({ status: 0, text: '' });
  var status = Number(res.status || 0);
  if (typeof res.text === 'function') {
    return Promise.resolve(res.text()).then(function (t) { return { status: status, text: String(t || '') }; });
  }
  return Promise.resolve({ status: status, text: String(res.body || '') });
}

function checkViaApi(ids, deps) {
  deps = deps || {};
  var fetchImpl = deps.fetchAsync || deps.fetch || defaultFetch();
  if (!fetchImpl) return Promise.reject(MlError('NO_FETCH', 'fetchAsync tidak tersedia di aplikasi ini.'));
  var url = API_BASE + '/nickname/ml?id=' + encodeURIComponent(ids.userId) +
    '&server=' + encodeURIComponent(ids.zoneId);
  var opts = { method: 'GET', timeoutMs: deps.timeoutMs || DEFAULT_TIMEOUT_MS };
  return Promise.resolve()
    .then(function () { return fetchImpl(url, opts); })
    .then(normalizeResponse)
    .then(function (r) { return parseApiResponse(r.status, r.text); })
    .catch(function (e) {
      if (e && e.code) throw e;
      var msg = e && e.message ? e.message : String(e);
      if (/timeout/i.test(msg)) fail('TIMEOUT', 'Server cek ID timeout. Coba lagi.');
      fail('NETWORK', 'Gagal menghubungi server cek ID: ' + msg);
    });
}

/* ---------- jalur WebView (Codashop) ---------- */

// Probe DOM: JSON {challenge, nickname, inputs} — generik, tidak
// bergantung satu selector rapuh.
var PROBE_JS = '(function(){' +
  'var t=(document.body&&document.body.innerText)||"";' +
  'var challenge=/captcha|cloudflare|verify you are human|just a moment|attention required/i.test(t)||' +
  '!!document.querySelector("iframe[src*=captcha],iframe[src*=turnstile],iframe[src*=challenges]");' +
  'var nick=null;' +
  'var m=t.match(/(?:username|nickname|nama pengguna)\\s*[:\\n]\\s*([^\\n]{1,40})/i);' +
  'if(m)nick=m[1].trim();' +
  'var inputs=[].slice.call(document.querySelectorAll("input")).filter(function(i){return i.offsetParent!==null;}).length;' +
  'return JSON.stringify({challenge:challenge,nickname:nick,inputs:inputs,url:location.href});' +
  '})()';

// Isi dua input pertama yang label/placeholder-nya menyebut ID/zone/server.
function fillJs(userId, zoneId) {
  return '(function(){' +
    'function setVal(el,v){var s=Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype,"value").set;' +
    's.call(el,v);el.dispatchEvent(new Event("input",{bubbles:true}));el.dispatchEvent(new Event("change",{bubbles:true}));}' +
    'var ins=[].slice.call(document.querySelectorAll("input")).filter(function(i){return i.offsetParent!==null&&i.type!=="hidden";});' +
    'var idEl=null,zoneEl=null;' +
    'ins.forEach(function(i){var h=((i.placeholder||"")+" "+(i.name||"")+" "+(i.id||"")+" "+(i.getAttribute("aria-label")||"")).toLowerCase();' +
    'if(!zoneEl&&/zone|server/.test(h))zoneEl=i;else if(!idEl&&/id|user|player|akun/.test(h))idEl=i;});' +
    'if(!idEl)idEl=ins[0];if(!zoneEl)zoneEl=ins.filter(function(i){return i!==idEl;})[0];' +
    'if(!idEl||!zoneEl)return JSON.stringify({ok:false,found:ins.length});' +
    'setVal(idEl,' + JSON.stringify(String(userId)) + ');setVal(zoneEl,' + JSON.stringify(String(zoneId)) + ');' +
    'return JSON.stringify({ok:true,found:ins.length});' +
    '})()';
}

function sleep(ms) { return new Promise(function (r) { setTimeout(r, ms); }); }

function checkViaWebView(ids, deps) {
  deps = deps || {};
  var open = deps.browserOpen;
  if (!open && typeof RoCat !== 'undefined' && RoCat.browser) open = RoCat.browser.open;
  if (typeof open !== 'function') {
    return Promise.reject(MlError('NO_BROWSER', 'WebView (RoCat.browser) tidak tersedia. Perbarui aplikasi RoCat ke 0.2.1+.'));
  }
  var progress = deps.onProgress || function () {};
  var pollMs = deps.pollMs || 1500;
  var maxPolls = deps.maxPolls || 40; // ~60 detik termasuk waktu captcha
  var browser = null;
  var shown = false;

  function probe() {
    return Promise.resolve(browser.evaluate(PROBE_JS)).then(function (raw) {
      try { return JSON.parse(String(raw)); } catch (e) { return { challenge: false, nickname: null, inputs: 0 }; }
    });
  }

  return Promise.resolve()
    .then(function () { progress('Membuka Codashop di latar…'); return open(CODASHOP_URL, { show: false }); })
    .then(function (b) {
      browser = b;
      return sleep(deps.settleMs != null ? deps.settleMs : 2500);
    })
    .then(function () { return browser.evaluate(fillJs(ids.userId, ids.zoneId)); })
    .then(function (raw) {
      var r = null;
      try { r = JSON.parse(String(raw)); } catch (e) { /* abaikan */ }
      if (!r || !r.ok) fail('WEBVIEW_FORM', 'Form ID di Codashop tidak ditemukan (tampilan situs mungkin berubah).');
      progress('ID terisi, menunggu nickname dari Codashop…');
    })
    .then(function loop(n) {
      n = n || 0;
      return probe().then(function (state) {
        if (state.nickname) {
          return {
            nickname: state.nickname, country: null,
            userId: ids.userId, zoneId: ids.zoneId, source: 'webview'
          };
        }
        if (state.challenge && !shown) {
          shown = true;
          progress('Ada captcha/Cloudflare — popup dibuka, selesaikan di sana, lanjut otomatis setelah beres.');
          return Promise.resolve(browser.show()).then(function () { return loop(n + 1); });
        }
        if (!state.challenge && shown) {
          shown = false;
          progress('Tantangan selesai, popup ditutup, lanjut otomatis…');
          return Promise.resolve(browser.hide()).then(function () { return loop(n + 1); });
        }
        if (n >= maxPolls) {
          fail('WEBVIEW_TIMEOUT', 'Nickname tidak muncul dari Codashop (ID mungkin tidak ada, atau situs berubah/lambat).');
        }
        return sleep(pollMs).then(function () { return loop(n + 1); });
      });
    })
    .then(function (result) {
      return Promise.resolve(browser && browser.close && browser.close()).then(function () { return result; });
    }, function (e) {
      return Promise.resolve(browser && browser.close && browser.close()).then(function () { throw e; });
    });
}

/* ---------- gabungan: API dulu, WebView fallback ---------- */

function checkAccount(ids, deps) {
  deps = deps || {};
  var progress = deps.onProgress || function () {};
  progress('Mengecek via API publik…');
  return checkViaApi(ids, deps).catch(function (apiError) {
    if (apiError && apiError.code === 'NOT_FOUND') throw apiError;
    progress('API gagal (' + (apiError.message || apiError) + '), mencoba WebView Codashop…');
    return checkViaWebView(ids, deps).catch(function (webError) {
      fail('ALL_FAILED', 'Dua jalur gagal. API: ' + apiError.message + ' WebView: ' + webError.message);
    });
  });
}

function formatResult(r) {
  return [
    'ML Stalker',
    'Nickname: ' + r.nickname,
    'ID: ' + r.userId + ' (' + r.zoneId + ')',
    r.country ? 'Negara/Region: ' + r.country : null,
    'Sumber: ' + (r.source === 'webview' ? 'WebView Codashop' : 'API cek ID')
  ].filter(Boolean).join('\n');
}

module.exports = {
  API_BASE: API_BASE,
  CODASHOP_URL: CODASHOP_URL,
  MlError: MlError,
  parseTarget: parseTarget,
  parseApiResponse: parseApiResponse,
  checkViaApi: checkViaApi,
  checkViaWebView: checkViaWebView,
  checkAccount: checkAccount,
  formatResult: formatResult,
  PROBE_JS: PROBE_JS,
  fillJs: fillJs
};
