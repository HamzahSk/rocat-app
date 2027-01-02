package app.rocat.scripting.api

/**
 * The auto-injected **settings bridge** (Tahap 35). `The script engines` evaluates
 * this into the scope *after* the core wrapper whenever the host supplies a
 * [ScriptSettingsBridge], exposing the ergonomic `RoCat.settings` object:
 *
 * - `RoCat.settings` — a typed snapshot of the script's persisted settings; direct
 *   property access (`RoCat.settings.username`), `get(key)`, `getAll()`.
 * - `RoCat.settings.set(key, value)` — persists a value and fires registered
 *   `onSettingsChanged` callbacks within the current execution.
 * - `RoCat.settings.setTemp(key, value)` / `getTemp(key)` — per-session storage.
 * - `RoCat.onSettingsChanged(fn)` — registers a callback for in-scope setting changes.
 * - `RoCat.saveHistory(key, value)` / `RoCat.clearHistory(key)` — input history.
 * - `RoCat.openSettings()` — asks the host to open this script's settings page.
 *
 * Written in ES5 (Rhino 1.7.15-safe). Every bridge call is guarded so a missing
 * bridge (plain executions) degrades gracefully.
 */
const val RO_CAT_SETTINGS_WRAPPER_JS: String = """
(function () {
    var base = {};
    try { base = JSON.parse(__rocatSettingsJson__ || "{}") || {}; } catch (e) { base = {}; }
    var callbacks = [];

    function bridge() {
        if (typeof __rocatSettingsBridge__ === "undefined") return null;
        return __rocatSettingsBridge__;
    }

    function fireChanged() {
        for (var i = 0; i < callbacks.length; i++) {
            try { callbacks[i](RoCat.settings); } catch (e) { /* listener errors are isolated */ }
        }
    }

    base.get = function (k) { return base[k]; };
    base.getAll = function () { return base; };
    base.set = function (k, v) {
        if (k === null || k === undefined) return;
        if (v !== undefined) base[k] = v;
        var b = bridge();
        if (b) { try { b.setValue(String(k), String(v)); } catch (e) {} }
        fireChanged();
    };
    base.setTemp = function (k, v) {
        var b = bridge();
        if (b) { try { b.setTemp(String(k), String(v)); } catch (e) {} }
    };
    base.getTemp = function (k) {
        var b = bridge();
        if (!b) return null;
        try { return b.getTemp(String(k)); } catch (e) { return null; }
    };

    RoCat.settings = base;
    RoCat.storage = {
        set: function (key, value) { var b = bridge(); if (b) { try { b.storageSet(String(key), String(value)); } catch (e) {} } },
        get: function (key) { var b = bridge(); if (!b) return null; try { return b.storageGet(String(key)); } catch (e) { return null; } },
        remove: function (key) { var b = bridge(); if (b) { try { b.storageRemove(String(key)); } catch (e) {} } },
        clear: function () { var b = bridge(); if (b) { try { b.storageClear(); } catch (e) {} } }
    };
    // Encrypted-at-rest twin of RoCat.storage (host: Android Keystore
    // AES-GCM, per script). get() returns null when absent or tampered.
    RoCat.secureStorage = {
        set: function (key, value) { var b = bridge(); if (b && b.secureSet) { try { b.secureSet(String(key), String(value)); } catch (e) {} } },
        get: function (key) { var b = bridge(); if (!b || !b.secureGet) return null; try { var v = b.secureGet(String(key)); return (v === undefined) ? null : v; } catch (e) { return null; } },
        remove: function (key) { var b = bridge(); if (b && b.secureRemove) { try { b.secureRemove(String(key)); } catch (e) {} } },
        clear: function () { var b = bridge(); if (b && b.secureClear) { try { b.secureClear(); } catch (e) {} } }
    };
    RoCat.onSettingsChanged = function (fn) {
        if (typeof fn === "function") callbacks.push(fn);
    };
    RoCat.saveHistory = function (key, value) {
        var b = bridge();
        if (b) { try { b.saveHistory(String(key), String(value)); } catch (e) {} }
    };
    RoCat.clearHistory = function (key) {
        var b = bridge();
        if (b) { try { b.clearHistory(String(key)); } catch (e) {} }
    };
    RoCat.diagnostic = function (tag, event) {
        var b = bridge();
        if (b && b.diagnostic) {
            try { b.diagnostic(String(tag || "Script"), JSON.stringify(event || {})); } catch (e) {}
        }
    };
    RoCat.openSettings = function () {
        var b = bridge();
        if (b) { try { b.openSettings(); } catch (e) {} }
    };
})();
"""

