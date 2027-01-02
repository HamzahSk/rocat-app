'use strict';
/*
 * Temp-mail untuk OTP Manus — port adaptasi dari roccky_bot
 * lib/scrapers/temp-mail-id.js (TempMail.id, Laravel + Livewire v3) dan
 * lib/scrapers/generator-email.js (generator.email, inbox publik).
 *
 * Urutan provider: TempMail.id -> generator.email (fallback bila inbox
 * gagal dibuat; domain ditolak Manus ditangani pemanggil dengan mencoba
 * provider berikut sekali). Tidak ada bypass captcha/Cloudflare: bila
 * provider menantang, error jujur dilempar.
 *
 * CATATAN fetch RoCat: respons membawa header sebagai plain object;
 * header multi-nilai (termasuk SEMUA set-cookie) digabung host menjadi
 * satu string "a, b". Parser di bawah memecah set-cookie gabungan itu
 * secara heuristik (koma di dalam Expires= tidak memecah cookie).
 * Header Cookie manual digabung host dengan cookie jar bersama WebView
 * (nilai manual menang per nama), jadi cookie sesi yang hanya ada di jar
 * tidak tertekan oleh header manual parsial. Kegagalan jaringan dari host
 * datang sebagai status 0 + field error — itu dicek eksplisit di sini,
 * tidak diteruskan ke parser sebagai body kosong.
 *
 * Timeout: tiap request dibatasi requestTimeoutMs (default 15 dtk,
 * Promise.race dengan timer DI requestSleep) dan pembuatan inbox via
 * fallback dibatasi total createTimeoutMs (default 30 dtk) lintas
 * provider, jadi provider yang menggantung selalu berakhir sebagai error
 * jelas yang menyebut provider + host + status/sebab, bukan "Running"
 * tanpa akhir. requestSleep terpisah dari sleep polling OTP: sleep
 * polling boleh no-op/fake di test dan tidak boleh membuat request
 * langsung timeout.
 *
 * DI: semua fungsi menerima deps { fetchAsync, sleep, requestSleep,
 * requestTimeoutMs, createTimeoutMs, now, randomHex, onProgress,
 * onDiagnostic }. Modul murni CommonJS, bisa di-require Node untuk test.
 *
 * Header Livewire WAJIB bernilai: 'x-livewire: true'. Nilai kosong ('')
 * dibuang transport lama RoCat (ScriptFetch menyaring value blank),
 * sehingga server tidak mengenali request Livewire dan menjawab halaman
 * HTML 200 penuh, bukan JSON components (bug HP 2027-01-02, terbukti
 * live: tanpa header koneksi ditutup/HTML, '' dan 'true' sama-sama JSON
 * dari Node). 'true' membuat paket ini jalan juga di APK lama.
 * Respons Livewire 2xx non-JSON (HTML) diperlakukan sesi hilang:
 * sekali retry dengan sesi segar total (cookie script dibersihkan,
 * openHome ulang), lalu error jujur -> fallback provider berikut.
 *
 * Diagnostik opsional deps.onDiagnostic(event): satu event per request
 * HTTP { type:'tempmail.http', provider, host, method, path, status,
 * contentType, requestCookieNames, responseCookieNames, durationMs,
 * outcome, errorCode?, bodySnippet? }. Hanya NAMA cookie (tidak pernah
 * nilai); bodySnippet (maks 300 char, teredaksi token/csrf/cookie/email)
 * hanya saat respons yang diharapkan JSON ternyata bukan JSON. Default
 * no-op; callback yang melempar tidak pernah menggagalkan request.
 */

function TempMailError(code, message, status) {
  var err = new Error(message);
  err.name = 'TempMailError';
  err.code = code;
  err.status = typeof status === 'number' ? status : null;
  return err;
}
function fail(code, message, status) { throw TempMailError(code, message, status); }

var UA = 'Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36';
var PROVIDERS = ['temp-mail-id', 'generator-email'];

function defaultFetchAsync() {
  if (typeof fetchAsync === 'function') return fetchAsync;
  if (typeof fetch === 'function') return fetch;
  return null;
}
function defaultSleep(ms) { return new Promise(function (r) { setTimeout(r, ms); }); }
function clamp(value, fallback, min, max) {
  var n = Math.trunc(Number(value));
  if (!Number.isFinite(n) || n === 0) n = fallback;
  return Math.min(max, Math.max(min, n));
}
function randomHex(deps, bytes) {
  if (deps && typeof deps.randomHex === 'function') return deps.randomHex(bytes);
  try {
    var crypto = require('crypto');
    if (crypto && typeof crypto.randomBytes === 'function') {
      var buf = crypto.randomBytes(bytes);
      var hex = '';
      for (var i = 0; i < buf.length; i++) hex += ('0' + buf[i].toString(16)).slice(-2);
      return hex;
    }
  } catch (e) { /* fallback di bawah */ }
  var out = '';
  for (var j = 0; j < bytes * 2; j++) out += '0123456789abcdef'[Math.floor(Math.random() * 16)];
  return out;
}

var EMAIL_RE = /^[a-z0-9._%+-]{1,64}@(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,}$/;
var DOMAIN_RE = /^(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,}$/;
function normalizeEmail(value) {
  var email = String(value == null ? '' : value).trim().toLowerCase();
  if (email.length > 254 || !EMAIL_RE.test(email)) fail('TEMPMAIL_INVALID_INPUT', 'Alamat email inbox sementara tidak valid.');
  return email;
}
function normalizeDomain(value) {
  var domain = String(value == null ? '' : value).trim().toLowerCase().replace(/^@/, '');
  if (!domain) return null;
  if (!DOMAIN_RE.test(domain)) fail('TEMPMAIL_INVALID_INPUT', 'Domain inbox sementara tidak valid.');
  return domain;
}

/* ---------- ekstraksi OTP (konservatif, seperti bot) ---------- */

function stripHtml(value) {
  return String(value == null ? '' : value)
    .replace(/<style[\s\S]*?<\/style>/gi, ' ').replace(/<script[\s\S]*?<\/script>/gi, ' ')
    .replace(/<[^>]+>/g, ' ').replace(/&nbsp;/gi, ' ').replace(/&amp;/gi, '&')
    .replace(/&#(\d+);/g, function (_, code) {
      var n = Math.min(Number(code) || 32, 0x10ffff);
      return n <= 0xffff ? String.fromCharCode(n) : ' ';
    });
}

// Kode dekat kata kunci verifikasi (4-8 digit) menang; tanpa konteks,
// hanya satu-satunya kode 6 digit yang diterima. Ambigu = tidak ditebak.
function extractCode(text) {
  var source = stripHtml(text).slice(0, 65536);
  var keyword = /(?:verification|verifikasi|otp|kode|code|confirm|konfirmasi)/i;
  var re = /(?<!\d)(\d{4,8})(?!\d)/g;
  var matches = [];
  var m;
  while ((m = re.exec(source)) !== null) matches.push({ code: m[1], index: m.index });
  if (!matches.length) return null;
  for (var i = 0; i < matches.length; i++) {
    var ctx = source.slice(Math.max(0, matches[i].index - 120), matches[i].index + matches[i].code.length + 40);
    if (keyword.test(ctx)) return matches[i].code;
  }
  var six = matches.filter(function (x) { return x.code.length === 6; });
  var distinct = [];
  six.forEach(function (x) { if (distinct.indexOf(x.code) < 0) distinct.push(x.code); });
  return distinct.length === 1 ? distinct[0] : null;
}

/* ---------- transport + cookie jar ---------- */

// Pecah header set-cookie gabungan: koma hanya pemisah bila diikuti
// pola "nama=" (koma di Expires=Wed, 21 Oct ... tidak memecah).
function splitSetCookie(header) {
  if (!header) return [];
  if (Array.isArray(header)) return header;
  return String(header).split(/,\s*(?=[A-Za-z0-9!#$%&'*+\-.^_`|~]+=)/);
}

function headerValue(headers, name) {
  if (!headers) return null;
  if (typeof headers.get === 'function') {
    try { return headers.get(name); } catch (e) { return null; }
  }
  var lower = name.toLowerCase();
  var keys = Object.keys(headers);
  for (var i = 0; i < keys.length; i++) {
    if (keys[i].toLowerCase() === lower) {
      var v = headers[keys[i]];
      return Array.isArray(v) ? v.join(', ') : v;
    }
  }
  return null;
}

// Sebab error dari host/jaringan untuk pesan pengguna: satu baris pendek,
// tanpa karakter kontrol. Nilai cookie/token tidak pernah ikut.
function sanitizeCause(value) {
  var text = String(value == null ? '' : value).replace(/[\u0000-\u001f\u007f]+/g, ' ').trim();
  return text.length > 160 ? text.slice(0, 160) + '…' : text;
}

// Cuplikan body untuk diagnostik: maks 300 char, nilai token/csrf/cookie/
// email dan string panjang mirip token selalu diredaksi. Urutan penting:
// atribut bernama sensitif dulu, lalu email, lalu sisa token panjang.
function redactDiagnosticSnippet(text) {
  var out = String(text == null ? '' : text)
    .replace(/([\w-]*(?:csrf|token|cookie|password|secret|session|snapshot)[\w-]*\s*=\s*)("[^"]*"|'[^']*'|[^\s&;]+)/gi, '$1[redacted]')
    .replace(/([\w-]*(?:csrf|token|cookie|password|secret|session)[\w-]*["']?\s*:\s*)("[^"]*"|'[^']*')/gi, '$1[redacted]')
    .replace(/[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}/g, '[email]')
    .replace(/[A-Za-z0-9_\-+/=.]{24,}/g, '[redacted]')
    .replace(/[\u0000-\u001f\u007f]+/g, ' ')
    .trim();
  return out.length > 300 ? out.slice(0, 300) + '…' : out;
}
function cookieNamesFromHeader(header) {
  if (!header) return [];
  return String(header).split(';').map(function (part) {
    return part.split('=')[0].trim();
  }).filter(function (name) { return /^[!#$%&'*+\-.^_`|~0-9A-Za-z]{1,128}$/.test(name); });
}
function setCookieNames(headers) {
  var raw = null;
  if (headers && typeof headers.getSetCookie === 'function') {
    try { raw = headers.getSetCookie(); } catch (e) { raw = null; }
  }
  if (!raw) raw = headerValue(headers, 'set-cookie');
  return splitSetCookie(raw).map(function (line) {
    return String(line).split(';')[0].split('=')[0].trim();
  }).filter(function (name) { return /^[!#$%&'*+\-.^_`|~0-9A-Za-z]{1,128}$/.test(name); });
}

function createHttp(deps, base, hostLabel, providerId) {
  deps = deps || {};
  var fetchImpl = deps.fetchAsync || deps.fetch || defaultFetchAsync();
  var host = base.replace(/^https?:\/\//, '');
  var requestTimeoutMs = clamp(deps.requestTimeoutMs, 15000, 1, 60000);
  var cookies = {};
  Object.assign(cookies, deps.cookies || {});
  var nowFn = typeof deps.now === 'function' ? deps.now : Date.now;
  function emitDiagnostic(event) {
    if (typeof deps.onDiagnostic !== 'function') return;
    try { deps.onDiagnostic(event); } catch (e) { /* diagnostik tidak boleh menggagalkan request */ }
  }

  function cookieHeader() {
    return Object.keys(cookies).map(function (k) { return k + '=' + cookies[k]; }).join('; ');
  }
  function storeCookies(headers) {
    var raw = null;
    if (headers && typeof headers.getSetCookie === 'function') {
      try { raw = headers.getSetCookie(); } catch (e) { raw = null; }
    }
    if (!raw) raw = headerValue(headers, 'set-cookie');
    splitSetCookie(raw).forEach(function (line) {
      var pair = String(line).split(';')[0];
      var idx = pair.indexOf('=');
      if (idx <= 0) return;
      var name = pair.slice(0, idx).trim();
      var value = pair.slice(idx + 1).trim();
      if (/^[!#$%&'*+\-.^_`|~0-9A-Za-z]{1,128}$/.test(name) && value && !/[\u0000-\u001f\u007f;]/.test(value)) {
        cookies[name] = value;
      }
    });
  }
  function looksLikeChallenge(status, headers, bodyText) {
    if (String(headerValue(headers, 'cf-mitigated') || '').toLowerCase() === 'challenge') return true;
    if (status !== 403) return false;
    return /Just a moment|Performing security verification|challenge-platform/i.test(String(bodyText).slice(0, 16384));
  }

  // Sisa budget total pembuatan inbox (diisi createInboxWithFallback),
  // atau null bila request ini di luar jalur pembuatan inbox.
  function budgetRemainingMs() {
    if (typeof deps._inboxDeadline !== 'number') return null;
    return deps._inboxDeadline - nowFn();
  }
  function networkError(status, cause) {
    return TempMailError('TEMPMAIL_NETWORK',
      hostLabel + ' (' + host + ') tidak dapat dihubungi dari perangkat ini' +
      ' (status ' + status + (cause ? ': ' + sanitizeCause(cause) : '') + '). Coba lagi sebentar.',
      status);
  }
  function startTimeout(limitMs) {
    if (typeof deps.requestSleep === 'function') {
      return { promise: Promise.resolve(deps.requestSleep(limitMs)), cancel: function () {} };
    }
    var id = null;
    var promise = new Promise(function (resolve) { id = setTimeout(resolve, limitMs); });
    return {
      promise: promise,
      cancel: function () { if (id !== null && typeof clearTimeout === 'function') clearTimeout(id); }
    };
  }
  function timeoutError(limitMs, budgetExhausted) {
    if (budgetExhausted && limitMs <= 0) {
      return TempMailError('TEMPMAIL_REQUEST_TIMEOUT',
        hostLabel + ' (' + host + ') kehabisan budget total pembuatan inbox sebelum sempat menjawab (timeout). Coba lagi sebentar.');
    }
    return TempMailError('TEMPMAIL_REQUEST_TIMEOUT',
      hostLabel + ' (' + host + ') tidak menjawab dalam ' + Math.max(1, Math.round(limitMs / 1000)) +
      ' detik (timeout' + (budgetExhausted ? ', budget total pembuatan inbox habis' : '') +
      '). Provider berikutnya akan dicoba bila ada, atau coba lagi sebentar.');
  }

  // -> { status, text, json|null, headers }
  // Error jaringan host (status 0 / field error), penolakan fetch, dan
  // timeout selalu jadi TempMailError yang menyebut provider+host+sebab;
  // tidak pernah lolos ke parser sebagai body kosong.
  function request(path, opts) {
    opts = opts || {};
    if (!fetchImpl) {
      return Promise.reject(TempMailError('TEMPMAIL_NETWORK',
        hostLabel + ' (' + host + '): fetchAsync tidak tersedia di runtime ini (status 0).'));
    }
    var remaining = budgetRemainingMs();
    if (remaining !== null && remaining <= 0) return Promise.reject(timeoutError(0, true));
    var limitMs = remaining === null ? requestTimeoutMs : Math.min(requestTimeoutMs, remaining);
    var headers = {
      'user-agent': UA,
      'accept-language': 'en-US,en;q=0.9,id;q=0.8',
      'accept': opts.accept || 'application/json',
      'origin': base,
      'referer': base + '/'
    };
    var cookie = cookieHeader();
    if (cookie) headers.cookie = cookie;
    Object.assign(headers, opts.headers || {});
    var method = opts.method || 'GET';
    var startedAt = nowFn();
    var diagnosticDone = false;
    function diagnostic(outcome, status, resHeaders, errorCode, bodyText) {
      if (diagnosticDone) return;
      diagnosticDone = true;
      var event = {
        type: 'tempmail.http',
        provider: providerId || null,
        host: host,
        method: method,
        path: String(path).split(/[?#]/)[0],
        status: typeof status === 'number' ? status : null,
        contentType: sanitizeCause(headerValue(resHeaders, 'content-type')) || null,
        requestCookieNames: cookieNamesFromHeader(headers.cookie),
        responseCookieNames: setCookieNames(resHeaders),
        durationMs: Math.max(0, nowFn() - startedAt),
        outcome: outcome
      };
      if (errorCode) event.errorCode = errorCode;
      if (bodyText != null) event.bodySnippet = redactDiagnosticSnippet(bodyText);
      emitDiagnostic(event);
    }
    var init = { method: method, headers: headers, timeoutMs: limitMs };
    if (opts.body !== undefined) init.body = opts.body;
    var result;
    try { result = fetchImpl(base + path, init); }
    catch (e) {
      diagnostic('network-error', 0, null, 'TEMPMAIL_NETWORK');
      return Promise.reject(networkError(0, e && (e.code || e.message)));
    }
    var responsePromise = Promise.resolve(result).then(function (res) {
      var status = res && typeof res.status === 'number' ? res.status : 0;
      var hostError = res && res.error != null && String(res.error).trim() !== '' ? String(res.error) : null;
      if (status === 0 || hostError) {
        if (hostError && /timeout/i.test(hostError)) {
          diagnostic('timeout', status, res && res.headers, 'TEMPMAIL_REQUEST_TIMEOUT');
          throw timeoutError(limitMs, remaining !== null && remaining <= requestTimeoutMs);
        }
        diagnostic('network-error', status, res && res.headers, 'TEMPMAIL_NETWORK');
        throw networkError(status, hostError || 'respons tanpa status HTTP');
      }
      var bodyPromise;
      if (res && typeof res.text === 'function') {
        try { bodyPromise = Promise.resolve(res.text()); } catch (e) { bodyPromise = Promise.resolve(res.body || ''); }
      } else bodyPromise = Promise.resolve(res && res.body != null ? String(res.body) : '');
      return bodyPromise.then(function (bodyText) {
        bodyText = bodyText == null ? '' : String(bodyText);
        storeCookies(res && res.headers);
        var parsedJson = null;
        try { parsedJson = JSON.parse(bodyText); } catch (e) { /* bukan JSON */ }
        if (looksLikeChallenge(status, res && res.headers, bodyText)) {
          diagnostic('challenge', status, res && res.headers, 'TEMPMAIL_CHALLENGE',
            opts.expectJson && parsedJson === null ? bodyText : null);
          fail('TEMPMAIL_CHALLENGE', hostLabel + ' (' + host + ') dilindungi tantangan Cloudflare yang tidak dapat dilewati tanpa browser. Provider berikutnya akan dicoba bila ada.', status);
        }
        if (status === 429) {
          diagnostic('rate-limited', status, res && res.headers, 'TEMPMAIL_RATE_LIMITED',
            opts.expectJson && parsedJson === null ? bodyText : null);
          fail('TEMPMAIL_RATE_LIMITED', hostLabel + ' (' + host + ') membatasi permintaan (HTTP 429). Tunggu sebentar lalu coba lagi.', 429);
        }
        diagnostic('response', status, res && res.headers, null,
          opts.expectJson && parsedJson === null ? bodyText : null);
        return { status: status, text: bodyText, json: parsedJson, headers: (res && res.headers) || {} };
      });
    }, function (e) {
      if (e && e.name === 'TempMailError') throw e;
      diagnostic('network-error', 0, null, 'TEMPMAIL_NETWORK');
      throw networkError(0, e && (e.code || e.message));
    });
    // Balapan timeout: fetch yang menggantung (atau body yang tak kunjung
    // selesai) kalah dari timer; yang telat diabaikan Promise.race. Timer
    // bawaan dibatalkan begitu respons menang agar tidak menggantung
    // proses; requestSleep DI (test) tidak bisa dibatalkan, cukup diabaikan.
    var timer = startTimeout(limitMs);
    var timeoutPromise = timer.promise.then(function () {
      diagnostic('timeout', null, null, 'TEMPMAIL_REQUEST_TIMEOUT');
      throw timeoutError(limitMs, remaining !== null && remaining <= requestTimeoutMs);
    });
    return Promise.race([responsePromise, timeoutPromise]).then(function (value) {
      timer.cancel();
      return value;
    }, function (e) {
      timer.cancel();
      throw e;
    });
  }

  return {
    request: request,
    cookies: cookies,
    setCookie: function (name, value) { cookies[name] = value; },
    clearCookies: function () { Object.keys(cookies).forEach(function (k) { delete cookies[k]; }); },
    cookieState: function () { return Object.assign({}, cookies); }
  };
}

/* ---------- TempMail.id (Livewire) ---------- */

var TMID_BASE = 'https://temp-mail.id';

function decodeEntities(value) {
  return String(value)
    .replace(/&quot;|&#0*34;|&#x0*22;/gi, '"')
    .replace(/&apos;|&#0*39;|&#x0*27;/gi, "'")
    .replace(/&lt;|&#0*60;|&#x0*3c;/gi, '<')
    .replace(/&gt;|&#0*62;|&#x0*3e;/gi, '>')
    .replace(/&nbsp;/gi, ' ')
    .replace(/&amp;|&#0*38;|&#x0*26;/gi, '&');
}
function tagAttribute(tag, name) {
  var match = new RegExp('\\b' + name + '\\s*=\\s*(?:"([^"]*)"|\'([^\']*)\'|([^\\s>]+))', 'i').exec(tag);
  return match ? decodeEntities(match[1] != null ? match[1] : (match[2] != null ? match[2] : (match[3] || ''))) : null;
}
function parseTempMailIdPage(html) {
  var metaTags = String(html).match(/<meta\b[^>]*>/gi) || [];
  var csrf = null;
  for (var i = 0; i < metaTags.length; i++) {
    if (tagAttribute(metaTags[i], 'name') === 'csrf-token') { csrf = (tagAttribute(metaTags[i], 'content') || '').trim() || null; break; }
  }
  if (!csrf) fail('TEMPMAIL_API_ERROR', 'TempMail.id tidak memberikan token halaman (CSRF).');
  var snapshots = {};
  var pattern = /\bwire:snapshot\s*=\s*(?:"([^"]*)"|'([^']*)')/g;
  var match;
  while ((match = pattern.exec(html)) !== null) {
    var raw = decodeEntities(match[1] != null ? match[1] : (match[2] || ''));
    if (!raw) continue;
    var snapshot = null;
    try { snapshot = JSON.parse(raw); } catch (e) { continue; }
    var name = snapshot && snapshot.memo && snapshot.memo.name;
    if (typeof name === 'string' && name) snapshots[name] = { raw: raw, snapshot: snapshot };
  }
  if (!snapshots['frontend.actions'] || !snapshots['frontend.app']) {
    fail('TEMPMAIL_API_ERROR', 'Halaman TempMail.id tidak memuat komponen inbox yang diharapkan.');
  }
  return { csrf: csrf, snapshots: snapshots };
}
function componentDomains(component) {
  var raw = component && component.snapshot && component.snapshot.data && component.snapshot.data.domains;
  var list = Array.isArray(raw && raw[0]) ? raw[0] : Array.isArray(raw) ? raw : [];
  return list.filter(function (d) { return typeof d === 'string' && DOMAIN_RE.test(d.toLowerCase()); })
    .map(function (d) { return d.toLowerCase(); });
}
function componentEmail(component) {
  var email = component && component.snapshot && component.snapshot.data && component.snapshot.data.email;
  return typeof email === 'string' ? email.trim().toLowerCase() : null;
}

// Path redirect yang aman ditampilkan: tanpa query/fragment (bisa berisi
// token), hanya path same-site; URL eksternal cukup disebut host-nya.
function safeRedirectPath(value) {
  var text = sanitizeCause(value);
  if (!text) return null;
  var sameSite = text.charAt(0) === '/' && text.charAt(1) !== '/';
  var ownHost = text.indexOf(TMID_BASE + '/') === 0 || text === TMID_BASE;
  if (!sameSite && !ownHost) return '(host lain)';
  var path = ownHost ? text.slice(TMID_BASE.length) || '/' : text;
  return path.split(/[?#]/)[0].slice(0, 80) || '/';
}
function isSessionRedirect(value) {
  var path = safeRedirectPath(value);
  return path === '/' || /^\/(login|masuk|auth)(\/|$)/.test(path || '');
}
// Bentuk respons Livewire untuk pesan error: hanya struktur (status, ada
// tidaknya components/snapshot, nama kunci teratas), tidak pernah isi.
function describeLivewireShape(r) {
  if (!r.json || typeof r.json !== 'object') {
    return 'body bukan JSON' + (/^\s*</.test(r.text || '') ? ' (HTML)' : '');
  }
  if (Array.isArray(r.json)) return 'JSON array tanpa components';
  var keys = Object.keys(r.json).filter(function (k) { return /^[A-Za-z0-9_-]{1,32}$/.test(k); }).slice(0, 8);
  var shape = 'JSON { ' + (keys.join(', ') || '(tanpa kunci)') + ' }';
  if (!('components' in r.json)) return shape + ' tanpa components';
  if (!Array.isArray(r.json.components)) return shape + ', components bukan array';
  if (!r.json.components.length) return shape + ', components kosong';
  var first = r.json.components[0];
  if (!first || typeof first !== 'object') return shape + ', components[0] bukan objek';
  return shape + ', components[0].snapshot bertipe ' +
    (first.snapshot === null ? 'null' : Array.isArray(first.snapshot) ? 'array' : typeof first.snapshot);
}

function tempMailIdClient(deps) {
  var http = createHttp(deps, TMID_BASE, 'TempMail.id', 'temp-mail-id');
  function openHome() {
    // Cloudflare menantang GET halaman HTML; POST _method=GET (override
    // Laravel) sampai ke origin — pola yang sama dengan bot.
    return http.request('/', {
      method: 'POST', body: '_method=GET',
      headers: { 'content-type': 'application/x-www-form-urlencoded' },
      accept: 'text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8'
    }).then(function (r) {
      if (r.status < 200 || r.status >= 300) fail('TEMPMAIL_API_ERROR', 'TempMail.id (temp-mail.id) menjawab HTTP ' + r.status + ' saat membuka halaman utama.', r.status);
      return parseTempMailIdPage(r.text);
    });
  }
  function livewireUpdate(csrf, component, opts) {
    opts = opts || {};
    var body = JSON.stringify({
      _token: csrf,
      components: [{ snapshot: component.raw, updates: opts.updates || {}, calls: opts.calls || [] }]
    });
    return http.request('/livewire/update', {
      method: 'POST', body: body, expectJson: true,
      // 'true', bukan '': header bernilai kosong dibuang transport lama
      // RoCat dan server lalu menjawab HTML penuh (lihat catatan atas).
      headers: { 'content-type': 'application/json', 'x-livewire': 'true', 'x-csrf-token': csrf, 'x-requested-with': 'XMLHttpRequest' }
    }).then(function (r) {
      if (r.status === 419) fail('TEMPMAIL_CSRF', 'Sesi Livewire TempMail.id (temp-mail.id) kedaluwarsa (CSRF 419).', 419);
      // 2xx tapi bukan JSON (halaman HTML penuh): request tidak dikenali
      // sebagai Livewire / sesi hilang. Bisa dipulihkan sekali dengan
      // sesi segar total — pemanggil yang memutuskan retry.
      if (r.status >= 200 && r.status < 300 && !r.json) {
        fail('TEMPMAIL_HTML_RESPONSE',
          'TempMail.id (temp-mail.id) mengembalikan data komponen yang tidak dikenali (HTTP ' +
          r.status + ', ' + describeLivewireShape(r) + ').', r.status);
      }
      var component = r.json && Array.isArray(r.json.components) ? r.json.components[0] : null;
      var raw = component && component.snapshot;
      var redirect = (component && component.effects && component.effects.redirect) ||
        (r.json && r.json.effects && r.json.effects.redirect) ||
        headerValue(r.headers, 'location');
      // Sesi hilang di tengah jalan: Livewire menjawab effects.redirect ke
      // halaman utama/login (kadang components kosong), atau HTTP 3xx
      // ber-Location. Itu bisa dipulihkan sekali dengan openHome segar,
      // sama seperti jalur CSRF 419 — pemanggil yang memutuskan retry.
      if (redirect && isSessionRedirect(redirect) && !(typeof raw === 'string' && raw)) {
        fail('TEMPMAIL_SESSION_REDIRECT',
          'Sesi TempMail.id (temp-mail.id) hilang: Livewire mengalihkan ke ' +
          safeRedirectPath(redirect) + ' (HTTP ' + r.status + ').', r.status);
      }
      if (r.status >= 400) {
        fail('TEMPMAIL_API_ERROR', 'TempMail.id (temp-mail.id) menjawab HTTP ' + r.status + ' saat memproses inbox (' + describeLivewireShape(r) + ').', r.status);
      }
      // Varian utama Livewire v3: snapshot string JSON.
      if (typeof raw === 'string' && raw) {
        var snapshot = null;
        try { snapshot = JSON.parse(raw); } catch (e) { /* di bawah */ }
        if (!snapshot || typeof snapshot !== 'object' || Array.isArray(snapshot)) {
          fail('TEMPMAIL_API_ERROR', 'TempMail.id (temp-mail.id) mengembalikan snapshot komponen yang tidak valid (HTTP ' + r.status + ').', r.status);
        }
        return { raw: raw, snapshot: snapshot };
      }
      // Varian snapshot sudah berupa objek (sebagian deployment/proksi
      // mengembalikan JSON ter-decode): pakai apa adanya, raw dirakit ulang
      // untuk panggilan berikutnya.
      if (raw && typeof raw === 'object' && !Array.isArray(raw)) {
        return { raw: JSON.stringify(raw), snapshot: raw };
      }
      fail('TEMPMAIL_API_ERROR',
        'TempMail.id (temp-mail.id) mengembalikan data komponen yang tidak dikenali (HTTP ' +
        r.status + ', ' + describeLivewireShape(r) +
        (redirect ? ', redirect ke ' + safeRedirectPath(redirect) : '') + ').', r.status);
    });
  }
  // Satu panggilan komponen; CSRF kedaluwarsa / sesi hilang (redirect ke
  // halaman utama) -> muat ulang halaman sekali lalu ulangi panggilan.
  function callComponent(page, name, opts) {
    var component = page.snapshots[name];
    if (!component) return Promise.reject(TempMailError('TEMPMAIL_API_ERROR', 'Komponen inbox TempMail.id tidak ditemukan.'));
    return livewireUpdate(page.csrf, component, opts).then(function (response) {
      return { page: page, response: response };
    }, function (e) {
      if (!e || (e.code !== 'TEMPMAIL_CSRF' && e.code !== 'TEMPMAIL_SESSION_REDIRECT' &&
          e.code !== 'TEMPMAIL_HTML_RESPONSE')) throw e;
      // Sesi segar total: buang cookie script lama (jar persisten host
      // masih bisa menyisipkan cookie basi, tapi set-cookie respons
      // openHome baru menang per nama lewat header manual berikutnya).
      http.clearCookies();
      return openHome().then(function (refreshed) {
        var rc = refreshed.snapshots[name];
        if (!rc) fail('TEMPMAIL_API_ERROR', 'Komponen inbox TempMail.id tidak ditemukan setelah memuat ulang halaman.');
        return livewireUpdate(refreshed.csrf, rc, opts).then(function (response) {
          return { page: refreshed, response: response };
        });
      });
    });
  }
  return { http: http, openHome: openHome, livewireUpdate: livewireUpdate, callComponent: callComponent };
}

function createTempMailIdInbox(deps) {
  deps = deps || {};
  var client = tempMailIdClient(deps);
  return client.openHome().then(function (page) {
    var domains = componentDomains(page.snapshots['frontend.actions']);
    var domain = normalizeDomain(deps.domain) || domains[Math.floor(Math.random() * domains.length)];
    if (!domain) fail('TEMPMAIL_NO_DOMAIN', 'TempMail.id sedang tidak punya domain inbox publik yang aktif.');
    var name = 'temp' + randomHex(deps, 5);
    var email = normalizeEmail(name + '@' + domain);
    return client.callComponent(page, 'frontend.actions', {
      updates: { in_app: true, user: name, domain: domain },
      calls: [{ path: '', method: 'create', params: [] }]
    }).then(function (created) {
      var data = (created.response.snapshot && created.response.snapshot.data) || {};
      if (data.captcha || /captcha/i.test(String(data.error || ''))) {
        fail('TEMPMAIL_CAPTCHA', 'TempMail.id meminta captcha yang tidak dapat dipenuhi dari script ini.', 403);
      }
      if (data.error) fail('TEMPMAIL_API_ERROR', 'TempMail.id gagal membuat inbox sementara.');
      var returned = typeof data.email === 'string' ? data.email.trim().toLowerCase() : '';
      if (returned !== email) fail('TEMPMAIL_API_ERROR', 'TempMail.id tidak mengonfirmasi alamat inbox yang diminta (cookie sesi mungkin tidak diteruskan runtime).');
      return client.openHome().then(function (mailbox) {
        var app = mailbox.snapshots['frontend.app'];
        var appEmail = componentEmail(app);
        if (appEmail && appEmail !== email) fail('TEMPMAIL_API_ERROR', 'Sesi inbox TempMail.id tidak cocok dengan alamat yang baru dibuat.');
        return {
          email: email, provider: 'temp-mail-id', expiresAt: null,
          state: { cookies: client.http.cookieState(), csrf: mailbox.csrf, appSnapshot: app.raw }
        };
      });
    });
  });
}

function collectMessages(value) {
  var results = [], seen = {};
  (function walk(node) {
    if (Array.isArray(node)) { node.forEach(walk); return; }
    if (!node || typeof node !== 'object') return;
    var hasId = (typeof node.id === 'string' && node.id) || typeof node.id === 'number';
    var hasBody = typeof node.subject === 'string' || typeof node.content === 'string';
    if (hasId && hasBody) {
      var key = String(node.id);
      if (!seen[key]) { seen[key] = 1; results.push(node); }
      return;
    }
    Object.keys(node).forEach(function (k) { walk(node[k]); });
  })(value);
  return results;
}

function waitForCodeTempMailId(inbox, deps) {
  deps = deps || {};
  var email = normalizeEmail(inbox && inbox.email);
  var state = inbox && inbox.state;
  if (!state || !state.cookies || !state.csrf || !state.appSnapshot) {
    return Promise.reject(TempMailError('TEMPMAIL_SESSION_MISSING', 'State sesi inbox TempMail.id tidak tersedia; gunakan hasil createInbox.'));
  }
  var client = tempMailIdClient(Object.assign({}, deps, { cookies: state.cookies }));
  var session = { csrf: state.csrf, appSnapshot: state.appSnapshot };
  var sleep = deps.sleep || defaultSleep;
  var now = deps.now || Date.now;
  var interval = clamp(deps.pollIntervalMs, 5000, 1, 30000);
  var deadline = now() + clamp(deps.timeoutMs, 180000, 100, 600000);

  function poll(retry) {
    return client.livewireUpdate(session.csrf, { raw: session.appSnapshot }, {
      calls: [{ path: '', method: '__dispatch', params: ['fetchMessages', {}] }]
    }).then(function (response) {
      session.appSnapshot = response.raw;
      return response;
    }, function (e) {
      if (!e || (e.code !== 'TEMPMAIL_CSRF' && e.code !== 'TEMPMAIL_SESSION_REDIRECT' &&
          e.code !== 'TEMPMAIL_HTML_RESPONSE') || !retry) throw e;
      return client.openHome().then(function (page) {
        var app = page.snapshots['frontend.app'];
        var appEmail = componentEmail(app);
        if (appEmail && appEmail !== email) fail('TEMPMAIL_SESSION_MISSING', 'Sesi inbox TempMail.id sudah berakhir; buat inbox baru.');
        session.csrf = page.csrf;
        session.appSnapshot = app.raw;
        return poll(false);
      });
    });
  }
  function loop() {
    return poll(true).then(function (response) {
      var data = (response.snapshot && response.snapshot.data) || {};
      if (data.error) fail('TEMPMAIL_API_ERROR', 'TempMail.id melaporkan kesalahan saat membaca inbox sementara.');
      var candidates = collectMessages(data.messages).slice(-10).reverse();
      for (var i = 0; i < candidates.length; i++) {
        var item = candidates[i];
        var code = extractCode([item.subject, item.content, item.body, item.html, item.text]
          .filter(function (v) { return typeof v === 'string' && v; }).join('\n'));
        if (code) return code;
      }
      if (now() + interval > deadline) {
        fail('TEMPMAIL_TIMEOUT', 'Kode OTP belum masuk ke inbox TempMail.id dalam batas waktu.');
      }
      return sleep(Math.min(interval, Math.max(1, deadline - now()))).then(loop);
    });
  }
  return loop();
}

/* ---------- generator.email (inbox publik) ---------- */

var GEN_BASE = 'https://generator.email';

function generatorClient(deps) {
  var http = createHttp(deps, GEN_BASE, 'Generator.email', 'generator-email');
  function setInboxCookies(email, link) {
    var parts = email.split('@');
    http.setCookie('inbox_ctx', encodeURIComponent(parts[1] + '/' + parts[0] + '/' + (link || '')));
    http.setCookie('surl', parts[1] + '/' + parts[0]);
    http.setCookie('embx', encodeURIComponent(JSON.stringify([email])));
  }
  function pageToken() {
    return http.request('/', { accept: 'text/html,application/xhtml+xml,*/*;q=0.8' }).then(function (r) {
      if (r.status < 200 || r.status >= 300) fail('TEMPMAIL_API_ERROR', 'Generator.email (generator.email) menjawab HTTP ' + r.status + ' saat membuka halaman utama.', r.status);
      var m = r.text.match(/<meta[^>]*name=["']api-token["'][^>]*>/i);
      var token = m ? (tagAttribute(m[0], 'content') || '').trim() : '';
      if (!token) fail('TEMPMAIL_API_ERROR', 'Generator.email (generator.email) tidak memberikan token halaman (api-token, HTTP ' + r.status + ').', r.status);
      return token;
    });
  }
  return { http: http, setInboxCookies: setInboxCookies, pageToken: pageToken };
}

function generatorDomains(deps) {
  var client = generatorClient(deps || {});
  return client.pageToken().then(function (token) {
    return client.http.request('/api/domains.php', {
      expectJson: true,
      headers: { 'x-api-token': token, 'x-requested-with': 'XMLHttpRequest' },
      accept: 'application/json'
    }).then(function (r) {
      if (r.status < 200 || r.status >= 300) fail('TEMPMAIL_API_ERROR', 'Generator.email (generator.email) menjawab HTTP ' + r.status + ' saat mengambil daftar domain.', r.status);
      var domains = (Array.isArray(r.json) ? r.json : [])
        .map(function (item) { return typeof item === 'string' ? item : (item && (item.ascii || item.display)); })
        .filter(function (d) { return typeof d === 'string'; })
        .map(function (d) { return d.trim().toLowerCase(); })
        .filter(function (d) { return DOMAIN_RE.test(d); });
      var uniq = [];
      domains.forEach(function (d) { if (uniq.indexOf(d) < 0) uniq.push(d); });
      if (!uniq.length) fail('TEMPMAIL_NO_DOMAIN', 'Generator.email sedang tidak punya domain inbox aktif.');
      return uniq;
    });
  });
}

function createGeneratorInbox(deps) {
  deps = deps || {};
  return generatorDomains(deps).then(function (domains) {
    var domain = normalizeDomain(deps.domain) || domains[Math.floor(Math.random() * domains.length)];
    if (domains.indexOf(domain) < 0) fail('TEMPMAIL_INVALID_INPUT', 'Domain ' + domain + ' tidak ada di daftar aktif Generator.email.');
    // Inbox generator.email publik: alamat acak panjang wajib.
    var name = 'user' + randomHex(deps, 8);
    return { email: normalizeEmail(name + '@' + domain), provider: 'generator-email', expiresAt: null, state: {} };
  });
}

function cleanText(v) { return String(v == null ? '' : v).replace(/\s+/g, ' ').trim(); }

function parseGeneratorInbox(html) {
  var messages = [];
  var itemRe = /<[^>]*class=["'][^"']*list-group-item[^"']*["'][^>]*>([\s\S]*?)(?=<[^>]*class=["'][^"']*list-group-item|<\/(?:ul|div)>\s*<\/(?:div|section)>|$)/gi;
  var m;
  while ((m = itemRe.exec(html)) !== null) {
    var chunk = m[0];
    var linkMatch = chunk.match(/loadInboxClientSide\(['"]([^'"]+)['"]\)/);
    var from = cleanText(stripHtml((chunk.match(/class=["'][^"']*from_div[^"']*["'][^>]*>([\s\S]*?)<\//i) || [])[1] || ''));
    var subject = cleanText(stripHtml((chunk.match(/class=["'][^"']*subj_div[^"']*["'][^>]*>([\s\S]*?)<\//i) || [])[1] || ''));
    if (linkMatch || from || subject) messages.push({ from: from, subject: subject, link: linkMatch ? linkMatch[1] : '' });
    if (messages.length >= 20) break;
  }
  return messages;
}

function generatorInbox(emailInput, deps) {
  var email = normalizeEmail(typeof emailInput === 'string' ? emailInput : emailInput && emailInput.email);
  var client = generatorClient(deps || {});
  client.setInboxCookies(email);
  return client.http.request('/inbox1/', { accept: 'text/html,application/xhtml+xml,*/*;q=0.8' }).then(function (r) {
    if (r.status < 200 || r.status >= 300) fail('TEMPMAIL_API_ERROR', 'Generator.email (generator.email) menjawab HTTP ' + r.status + ' saat membaca inbox.', r.status);
    return { email: email, messages: parseGeneratorInbox(r.text) };
  });
}

function generatorReadMessage(emailInput, linkInput, deps) {
  var email = normalizeEmail(typeof emailInput === 'string' ? emailInput : emailInput && emailInput.email);
  var parts = email.split('@');
  var link = String(linkInput == null ? '' : linkInput).trim().replace(/^\//, '');
  if (!link || link.length > 512 || /[\s\\]/.test(link) || link.split('/').indexOf('..') >= 0) {
    return Promise.reject(TempMailError('TEMPMAIL_INVALID_INPUT', 'Tautan pesan Generator.email tidak valid.'));
  }
  var path = link.indexOf(parts[1] + '/') === 0 ? '/' + link : '/' + parts[1] + '/' + parts[0] + '/' + link;
  var client = generatorClient(deps || {});
  client.setInboxCookies(email, link);
  return client.http.request(path, { accept: 'text/html,application/xhtml+xml,*/*;q=0.8' }).then(function (r) {
    if (r.status < 200 || r.status >= 300) fail('TEMPMAIL_API_ERROR', 'Generator.email (generator.email) menjawab HTTP ' + r.status + ' saat membaca pesan.', r.status);
    var bodyMatch = r.text.match(/<div[^>]*class=["'][^"']*mess_bod[^"']*["'][^>]*>([\s\S]*?)<\/div>/i);
    var bodyText = stripHtml(bodyMatch ? bodyMatch[1] : r.text).replace(/\s+\n/g, '\n').trim().slice(0, 8000);
    var subjectMatch = r.text.match(/(?:Subject|Subjek):\s*([^\n<]+)/i);
    var subject = subjectMatch ? cleanText(subjectMatch[1]) : '';
    return { email: email, subject: subject, bodyText: bodyText, otp: extractCode(subject + '\n' + bodyText) };
  });
}

function waitForCodeGenerator(inbox, deps) {
  deps = deps || {};
  var email = normalizeEmail(typeof inbox === 'string' ? inbox : inbox && inbox.email);
  var sleep = deps.sleep || defaultSleep;
  var now = deps.now || Date.now;
  var interval = clamp(deps.pollIntervalMs, 5000, 1, 30000);
  var deadline = now() + clamp(deps.timeoutMs, 180000, 100, 600000);
  function loop() {
    return generatorInbox(email, deps).then(function (result) {
      var messages = result.messages.slice(0, 5);
      var chain = Promise.resolve(null);
      messages.forEach(function (message) {
        chain = chain.then(function (found) {
          if (found) return found;
          var fromSubject = extractCode(message.subject);
          if (fromSubject) return fromSubject;
          if (!message.link) return null;
          return generatorReadMessage(email, message.link, deps).then(function (detail) { return detail.otp; });
        });
      });
      return chain.then(function (code) {
        if (code) return code;
        if (now() + interval > deadline) fail('TEMPMAIL_TIMEOUT', 'Kode OTP belum masuk ke inbox Generator.email dalam batas waktu.');
        return sleep(Math.min(interval, Math.max(1, deadline - now()))).then(loop);
      });
    });
  }
  return loop();
}

/* ---------- fasad provider + fallback ---------- */

function createInboxForProvider(provider, deps) {
  if (provider === 'temp-mail-id') return createTempMailIdInbox(deps);
  if (provider === 'generator-email') return createGeneratorInbox(deps);
  return Promise.reject(TempMailError('TEMPMAIL_INVALID_INPUT', 'Provider temp-mail tidak dikenal: ' + provider));
}

// Coba provider berurutan mulai dari startIndex; kegagalan membuat inbox
// (termasuk challenge/rate-limit provider itu) lanjut ke provider berikut.
// Total waktu lintas provider dibatasi createTimeoutMs (default 30 dtk):
// deadline bersama diteruskan ke tiap request, jadi provider pertama yang
// lambat mengurangi sisa provider berikut dan keseluruhan tidak pernah
// menggantung tanpa batas.
// => inbox { email, provider, state, providerIndex }
function createInboxWithFallback(deps, startIndex) {
  deps = Object.assign({}, deps || {});
  if (typeof deps._inboxDeadline !== 'number') {
    var nowFn = typeof deps.now === 'function' ? deps.now : Date.now;
    deps._inboxDeadline = nowFn() + clamp(deps.createTimeoutMs, 30000, 1, 120000);
  }
  var index = startIndex || 0;
  if (index >= PROVIDERS.length) {
    return Promise.reject(TempMailError('TEMPMAIL_ALL_FAILED', 'Semua provider temp-mail gagal membuat inbox. Coba lagi nanti.'));
  }
  var provider = PROVIDERS[index];
  if (typeof deps.onProgress === 'function') deps.onProgress('Membuat inbox sementara via ' + provider + '…');
  return createInboxForProvider(provider, deps).then(function (inbox) {
    inbox.providerIndex = index;
    return inbox;
  }, function (e) {
    if (index + 1 >= PROVIDERS.length) throw e;
    if (typeof deps.onProgress === 'function') {
      deps.onProgress('Inbox ' + provider + ' gagal (' + (e && e.message || e) + '), mencoba ' + PROVIDERS[index + 1] + '…');
    }
    return createInboxWithFallback(deps, index + 1);
  });
}

function waitForCode(inbox, deps) {
  if (inbox && inbox.provider === 'generator-email') return waitForCodeGenerator(inbox, deps);
  return waitForCodeTempMailId(inbox, deps);
}

module.exports = {
  TempMailError: TempMailError,
  PROVIDERS: PROVIDERS,
  extractCode: extractCode,
  stripHtml: stripHtml,
  splitSetCookie: splitSetCookie,
  createTempMailIdInbox: createTempMailIdInbox,
  waitForCodeTempMailId: waitForCodeTempMailId,
  generatorDomains: generatorDomains,
  createGeneratorInbox: createGeneratorInbox,
  generatorInbox: generatorInbox,
  generatorReadMessage: generatorReadMessage,
  waitForCodeGenerator: waitForCodeGenerator,
  createInboxForProvider: createInboxForProvider,
  createInboxWithFallback: createInboxWithFallback,
  waitForCode: waitForCode,
  _redactDiagnosticSnippet: redactDiagnosticSnippet,
  _parseTempMailIdPage: parseTempMailIdPage,
  _parseGeneratorInbox: parseGeneratorInbox
};
