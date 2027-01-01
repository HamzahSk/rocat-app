'use strict';
/*
 * Orkestrasi auth + task Manus lewat WebView terlihat RoCat.
 *
 * Fakta Manus (dari roccky_bot): registrasi email+password+kode email di
 * balik Turnstile/hCaptcha, lalu verifikasi nomor HP. Script ini TIDAK
 * membypass captcha/HP dan tidak retry membabi buta saat captcha/rate
 * limit — WebView ditampilkan, user menyelesaikan sendiri, script
 * menunggu (waitForUser) lalu melanjutkan. Task creation websocket
 * tidak terdokumentasi, jadi task dibuat lewat otomasi UI manus.im/app
 * dan dipantau via API (ListSessions/getSessionV2 di manus-api.js).
 *
 * Selector signup/task BELUM terverifikasi live; karena itu semua
 * selector multi-kandidat + probe state halaman, dan kegagalan
 * dilaporkan jujur (dengan screenshot bila browser menyediakannya).
 *
 * DI: createAuth(deps) dengan deps {
 *   openBrowser(url)->Promise<browser>, api (manus-api client),
 *   accounts (accounts store), tempmail (modul tempmail),
 *   fetchAsync, sleep, now, onProgress(text), randomBytes
 * }
 * Browser contract: goto/fill/type/click/evaluate/cookies/
 * waitForSelector/waitForUrl/url/screenshot/show/hide/
 * waitForUser(ms)->"done"|"cancelled"|"timeout"/close — semua async.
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
// Mendeteksi captcha, verifikasi HP, kolom OTP/email/password, teks
// error yang terlihat, dan apakah sudah masuk /app.
var PROBE_JS = '(function(){' +
  'function vis(el){if(!el)return false;var r=el.getBoundingClientRect();var s=getComputedStyle(el);' +
  'return r.width>0&&r.height>0&&s.visibility!=="hidden"&&s.display!=="none";}' +
  'function any(sel){var els=document.querySelectorAll(sel);for(var i=0;i<els.length;i++)if(vis(els[i]))return true;return false;}' +
  'var text=(document.body?document.body.innerText:"").slice(0,8000);' +
  'var captcha=any("iframe[src*=\\"turnstile\\"],iframe[src*=\\"hcaptcha\\"],iframe[src*=\\"recaptcha\\"],' +
  '.cf-turnstile,.h-captcha,[data-sitekey]")||/verify you are human|are you human|buktikan anda manusia/i.test(text);' +
  'var phone=/phone number|nomor (telepon|hp|ponsel)|verify your phone|verifikasi nomor|sms code|kode sms/i.test(text)&&' +
  'any("input[type=\\"tel\\"],input[name*=\\"phone\\" i],input[autocomplete=\\"tel\\"]");' +
  'var otp=any("input[autocomplete=\\"one-time-code\\"],input[name*=\\"code\\" i],input[id*=\\"otp\\" i]")||' +
  '/verification code|kode verifikasi|enter the code|masukkan kode/i.test(text);' +
  'var errEls=document.querySelectorAll("[role=\\"alert\\"],.error,[class*=\\"error\\" i]");var err="";' +
  'for(var i=0;i<errEls.length;i++){if(vis(errEls[i])){err=(errEls[i].innerText||"").trim();if(err)break;}}' +
  'return JSON.stringify({url:location.href,captcha:captcha,phone:phone,otp:otp,' +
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
  var openBrowser = deps.openBrowser || function (url) {
    if (typeof RoCat !== 'undefined' && RoCat.browser && typeof RoCat.browser.open === 'function') {
      return RoCat.browser.open(url);
    }
    return Promise.reject(AuthError('BROWSER_UNAVAILABLE', 'RoCat.browser tidak tersedia di runtime ini.'));
  };

  /* ---------- helper browser ---------- */

  function tryFill(browser, selectors, value) {
    var chain = Promise.resolve(false);
    selectors.forEach(function (sel) {
      chain = chain.then(function (done) {
        if (done) return true;
        return Promise.resolve(browser.fill(sel, value)).then(function () { return true; }, function () { return false; });
      });
    });
    return chain;
  }
  function tryClick(browser, selectors) {
    var chain = Promise.resolve(false);
    selectors.forEach(function (sel) {
      chain = chain.then(function (done) {
        if (done) return true;
        return Promise.resolve(browser.click(sel)).then(function () { return true; }, function () { return false; });
      });
    });
    return chain;
  }
  function probe(browser) {
    return Promise.resolve(browser.evaluate(PROBE_JS)).then(function (raw) {
      if (raw && typeof raw === 'object') return raw;
      try { return JSON.parse(String(raw)); } catch (e) { return { url: '', text: '' }; }
    }, function () { return { url: '', text: '' }; });
  }
  function screenshotPath(browser) {
    if (!browser || typeof browser.screenshot !== 'function') return Promise.resolve(null);
    return Promise.resolve(browser.screenshot()).then(function (p) {
      return typeof p === 'string' && p ? p : null;
    }, function () { return null; });
  }
  function closeQuietly(browser) {
    if (!browser || typeof browser.close !== 'function') return Promise.resolve();
    return Promise.resolve(browser.close()).catch(function () {});
  }
  function sessionCookieFrom(browser) {
    return Promise.resolve(browser.cookies()).then(function (cookies) {
      var jar = manusApi.cookieJar(cookies);
      return jar.session_id ? jar : null;
    }, function () { return null; });
  }
  function currentUrl(browser, state) {
    if (state && state.url) return Promise.resolve(state.url);
    if (browser && typeof browser.url === 'function') {
      return Promise.resolve(browser.url()).catch(function () { return ''; });
    }
    return Promise.resolve('');
  }

  // Verifikasi cookie via API kredit lalu simpan akun (terenkripsi).
  function verifyAndSave(jar, meta) {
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
        if (jar) return jar;
        return probe(browser).then(function (state) {
          return currentUrl(browser, state).then(function (url) {
            state.url = url || state.url;
            if (/manus\.im\/app/.test(state.url || '')) {
              // Sudah di /app tapi cookie belum terbaca; beri jeda sekali.
              return sleep(1500).then(function () {
                return sessionCookieFrom(browser).then(function (jar2) {
                  if (jar2) return jar2;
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
              progress('Manus meminta verifikasi nomor HP. WebView diserahkan ke kamu: masukkan nomor HP, selesaikan verifikasi, lalu tekan Selesai/Done. Script tidak bisa (dan tidak akan) melewati langkah ini.');
              if (typeof browser.show === 'function') browser.show();
              return Promise.resolve(browser.waitForUser(opts.phoneWaitMs || 5 * 60 * 1000)).then(function (result) {
                if (result !== 'done') {
                  return screenshotPath(browser).then(function (shot) {
                    fail('PHONE_VERIFICATION', 'Verifikasi HP belum diselesaikan (' + result + '). Akun mungkin sudah tercipta; selesaikan verifikasi HP di manus.im lalu login dengan email+password tersimpan.', { screenshot: shot });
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
              progress('Captcha terdeteksi. Selesaikan captcha di WebView yang tampil, lalu tekan Selesai/Done. Script tidak membypass captcha.');
              if (typeof browser.show === 'function') browser.show();
              return Promise.resolve(browser.waitForUser(opts.captchaWaitMs || 3 * 60 * 1000)).then(function (result) {
                if (result === 'cancelled') fail('CAPTCHA_CANCELLED', 'Penyelesaian captcha dibatalkan. Proses dihentikan.');
                if (result === 'timeout') {
                  return screenshotPath(browser).then(function (shot) {
                    fail('CAPTCHA_TIMEOUT', 'Captcha tidak diselesaikan dalam batas waktu. Coba lagi dan selesaikan captcha di WebView.', { screenshot: shot });
                  });
                }
                // Setelah captcha: kirim form bila tombol submit masih ada.
                return tryClick(browser, SELECTORS.submit).then(function () { return sleep(1200); }).then(step);
              });
            }
            if (state.otp && opts.inbox && !otpSubmitted) {
              progress('Menunggu kode OTP masuk ke inbox sementara (maks 3 menit)…');
              return tempmail.waitForCode(opts.inbox, Object.assign({}, deps, {
                timeoutMs: opts.otpTimeoutMs || 180000
              })).then(function (code) {
                progress('Kode OTP diterima, mengisi otomatis…'); // kode tidak ditampilkan
                return tryFill(browser, SELECTORS.otp, code).then(function (filled) {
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
              progress('Manus meminta kode verifikasi email. Isi kode dari email kamu di WebView, lalu tekan Selesai/Done.');
              if (typeof browser.show === 'function') browser.show();
              return Promise.resolve(browser.waitForUser(opts.captchaWaitMs || 3 * 60 * 1000)).then(function (result) {
                if (result !== 'done') fail('OTP_TIMEOUT', 'Kode verifikasi email belum diisi (' + result + '). Proses dihentikan.');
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
    return tryFill(browser, SELECTORS.email, email).then(function (emailFilled) {
      if (!emailFilled) {
        return screenshotPath(browser).then(function (shot) {
          fail('SELECTOR_CHANGED', 'Kolom email tidak ditemukan di halaman Manus (selector mungkin berubah). Gunakan Login manual via WebView.', { screenshot: shot });
        });
      }
      return tryFill(browser, SELECTORS.password, password).then(function () {
        // Sebagian alur menampilkan password setelah email+continue.
        return tryClick(browser, SELECTORS.submit).then(function () { return sleep(1200); }).then(function () {
          return probe(browser).then(function (state) {
            if (state.password) {
              return tryFill(browser, SELECTORS.password, password).then(function () {
                return tryClick(browser, SELECTORS.submit);
              });
            }
            return null;
          });
        });
      });
    });
  }

  /* ---------- buat akun ---------- */

  function signupAttempt(providerIndex) {
    return tempmail.createInboxWithFallback(Object.assign({}, deps, { onProgress: progress }), providerIndex)
      .then(function (inbox) {
        var password = generatePassword(deps);
        progress('Inbox ' + inbox.provider + ' siap. Membuka halaman daftar Manus…');
        return Promise.resolve(openBrowser(LOGIN_URL)).then(function (browser) {
          var cleanup = function () { return closeQuietly(browser); };
          return fillCredentials(browser, inbox.email, password).then(function () {
            return driveAuthPage(browser, { inbox: inbox, allowDomainReject: true });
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
  }

  /* ---------- login ---------- */

  function loginWithPassword(email, password) {
    email = String(email || '').trim();
    if (!email || !password) return Promise.reject(AuthError('LOGIN_INPUT', 'Email dan password wajib diisi.'));
    progress('Membuka halaman login Manus…');
    return Promise.resolve(openBrowser(LOGIN_URL)).then(function (browser) {
      return fillCredentials(browser, email, password).then(function () {
        return driveAuthPage(browser, { inbox: null });
      }).then(function (jar) {
        return verifyAndSave(jar, { email: email, password: password, provider: 'password' });
      }).then(function (result) {
        return closeQuietly(browser).then(function () { return result; });
      }, function (e) {
        return closeQuietly(browser).then(function () { throw e; });
      });
    });
  }

  function loginWithCookie(input) {
    var jar;
    try { jar = manusApi.parseCookies(input); }
    catch (e) { return Promise.reject(e); }
    progress('Memverifikasi cookie ke API Manus…');
    return verifyAndSave(jar, { provider: 'cookie' });
  }

  function loginManual() {
    progress('Membuka Manus di WebView. Login sendiri (email/Google/dll), lalu tekan Selesai/Done.');
    return Promise.resolve(openBrowser(LOGIN_URL)).then(function (browser) {
      if (typeof browser.show === 'function') browser.show();
      return Promise.resolve(browser.waitForUser(5 * 60 * 1000)).then(function (result) {
        if (result !== 'done') {
          return closeQuietly(browser).then(function () {
            fail('LOGIN_CANCELLED', 'Login manual belum selesai (' + result + '). Proses dihentikan.');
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
          return verifyAndSave(jar, { provider: 'manual' }).then(function (result2) {
            return closeQuietly(browser).then(function () { return result2; });
          });
        });
      }, function (e) {
        return closeQuietly(browser).then(function () { throw e; });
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
      return Promise.resolve(openBrowser(APP_URL)).then(function (browser) {
        function finish(value) { return closeQuietly(browser).then(function () { return value; }); }
        function failWith(e) { return closeQuietly(browser).then(function () { throw e; }); }

        // Browser contract tidak punya setCookie; coba document.cookie
        // (hanya bekerja bila session_id tidak httpOnly), lalu bila
        // halaman login muncul serahkan ke user untuk login manual.
        var setCookieJs = 'document.cookie="session_id=' + String(jar.session_id || '').replace(/["\\]/g, '') +
          '; path=/; domain=.manus.im; secure"; "ok"';
        return Promise.resolve(browser.evaluate(setCookieJs)).catch(function () { return null; })
          .then(function () {
            return Promise.resolve(browser.goto(APP_URL)).catch(function () { return null; });
          })
          .then(function () { return probe(browser); })
          .then(function (state) {
            if (!state.prompt && (state.email || state.password || /\/login/.test(state.url || ''))) {
              progress('WebView belum login ke Manus (cookie tersimpan tidak bisa dipasang otomatis). Login manual di WebView, lalu tekan Selesai/Done.');
              if (typeof browser.show === 'function') browser.show();
              return Promise.resolve(browser.waitForUser(5 * 60 * 1000)).then(function (result) {
                if (result !== 'done') fail('LOGIN_CANCELLED', 'Login manual di WebView belum selesai (' + result + '), task tidak dibuat.');
                return Promise.resolve(browser.goto(APP_URL)).catch(function () { return null; });
              });
            }
            return null;
          })
          .then(function () {
            return tryFill(browser, SELECTORS.prompt, prompt).then(function (filled) {
              if (!filled) {
                // contenteditable sering butuh type, bukan fill.
                var chain = Promise.resolve(false);
                SELECTORS.prompt.forEach(function (sel) {
                  chain = chain.then(function (done) {
                    if (done) return true;
                    return Promise.resolve(browser.type(sel, prompt)).then(function () { return true; }, function () { return false; });
                  });
                });
                return chain;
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
