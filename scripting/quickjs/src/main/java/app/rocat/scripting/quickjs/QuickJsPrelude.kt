package app.rocat.scripting.quickjs

/**
 * Prelude evaluated in every fresh QuickJS runtime before user code. It builds
 * every rich global (console, timers, fetch/fetchAsync, RoCatUI, RoCatDOM,
 * RoCatPage, Buffer, URL, require shims, ...) on top of two host bindings that
 * only exchange JSON strings: `__rocatHost(json) -> json` (synchronous) and
 * `__rocatHostAsync(json) -> Promise<json>`. Keeping the native surface that
 * small means no reflection bindings and no ProGuard keep rules for our code.
 *
 * Written without template literals so it can live in a Kotlin raw string.
 */
internal const val QUICKJS_PRELUDE_JS: String = """
(function () {
    "use strict";
    var hostSync = globalThis.__rocatHost;
    var hostAsync = globalThis.__rocatHostAsync;
    var config = {};
    try { config = JSON.parse(globalThis.__rocatConfigJson || "{}") || {}; } catch (e) { config = {}; }

    function unwrap(raw) {
        var res = JSON.parse(raw);
        if (res && res.__error) throw new Error(String(res.__error));
        return res ? res.value : null;
    }
    function call(op, payload) {
        return unwrap(hostSync(JSON.stringify({ op: op, payload: payload || {} })));
    }
    function callAsync(op, payload) {
        return hostAsync(JSON.stringify({ op: op, payload: payload || {} })).then(unwrap);
    }
    globalThis.__rocatCall = call;
    globalThis.__rocatCallAsync = callAsync;

    // ---------------- console ----------------
    function formatArg(a) {
        if (typeof a === "string") return a;
        if (a instanceof Error) return a.stack || (a.name + ": " + a.message);
        if (a === undefined) return "undefined";
        try {
            var s = JSON.stringify(a);
            return s === undefined ? String(a) : s;
        } catch (e) { return String(a); }
    }
    function formatArgs(args) {
        var parts = [];
        for (var i = 0; i < args.length; i++) parts.push(formatArg(args[i]));
        return parts.join(" ");
    }
    function makeConsole(level) {
        return function () {
            try { call("console", { level: level, text: formatArgs(arguments) }); } catch (e) {}
        };
    }
    globalThis.console = {
        log: makeConsole("log"),
        info: makeConsole("info"),
        debug: makeConsole("debug"),
        warn: makeConsole("warn"),
        error: makeConsole("error")
    };

    // ---------------- timers ----------------
    var timerSeq = 0;
    var timers = new Map();
    function schedule(id, entry, ms) {
        callAsync("delay", { ms: ms, id: id }).then(function () {
            if (entry.cleared) return;
            try { entry.cb.apply(null, entry.args); }
            catch (e) { globalThis.console.error(e); }
            if (entry.interval !== null && !entry.cleared) {
                schedule(id, entry, entry.interval);
            } else if (entry.interval === null) {
                timers.delete(id);
            }
        }).catch(function () { /* cancelled delay */ });
    }
    function setTimer(cb, ms, interval, args) {
        if (typeof cb !== "function") throw new TypeError("timer callback must be a function");
        var delay = Math.max(0, Number(ms) || 0);
        var id = ++timerSeq;
        var entry = { cb: cb, args: args, interval: interval === null ? null : delay, cleared: false };
        timers.set(id, entry);
        schedule(id, entry, delay);
        return id;
    }
    function clearTimer(id) {
        var entry = timers.get(id);
        if (entry) {
            entry.cleared = true;
            timers.delete(id);
            try { call("cancelDelay", { id: id }); } catch (e) {}
        }
    }
    globalThis.setTimeout = function (cb, ms) {
        return setTimer(cb, ms, null, Array.prototype.slice.call(arguments, 2));
    };
    globalThis.setInterval = function (cb, ms) {
        return setTimer(cb, ms, Math.max(1, Number(ms) || 0), Array.prototype.slice.call(arguments, 2));
    };
    globalThis.clearTimeout = clearTimer;
    globalThis.clearInterval = clearTimer;
    globalThis.setImmediate = function (cb) {
        return setTimer(cb, 0, null, Array.prototype.slice.call(arguments, 1));
    };
    globalThis.clearImmediate = clearTimer;
    if (typeof globalThis.queueMicrotask !== "function") {
        globalThis.queueMicrotask = function (cb) { Promise.resolve().then(cb); };
    }
    globalThis.__rocatClearAllTimers = function () {
        var ids = Array.from(timers.keys());
        for (var i = 0; i < ids.length; i++) clearTimer(ids[i]);
    };

    // ---------------- fetch (sync compat + async) ----------------
    function normalizeHeaders(h) {
        var out = {};
        if (!h) return out;
        if (Array.isArray(h)) {
            h.forEach(function (pair) {
                if (pair && pair.length >= 2) out[String(pair[0])] = String(pair[1]);
            });
            return out;
        }
        if (typeof h.forEach === "function" && typeof h.get === "function") {
            h.forEach(function (v, k) { out[String(k)] = String(v); });
            return out;
        }
        Object.keys(h).forEach(function (k) {
            if (h[k] !== null && h[k] !== undefined) out[k] = String(h[k]);
        });
        return out;
    }
    function normalizeFetchArgs(url, options, headersArg, bodyArg) {
        var method = "GET";
        var headers = {};
        var body = null;
        var timeoutMs = null;
        if (typeof options === "string") {
            method = options;
        } else if (options && typeof options === "object") {
            if (options.method) method = String(options.method);
            headers = normalizeHeaders(options.headers);
            if (options.body !== null && options.body !== undefined) body = options.body;
            if (options.timeoutMs !== null && options.timeoutMs !== undefined) {
                var t = Math.trunc(Number(options.timeoutMs));
                if (isFinite(t) && t > 0) timeoutMs = t;
            }
        }
        if (headersArg && typeof headersArg === "object") headers = normalizeHeaders(headersArg);
        if (bodyArg !== null && bodyArg !== undefined) body = bodyArg;
        if (body !== null && typeof body !== "string") {
            body = JSON.stringify(body);
            var hasContentType = Object.keys(headers).some(function (k) {
                return k.toLowerCase() === "content-type";
            });
            if (!hasContentType) headers["Content-Type"] = "application/json; charset=utf-8";
        }
        return { url: String(url), method: method, headers: headers, body: body, timeoutMs: timeoutMs };
    }
    function makeResponse(result, url) {
        var body = result && result.body !== null && result.body !== undefined ? String(result.body) : "";
        return {
            status: result ? result.status : 0,
            statusText: result ? (result.statusText || "") : "",
            ok: result ? !!result.ok : false,
            url: url,
            body: body,
            error: result ? (result.error || null) : "no result",
            headers: result && result.headers ? result.headers : {},
            text: function () { return body; },
            json: function () {
                if (!body || !body.trim()) throw new Error("Empty response body cannot be parsed as JSON");
                return JSON.parse(body);
            }
        };
    }
    // Synchronous, Rhino-compatible: returns the Response object directly.
    globalThis.fetch = function (url, options, headers, body) {
        var req = normalizeFetchArgs(url, options, headers, body);
        return makeResponse(call("fetch", req), req.url);
    };
    // Promise-based variant for modern scripts; same Response shape.
    globalThis.fetchAsync = function (url, options, headers, body) {
        var req = normalizeFetchArgs(url, options, headers, body);
        return callAsync("fetch", req).then(function (result) { return makeResponse(result, req.url); });
    };

    // ---------------- base64 / text codecs ----------------
    var B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    function bytesToBase64(bytes) {
        var out = "";
        for (var i = 0; i < bytes.length; i += 3) {
            var a = bytes[i];
            var b = i + 1 < bytes.length ? bytes[i + 1] : 0;
            var c = i + 2 < bytes.length ? bytes[i + 2] : 0;
            out += B64[a >> 2];
            out += B64[((a & 3) << 4) | (b >> 4)];
            out += i + 1 < bytes.length ? B64[((b & 15) << 2) | (c >> 6)] : "=";
            out += i + 2 < bytes.length ? B64[c & 63] : "=";
        }
        return out;
    }
    function base64ToBytes(str) {
        var clean = String(str).replace(/[^A-Za-z0-9+/=]/g, "");
        var bytes = [];
        for (var i = 0; i < clean.length; i += 4) {
            var a = B64.indexOf(clean[i]);
            var b = B64.indexOf(clean[i + 1] || "A");
            var c = clean[i + 2] === "=" || clean[i + 2] === undefined ? -1 : B64.indexOf(clean[i + 2]);
            var d = clean[i + 3] === "=" || clean[i + 3] === undefined ? -1 : B64.indexOf(clean[i + 3]);
            bytes.push(((a << 2) | (b >> 4)) & 255);
            if (c >= 0) bytes.push((((b & 15) << 4) | (c >> 2)) & 255);
            if (d >= 0) bytes.push((((c & 3) << 6) | d) & 255);
        }
        return new Uint8Array(bytes);
    }
    function utf8Encode(str) {
        var esc = encodeURIComponent(String(str));
        var bytes = [];
        for (var i = 0; i < esc.length; i++) {
            if (esc[i] === "%") {
                bytes.push(parseInt(esc.substr(i + 1, 2), 16));
                i += 2;
            } else {
                bytes.push(esc.charCodeAt(i));
            }
        }
        return new Uint8Array(bytes);
    }
    function utf8Decode(bytes) {
        var esc = "";
        for (var i = 0; i < bytes.length; i++) {
            var hex = bytes[i].toString(16);
            esc += "%" + (hex.length === 1 ? "0" : "") + hex;
        }
        try { return decodeURIComponent(esc); }
        catch (e) {
            var out = "";
            for (var j = 0; j < bytes.length; j++) out += String.fromCharCode(bytes[j]);
            return out;
        }
    }
    globalThis.btoa = function (str) {
        var bytes = new Uint8Array(String(str).length);
        for (var i = 0; i < bytes.length; i++) {
            var code = String(str).charCodeAt(i);
            if (code > 255) throw new Error("btoa: character out of range");
            bytes[i] = code;
        }
        return bytesToBase64(bytes);
    };
    globalThis.atob = function (str) {
        var bytes = base64ToBytes(str);
        var out = "";
        for (var i = 0; i < bytes.length; i++) out += String.fromCharCode(bytes[i]);
        return out;
    };
    globalThis.TextEncoder = class TextEncoder {
        encode(str) { return utf8Encode(str === undefined ? "" : str); }
    };
    globalThis.TextDecoder = class TextDecoder {
        constructor(label) { this.encoding = (label || "utf-8").toLowerCase(); }
        decode(input) {
            if (!input) return "";
            var bytes = input instanceof Uint8Array ? input : new Uint8Array(input.buffer || input);
            return utf8Decode(bytes);
        }
    };

    // ---------------- Buffer (Uint8Array-backed shim) ----------------
    function bytesToHex(bytes) {
        var out = "";
        for (var i = 0; i < bytes.length; i++) {
            var hex = bytes[i].toString(16);
            out += (hex.length === 1 ? "0" : "") + hex;
        }
        return out;
    }
    function hexToBytes(str) {
        var clean = String(str).replace(/[^0-9a-fA-F]/g, "");
        if (clean.length % 2 === 1) clean = clean.slice(0, -1);
        var bytes = new Uint8Array(clean.length / 2);
        for (var i = 0; i < bytes.length; i++) bytes[i] = parseInt(clean.substr(i * 2, 2), 16);
        return bytes;
    }
    function decorateBuffer(bytes) {
        bytes.toString = function (enc) {
            var e = (enc || "utf8").toLowerCase();
            if (e === "base64") return bytesToBase64(bytes);
            if (e === "hex") return bytesToHex(bytes);
            if (e === "latin1" || e === "binary") {
                var out = "";
                for (var i = 0; i < bytes.length; i++) out += String.fromCharCode(bytes[i]);
                return out;
            }
            return utf8Decode(bytes);
        };
        bytes.toJSON = function () { return { type: "Buffer", data: Array.from(bytes) }; };
        return bytes;
    }
    var BufferShim = {
        from: function (input, enc) {
            if (typeof input === "string") {
                var e = (enc || "utf8").toLowerCase();
                if (e === "base64") return decorateBuffer(base64ToBytes(input));
                if (e === "hex") return decorateBuffer(hexToBytes(input));
                if (e === "latin1" || e === "binary") {
                    var b = new Uint8Array(input.length);
                    for (var i = 0; i < input.length; i++) b[i] = input.charCodeAt(i) & 255;
                    return decorateBuffer(b);
                }
                return decorateBuffer(utf8Encode(input));
            }
            if (input instanceof Uint8Array) return decorateBuffer(new Uint8Array(input));
            if (Array.isArray(input)) return decorateBuffer(new Uint8Array(input));
            if (input && typeof input === "object" && input.type === "Buffer" && Array.isArray(input.data)) {
                return decorateBuffer(new Uint8Array(input.data));
            }
            if (input instanceof ArrayBuffer) return decorateBuffer(new Uint8Array(input));
            throw new TypeError("Buffer.from: unsupported input");
        },
        alloc: function (size, fill) {
            var b = new Uint8Array(Math.max(0, Number(size) || 0));
            if (fill !== undefined) b.fill(typeof fill === "number" ? fill : 0);
            return decorateBuffer(b);
        },
        concat: function (list) {
            var total = 0;
            list.forEach(function (b) { total += b.length; });
            var out = new Uint8Array(total);
            var offset = 0;
            list.forEach(function (b) { out.set(b, offset); offset += b.length; });
            return decorateBuffer(out);
        },
        isBuffer: function (v) { return v instanceof Uint8Array && typeof v.toJSON === "function"; },
        byteLength: function (str, enc) { return BufferShim.from(String(str), enc).length; }
    };
    globalThis.Buffer = BufferShim;

    // ---------------- URL / URLSearchParams ----------------
    globalThis.URLSearchParams = class URLSearchParams {
        constructor(init) {
            this._pairs = [];
            if (!init) return;
            if (typeof init === "string") {
                var s = init.charAt(0) === "?" ? init.slice(1) : init;
                if (!s) return;
                var self = this;
                s.split("&").forEach(function (part) {
                    if (!part) return;
                    var eq = part.indexOf("=");
                    var k = eq >= 0 ? part.slice(0, eq) : part;
                    var v = eq >= 0 ? part.slice(eq + 1) : "";
                    self._pairs.push([decodeURIComponent(k.replace(/\+/g, " ")), decodeURIComponent(v.replace(/\+/g, " "))]);
                });
            } else if (Array.isArray(init)) {
                var self2 = this;
                init.forEach(function (p) { self2._pairs.push([String(p[0]), String(p[1])]); });
            } else if (typeof init === "object") {
                var self3 = this;
                Object.keys(init).forEach(function (k) { self3._pairs.push([k, String(init[k])]); });
            }
        }
        get(name) {
            for (var i = 0; i < this._pairs.length; i++) if (this._pairs[i][0] === name) return this._pairs[i][1];
            return null;
        }
        getAll(name) {
            return this._pairs.filter(function (p) { return p[0] === name; }).map(function (p) { return p[1]; });
        }
        has(name) { return this.get(name) !== null; }
        set(name, value) {
            this.delete(name);
            this._pairs.push([String(name), String(value)]);
        }
        append(name, value) { this._pairs.push([String(name), String(value)]); }
        delete(name) {
            this._pairs = this._pairs.filter(function (p) { return p[0] !== name; });
        }
        forEach(cb) { this._pairs.forEach(function (p) { cb(p[1], p[0]); }); }
        entries() { return this._pairs.map(function (p) { return [p[0], p[1]]; })[Symbol.iterator](); }
        keys() { return this._pairs.map(function (p) { return p[0]; })[Symbol.iterator](); }
        values() { return this._pairs.map(function (p) { return p[1]; })[Symbol.iterator](); }
        toString() {
            return this._pairs.map(function (p) {
                return encodeURIComponent(p[0]) + "=" + encodeURIComponent(p[1]);
            }).join("&");
        }
    };
    globalThis.URL = class URL {
        constructor(url, base) {
            var raw = String(url);
            if (base && !/^[a-zA-Z][a-zA-Z0-9+.-]*:/.test(raw)) {
                var b = new URL(String(base));
                if (raw.indexOf("//") === 0) raw = b.protocol + raw;
                else if (raw.charAt(0) === "/") raw = b.origin + raw;
                else if (raw.charAt(0) === "?") raw = b.origin + b.pathname + raw;
                else if (raw.charAt(0) === "#") raw = b.origin + b.pathname + b.search + raw;
                else {
                    var dir = b.pathname.slice(0, b.pathname.lastIndexOf("/") + 1);
                    raw = b.origin + dir + raw;
                }
            }
            var m = /^([a-zA-Z][a-zA-Z0-9+.-]*:)?(\/\/([^/?#]*))?([^?#]*)(\?[^#]*)?(#.*)?$/.exec(raw);
            if (!m || !m[1]) throw new TypeError("Invalid URL: " + raw);
            this.protocol = m[1].toLowerCase();
            var authority = m[3] || "";
            var at = authority.lastIndexOf("@");
            var hostPort = at >= 0 ? authority.slice(at + 1) : authority;
            var colon = hostPort.lastIndexOf(":");
            if (colon > 0 && /^\d+$/.test(hostPort.slice(colon + 1))) {
                this.hostname = hostPort.slice(0, colon);
                this.port = hostPort.slice(colon + 1);
            } else {
                this.hostname = hostPort;
                this.port = "";
            }
            this.host = this.port ? this.hostname + ":" + this.port : this.hostname;
            this.pathname = m[4] || (authority ? "/" : "");
            this.search = m[5] || "";
            this.hash = m[6] || "";
            this.origin = authority ? this.protocol + "//" + this.host : "null";
            this.searchParams = new URLSearchParams(this.search);
            this.href = this.protocol + (authority ? "//" + this.host : "") +
                this.pathname + this.search + this.hash;
        }
        toString() { return this.href; }
        toJSON() { return this.href; }
    };

    // ---------------- RoCatUI ----------------
    function uiCall(method, payload) {
        try { return call("ui." + method, payload || {}); }
        catch (e) { return null; }
    }
    function jsonArg(v) {
        if (v === null || v === undefined) return "";
        if (typeof v === "string") return v;
        try { return JSON.stringify(v); } catch (e) { return String(v); }
    }
    function strArg(v, def) {
        if (v === null || v === undefined) return def || "";
        return String(v);
    }
    function boolArg(v, def) {
        if (typeof v === "boolean") return v;
        if (typeof v === "string") return v.toLowerCase() === "true" || v === "1";
        return !!def;
    }
    function numArg(v, def) {
        var n = Number(v);
        return isNaN(n) ? (def || 0) : n;
    }
    function nullableNum(v) {
        if (v === null || v === undefined) return null;
        var n = Number(v);
        return isNaN(n) ? null : n;
    }
    function stringArray(v) {
        if (Array.isArray(v)) return v.map(function (x) { return String(x).trim(); }).filter(function (x) { return x !== ""; });
        if (typeof v === "string") return v.split(",").map(function (x) { return x.trim(); }).filter(function (x) { return x !== ""; });
        return [];
    }
    if (config.hasUi) {
        globalThis.RoCatUI = {
            addInput: function (id, hint) { uiCall("addInput", { id: strArg(id), hint: strArg(hint) }); },
            addButton: function (label, fn, options) {
                // options: { variant, icon, width } or a variant string shorthand.
                var o = typeof options === "string" ? { variant: options }
                    : (options && typeof options === "object" ? options : {});
                uiCall("addButton", {
                    label: strArg(label), functionName: strArg(fn),
                    variant: strArg(o.variant), icon: strArg(o.icon), width: strArg(o.width)
                });
            },
            thumbnailPreview: function (url) { uiCall("thumbnailPreview", { url: strArg(url) }); },
            videoPreview: function (url) { uiCall("videoPreview", { url: strArg(url) }); },
            addImage: function (url, title, allowDownload, headers, seamless) {
                uiCall("addImage", {
                    url: strArg(url), title: strArg(title),
                    allowDownload: boolArg(allowDownload, true),
                    headers: normalizeHeaders(headers), seamless: boolArg(seamless, false)
                });
            },
            addVideo: function (url, title, isStreamHls, allowDownload, headers) {
                uiCall("addVideo", {
                    url: strArg(url), title: strArg(title),
                    isStreamHls: boolArg(isStreamHls, false),
                    allowDownload: boolArg(allowDownload, true),
                    headers: normalizeHeaders(headers)
                });
            },
            clear: function () { uiCall("clear", {}); },
            addGrid: function (columns, items, onClick, headers) {
                uiCall("addGrid", {
                    columns: Math.trunc(numArg(columns, 3)), itemsJson: jsonArg(items),
                    onClickFunction: strArg(onClick), headers: normalizeHeaders(headers)
                });
            },
            log: function (text) { uiCall("log", { text: strArg(text) }); },
            save: function (fileName, content, mimeType) {
                var v = uiCall("save", {
                    fileName: strArg(fileName), content: strArg(content),
                    mimeType: strArg(mimeType, "text/plain")
                });
                return v === null || v === undefined ? "" : String(v);
            },
            decodeBase64: function (input) {
                var v = uiCall("decodeBase64", { input: strArg(input) });
                return v === null || v === undefined ? "" : String(v);
            },
            addJsonLog: function (data, title, allowCopy) {
                uiCall("addJsonLog", { dataJson: jsonArg(data), title: strArg(title), allowCopy: boolArg(allowCopy, true) });
            },
            addHtmlPreview: function (html, title) {
                uiCall("addHtmlPreview", { htmlContent: strArg(html), title: strArg(title) });
            },
            addAudio: function (url, title, allowDownload, headers) {
                uiCall("addAudio", {
                    url: strArg(url), title: strArg(title),
                    allowDownload: boolArg(allowDownload, true), headers: normalizeHeaders(headers)
                });
            },
            addAlert: function (message, type) {
                uiCall("addAlert", { message: strArg(message), type: strArg(type, "info") });
            },
            addBadgeGroup: function (badges) { uiCall("addBadgeGroup", { badgesJson: jsonArg(badges) }); },
            addText: function (content, style) {
                uiCall("addText", { content: strArg(content), style: strArg(style, "body") });
            },
            addDivider: function (thickness, color) {
                uiCall("addDivider", { thickness: Math.trunc(numArg(thickness, 1)), color: strArg(color, "#cccccc") });
            },
            addCheckbox: function (id, label, checked) {
                uiCall("addCheckbox", { id: strArg(id), label: strArg(label), checked: boolArg(checked, false) });
            },
            addToggle: function (id, label, checked) {
                uiCall("addToggle", { id: strArg(id), label: strArg(label), checked: boolArg(checked, false) });
            },
            addDropdown: function (id, options, selected, label) {
                uiCall("addDropdown", {
                    id: strArg(id), options: stringArray(options),
                    selected: strArg(selected), label: strArg(label)
                });
            },
            addNumber: function (id, value, min, max, step, label) {
                uiCall("addNumber", {
                    id: strArg(id), value: nullableNum(value), min: nullableNum(min),
                    max: nullableNum(max), step: nullableNum(step), label: strArg(label)
                });
            },
            addColorPicker: function (id, color, label) {
                uiCall("addColorPicker", { id: strArg(id), color: strArg(color, "#000000"), label: strArg(label) });
            },
            addTextArea: function (id, hint, rows, value) {
                uiCall("addTextArea", {
                    id: strArg(id), hint: strArg(hint),
                    rows: Math.trunc(numArg(rows, 3)), value: strArg(value)
                });
            },
            addAutocomplete: function (id, hint, suggestions, historyKey, maxHistory, showHistory, showClearHistory, value) {
                uiCall("addAutocomplete", {
                    id: strArg(id), hint: strArg(hint), suggestions: stringArray(suggestions),
                    historyKey: strArg(historyKey), maxHistory: Math.trunc(numArg(maxHistory, 20)),
                    showHistory: boolArg(showHistory, true),
                    showClearHistory: boolArg(showClearHistory, true), value: strArg(value)
                });
            },
            addGroup: function (title, collapsed, children) {
                uiCall("addGroup", { title: strArg(title), collapsed: boolArg(collapsed, false), childrenJson: jsonArg(children) });
            },
            addLayout: function (layout, columns, padding, divider, children, flex, margin, spacing, align) {
                uiCall("addLayout", {
                    layout: strArg(layout, "column"), columns: Math.trunc(numArg(columns, 2)),
                    padding: Math.trunc(numArg(padding, 0)), divider: boolArg(divider, false),
                    childrenJson: jsonArg(children),
                    flex: flex === null || flex === undefined || Number(flex) <= 0 ? null : Math.trunc(Number(flex)),
                    margin: Math.trunc(numArg(margin, 16)), spacing: Math.trunc(numArg(spacing, 8)),
                    align: strArg(align, "start")
                });
            }
        };
    }

    // ---------------- RoCatDOM ----------------
    function wrapElement(desc) {
        if (!desc) return null;
        var id = desc.id;
        return {
            text: desc.text || "",
            html: desc.html || "",
            innerHtml: desc.innerHtml || "",
            attrs: desc.attrs || {},
            attr: function (name) { return call("dom.attr", { id: id, name: strArg(name) }); },
            has: function (sel) { return call("dom.has", { id: id, selector: strArg(sel) }); },
            contains: function (sel) { return call("dom.contains", { id: id, selector: strArg(sel) }); },
            find: function (sel) {
                return call("dom.find", { id: id, selector: strArg(sel) }).map(wrapElement);
            },
            textOf: function (sel) { return call("dom.textOf", { id: id, selector: strArg(sel) }); },
            attrOf: function (sel, name) {
                return call("dom.attrOf", { id: id, selector: strArg(sel), name: strArg(name) });
            },
            textsOf: function (sel) { return call("dom.textsOf", { id: id, selector: strArg(sel) }); },
            nextElement: function (sel) {
                var next = call("dom.nextElement", { id: id, selector: strArg(sel) });
                return next ? wrapElement(next) : null;
            }
        };
    }
    globalThis.RoCatDOM = {
        parse: function (html) { return wrapElement(call("dom.parse", { html: strArg(html) })); },
        select: function (html, sel) {
            return call("dom.select", { html: strArg(html), selector: strArg(sel) }).map(wrapElement);
        },
        selectText: function (html, sel) {
            return call("dom.selectText", { html: strArg(html), selector: strArg(sel) });
        },
        selectAttr: function (html, sel, attr) {
            return call("dom.selectAttr", { html: strArg(html), selector: strArg(sel), name: strArg(attr) });
        },
        selectHtml: function (html, sel) {
            return call("dom.selectHtml", { html: strArg(html), selector: strArg(sel) });
        },
        has: function (html, sel) {
            return call("dom.hasHtml", { html: strArg(html), selector: strArg(sel) });
        }
    };

    // ---------------- RoCatPage + serialized async page ----------------
    if (config.hasBrowser) {
        var pageCall = function (method, payload) { return call("page." + method, payload || {}); };
        globalThis.RoCatPage = {
            open: function (url, timeoutMs) {
                return pageCall("open", { url: strArg(url), timeoutMs: numArg(timeoutMs, 15000) });
            },
            type: function (sel, text) { return pageCall("type", { selector: strArg(sel), text: strArg(text) }); },
            click: function (sel) { return pageCall("click", { selector: strArg(sel) }); },
            waitForSelector: function (sel, timeoutMs) {
                return pageCall("waitForSelector", { selector: strArg(sel), timeoutMs: numArg(timeoutMs, 15000) });
            },
            interceptedResponse: function (pattern) {
                return pageCall("interceptedResponse", { urlPattern: strArg(pattern) });
            },
            evaluate: function (script) { return pageCall("evaluate", { script: strArg(script) }); },
            getHtml: function () { return pageCall("getHtml", {}); },
            close: function () { return pageCall("close", {}); },
            sleep: function (ms) { return pageCall("sleep", { ms: numArg(ms, 0) }); },
            url: function () { return pageCall("url", {}); },
            title: function () { return pageCall("title", {}); },
            goBack: function () { return pageCall("goBack", {}); },
            goForward: function () { return pageCall("goForward", {}); },
            reload: function () { return pageCall("reload", {}); },
            stop: function () { return pageCall("stop", {}); },
            waitForLoad: function (state, timeoutMs) {
                return pageCall("waitForLoad", { state: strArg(state, "load"), timeoutMs: numArg(timeoutMs, 15000) });
            },
            screenshot: function (path, quality) {
                return pageCall("screenshot", { path: strArg(path), quality: Math.trunc(numArg(quality, 80)) });
            },
            scrollTo: function (x, y) {
                return pageCall("scrollTo", { x: Math.trunc(numArg(x, 0)), y: Math.trunc(numArg(y, 0)) });
            },
            scrollBottom: function () { return pageCall("scrollBottom", {}); },
            getCookies: function () { return pageCall("getCookies", {}); },
            setCookie: function (json) { return pageCall("setCookie", { cookieJson: jsonArg(json) }); },
            clearCookies: function () { return pageCall("clearCookies", {}); },
            show: function () { return pageCall("show", {}); },
            hide: function () { return pageCall("hide", {}); },
            isVisible: function () { return pageCall("isVisible", {}); },
            waitForUser: function (timeoutMs) {
                return pageCall("waitForUser", { timeoutMs: numArg(timeoutMs, 300000) });
            },
            lastUserWaitOutcome: function () { return pageCall("lastUserWaitOutcome", {}); }
        };
        // Promise queue over the single WebView: concurrent async callers
        // (Promise.all) run their page operations strictly one at a time.
        var pageQueue = Promise.resolve();
        function queuedPage(targetName, method) {
            return function () {
                var args = Array.prototype.slice.call(arguments);
                var run = function () {
                    var target = globalThis[targetName];
                    if (!target || typeof target[method] !== "function") {
                        throw new Error(targetName + "." + method + " is not available");
                    }
                    return target[method].apply(target, args);
                };
                var result = pageQueue.then(run, run);
                pageQueue = result.catch(function () {});
                return result;
            };
        }
        var pageMethods = ["goto", "click", "fill", "type", "text", "content", "url", "title",
            "waitForSelector", "waitForLoad", "waitForTimeout", "evaluate", "screenshot",
            "scrollTo", "scrollBottom", "cookies", "setCookie", "clearCookies",
            "goBack", "goForward", "reload", "stop", "close",
            "show", "hide", "isVisible", "waitForUser", "lastUserWaitOutcome"];
        globalThis.pageAsync = {};
        pageMethods.forEach(function (method) {
            globalThis.pageAsync[method] = queuedPage("page", method);
        });
        globalThis.RoCatPageAsync = {};
        Object.keys(globalThis.RoCatPage).forEach(function (method) {
            globalThis.RoCatPageAsync[method] = queuedPage("RoCatPage", method);
        });
    }

    // ---------------- settings bridge globals ----------------
    if (config.hasSettings) {
        globalThis.__rocatSettingsJson__ = config.settingsJson || "{}";
        var settingsCall = function (method, payload) {
            try { return call("settings." + method, payload || {}); }
            catch (e) { return null; }
        };
        globalThis.__rocatSettingsBridge__ = {
            setValue: function (k, v) { settingsCall("setValue", { key: strArg(k), value: strArg(v) }); },
            setTemp: function (k, v) { settingsCall("setTemp", { key: strArg(k), value: strArg(v) }); },
            getTemp: function (k) { return settingsCall("getTemp", { key: strArg(k) }); },
            saveHistory: function (k, v) { settingsCall("saveHistory", { key: strArg(k), value: strArg(v) }); },
            clearHistory: function (k) { settingsCall("clearHistory", { key: strArg(k) }); },
            storageSet: function (k, v) { settingsCall("storageSet", { key: strArg(k), value: strArg(v) }); },
            storageGet: function (k) { return settingsCall("storageGet", { key: strArg(k) }); },
            storageRemove: function (k) { settingsCall("storageRemove", { key: strArg(k) }); },
            storageClear: function () { settingsCall("storageClear", {}); },
            secureSet: function (k, v) { settingsCall("secureSet", { key: strArg(k), value: strArg(v) }); },
            secureGet: function (k) { return settingsCall("secureGet", { key: strArg(k) }); },
            secureRemove: function (k) { settingsCall("secureRemove", { key: strArg(k) }); },
            secureClear: function () { settingsCall("secureClear", {}); },
            openSettings: function () { settingsCall("openSettings", {}); },
            diagnostic: function (tag, json) { settingsCall("diagnostic", { tag: strArg(tag), json: strArg(json) }); }
        };
    }

    // ---------------- crypto ----------------
    function toBytes(input) {
        if (typeof input === "string") return utf8Encode(input);
        if (input instanceof Uint8Array) return input;
        if (Array.isArray(input)) return new Uint8Array(input);
        return utf8Encode(String(input));
    }
    function digestObject(kind, algorithm, keyBytes) {
        var chunks = [];
        return {
            update: function (data) { chunks.push(toBytes(data)); return this; },
            digest: function (enc) {
                var all = BufferShim.concat(chunks);
                var result = call("crypto." + kind, {
                    algorithm: String(algorithm),
                    dataBase64: bytesToBase64(all),
                    keyBase64: keyBytes ? bytesToBase64(keyBytes) : ""
                });
                var bytes = base64ToBytes(result);
                if (!enc) return decorateBuffer(bytes);
                return decorateBuffer(bytes).toString(enc);
            }
        };
    }
    var cryptoShim = {
        createHash: function (algorithm) { return digestObject("hash", algorithm, null); },
        createHmac: function (algorithm, key) { return digestObject("hmac", algorithm, toBytes(key)); },
        randomBytes: function (size, cb) {
            var bytes = base64ToBytes(call("crypto.randomBytes", { size: Math.trunc(numArg(size, 0)) }));
            var buf = decorateBuffer(bytes);
            if (typeof cb === "function") {
                queueMicrotask(function () { cb(null, buf); });
                return undefined;
            }
            return buf;
        },
        randomUUID: function () { return call("crypto.randomUUID", {}); },
        getRandomValues: function (array) {
            var bytes = base64ToBytes(call("crypto.randomBytes", { size: array.byteLength }));
            new Uint8Array(array.buffer, array.byteOffset, array.byteLength).set(bytes);
            return array;
        }
    };
    try { globalThis.crypto = cryptoShim; } catch (e) {
        try { Object.defineProperty(globalThis, "crypto", { value: cryptoShim, configurable: true }); } catch (e2) {}
    }

    // ---------------- process ----------------
    globalThis.process = {
        env: {},
        argv: [],
        platform: "android",
        versions: { rocat: "quickjs" },
        nextTick: function (cb) {
            var args = Array.prototype.slice.call(arguments, 1);
            queueMicrotask(function () { cb.apply(null, args); });
        },
        cwd: function () { return "/"; }
    };
    globalThis.global = globalThis;

    // ---------------- Node builtin shims (not a full Node runtime) ----------------
    var utilShim = {
        format: function () {
            var args = Array.prototype.slice.call(arguments);
            if (args.length === 0) return "";
            if (typeof args[0] !== "string") return formatArgs(args);
            var i = 1;
            var out = args[0].replace(/%[sdj%]/g, function (token) {
                if (token === "%%") return "%";
                if (i >= args.length) return token;
                var v = args[i++];
                if (token === "%d") return String(Number(v));
                if (token === "%j") {
                    try { return JSON.stringify(v); } catch (e) { return "[Circular]"; }
                }
                return String(v);
            });
            while (i < args.length) out += " " + formatArg(args[i++]);
            return out;
        },
        inspect: function (v) { return formatArg(v); },
        promisify: function (fn) {
            return function () {
                var args = Array.prototype.slice.call(arguments);
                var self = this;
                return new Promise(function (resolve, reject) {
                    args.push(function (err, value) {
                        if (err) reject(err); else resolve(value);
                    });
                    fn.apply(self, args);
                });
            };
        },
        deprecate: function (fn) { return fn; },
        types: { isPromise: function (v) { return !!v && typeof v.then === "function"; } }
    };
    function EventEmitterShim() { this._listeners = {}; }
    EventEmitterShim.prototype.on = function (event, cb) {
        (this._listeners[event] = this._listeners[event] || []).push(cb);
        return this;
    };
    EventEmitterShim.prototype.once = function (event, cb) {
        var self = this;
        var wrapper = function () {
            self.removeListener(event, wrapper);
            cb.apply(null, arguments);
        };
        return this.on(event, wrapper);
    };
    EventEmitterShim.prototype.emit = function (event) {
        var args = Array.prototype.slice.call(arguments, 1);
        var list = (this._listeners[event] || []).slice();
        list.forEach(function (cb) { cb.apply(null, args); });
        return list.length > 0;
    };
    EventEmitterShim.prototype.removeListener = function (event, cb) {
        var list = this._listeners[event] || [];
        this._listeners[event] = list.filter(function (f) { return f !== cb; });
        return this;
    };
    EventEmitterShim.prototype.removeAllListeners = function (event) {
        if (event) delete this._listeners[event]; else this._listeners = {};
        return this;
    };
    var pathShim = {
        join: function () {
            var parts = Array.prototype.slice.call(arguments).filter(function (p) { return p; });
            return parts.join("/").replace(/\/{2,}/g, "/");
        },
        basename: function (p, ext) {
            var base = String(p).split("/").filter(function (x) { return x; }).pop() || "";
            if (ext && base.slice(-ext.length) === ext) base = base.slice(0, -ext.length);
            return base;
        },
        dirname: function (p) {
            var s = String(p);
            var idx = s.lastIndexOf("/");
            return idx <= 0 ? "/" : s.slice(0, idx);
        },
        extname: function (p) {
            var base = pathShim.basename(p);
            var idx = base.lastIndexOf(".");
            return idx > 0 ? base.slice(idx) : "";
        },
        resolve: function () { return pathShim.join.apply(null, arguments); },
        sep: "/"
    };
    var querystringShim = {
        parse: function (str) {
            var params = new URLSearchParams(String(str));
            var out = {};
            params.forEach(function (v, k) { out[k] = v; });
            return out;
        },
        stringify: function (obj) { return new URLSearchParams(obj).toString(); }
    };
    var assertShim = function (value, message) {
        if (!value) throw new Error(message || "Assertion failed");
    };
    assertShim.ok = assertShim;
    assertShim.equal = function (a, b, message) {
        if (a != b) throw new Error(message || (String(a) + " != " + String(b)));
    };
    assertShim.strictEqual = function (a, b, message) {
        if (a !== b) throw new Error(message || (String(a) + " !== " + String(b)));
    };
    assertShim.deepStrictEqual = function (a, b, message) {
        if (JSON.stringify(a) !== JSON.stringify(b)) {
            throw new Error(message || "deepStrictEqual failed");
        }
    };

    function httpShim(defaultProtocol) {
        function request(options, cb) {
            var opts = {};
            if (typeof options === "string") {
                var u = new URL(options);
                opts = {
                    protocol: u.protocol, hostname: u.hostname, port: u.port,
                    path: u.pathname + u.search, method: "GET", headers: {}
                };
            } else {
                opts = options || {};
            }
            var protocol = opts.protocol || defaultProtocol;
            var host = opts.hostname || opts.host || "localhost";
            var port = opts.port ? ":" + opts.port : "";
            var path = opts.path || "/";
            var url = opts.href || (protocol + "//" + host + port + path);
            var chunks = [];
            var req = new EventEmitterShim();
            var ended = false;
            req.write = function (chunk) { chunks.push(String(chunk)); return true; };
            req.end = function (chunk, endCb) {
                if (typeof chunk === "function") { endCb = chunk; chunk = null; }
                if (chunk !== null && chunk !== undefined) chunks.push(String(chunk));
                if (ended) return req;
                ended = true;
                var body = chunks.length ? chunks.join("") : null;
                globalThis.fetchAsync(url, {
                    method: opts.method || "GET",
                    headers: opts.headers || {},
                    body: body
                }).then(function (res) {
                    var response = new EventEmitterShim();
                    response.statusCode = res.status;
                    response.statusMessage = res.statusText;
                    response.headers = res.headers;
                    response.setEncoding = function () {};
                    if (typeof cb === "function") cb(response);
                    queueMicrotask(function () {
                        if (res.body) response.emit("data", res.body);
                        response.emit("end");
                        if (typeof endCb === "function") endCb();
                    });
                }).catch(function (err) { req.emit("error", err); });
                return req;
            };
            req.abort = function () {};
            req.setHeader = function (name, value) {
                opts.headers = opts.headers || {};
                opts.headers[name] = value;
            };
            return req;
        }
        return {
            request: request,
            get: function (options, cb) {
                var req = request(options, cb);
                req.end();
                return req;
            }
        };
    }

    var builtins = {
        crypto: cryptoShim,
        buffer: { Buffer: BufferShim },
        url: { URL: globalThis.URL, URLSearchParams: globalThis.URLSearchParams },
        util: utilShim,
        http: httpShim("http:"),
        https: httpShim("https:"),
        events: { EventEmitter: EventEmitterShim },
        path: pathShim,
        querystring: querystringShim,
        assert: assertShim,
        timers: {
            setTimeout: globalThis.setTimeout,
            setInterval: globalThis.setInterval,
            clearTimeout: globalThis.clearTimeout,
            clearInterval: globalThis.clearInterval,
            setImmediate: globalThis.setImmediate
        },
        process: globalThis.process
    };
    // ---------------- require: builtins + relative package files ----------------
    // ZIP packages: require("./lib/x") / require("../x") resolves inside the
    // package (exact, .js, .mjs, .json, /index.js), reads through the host
    // "package.read" op, caches per run (same module = same exports object,
    // circular requires see partial exports like Node), and gives each module
    // its own module/exports/require/__dirname/__filename. JSON modules
    // return the parsed object. Builtin shims keep priority for bare names.
    // Path normalization mirrors PackagePaths in scripting/api.
    var hasPackage = !!config.hasPackage;
    var entryPath = typeof config.entryPath === "string" && config.entryPath
        ? config.entryPath : "main.js";
    function pkgDirname(p) {
        var i = p.lastIndexOf("/");
        return i < 0 ? "" : p.slice(0, i);
    }
    function pkgNormalize(path) {
        var raw = String(path).replace(/\\/g, "/").trim();
        if (!raw || raw.charAt(0) === "/") return null;
        var segments = [];
        var parts = raw.split("/");
        for (var i = 0; i < parts.length; i++) {
            var seg = parts[i];
            if (seg === "" || seg === ".") continue;
            if (seg === "..") {
                if (segments.length === 0) return null;
                segments.pop();
            } else {
                segments.push(seg);
            }
        }
        return segments.length ? segments.join("/") : null;
    }
    var pkgContentCache = {};
    function pkgRead(normalizedPath) {
        if (Object.prototype.hasOwnProperty.call(pkgContentCache, normalizedPath)) {
            return pkgContentCache[normalizedPath];
        }
        var result = call("package.read", { path: normalizedPath });
        var content = result ? String(result.content) : null;
        pkgContentCache[normalizedPath] = content;
        return content;
    }
    function pkgResolve(fromDir, specifier) {
        var joined = fromDir ? fromDir + "/" + specifier : specifier;
        var resolved = pkgNormalize(joined);
        if (resolved === null) {
            throw new Error(
                "require('" + specifier + "'): path escapes the script package"
            );
        }
        var candidates = [
            resolved,
            resolved + ".js",
            resolved + ".mjs",
            resolved + ".json",
            resolved + "/index.js"
        ];
        for (var i = 0; i < candidates.length; i++) {
            if (pkgRead(candidates[i]) !== null) return candidates[i];
        }
        throw new Error(
            "require('" + specifier + "'): module not found in script package (tried " +
            candidates.join(", ") + ")"
        );
    }
    var pkgModuleCache = {};
    function pkgLoad(resolvedPath) {
        if (Object.prototype.hasOwnProperty.call(pkgModuleCache, resolvedPath)) {
            return pkgModuleCache[resolvedPath].exports;
        }
        var content = pkgRead(resolvedPath);
        var module = { exports: {}, id: resolvedPath, filename: resolvedPath };
        // Cache before evaluating so circular requires see partial exports.
        pkgModuleCache[resolvedPath] = module;
        try {
            if (/\.json$/i.test(resolvedPath)) {
                try {
                    module.exports = JSON.parse(content);
                } catch (e) {
                    throw new Error(
                        "require('" + resolvedPath + "'): invalid JSON in package file: " + e.message
                    );
                }
            } else {
                var dirname = pkgDirname(resolvedPath);
                var wrapper = new Function(
                    "module", "exports", "require", "__dirname", "__filename",
                    content + "\n//# sourceURL=" + resolvedPath
                );
                wrapper.call(
                    module.exports, module, module.exports,
                    makeRequire(dirname), dirname || ".", resolvedPath
                );
            }
        } catch (e) {
            delete pkgModuleCache[resolvedPath];
            throw e;
        }
        return module.exports;
    }
    function isRelativeSpecifier(name) {
        return name === "." || name === ".." ||
            name.indexOf("./") === 0 || name.indexOf("../") === 0;
    }
    function makeRequire(fromDir) {
        return function (name) {
            var key = String(name).replace(/^node:/, "");
            if (Object.prototype.hasOwnProperty.call(builtins, key)) return builtins[key];
            if (isRelativeSpecifier(key) || key.charAt(0) === "/") {
                if (!hasPackage) {
                    throw new Error(
                        "require('" + name + "'): relative file modules need a ZIP " +
                        "script package; this script was imported as a single file"
                    );
                }
                if (key.charAt(0) === "/") {
                    throw new Error(
                        "require('" + name + "'): absolute paths are not allowed; " +
                        "use a relative path inside the package"
                    );
                }
                return pkgLoad(pkgResolve(fromDir, key));
            }
            throw new Error(
                "require('" + name + "'): module is not available in RoCat. Built-in shims: " +
                Object.keys(builtins).join(", ") +
                "; package files use relative paths like require('./lib/util')"
            );
        };
    }
    globalThis.require = makeRequire(pkgDirname(entryPath));
    globalThis.__filename = entryPath;
    globalThis.__dirname = pkgDirname(entryPath) || ".";
    globalThis.module = { exports: {} };
    globalThis.exports = globalThis.module.exports;

    // ---------------- entry-point plumbing ----------------
    function serializeResult(value, mode) {
        if (value === undefined) return mode === "invoke" ? "null" : "";
        if (typeof value === "string") {
            return mode === "execute" ? value : JSON.stringify(value);
        }
        try {
            var json = JSON.stringify(value);
            return json === undefined ? String(value) : json;
        } catch (e) {
            return String(value);
        }
    }
    globalThis.returns = function (value) {
        call("setResult", { value: serializeResult(value, "execute") });
    };
    globalThis.__rocatFinish = function (mainFn, args, mode) {
        return (async function () {
            try {
                var result = typeof mainFn === "function"
                    ? await mainFn.apply(null, args || [])
                    : undefined;
                if (typeof mainFn === "function") {
                    call("setResult", { value: serializeResult(result, mode || "execute") });
                }
            } catch (e) {
                call("setError", { value: String(e && e.message ? (e.name || "Error") + ": " + e.message + (e.stack ? "\n" + e.stack : "") : e) });
            } finally {
                globalThis.__rocatClearAllTimers();
                call("finish", {});
            }
        })();
    };
    globalThis.__rocatInvokeFn = function (fn, name, args, mode) {
        return (async function () {
            try {
                if (typeof fn !== "function") {
                    throw new Error("Script has no function named '" + name + "'");
                }
                var result = await fn.apply(null, args || []);
                call("setResult", { value: serializeResult(result, mode || "invoke") });
            } catch (e) {
                call("setError", { value: String(e && e.message ? (e.name || "Error") + ": " + e.message + (e.stack ? "\n" + e.stack : "") : e) });
            } finally {
                globalThis.__rocatClearAllTimers();
                call("finish", {});
            }
        })();
    };
})();
"""
