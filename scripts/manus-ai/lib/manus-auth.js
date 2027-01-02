'use strict';
/*
 * Orkestrasi auth + task Manus lewat WebView terlihat RoCat.
 *
 * Fakta Manus (dari roccky_bot): registrasi email+password+kode email di
 * balik Turnstile/hCaptcha, lalu verifikasi nomor HP. Script ini TIDAK
 * membypass captcha/HP dan tidak retry membabi buta saat captcha/rate
 * limit. Alur latar: browser dibuka TANPA popup ({show:false}), form
 * diisi + submit + OTP dipoll otomatis; popup WebView HANYA muncul
 * saat tantangan (captcha/Cloudflare/HP/OTP manual/login manual).
 * Setelah user menyelesaikan tantangan, script mendeteksinya sendiri
 * lewat poll probe (bukan parkir waitForUser — antrean pageAsync
 * terserialisasi, evaluate poll akan antre di belakangnya), popup
 * menutup sendiri (hide) dan alur lanjut otomatis. Tombol
 * Selesai/Batal overlay tetap fallback via lastUserWaitOutcome()/
 * isVisible() bila host menyediakannya. Task creation websocket
 * tidak terdokumentasi, jadi task dibuat lewat otomasi UI manus.im/app
 * dan dipantau via API (ListSessions/getSessionV2 di manus-api.js).
 *
 * Selector signup/task BELUM terverifikasi live; karena itu semua
 * selector multi-kandidat + probe state halaman, dan kegagalan
 * dilaporkan jujur (dengan screenshot bila browser menyediakannya).
 *
 * DI: createAuth(deps) dengan deps {
 *   openBrowser(url, {show})->Promise<browser>, api (manus-api
 *   client), accounts (accounts store), tempmail (modul tempmail),
 *   fetchAsync, sleep, now, onProgress(text), onDiagnostic(event),
 *   randomBytes, browserOpenTimeoutMs, fillTimeoutMs,
 *   browserCallTimeoutMs, formWaitMs, challengePollMs,
 *   captchaWaitMs, phoneWaitMs, browserSleep (timer timeout
 *   browser; terpisah dari sleep polling agar fake sleep di test
 *   tidak membuat operasi langsung timeout)
 * }
 * Browser contract (RoCat.browser host, RoCatBrowserWrapper.kt):
 * semua async (Promise antrean pageAsync). fill/type/click/
 * waitForSelector/waitForUrl resolve BOOLEAN — false berarti elemen
 * tidak ditemukan/timeout, BUKAN throw; goto resolve browser;
 * evaluate resolve nilai halaman; cookies resolve [{name,value,...}];
 * url/screenshot resolve string; show/hide resolve boolean;
 * waitForUser(ms) resolve "done"|"cancelled"|"timeout"; close
 * resolve true. open(url) = show() lalu goto(url).
 *
 * Diagnostik deps.onDiagnostic(event): { type:'manus.step', step,
 * purpose?, provider?, host?, code?, challenge?, ... } per langkah
 * (inbox-ready, browser-opening/opened, filling-credentials,
 * credentials-filled, waiting-captcha/phone/otp/user, popup-shown/
 * hidden, otp-received, session-found, verifying-api, done, failed,
 * browser-call-timeout, browser-show/hide-failed). Tidak pernah
 * berisi email penuh, password, kode OTP, atau cookie. Callback
 * yang melempar tidak menggagalkan.
 *
 * Timeout: openBrowser dibatasi browserOpenTimeoutMs (default 45
 * dtk) dan pengisian kredensial awal fillTimeoutMs (default 60 dtk)
 * agar promise host yang tidak pernah settle (antrean pageAsync
 * macet) gagal berkode jelas, bukan menggantung diam-diam. Panggilan
 * browser tunggal (fill/click/type/evaluate/cookies/url/show/hide)
 * dibatasi browserCallTimeoutMs (default 20 dtk). Menunggu user
 * menyelesaikan tantangan/HP/manual TIDAK dipotong timeout ini —
 * tetap panjang (captcha 3 mnt, HP/manual 5 mnt) via poll probe.
 */

var manusApi = require('./manus-api');
var tempmailModule = require('./tempmail');

var LOGIN_URL = 'https://manus.im/login';
var APP_URL = 'https://manus.im/app';

var SELECTORS = {
  email: [
    'input[type="email"]', 'input[name="email"]', 'input[autocomplete="email"]',
    'input[placeholder*="mail" i]', 'input[id*="email" i]'
  ],
  password: [
    'input[type="password"]', 'input[name="password"]', 'input[autocomplete="new-password"]',
    'input[autocomplete="current-password"]'
  ],
  otp: [
    'input[autocomplete="one-time-code"]', 'input[name*="code" i]', 'input[id*="otp" i]',
    'input[placeholder*="code" i]', 'input[inputmode="numeric"]', 'input[type="tel"][maxlength="6"]'
  ],
  submit: [
    'button[type="submit"]', 'button[data-testid*="submit" i]', 'button[data-testid*="continue" i]'
  ],
  prompt: [
    'textarea[placeholder*="task" i]', 'textarea[placeholder*="Manus" i]',
    'div[contenteditable="true"]', 'textarea', '[role="textbox"]'
  ],
  send: [
    'button[data-testid*="send" i]', 'button[aria-label*="send" i]',
    'button[aria-label*="kirim" i]', 'button[type="submit"]'
  ]
};

// Probe state halaman: satu evaluate mengembalikan JSON string.
// Mendeteksi tantangan (diklasifikasikan: cloudflare/turnstile/
// hcaptcha/recaptcha/captcha), verifikasi HP, kolom OTP/email/
// password, teks error yang terlihat, dan apakah sudah masuk /app.
var PROBE_JS = '(function(){' +
  'function vis(el){if(!el)return false;var r=el.getBoundingClientRect();var s=getComputedStyle(el);' +
  'return r.width>0&&r.height>0&&s.visibility!=="hidden"&&s.display!=="none";}' +
  'function any(sel){var els=document.querySelectorAll(sel);for(var i=0;i<els.length;i++)if(vis(els[i]))return true;return false;}' +
  'function anySrc(sub){var els=document.querySelectorAll("iframe");for(var i=0;i<els.length;i++)' +
  'if(vis(els[i])&&String(els[i].src||"").indexOf(sub)>=0)return true;return false;}' +
  'var text=(document.body?document.body.innerText:"").slice(0,8000);' +
  'var title=document.title||"";' +
  'var challenge=null;' +
  'if(any(".h-captcha")||anySrc("hcaptcha.com"))challenge="hcaptcha";' +
  'else if(any(".g-recaptcha")||anySrc("google.com/recaptcha")||anySrc("recaptcha.net"))challenge="recaptcha";' +
  'else if(any(".cf-turnstile")||anySrc("turnstile"))challenge="turnstile";' +
  'else if(/just a moment/i.test(title)||location.href.indexOf("/cdn-cgi/challenge")>=0||' +
  'anySrc("challenges.cloudflare.com")||' +
  '/checking your browser|performing security verification|verify you are human/i.test(text))challenge="cloudflare";' +
  'else if(any("[data-sitekey]")||/are you human|buktikan anda manusia/i.test(text))challenge="captcha";' +
  'var captcha=!!challenge;' +
  'var phone=/phone number|nomor (telepon|hp|ponsel)|verify your phone|verifikasi nomor|sms code|kode sms/i.test(text)&&' +
  'any("input[type=\\"tel\\"],input[name*=\\"phone\\" i],input[autocomplete=\\"tel\\"]");' +
  'var otp=any("input[autocomplete=\\"one-time-code\\"],input[name*=\\"code\\" i],input[id*=\\"otp\\" i]")||' +
  '/verification code|kode verifikasi|enter the code|masukkan kode/i.test(text);' +
  'var errEls=document.querySelectorAll("[role=\\"alert\\"],.error,[class*=\\"error\\" i]");var err="";' +
  'for(var i=0;i<errEls.length;i++){if(vis(errEls[i])){err=(errEls[i].innerText||"").trim();if(err)break;}}' +
  'return JSON.stringify({url:location.href,captcha:captcha,challenge:challenge,phone:phone,otp:otp,' +
  'email:any("input[type=\\"email\\"],input[name=\\"email\\"]"),' +
  'password:any("input[type=\\"password\\"]"),' +
  'prompt:any("textarea,div[contenteditable=\\"true\\"]"),' +
  'errorText:err.slice(0,300),text:text.slice(0,2000)});' +
  '})()';

function AuthError(code, message, extra) {
  var err = new Error(message);
  err.name = 'AuthError';
  err.code = code;
  if (extra) Object.assign(err, extra);
  return err;
}
function fail(code, message, extra) { throw AuthError(code, message, extra); }

function defaultSleep(ms) { return new Promise(function (r) { setTimeout(r, ms); }); }

function generatePassword(deps) {
  deps = deps || {};
  var bytes = [];
  if (typeof deps.randomBytes === 'function') {
    var raw = deps.randomBytes(18);
    for (var i = 0; i < raw.length; i++) bytes.push(raw[i] & 255);
  } else {
    try {
      var crypto = require('crypto');
      var buf = crypto.randomBytes(18);
      for (var j = 0; j < buf.length; j++) bytes.push(buf[j]);
    } catch (e) {
      for (var k = 0; k < 18; k++) bytes.push(Math.floor(Math.random() * 256));
    }
  }
  var upper = 'ABCDEFGHJKLMNPQRSTUVWXYZ', lower = 'abcdefghijkmnpqrstuvwxyz';
  var digits = '23456789', symbols = '!@#$%^&*_-';
  var all = upper + lower + digits + symbols;
  var pick = function (set, byte) { return set[byte % set.length]; };
  // Jamin tiap kelas karakter hadir, sisanya acak. Password tidak pernah
  // ditampilkan/dilog oleh pemanggil; hanya disimpan di secureStorage.
  var chars = [pick(upper, bytes[0]), pick(lower, bytes[1]), pick(digits, bytes[2]), pick(symbols, bytes[3])];
  for (var n = 4; n < 18; n++) chars.push(pick(all, bytes[n]));
  return chars.join('');
}

function isDomainRejected(state) {
  var hay = ((state && state.errorText) || '') + ' ' + ((state && state.text) || '');
  return /disposable|temporary email|email.*(not allowed|invalid|rejected|tidak (diizinkan|valid))|domain.*(not allowed|blocked|rejected|diblokir)|use a (different|valid) email/i.test(hay);
}
function isRateLimited(state) {
  var hay = ((state && state.errorText) || '') + ' ' + ((state && state.text) || '');
  return /too many (requests|attempts)|rate limit|try again later|coba lagi nanti/i.test(hay);
}

function createAuth(deps) {
  deps = deps || {};
  var api = deps.api || manusApi.createClient(deps);
  var accounts = deps.accounts;
  var tempmail = deps.tempmail || tempmailModule;
  var sleep = deps.sleep || defaultSleep;
  var now = deps.now || Date.now;
  var progress = typeof deps.onProgress === 'function' ? deps.onProgress : function () {};
  var openBrowser = deps.openBrowser || function (url, options) {
    if (typeof RoCat !== 'undefined' && RoCat.browser && typeof RoCat.browser.open === 'function') {
      return RoCat.browser.open(url, options);
    }
    return Promise.reject(AuthError('BROWSER_UNAVAILABLE', 'RoCat.browser tidak tersedia di runtime ini.'));
  };
  var browserOpenTimeoutMs = deps.browserOpenTimeoutMs || 45000;
  var fillTimeoutMs = deps.fillTimeoutMs || 60000;
  var browserCallTimeoutMs = deps.browserCallTimeoutMs || 20000;
  var formWaitMs = deps.formWaitMs == null ? 15000 : deps.formWaitMs;
  var challengePollMs = deps.challengePollMs || 1500;

  function diagnostic(step, extra) {
    if (typeof deps.onDiagnostic !== 'function') return;
    try {
      deps.onDiagnostic(Object.assign({ type: 'manus.step', step: step }, extra || {}));
    } catch (e) { /* diagnostik tidak boleh menggagalkan proses */ }
  }

  // Race promise dengan batas waktu. Timer native dibersihkan saat
  // promise settle (tidak menahan proses); deps.browserSleep hanya
  // untuk test yang ingin mengendalikan timer.
  function withTimeout(promise, ms, makeError) {
    if (!ms || ms <= 0) return Promise.resolve(promise);
    if (typeof deps.browserSleep === 'function') {
      return Promise.race([
        Promise.resolve(promise),
        Promise.resolve(deps.browserSleep(ms)).then(function () { throw makeError(); })
      ]);
    }
    return new Promise(function (resolve, reject) {
      var timer = setTimeout(function () { reject(makeError()); }, ms);
      Promise.resolve(promise).then(function (v) {
        clearTimeout(timer); resolve(v);
      }, function (e) {
        clearTimeout(timer); reject(e);
      });
    });
  }
  function callTimeoutError(op, ms) {
    return AuthError('BROWSER_CALL_TIMEOUT',
      'Panggilan browser "' + op + '" tidak selesai dalam ' + Math.round(ms / 1000) +
      ' detik (WebView/antrean browser mungkin macet).');
  }
  // Panggilan browser tunggal berbatas waktu; timeout dicatat sebagai
  // diagnostik lalu dilempar agar pemanggil memutuskan (coba selector
  // berikut / anggap state kosong / gagal).
  function browserCall(op, promise, ms) {
    var limit = ms || browserCallTimeoutMs;
    return withTimeout(promise, limit, function () {
      diagnostic('browser-call-timeout', { op: op, timeoutMs: limit });
      return callTimeoutError(op, limit);
    });
  }
  function invoke(fn) {
    try { return Promise.resolve(fn()); } catch (e) { return Promise.reject(e); }
  }

  // Buka browser berbatas waktu + validasi bentuk objek host.
  // Default LATAR ({show:false}): popup hanya untuk tantangan/
  // login manual. Host lama yang belum mengenal opsi mengabaikannya.
  // Reject host dibungkus berkode jelas (sebab asli disebut), throw
  // sinkron dari openBrowser juga menjadi rejection, bukan lolos.
  function openBrowserChecked(url, purpose, options) {
    var opts = options || { show: false };
    var host = String(url || '').replace(/^https?:\/\//, '').split('/')[0];
    diagnostic('browser-opening', { purpose: purpose, host: host, background: opts.show !== true });
    return withTimeout(invoke(function () { return openBrowser(url, opts); }), browserOpenTimeoutMs, function () {
      return AuthError('BROWSER_OPEN_TIMEOUT',
        'Membuka WebView ' + host + ' tidak selesai dalam ' + Math.round(browserOpenTimeoutMs / 1000) +
        ' detik. Tutup overlay browser bila tampil, lalu coba lagi.');
    }).then(function (browser) {
      if (!browser || typeof browser.fill !== 'function' || typeof browser.evaluate !== 'function' ||
          typeof browser.cookies !== 'function' || typeof browser.waitForUser !== 'function') {
        fail('BROWSER_UNAVAILABLE', 'RoCat.browser.open tidak mengembalikan objek browser yang lengkap (fill/evaluate/cookies/waitForUser). Perbarui aplikasi RoCat.');
      }
      diagnostic('browser-opened', { purpose: purpose, host: host });
      return browser;
    }, function (e) {
      if (e && e.name === 'AuthError') throw e;
      fail('BROWSER_OPEN_FAILED',
        'Gagal membuka WebView ' + host + ': ' + ((e && e.message) || String(e)) +
        '. Pastikan izin browser paket aktif, lalu coba lagi.');
    });
  }

  // show() host async: tunggu + catat kegagalan, tapi jangan gagalkan
  // proses — overlay mungkin sudah tampil dari open().
  function showBrowser(browser) {
    if (!browser || typeof browser.show !== 'function') return Promise.resolve();
    return browserCall('show', invoke(function () { return browser.show(); }))
      .then(function () {}, function (e) {
        diagnostic('browser-show-failed', { code: (e && e.code) || 'UNKNOWN' });
      });
  }
  function hideBrowser(browser) {
    if (!browser || typeof browser.hide !== 'function') return Promise.resolve();
    return browserCall('hide', invoke(function () { return browser.hide(); }))
      .then(function () {}, function (e) {
        diagnostic('browser-hide-failed', { code: (e && e.code) || 'UNKNOWN' });
      });
  }

  /*
   * Tampilkan popup untuk tantangan/manual, lalu deteksi sendiri
   * penyelesaiannya lewat poll probe + cookie session tiap
   * challengePollMs — TIDAK parkir di waitForUser (antrean pageAsync
   * terserialisasi: evaluate poll akan antre di belakangnya).
   * opts: { challenge, purpose, timeoutMs, isResolved(state) }
   * Resolve { result: 'auto'|'done'|'cancelled'|'timeout', state }:
   *  - auto: tantangan hilang 2 poll berurutan, atau state lanjut
   *    (OTP/HP/prompt/session//app) — popup ditutup sendiri;
   *  - done/cancelled: tombol Selesai/Batal overlay, terbaca via
   *    lastUserWaitOutcome()/isVisible() bila host menyediakannya
   *    (outcome lama sebelum popup tampil tidak dihitung);
   *  - timeout: batas popup tercapai, popup ditutup.
   * Popup selalu di-hide sebelum resolve, apa pun hasilnya.
   */
  function waitForUserResolution(browser, opts) {
    opts = opts || {};
    var timeoutMs = opts.timeoutMs || 3 * 60 * 1000;
    var deadline = now() + timeoutMs;
    var clearPolls = 0;
    var sawVisible = false;

    function outcome() {
      if (!browser || typeof browser.lastUserWaitOutcome !== 'function') return Promise.resolve(null);
      return browserCall('lastUserWaitOutcome', invoke(function () {
        return browser.lastUserWaitOutcome();
      })).then(function (v) { return v || null; }, function () { return null; });
    }
    function visible() {
      if (!browser || typeof browser.isVisible !== 'function') return Promise.resolve(null);
      return browserCall('isVisible', invoke(function () {
        return browser.isVisible();
      })).then(function (v) { return v === true ? true : (v === false ? false : null); },
      function () { return null; });
    }
    function finish(result, state) {
      return hideBrowser(browser).then(function () {
        diagnostic('popup-hidden', {
          challenge: opts.challenge || null, purpose: opts.purpose || null, result: result
        });
        return { result: result, state: state || null };
      });
    }
    function poll(outcomeBefore) {
      if (now() >= deadline) return finish('timeout', null);
      return sleep(challengePollMs).then(function () {
        return outcome().then(function (oc) {
          return visible().then(function (vis) {
            if (vis === true) sawVisible = true;
            // Outcome segar: berubah dari sebelum popup, atau overlay
            // yang tadi tampil kini tertutup oleh tombol user.
            var fresh = !!oc && (oc !== outcomeBefore || (sawVisible && vis === false));
            if (fresh && oc === 'cancelled') return finish('cancelled', null);
            return sessionCookieFrom(browser).then(function (jar) {
              // Login manual/task: cookie lama mungkin sudah ada di
              // WebView sebelum user login — jangan anggap selesai.
              if (jar && opts.sessionIsResolved !== false) return finish('auto', { session: true });
              return probe(browser).then(function (state) {
                var advanced = !!(state.otp || state.phone || state.prompt ||
                  /manus\.im\/app/.test(state.url || ''));
                if (opts.isResolved && opts.isResolved(state)) {
                  clearPolls++;
                  if (clearPolls >= 2 || advanced) return finish('auto', state);
                } else {
                  clearPolls = 0;
                  if (advanced && opts.advancedIsResolved) return finish('auto', state);
                }
                if (fresh && oc === 'done') return finish('done', state);
                if (now() >= deadline) return finish('timeout', state);
                return poll(outcomeBefore);
              });
            });
          });
        });
      });
    }
    return outcome().then(function (outcomeBefore) {
      diagnostic('popup-shown', { challenge: opts.challenge || null, purpose: opts.purpose || null });
      return showBrowser(browser).then(function () { return poll(outcomeBefore); });
    });
  }

  /* ---------- helper browser ---------- */

  // Host resolve boolean: false / {success:false} = elemen tidak ada.
  // undefined (fake lama) dianggap sukses.
  function successOf(res) {
    if (res === false) return false;
    if (res && typeof res === 'object' && 'success' in res) return res.success === true;
    return true;
  }
  function trySelectors(browser, op, selectors, value) {
    var chain = Promise.resolve(false);
    selectors.forEach(function (sel) {
      chain = chain.then(function (done) {
        if (done) return true;
        return browserCall(op, invoke(function () {
          return value === undefined ? browser[op](sel) : browser[op](sel, value);
        })).then(successOf, function () { return false; });
      });
    });
    return chain;
  }
  function tryFill(browser, selectors, value) { return trySelectors(browser, 'fill', selectors, value); }
  function tryType(browser, selectors, value) { return trySelectors(browser, 'type', selectors, value); }
  function tryClick(browser, selectors) { return trySelectors(browser, 'click', selectors); }
  function probe(browser) {
    return browserCall('evaluate', invoke(function () { return browser.evaluate(PROBE_JS); }))
      .then(function (raw) {
        if (raw && typeof raw === 'object') return raw;
        try { return JSON.parse(String(raw)); } catch (e) { return { url: '', text: '' }; }
      }, function () { return { url: '', text: '' }; });
  }
  function screenshotPath(browser) {
    if (!browser || typeof browser.screenshot !== 'function') return Promise.resolve(null);
    // Berbatas pendek: screenshot antre di belakang operasi macet
    // tidak boleh menahan jalur gagal.
    return browserCall('screenshot', invoke(function () { return browser.screenshot(); }), 5000)
      .then(function (p) {
        return typeof p === 'string' && p ? p : null;
      }, function () { return null; });
  }
  function closeQuietly(browser) {
    if (!browser || typeof browser.close !== 'function') return Promise.resolve();
    return browserCall('close', invoke(function () { return browser.close(); }), 5000)
      .then(function () {}, function () {});
  }
  function sessionCookieFrom(browser) {
    return browserCall('cookies', invoke(function () { return browser.cookies(); }))
      .then(function (cookies) {
        var jar = manusApi.cookieJar(cookies);
        return jar.session_id ? jar : null;
      }, function () { return null; });
  }
  function currentUrl(browser, state) {
    if (state && state.url) return Promise.resolve(state.url);
    if (browser && typeof browser.url === 'function') {
      return browserCall('url', invoke(function () { return browser.url(); }))
        .then(function (u) { return u || ''; }, function () { return ''; });
    }
    return Promise.resolve('');
  }

  // Verifikasi cookie via API kredit lalu simpan akun (terenkripsi).
  function verifyAndSave(jar, meta) {
    diagnostic('verifying-api', { provider: meta.provider || null });
    var cookieString = manusApi.cookieHeader(jar);
    return api.account(cookieString).then(function (account) {
      var entry = accounts.saveAccount({
        email: meta.email || account.email,
        name: account.name,
        password: meta.password || null,
        cookie: cookieString,
        provider: meta.provider || null,
        createdAt: meta.createdAt || undefined,
        lastCredits: account.totalCredits
      });
      return { entry: entry, account: account };
    }, function (e) {
      if (e && e.code === 'MANUS_SESSION') {
        fail('SESSION_INVALID', 'Cookie session_id ditemukan tapi Manus menolaknya (sesi tidak valid/kedaluwarsa). Login ulang manual lalu coba lagi.');
      }
      throw e;
    });
  }

  /*
   * Loop state halaman login/signup sampai session_id muncul.
   * opts: { inbox|null, otpTimeoutMs, captchaWaitMs, phoneWaitMs,
   *         deadlineMs, allowDomainReject }
   * Melempar AuthError berkode spesifik; tidak pernah membypass captcha/HP.
   */
  function driveAuthPage(browser, opts) {
    opts = opts || {};
    var deadline = now() + (opts.deadlineMs || 10 * 60 * 1000);
    var otpSubmitted = false;
    var captchaWaits = 0;
    var phoneWaits = 0;

    function step() {
      if (now() > deadline) {
        return screenshotPath(browser).then(function (shot) {
          fail('AUTH_TIMEOUT', 'Proses login/daftar Manus melewati batas waktu. Akun mungkin sudah tercipta; coba Login dengan email+password tersimpan, atau ulangi.', { screenshot: shot });
        });
      }
      return sessionCookieFrom(browser).then(function (jar) {
        if (jar) { diagnostic('session-found', {}); return jar; }
        return probe(browser).then(function (state) {
          return currentUrl(browser, state).then(function (url) {
            state.url = url || state.url;
            if (/manus\.im\/app/.test(state.url || '')) {
              // Sudah di /app tapi cookie belum terbaca; beri jeda sekali.
              return sleep(1500).then(function () {
                return sessionCookieFrom(browser).then(function (jar2) {
                  if (jar2) { diagnostic('session-found', {}); return jar2; }
                  return screenshotPath(browser).then(function (shot) {
                    fail('SESSION_NOT_FOUND', 'Sudah masuk ke manus.im/app tapi cookie session_id tidak terbaca dari WebView (mungkin httpOnly dan browser.cookies() tidak mengembalikannya). Gunakan Login via paste cookie.', { screenshot: shot });
                  });
                });
              });
            }
            if (opts.allowDomainReject && isDomainRejected(state)) {
              fail('DOMAIN_REJECTED', 'Manus menolak domain email sementara ini' + (state.errorText ? ' ("' + state.errorText + '")' : '') + '.');
            }
            if (isRateLimited(state)) {
              fail('RATE_LIMITED', 'Manus membatasi laju percobaan (rate limit). Berhenti di sini — tunggu beberapa menit sebelum mencoba lagi, script tidak retry membabi buta.');
            }
            if (state.phone) {
              if (phoneWaits >= 1) {
                return screenshotPath(browser).then(function (shot) {
                  fail('PHONE_VERIFICATION', 'Manus meminta verifikasi nomor HP yang belum selesai. Selesaikan verifikasi HP di WebView Manus, lalu login lagi dengan email+password tersimpan.', { screenshot: shot });
                });
              }
              phoneWaits++;
              diagnostic('waiting-phone', { challenge: 'phone' });
              progress('Manus meminta verifikasi nomor HP. Popup WebView ditampilkan: masukkan nomor HP dan selesaikan verifikasi — popup menutup sendiri dan proses lanjut otomatis (tombol Selesai tetap bisa dipakai). Script tidak bisa (dan tidak akan) melewati langkah ini.');
              return waitForUserResolution(browser, {
                challenge: 'phone', purpose: 'signup',
                timeoutMs: opts.phoneWaitMs || 5 * 60 * 1000,
                isResolved: function (s) { return !s.phone; },
                advancedIsResolved: true
              }).then(function (res) {
                if (res.result !== 'auto' && res.result !== 'done') {
                  return screenshotPath(browser).then(function (shot) {
                    fail('PHONE_VERIFICATION', 'Verifikasi HP belum diselesaikan (' + res.result + '). Akun mungkin sudah tercipta; selesaikan verifikasi HP di manus.im lalu login dengan email+password tersimpan.', { screenshot: shot });
                  });
                }
                return step();
              });
            }
            if (state.captcha) {
              if (captchaWaits >= 3) {
                return screenshotPath(browser).then(function (shot) {
                  fail('CAPTCHA_TIMEOUT', 'Captcha Manus belum terselesaikan setelah beberapa kali menunggu. Selesaikan captcha manual di WebView lalu coba lagi.', { screenshot: shot });
                });
              }
              captchaWaits++;
              var challengeKind = state.challenge || 'captcha';
              diagnostic('waiting-captcha', { attempt: captchaWaits, challenge: challengeKind });
              progress('Tantangan ' + challengeKind + ' terdeteksi. Popup WebView ditampilkan: selesaikan tantangannya — popup menutup sendiri dan proses lanjut otomatis (tombol Selesai tetap bisa dipakai). Script tidak membypass captcha.');
              return waitForUserResolution(browser, {
                challenge: challengeKind, purpose: 'auth',
                timeoutMs: opts.captchaWaitMs || 3 * 60 * 1000,
                isResolved: function (s) { return !s.captcha; }
              }).then(function (res) {
                if (res.result === 'cancelled') fail('CAPTCHA_CANCELLED', 'Penyelesaian captcha dibatalkan. Proses dihentikan.');
                if (res.result === 'timeout') {
                  return screenshotPath(browser).then(function (shot) {
                    fail('CAPTCHA_TIMEOUT', 'Captcha tidak diselesaikan dalam batas waktu. Coba lagi dan selesaikan captcha di popup WebView.', { screenshot: shot });
                  });
                }
                var st = res.state || {};
                // State sudah lanjut (OTP/HP/session): jangan klik
                // submit lagi, langsung probe ulang di step berikut.
                if (st.session || st.otp || st.phone) return step();
                // Captcha hilang tapi form masih ada: kirim form.
                return tryClick(browser, SELECTORS.submit).then(function () { return sleep(1200); }).then(step);
              });
            }
            if (state.otp && opts.inbox && !otpSubmitted) {
              diagnostic('waiting-otp', { source: 'inbox', provider: opts.inbox.provider || null });
              progress('Menunggu kode OTP masuk ke inbox sementara (maks 3 menit)…');
              return tempmail.waitForCode(opts.inbox, Object.assign({}, deps, {
                timeoutMs: opts.otpTimeoutMs || 180000
              })).then(function (code) {
                diagnostic('otp-received', {}); // kode tidak pernah dicatat
                progress('Kode OTP diterima, mengisi otomatis…'); // kode tidak ditampilkan
                return withTimeout(tryFill(browser, SELECTORS.otp, code), fillTimeoutMs, function () {
                  return AuthError('FILL_TIMEOUT', 'Mengisi kode OTP ke WebView tidak selesai dalam ' + Math.round(fillTimeoutMs / 1000) + ' detik (browser mungkin macet).');
                }).then(function (filled) {
                  if (!filled) {
                    return screenshotPath(browser).then(function (shot) {
                      fail('SELECTOR_CHANGED', 'Kolom kode OTP tidak ditemukan (selector halaman Manus mungkin berubah). Isi kode dari inbox secara manual di WebView, lalu login lagi.', { screenshot: shot });
                    });
                  }
                  otpSubmitted = true;
                  return tryClick(browser, SELECTORS.submit).then(function () { return sleep(1500); }).then(step);
                });
              }, function (e) {
                if (e && e.code === 'TEMPMAIL_TIMEOUT') {
                  fail('OTP_TIMEOUT', 'Kode OTP tidak datang ke inbox sementara dalam 3 menit. Domain mungkin ditolak diam-diam oleh Manus atau email terlambat; coba lagi (provider berikutnya akan dicoba bila tersedia).');
                }
                throw e;
              });
            }
            if (state.otp && !opts.inbox) {
              diagnostic('waiting-otp', { source: 'user', challenge: 'otp-manual' });
              progress('Manus meminta kode verifikasi email. Popup WebView ditampilkan: isi kode dari email kamu — popup menutup sendiri setelah kode terkirim (tombol Selesai tetap bisa dipakai).');
              return waitForUserResolution(browser, {
                challenge: 'otp-manual', purpose: 'auth',
                timeoutMs: opts.captchaWaitMs || 3 * 60 * 1000,
                isResolved: function (s) { return !s.otp; },
                advancedIsResolved: true
              }).then(function (res) {
                if (res.result !== 'auto' && res.result !== 'done') {
                  fail('OTP_TIMEOUT', 'Kode verifikasi email belum diisi (' + res.result + '). Proses dihentikan.');
                }
                var st = res.state || {};
                if (st.session || !st.otp) return step();
                return tryClick(browser, SELECTORS.submit).then(function () { return sleep(1200); }).then(step);
              });
            }
            if (state.errorText && /password|kata sandi/i.test(state.errorText) && /incorrect|wrong|salah|invalid/i.test(state.errorText)) {
              fail('LOGIN_REJECTED', 'Manus menolak login: "' + state.errorText + '". Periksa email/password lalu coba lagi.');
            }
            // Belum ada sinyal jelas: tunggu sebentar lalu probe lagi.
            return sleep(1500).then(step);
          });
        });
      });
    }
    return step();
  }

  function fillCredentials(browser, email, password) {
    diagnostic('filling-credentials', {});
    // Tantangan interstitial (mis. Cloudflare "Just a moment") yang
    // memblokir form: popup dulu, selesaikan, baru isi di latar.
    // Widget captcha di samping form (email tetap tampil) TIDAK
    // memblokir pengisian — popup-nya setelah submit, di driveAuthPage.
    var clearBlockingChallenge = probe(browser).then(function (state) {
      if (!state.captcha || state.email) return null;
      var kind = state.challenge || 'captcha';
      diagnostic('waiting-captcha', { challenge: kind, phase: 'before-fill' });
      progress('Tantangan ' + kind + ' memblokir halaman Manus. Popup WebView ditampilkan: selesaikan tantangannya — popup menutup sendiri dan pengisian lanjut otomatis di latar.');
      return waitForUserResolution(browser, {
        challenge: kind, purpose: 'auth',
        timeoutMs: deps.captchaWaitMs || 3 * 60 * 1000,
        isResolved: function (s) { return !s.captcha; },
        advancedIsResolved: true
      }).then(function (res) {
        if (res.result === 'cancelled') fail('CAPTCHA_CANCELLED', 'Penyelesaian tantangan dibatalkan. Proses dihentikan.');
        if (res.result === 'timeout') {
          return screenshotPath(browser).then(function (shot) {
            fail('CAPTCHA_TIMEOUT', 'Tantangan ' + kind + ' tidak diselesaikan dalam batas waktu. Coba lagi dan selesaikan di popup WebView.', { screenshot: shot });
          });
        }
        return null;
      });
    });
    // SPA Manus mungkin belum merender form saat goto selesai; beri
    // waktu kolom email muncul sebelum menyimpulkan selector berubah.
    var waitForm = clearBlockingChallenge.then(function () {
      if (!(formWaitMs > 0 && typeof browser.waitForSelector === 'function')) return null;
      return browserCall('waitForSelector',
        invoke(function () { return browser.waitForSelector(SELECTORS.email[0], formWaitMs); }),
        formWaitMs + 5000).then(function () {}, function () {});
    });
    var filling = waitForm.then(function () {
      return tryFill(browser, SELECTORS.email, email);
    }).then(function (emailFilled) {
      if (!emailFilled) {
        return screenshotPath(browser).then(function (shot) {
          fail('SELECTOR_CHANGED', 'Kolom email tidak ditemukan di halaman Manus (selector mungkin berubah atau form belum tampil). Gunakan Login manual via WebView.', { screenshot: shot });
        });
      }
      return tryFill(browser, SELECTORS.password, password).then(function (passwordFilled) {
        // Sebagian alur menampilkan password setelah email+continue.
        return tryClick(browser, SELECTORS.submit).then(function () { return sleep(1200); }).then(function () {
          return probe(browser).then(function (state) {
            if (state.password) {
              return tryFill(browser, SELECTORS.password, password).then(function (filled2) {
                if (!filled2) {
                  return screenshotPath(browser).then(function (shot) {
                    fail('SELECTOR_CHANGED', 'Kolom password tampil tapi tidak bisa diisi (selector halaman Manus mungkin berubah). Gunakan Login manual via WebView.', { screenshot: shot });
                  });
                }
                diagnostic('credentials-filled', { email: true, password: true });
                return tryClick(browser, SELECTORS.submit);
              });
            }
            diagnostic('credentials-filled', { email: true, password: passwordFilled === true });
            return null;
          });
        });
      });
    });
    // Timeout fill hanya untuk pengisian di latar; menunggu user
    // menyelesaikan tantangan interstitial tidak dipotong timeout ini.
    return clearBlockingChallenge.then(function () {
      return withTimeout(filling, fillTimeoutMs, function () {
        return AuthError('FILL_TIMEOUT',
          'Mengisi kredensial ke WebView Manus tidak selesai dalam ' + Math.round(fillTimeoutMs / 1000) +
          ' detik (browser mungkin macet). Tutup overlay browser bila tampil, lalu coba lagi.');
      });
    });
  }

  // Bungkus operasi publik: diagnostik done/failed (+kode) sekali di
  // ujung, termasuk kegagalan awal (cooldown/input) dan throw sinkron.
  function tracked(purpose, fn) {
    return invoke(fn).then(function (result) {
      diagnostic('done', { purpose: purpose });
      return result;
    }, function (e) {
      diagnostic('failed', { purpose: purpose, code: (e && e.code) || 'UNKNOWN' });
      throw e;
    });
  }

  /* ---------- buat akun ---------- */

  function signupAttempt(providerIndex) {
    return tempmail.createInboxWithFallback(Object.assign({}, deps, { onProgress: progress }), providerIndex)
      .then(function (inbox) {
        diagnostic('inbox-ready', { provider: inbox.provider });
        var password = generatePassword(deps);
        progress('Inbox ' + inbox.provider + ' siap. Membuka halaman daftar Manus…');
        return openBrowserChecked(LOGIN_URL, 'signup').then(function (browser) {
          var cleanup = function () { return closeQuietly(browser); };
          return fillCredentials(browser, inbox.email, password).then(function () {
            return driveAuthPage(browser, {
              inbox: inbox, allowDomainReject: true,
              captchaWaitMs: deps.captchaWaitMs, phoneWaitMs: deps.phoneWaitMs
            });
          }).then(function (jar) {
            progress('Session ditemukan, memverifikasi ke API Manus…');
            return verifyAndSave(jar, {
              email: inbox.email, password: password, provider: inbox.provider, createdAt: now()
            }).then(function (result) {
              return cleanup().then(function () {
                return Object.assign(result, { provider: inbox.provider, email: inbox.email });
              });
            });
          }, function (e) {
            return cleanup().then(function () {
              // Domain ditolak / OTP tak datang -> provider berikut sekali.
              var retryable = e && (e.code === 'DOMAIN_REJECTED' || e.code === 'OTP_TIMEOUT');
              if (retryable && inbox.providerIndex + 1 < tempmail.PROVIDERS.length) {
                progress(e.message + ' Mencoba provider temp-mail berikutnya…');
                return signupAttempt(inbox.providerIndex + 1);
              }
              throw e;
            });
          });
        });
      });
  }

  function createAccount() {
    return tracked('signup', function () {
      if (!accounts) return Promise.reject(AuthError('STORAGE_UNAVAILABLE', 'Penyimpanan akun tidak tersedia.'));
      var cooldown = accounts.checkCreateCooldown();
      if (!cooldown.allowed) {
        var minutes = Math.ceil(cooldown.retryAfterMs / 60000);
        var message = cooldown.reason === 'success'
          ? 'Cooldown buat akun: akun terakhir berhasil dibuat kurang dari 1 jam lalu. Coba lagi dalam ±' + minutes + ' menit (login akun yang ada tetap bisa).'
          : 'Baru saja ada percobaan buat akun. Tunggu ±' + minutes + ' menit sebelum mencoba lagi.';
        return Promise.reject(AuthError('COOLDOWN', message, { retryAfterMs: cooldown.retryAfterMs }));
      }
      accounts.recordAttempt();
      return signupAttempt(0).then(function (result) {
        // Cooldown 1 jam HANYA setelah akun tercipta + terverifikasi.
        accounts.recordSuccessCreate();
        return result;
      });
      // Gagal: hanya jeda 1 menit dari recordAttempt di atas.
    });
  }

  /* ---------- login ---------- */

  function loginWithPassword(email, password) {
    return tracked('login', function () {
      email = String(email || '').trim();
      if (!email || !password) return Promise.reject(AuthError('LOGIN_INPUT', 'Email dan password wajib diisi.'));
      progress('Membuka halaman login Manus…');
      return openBrowserChecked(LOGIN_URL, 'login').then(function (browser) {
        return fillCredentials(browser, email, password).then(function () {
          return driveAuthPage(browser, {
            inbox: null, captchaWaitMs: deps.captchaWaitMs, phoneWaitMs: deps.phoneWaitMs
          });
        }).then(function (jar) {
          return verifyAndSave(jar, { email: email, password: password, provider: 'password' });
        }).then(function (result) {
          return closeQuietly(browser).then(function () { return result; });
        }, function (e) {
          return closeQuietly(browser).then(function () { throw e; });
        });
      });
    });
  }

  function loginWithCookie(input) {
    return tracked('cookie-login', function () {
      var jar;
      try { jar = manusApi.parseCookies(input); }
      catch (e) { return Promise.reject(e); }
      progress('Memverifikasi cookie ke API Manus…');
      return verifyAndSave(jar, { provider: 'cookie' });
    });
  }

  function loginManual() {
    return tracked('manual-login', function () {
    progress('Membuka Manus di WebView. Login sendiri (email/Google/dll) — popup menutup sendiri setelah session terdeteksi, atau tekan Selesai/Done.');
    return openBrowserChecked(LOGIN_URL, 'manual-login', { show: true }).then(function (browser) {
      diagnostic('waiting-user', { purpose: 'manual-login' });
      return waitForUserResolution(browser, {
        challenge: 'manual-login', purpose: 'manual-login',
        timeoutMs: 5 * 60 * 1000, sessionIsResolved: false,
        isResolved: function (s) { return /manus\.im\/app/.test(s.url || ''); }
      }).then(function (res) {
        if (res.result !== 'auto' && res.result !== 'done') {
          return closeQuietly(browser).then(function () {
            fail('LOGIN_CANCELLED', 'Login manual belum selesai (' + res.result + '). Proses dihentikan.');
          });
        }
        return sessionCookieFrom(browser).then(function (jar) {
          if (!jar) {
            return screenshotPath(browser).then(function (shot) {
              return closeQuietly(browser).then(function () {
                fail('SESSION_NOT_FOUND', 'Cookie session_id tidak ditemukan setelah login manual. Pastikan sudah benar-benar masuk ke manus.im/app, atau gunakan Login via paste cookie.', { screenshot: shot });
              });
            });
          }
          diagnostic('session-found', {});
          return verifyAndSave(jar, { provider: 'manual' }).then(function (result2) {
            return closeQuietly(browser).then(function () { return result2; });
          });
        });
      }, function (e) {
        return closeQuietly(browser).then(function () { throw e; });
      });
    });
    });
  }

  /* ---------- buat task ---------- */

  // Pantau task via API sampai status terminal atau berhenti berubah.
  function pollTask(cookieString, taskId, opts) {
    opts = opts || {};
    var interval = opts.pollIntervalMs || 10000;
    var deadline = now() + (opts.timeoutMs || 15 * 60 * 1000);
    var stableNeeded = opts.stablePolls || 4;
    var lastSignature = null;
    var stableCount = 0;
    function loop() {
      return api.task(cookieString, taskId).then(function (task) {
        var signature = JSON.stringify([task.status, task.texts, task.files.length]);
        if (signature === lastSignature) stableCount++; else { stableCount = 0; lastSignature = signature; }
        progress('Status task: ' + (task.status || 'berjalan') + (task.title ? ' — ' + task.title : ''));
        if (manusApi.isTerminalStatus(task.status)) return task;
        if (stableCount >= stableNeeded) {
          task.stalled = true;
          return task;
        }
        if (now() + interval > deadline) {
          task.timedOut = true;
          return task;
        }
        return sleep(interval).then(loop);
      });
    }
    return loop();
  }

  function createTask(prompt, opts) {
    return tracked('task', function () {
    opts = opts || {};
    prompt = String(prompt || '').trim();
    if (!prompt) return Promise.reject(AuthError('TASK_INPUT', 'Prompt task kosong.'));
    var active = accounts && accounts.activeAccount();
    if (!active || !active.secret || !active.secret.cookie) {
      return Promise.reject(AuthError('NOT_LOGGED_IN', 'Belum ada akun Manus aktif dengan session tersimpan. Buat akun atau login dulu.'));
    }
    var cookieString = active.secret.cookie;
    var jar = manusApi.cookieJar(cookieString);
    progress('Membuka manus.im/app…');
    return api.sessions(cookieString).catch(function () { return []; }).then(function (before) {
      var beforeIds = {};
      before.forEach(function (s) { beforeIds[s.id] = 1; });
      return openBrowserChecked(APP_URL, 'task').then(function (browser) {
        function finish(value) { return closeQuietly(browser).then(function () { return value; }); }
        function failWith(e) { return closeQuietly(browser).then(function () { throw e; }); }

        // Browser contract tidak punya setCookie; coba document.cookie
        // (hanya bekerja bila session_id tidak httpOnly), lalu bila
        // halaman login muncul serahkan ke user untuk login manual.
        var setCookieJs = 'document.cookie="session_id=' + String(jar.session_id || '').replace(/["\\]/g, '') +
          '; path=/; domain=.manus.im; secure"; "ok"';
        return browserCall('evaluate', invoke(function () { return browser.evaluate(setCookieJs); }))
          .catch(function () { return null; })
          .then(function () {
            return browserCall('goto', invoke(function () { return browser.goto(APP_URL); }))
              .catch(function () { return null; });
          })
          .then(function () { return probe(browser); })
          .then(function (state) {
            if (!state.prompt && (state.email || state.password || /\/login/.test(state.url || ''))) {
              diagnostic('waiting-user', { purpose: 'task-manual-login' });
              progress('WebView belum login ke Manus (cookie tersimpan tidak bisa dipasang otomatis). Popup login manual ditampilkan: login di sana — popup menutup sendiri dan task lanjut otomatis (tombol Selesai tetap bisa dipakai).');
              return waitForUserResolution(browser, {
                challenge: 'manual-login', purpose: 'task-manual-login',
                timeoutMs: 5 * 60 * 1000, sessionIsResolved: false,
                isResolved: function (s) { return !!s.prompt; }
              }).then(function (res) {
                if (res.result !== 'auto' && res.result !== 'done') {
                  fail('LOGIN_CANCELLED', 'Login manual di WebView belum selesai (' + res.result + '), task tidak dibuat.');
                }
                return browserCall('goto', invoke(function () { return browser.goto(APP_URL); }))
                  .catch(function () { return null; });
              });
            }
            return null;
          })
          .then(function () {
            diagnostic('filling-prompt', {});
            return withTimeout(tryFill(browser, SELECTORS.prompt, prompt), fillTimeoutMs, function () {
              return AuthError('FILL_TIMEOUT', 'Mengisi prompt task ke WebView tidak selesai dalam ' + Math.round(fillTimeoutMs / 1000) + ' detik (browser mungkin macet).');
            }).then(function (filled) {
              if (!filled) {
                // contenteditable sering butuh type, bukan fill.
                return tryType(browser, SELECTORS.prompt, prompt);
              }
              return true;
            });
          })
          .then(function (filled) {
            if (!filled) {
              return screenshotPath(browser).then(function (shot) {
                fail('SELECTOR_CHANGED', 'Kolom prompt Manus tidak ditemukan (UI manus.im/app mungkin berubah). Task belum dibuat; coba buat task manual di manus.im/app.', { screenshot: shot });
              });
            }
            progress('Mengirim prompt ke Manus…');
            return tryClick(browser, SELECTORS.send).then(function (clicked) {
              if (!clicked) {
                return screenshotPath(browser).then(function (shot) {
                  fail('SELECTOR_CHANGED', 'Tombol kirim Manus tidak ditemukan (UI mungkin berubah). Prompt sudah terisi di WebView; kirim manual lalu cek daftar task.', { screenshot: shot });
                });
              }
              return sleep(3000);
            });
          })
          .then(function () {
            // Cari ID task baru: dari URL /app/<id> atau ListSessions.
            return currentUrl(browser, null).then(function (url) {
              var m = String(url || '').match(/manus\.im\/app\/([A-Za-z0-9_-]{6,80})/);
              if (m) return m[1];
              var attempts = 0;
              function findNew() {
                attempts++;
                return api.sessions(cookieString).then(function (list) {
                  var fresh = list.filter(function (s) { return !beforeIds[s.id]; })[0];
                  if (fresh) return fresh.id;
                  if (attempts >= 6) return null;
                  return sleep(5000).then(findNew);
                }, function () {
                  if (attempts >= 6) return null;
                  return sleep(5000).then(findNew);
                });
              }
              return findNew();
            });
          })
          .then(function (taskId) {
            if (!taskId) {
              return screenshotPath(browser).then(function (shot) {
                fail('TASK_NOT_FOUND', 'Prompt sudah dikirim tapi task baru tidak terdeteksi via API/URL. Task mungkin tetap berjalan di Manus — cek daftar task di dashboard.', { screenshot: shot });
              });
            }
            progress('Task terdeteksi, memantau via API Manus…');
            return pollTask(cookieString, taskId, opts);
          })
          .then(finish, failWith);
      });
    });
    });
  }

  return {
    createAccount: createAccount,
    loginWithPassword: loginWithPassword,
    loginWithCookie: loginWithCookie,
    loginManual: loginManual,
    createTask: createTask,
    pollTask: pollTask,
    driveAuthPage: driveAuthPage,
    _probe: probe
  };
}

module.exports = {
  LOGIN_URL: LOGIN_URL,
  APP_URL: APP_URL,
  SELECTORS: SELECTORS,
  PROBE_JS: PROBE_JS,
  AuthError: AuthError,
  generatePassword: generatePassword,
  isDomainRejected: isDomainRejected,
  isRateLimited: isRateLimited,
  createAuth: createAuth
};
