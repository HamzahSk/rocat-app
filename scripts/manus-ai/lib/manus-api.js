'use strict';
/*
 * Klien baca Manus (api.manus.im) untuk RoCat — port adaptasi dari
 * roccky_bot lib/scrapers/manus.js (endpoint terverifikasi di sana):
 *   GET  /api/chat/listMainModelCandidates
 *   GET  /api/chat/getSessionV2?sessionId=
 *   GET  /api/chat/getSessionOutline?sessionId=
 *   GET  /api/chat/getSessionFilesV2?sessionId=
 *   POST /user.v1.UserService/GetAvailableCredits  (Connect RPC JSON)
 *   POST /session.v1.SessionService/ListSessions   (Connect RPC JSON)
 * Auth: cookie session_id (JWT) + Authorization: Bearer <session_id>.
 * Membuat task TIDAK lewat API (websocket chat tidak terdokumentasi);
 * lihat manus-auth.js (otomasi UI WebView + pantau lewat API ini).
 *
 * Dependency injection: createClient({ fetchAsync }) — default memakai
 * global fetchAsync RoCat, fallback global fetch (Node). Modul ini murni
 * CommonJS dan bisa di-require Node untuk test.
 */

var BASE = 'https://api.manus.im';
var UA = 'Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36';

function ManusError(code, message) {
  var err = new Error(message);
  err.name = 'ManusError';
  err.code = code;
  return err;
}
function fail(code, message) { throw ManusError(code, message); }

/* ---------- cookie & JWT ---------- */

// Cookie tempel user: header lengkap, baris Netscape-ish, JSON array
// [{name,value}], objek map, atau JWT session_id polos. session_id wajib.
function parseCookies(input) {
  var jar = {};
  if (Array.isArray(input)) {
    input.forEach(function (c) {
      if (typeof c === 'string') Object.assign(jar, parseCookies(c));
      else if (c && c.name) jar[String(c.name)] = String(c.value == null ? '' : c.value);
    });
  } else if (input && typeof input === 'object') {
    Object.keys(input).forEach(function (k) { jar[k] = String(input[k]); });
  } else {
    var text = String(input || '').trim();
    if (/^[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+$/.test(text)) jar.session_id = text;
    text.split(/[;\n]/).forEach(function (part) {
      var seg = part.trim();
      var eq = seg.indexOf('=');
      if (eq < 1) return;
      var name = seg.slice(0, eq).trim().split(/\s+/).pop();
      var value = seg.slice(eq + 1).trim().replace(/^"|"$/g, '');
      if (/^[A-Za-z0-9_.-]+$/.test(name) && value && !/[\u0000-\u001f\u007f]/.test(value)) jar[name] = value;
    });
  }
  if (!jar.session_id) {
    fail('MANUS_COOKIE', 'Cookie Manus tidak valid: tidak ada session_id. Salin header Cookie lengkap dari manus.im setelah login, atau tempel nilai session_id-nya saja.');
  }
  return jar;
}

// Seperti parseCookies tapi tidak melempar (untuk cookie dari browser).
function cookieJar(input) {
  if (!input) return {};
  try { return parseCookies(input); } catch (e) {
    if (input && typeof input === 'object' && !Array.isArray(input)) {
      var jar = {};
      Object.keys(input).forEach(function (k) { jar[k] = String(input[k]); });
      return jar;
    }
    return {};
  }
}

function cookieHeader(jar) {
  return Object.keys(jar || {}).map(function (k) { return k + '=' + jar[k]; }).join('; ');
}

// Dekode base64url -> string UTF-8 tanpa bergantung Buffer shim.
function base64UrlDecodeToString(input) {
  var s = String(input).replace(/-/g, '+').replace(/_/g, '/');
  while (s.length % 4) s += '=';
  var chars = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
  var bytes = [];
  for (var i = 0; i < s.length; i += 4) {
    var a = chars.indexOf(s[i]), b = chars.indexOf(s[i + 1]);
    var c = s[i + 2] === '=' ? -1 : chars.indexOf(s[i + 2]);
    var d = s[i + 3] === '=' ? -1 : chars.indexOf(s[i + 3]);
    if (a < 0 || b < 0) throw new Error('base64 tidak valid');
    bytes.push((a << 2) | (b >> 4));
    if (c >= 0) bytes.push(((b & 15) << 4) | (c >> 2));
    if (d >= 0) bytes.push(((c & 3) << 6) | d);
  }
  // UTF-8 decode manual (klaim JWT bisa berisi nama non-ASCII).
  var out = '';
  for (var j = 0; j < bytes.length;) {
    var b0 = bytes[j];
    if (b0 < 0x80) { out += String.fromCharCode(b0); j += 1; }
    else if (b0 >= 0xc2 && b0 < 0xe0 && j + 1 < bytes.length) {
      out += String.fromCharCode(((b0 & 31) << 6) | (bytes[j + 1] & 63)); j += 2;
    } else if (b0 >= 0xe0 && b0 < 0xf0 && j + 2 < bytes.length) {
      out += String.fromCharCode(((b0 & 15) << 12) | ((bytes[j + 1] & 63) << 6) | (bytes[j + 2] & 63)); j += 3;
    } else if (b0 >= 0xf0 && j + 3 < bytes.length) {
      var cp = ((b0 & 7) << 18) | ((bytes[j + 1] & 63) << 12) | ((bytes[j + 2] & 63) << 6) | (bytes[j + 3] & 63);
      cp -= 0x10000;
      out += String.fromCharCode(0xd800 + (cp >> 10), 0xdc00 + (cp & 1023)); j += 4;
    } else { out += '�'; j += 1; }
  }
  return out;
}

// Klaim JWT session_id (nama/email/exp) untuk kartu akun; token mentah
// tidak pernah dikembalikan dari sini.
function decodeSession(cookies) {
  var token = cookieJar(cookies).session_id || '';
  var parts = token.split('.');
  if (parts.length < 2) return null;
  try {
    var payload = JSON.parse(base64UrlDecodeToString(parts[1]));
    return {
      name: typeof payload.name === 'string' ? payload.name : null,
      email: typeof payload.email === 'string' ? payload.email : null,
      type: typeof payload.type === 'string' ? payload.type : null,
      expiresAt: Number.isFinite(payload.exp) ? payload.exp * 1000 : null
    };
  } catch (e) { return null; }
}

/* ---------- normalizer ---------- */

function text(v, max) {
  max = max || 200;
  return typeof v === 'string' && v.trim() ? v.trim().slice(0, max) : null;
}
function num(v) {
  return v !== null && v !== '' && v !== undefined && Number.isFinite(Number(v)) ? Number(v) : null;
}

function normalizeCredits(data) {
  var d = data && typeof data === 'object' ? data : {};
  return {
    totalCredits: num(d.totalCredits),
    freeCredits: num(d.freeCredits),
    periodicCredits: num(d.periodicCredits),
    proMonthlyCredits: num(d.proMonthlyCredits),
    refreshCredits: num(d.refreshCredits),
    maxRefreshCredits: num(d.maxRefreshCredits),
    nextRefreshTime: text(d.nextRefreshTime, 64)
  };
}

function normalizeModels(data) {
  var list = data && Array.isArray(data.candidates) ? data.candidates
    : Array.isArray(data) ? data : [];
  return list.slice(0, 30).map(function (item) {
    if (typeof item === 'string') return { id: item, name: item, description: null };
    var o = item && typeof item === 'object' ? item : {};
    return {
      id: text(o.id != null ? o.id : (o.modelId != null ? o.modelId : o.key), 80),
      name: text(o.name != null ? o.name : (o.displayName != null ? o.displayName : (o.title != null ? o.title : o.id)), 80),
      description: text(o.description, 160)
    };
  }).filter(function (m) { return m.name; });
}

function sessionIdOf(item) {
  var o = item && typeof item === 'object' ? item : {};
  return text(o.sessionId != null ? o.sessionId : (o.session_id != null ? o.session_id : o.id), 80);
}

function normalizeSessions(data) {
  var list = data && Array.isArray(data.sessions) ? data.sessions
    : data && Array.isArray(data.items) ? data.items
    : Array.isArray(data) ? data : [];
  return list.slice(0, 20).map(function (item) {
    var o = item && typeof item === 'object' ? item : {};
    return {
      id: sessionIdOf(o),
      title: text(o.title != null ? o.title : (o.name != null ? o.name : o.prompt), 120),
      status: text(o.status != null ? o.status : o.state, 40),
      updatedAt: text(o.updatedAt != null ? o.updatedAt : (o.updateTime != null ? o.updateTime : o.createdAt), 64)
    };
  }).filter(function (item) { return item.id; });
}

// Ringkasan task defensif dari bentuk respons yang tidak terdokumentasi
// penuh: judul/status + cuplikan teks terakhir + file (nama + URL bila ada).
function collectTexts(value, out, depth) {
  depth = depth || 0;
  if (out.length >= 6 || depth > 6 || value == null) return;
  if (typeof value === 'string') {
    var clean = value.replace(/\s+/g, ' ').trim();
    if (clean.length >= 20 && clean.length <= 2000 && !/^https?:\/\//.test(clean)) out.push(clean.slice(0, 400));
    return;
  }
  if (Array.isArray(value)) {
    value.slice(-12).forEach(function (item) { collectTexts(item, out, depth + 1); });
    return;
  }
  if (typeof value === 'object') {
    Object.keys(value).forEach(function (key) {
      if (/content|text|message|result|summary|answer/i.test(key)) collectTexts(value[key], out, depth + 1);
    });
  }
}

function normalizeTask(detail, outline, files) {
  var d = detail && typeof detail === 'object' ? detail : {};
  var inner = d.session && typeof d.session === 'object' ? d.session : d;
  var texts = [];
  collectTexts(inner, texts, 0);
  if (outline) collectTexts(outline, texts, 0);
  var fileList = files && Array.isArray(files.files) ? files.files
    : Array.isArray(files) ? files : [];
  var seen = {};
  var uniqTexts = texts.filter(function (t) { if (seen[t]) return false; seen[t] = 1; return true; });
  return {
    title: text(inner.title != null ? inner.title : (inner.name != null ? inner.name : (outline && outline.title)), 140),
    status: text(inner.status != null ? inner.status : inner.state, 40),
    texts: uniqTexts.slice(-3),
    files: fileList.slice(0, 20).map(function (f) {
      if (typeof f === 'string') return { name: text(f, 120), url: /^https:\/\//.test(f) ? f : null };
      var o = f && typeof f === 'object' ? f : {};
      var url = text(o.url != null ? o.url : (o.downloadUrl != null ? o.downloadUrl : o.href), 2048);
      return {
        name: text(o.name != null ? o.name : (o.fileName != null ? o.fileName : o.path), 120),
        url: url && /^https:\/\//.test(url) ? url : null
      };
    }).filter(function (f) { return f.name || f.url; })
  };
}

var TERMINAL_STATUSES = /^(completed|complete|done|finished|success|succeeded|failed|error|stopped|cancelled|canceled|timeout)$/i;
function isTerminalStatus(status) {
  return typeof status === 'string' && TERMINAL_STATUSES.test(status.trim());
}

/* ---------- transport ---------- */

function errorFor(status, code, message) {
  var c = String(code || '');
  var msg = String(message || '');
  if (/CAPTCHA|HUMAN_VERIFICATION/i.test(c) || /captcha/i.test(msg)) {
    return ManusError('MANUS_CAPTCHA', 'Manus meminta verifikasi captcha untuk langkah ini. Selesaikan captcha manual di WebView; script tidak membypass-nya.');
  }
  if (status === 401 || status === 403 || /unauthenticated|unauthorized/i.test(c + msg)) {
    return ManusError('MANUS_SESSION', 'Sesi Manus tidak valid/kedaluwarsa. Login ulang untuk akun ini.');
  }
  if (status === 404) return ManusError('MANUS_NOT_FOUND', 'Data Manus yang diminta tidak ditemukan (HTTP 404). Periksa ID task-nya.');
  if (status === 429) return ManusError('MANUS_RATE', 'Manus membatasi laju permintaan (HTTP 429). Tunggu sebentar lalu coba lagi; script tidak retry membabi buta.');
  var detail = msg.slice(0, 160);
  return ManusError('MANUS_HTTP', 'Manus menolak permintaan (api.manus.im HTTP ' + status + (c ? ', kode ' + c : '') + ')' + (detail ? ': ' + detail : '') + '.');
}

function defaultFetchAsync() {
  if (typeof fetchAsync === 'function') return fetchAsync; // global RoCat
  if (typeof fetch === 'function') return fetch; // Node / QuickJS shim lain
  return null;
}

// Normalisasi Response RoCat {status,ok,headers,body,text(),json()} dan
// Response standar fetch {status,headers.get,text():Promise} ke {status, text}.
function readResponse(res) {
  var status = res && typeof res.status === 'number' ? res.status : 0;
  var bodyPromise;
  if (res && typeof res.text === 'function') {
    try { bodyPromise = Promise.resolve(res.text()); } catch (e) { bodyPromise = Promise.resolve(res.body || ''); }
  } else {
    bodyPromise = Promise.resolve(res && res.body != null ? String(res.body) : '');
  }
  return bodyPromise.then(function (bodyText) {
    return { status: status, text: bodyText == null ? '' : String(bodyText) };
  });
}

function createClient(deps) {
  deps = deps || {};
  var fetchImpl = deps.fetchAsync || deps.fetch || defaultFetchAsync();

  function request(path, opts) {
    opts = opts || {};
    if (!fetchImpl) return Promise.reject(ManusError('MANUS_NETWORK', 'fetchAsync tidak tersedia di runtime ini.'));
    var jar = cookieJar(opts.cookies);
    var headers = {
      'user-agent': UA,
      'accept': 'application/json',
      'origin': 'https://manus.im',
      'referer': 'https://manus.im/app',
      'x-client-platform': jar.manus_client_platform || 'web'
    };
    if (jar.manus_client_version) headers['x-client-version'] = jar.manus_client_version;
    var cookie = cookieHeader(jar);
    if (cookie) headers.cookie = cookie;
    if (jar.session_id) headers.authorization = 'Bearer ' + jar.session_id;
    var init = { method: opts.method || 'GET', headers: headers };
    if (opts.body !== undefined) {
      headers['content-type'] = 'application/json';
      init.body = JSON.stringify(opts.body);
    }
    var result;
    try { result = fetchImpl(BASE + path, init); }
    catch (e) { return Promise.reject(ManusError('MANUS_NETWORK', 'Tidak bisa menghubungi api.manus.im (' + (e && e.message || 'jaringan') + '). Coba lagi nanti.')); }
    return Promise.resolve(result).then(readResponse).then(function (r) {
      var json = null;
      try { json = JSON.parse(r.text); } catch (e) { /* di bawah */ }
      if (!json || typeof json !== 'object') {
        fail('MANUS_INVALID', 'Respons api.manus.im tidak dapat dibaca (HTTP ' + r.status + ').');
      }
      if (r.status >= 400 || json.success === false) {
        throw errorFor(r.status, json.code || json.errorCode, json.message || json.error_msg);
      }
      return json.data !== undefined && json.data !== null ? json.data : json;
    }, function (e) {
      if (e && e.name === 'ManusError') throw e;
      fail('MANUS_NETWORK', 'Tidak bisa menghubungi api.manus.im (' + (e && (e.code || e.message) || 'jaringan') + '). Coba lagi nanti.');
    });
  }

  // Akun + kredit; sekaligus verifikasi cookie (401/403 = sesi mati).
  function account(cookies) {
    var claims = decodeSession(cookies);
    return request('/user.v1.UserService/GetAvailableCredits', { method: 'POST', body: {}, cookies: cookies })
      .then(function (data) {
        var credits = normalizeCredits(data);
        return request('/api/chat/listMainModelCandidates', { cookies: cookies })
          .then(normalizeModels, function () { return []; }) // kredit sudah membuktikan sesi
          .then(function (models) {
            return Object.assign({}, credits, {
              name: claims ? claims.name : null,
              email: claims ? claims.email : null,
              type: claims ? claims.type : null,
              expiresAt: claims ? claims.expiresAt : null,
              models: models
            });
          });
      });
  }

  function models(cookies) {
    return request('/api/chat/listMainModelCandidates', { cookies: cookies }).then(normalizeModels);
  }

  function sessions(cookies) {
    return request('/session.v1.SessionService/ListSessions', { method: 'POST', body: {}, cookies: cookies })
      .then(normalizeSessions);
  }

  function task(cookies, sessionId) {
    var id = String(sessionId || '').trim();
    if (!/^[A-Za-z0-9_-]{6,80}$/.test(id)) {
      return Promise.reject(ManusError('MANUS_INPUT', 'ID task Manus tidak valid. Salin ID dari URL manus.im/app/<id>.'));
    }
    var query = '?sessionId=' + encodeURIComponent(id);
    return request('/api/chat/getSessionV2' + query, { cookies: cookies }).then(function (detail) {
      return Promise.all([
        request('/api/chat/getSessionOutline' + query, { cookies: cookies }).catch(function () { return null; }),
        request('/api/chat/getSessionFilesV2' + query, { cookies: cookies }).catch(function () { return null; })
      ]).then(function (parts) {
        return Object.assign({ id: id }, normalizeTask(detail, parts[0], parts[1]));
      });
    });
  }

  return { request: request, account: account, models: models, sessions: sessions, task: task };
}

module.exports = {
  BASE: BASE,
  ManusError: ManusError,
  parseCookies: parseCookies,
  cookieJar: cookieJar,
  cookieHeader: cookieHeader,
  decodeSession: decodeSession,
  base64UrlDecodeToString: base64UrlDecodeToString,
  normalizeCredits: normalizeCredits,
  normalizeModels: normalizeModels,
  normalizeSessions: normalizeSessions,
  normalizeTask: normalizeTask,
  isTerminalStatus: isTerminalStatus,
  errorFor: errorFor,
  createClient: createClient
};
