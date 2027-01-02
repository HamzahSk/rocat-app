package app.rocat.scripting.api

/**
 * Attaches `RoCat.tcp` / `RoCat.zlib` to the core wrapper's `RoCat` object.
 * Evaluated by both engines right after [RO_CAT_CORE_WRAPPER_JS] (the core
 * wrapper defines `RoCat`, so this cannot live in the QuickJS prelude, which
 * runs before it):
 *
 * - QuickJS: the prelude installs `__rocatNet` (`{ tcp, zlib }`) built on the
 *   async/sync host bindings; both objects are attached verbatim. The same
 *   implementations back `require("net")` / `require("zlib")`.
 * - Rhino: no Promise-based TCP (packages always run QuickJS, and
 *   single-file scripts may not use TCP at all), but the synchronous zlib
 *   bridge `__rocatZlibBridge__` is attached as `RoCat.zlib`, so legacy
 *   scripts get compression too. `RoCat.tcp` stays `undefined` there.
 *
 * Deliberately Rhino-1.7.15-safe ES5, like the other wrappers.
 */
const val RO_CAT_NET_WRAPPER_JS: String = """
(function () {
    if (typeof RoCat === "undefined" || RoCat === null) return;
    if (typeof __rocatNet !== "undefined" && __rocatNet) {
        RoCat.tcp = __rocatNet.tcp;
        RoCat.zlib = __rocatNet.zlib;
        return;
    }
    if (typeof __rocatZlibBridge__ !== "undefined" && __rocatZlibBridge__) {
        var bridge = __rocatZlibBridge__;
        RoCat.zlib = {
            zstdCompress: function (base64) { return bridge.zstdCompress(String(base64)); },
            zstdDecompress: function (base64) { return bridge.zstdDecompress(String(base64)); },
            inflate: function (base64) { return bridge.inflate(String(base64)); },
            deflate: function (base64) { return bridge.deflate(String(base64)); }
        };
    }
})();
"""
