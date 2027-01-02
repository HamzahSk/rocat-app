// ==UserScript==
// @name         XVideos Scraper
// @version      2.0.0
// @description  Cari dan putar video (HLS varian terbaik / MP4) dengan API
//               Tahap 22: RoCat.render, RoCat.safeParseJson, addAlert,
//               addBadgeGroup, addJsonLog, plus fallback headless WebView
//               (RoCatPage) bila player di-generate JavaScript.
//               Fixture untuk FixedTestscrapeScraperTest.
// @author       RoCat AI
// @category     Video
// @match        https://www.xvideos.com/*
// ==/UserScript==
//
// Alur kanvas: onLaunch -> doSearch -> openDetail -> openVideo.
// Gaya Rhino 1.7.15 sinkron (ES5): tanpa async/await, class, optional
// chaining, atau spread. fetch() sinkron, parsing DOM lewat RoCatDOM.

var BASE = "https://www.xvideos.com";

// Item yang sedang dibuka di detail; tombol "Putar Video" memanggil
// openVideo dengan objek input, jadi URL-nya diambil dari state ini.
// (Tile grid / pemanggil lain tetap bisa mengirim payload JSON string.)
var CURRENT_VIDEO = null;

// ---------------------------------------------------------------------------
// Utilitas
// ---------------------------------------------------------------------------

function trimText(s) {
    return String(s === null || s === undefined ? "" : s).replace(/^\s+|\s+$/g, "");
}

function absoluteUrl(url) {
    var u = trimText(url);
    if (u === "") return "";
    if (/^https?:\/\//i.test(u)) return u;
    if (/^\/\//.test(u)) return "https:" + u;
    if (u.charAt(0) === "/") return BASE + u;
    return BASE + "/" + u;
}

/** Judul kartu dibersihkan dari tag kurung siku, mis. "Sample [4K] Title". */
function cleanTitle(title) {
    return trimText(String(title || "").replace(/\[[^\]]*\]/g, " ").replace(/\s+/g, " "));
}

/**
 * Normalisasi payload handler: menerima JSON string (tile grid), objek
 * langsung, atau objek input tombol (tanpa url -> pakai CURRENT_VIDEO).
 * Mengembalikan {} untuk payload rusak, tidak pernah throw.
 */
function parsePayload(payload) {
    if (payload !== null && typeof payload === "object") {
        if (payload.url) return payload;
        return CURRENT_VIDEO || {};
    }
    var item = RoCat.safeParseJson(payload, {});
    return item && typeof item === "object" ? item : {};
}

// ---------------------------------------------------------------------------
// HLS: pilih varian VALID terbaik dari master playlist
// ---------------------------------------------------------------------------

function parseHlsVariants(playlist, masterUrl) {
    var lines = String(playlist || "").split(/\r?\n/);
    var variants = [];
    for (var i = 0; i < lines.length; i++) {
        var line = trimText(lines[i]);
        if (line.indexOf("#EXT-X-STREAM-INF") !== 0) continue;
        var uri = "";
        for (var j = i + 1; j < lines.length; j++) {
            var next = trimText(lines[j]);
            if (next === "") continue;
            if (next.charAt(0) === "#") break; // tanpa URI -> varian malformed
            uri = next;
            break;
        }
        if (uri === "") continue;
        var bw = line.match(/BANDWIDTH=(\d+)/i);
        var res = line.match(/RESOLUTION=(\d+)x(\d+)/i);
        variants.push({
            url: resolvePlaylistUri(uri, masterUrl),
            bandwidth: bw ? parseInt(bw[1], 10) : 0,
            height: res ? parseInt(res[2], 10) : 0
        });
    }
    return variants;
}

function resolvePlaylistUri(uri, masterUrl) {
    if (/^https?:\/\//i.test(uri)) return uri;
    if (/^\/\//.test(uri)) return "https:" + uri;
    var base = String(masterUrl || "");
    if (uri.charAt(0) === "/") {
        var origin = base.match(/^(https?:\/\/[^\/]+)/i);
        return (origin ? origin[1] : BASE) + uri;
    }
    var slash = base.lastIndexOf("/");
    return (slash >= 0 ? base.substring(0, slash + 1) : BASE + "/") + uri;
}

/**
 * Fetch master playlist dan kembalikan {url, height} varian terbaik
 * (bandwidth terbesar). Bila playlist tidak memuat varian valid — misalnya
 * master itu sendiri yang harus diputar — URL master dikembalikan apa adanya.
 */
function resolveHlsStream(masterUrl) {
    var best = null;
    try {
        var res = fetch(masterUrl, "GET", {}, null);
        if (res && res.ok) {
            var variants = parseHlsVariants(res.text(), masterUrl);
            for (var i = 0; i < variants.length; i++) {
                var v = variants[i];
                if (best === null || v.bandwidth > best.bandwidth ||
                        (v.bandwidth === best.bandwidth && v.height > best.height)) {
                    best = v;
                }
            }
        }
    } catch (e) {
        best = null;
    }
    return best || { url: masterUrl, height: 0 };
}

// ---------------------------------------------------------------------------
// Ekstraksi sumber video (html5player)
// ---------------------------------------------------------------------------

function setterUrl(text, setterName) {
    var re = new RegExp(setterName + "\\s*\\(\\s*['\"]([^'\"]+)['\"]");
    var m = String(text || "").match(re);
    return m ? trimText(m[1]) : "";
}

/**
 * Baca URL player dari HTML statis. Konten <script> adalah CDATA di Jsoup
 * (text() kosong), jadi kode JS dibaca lewat innerHtml wrapper RoCatDOM;
 * body mentah dipakai sebagai cadangan.
 */
function extractSources(html) {
    var scriptText = "";
    try {
        var scripts = RoCatDOM.parse(html).find("script");
        for (var i = 0; i < scripts.length; i++) {
            scriptText += "\n" + scripts[i].innerHtml;
        }
    } catch (e) {
        scriptText = "";
    }
    var haystack = scriptText.indexOf("setVideo") >= 0 ? scriptText : String(html || "");
    var low = setterUrl(haystack, "setVideoUrlLow");
    var high = setterUrl(haystack, "setVideoUrlHigh");
    var hls = setterUrl(haystack, "setVideoHLS");
    return sourcesFromUrls(low, high, hls);
}

function sourcesFromUrls(low, high, hls) {
    var sources = [];
    if (hls) sources.push({ quality: "HLS", url: hls });
    if (high) sources.push({ quality: "High", url: high });
    if (low) sources.push({ quality: "Low", url: low });
    return sources;
}

/**
 * Fallback interaktif: player di-generate JavaScript sehingga tidak terlihat
 * fetch()+Jsoup. Buka halaman di WebView headless (RoCatPage), evaluasi JS
 * yang memanen panggilan setter html5player dari DOM hasil render, lalu
 * selalu tutup WebView-nya. Mengembalikan [] bila bridge tidak tersedia
 * atau ekstraksi gagal — tidak pernah throw.
 */
function extractSourcesHeadless(url) {
    if (typeof RoCatPage === "undefined" || RoCatPage === null) return [];
    RoCatUI.addAlert(
        "Player tidak ditemukan di HTML statis, mencoba mode interaktif via WebView headless...",
        "warning");
    var sources = [];
    try {
        if (RoCatPage.open(url, 30000)) {
            var js = "(function(){var h=document.documentElement.innerHTML;" +
                "function m(n){var i=h.indexOf(n);if(i<0)return '';" +
                "var q=h.indexOf(String.fromCharCode(39),i);" +
                "if(q<0)q=h.indexOf(String.fromCharCode(34),i);if(q<0)return '';" +
                "var e=h.indexOf(h.charAt(q),q+1);return e<0?'':h.substring(q+1,e);}" +
                "return JSON.stringify({low:m('setVideoUrlLow')," +
                "high:m('setVideoUrlHigh'),hls:m('setVideoHLS')});})()";
            var raw = RoCatPage.evaluate(js);
            // Bridge bisa mengembalikan objek hasil parse atau string JSON.
            var data = typeof raw === "string" ? RoCat.safeParseJson(raw, {}) : (raw || {});
            if (data && typeof data === "object") {
                sources = sourcesFromUrls(
                    trimText(data.low), trimText(data.high), trimText(data.hls));
            }
        }
    } catch (e) {
        RoCatUI.log("Ekstraksi headless gagal: " + e.message);
        sources = [];
    } finally {
        try { RoCatPage.close(); } catch (e2) { /* WebView sudah tertutup */ }
    }
    return sources;
}

/** Tampilkan kartu debug JSON + kartu video untuk sumber terpilih. */
function presentSources(sources, title, modeLabel) {
    RoCatUI.addJsonLog(
        JSON.stringify({ title: title, mode: modeLabel, sources: sources }),
        modeLabel, true);
    var hls = null;
    var mp4 = null;
    for (var i = 0; i < sources.length; i++) {
        if (sources[i].quality === "HLS" && hls === null) hls = sources[i];
        if (sources[i].quality !== "HLS" && mp4 === null) mp4 = sources[i];
    }
    if (hls !== null) {
        var stream = resolveHlsStream(hls.url);
        var quality = stream.height > 0 ? " " + stream.height + "p" : "";
        RoCatUI.addVideo(stream.url, title + " (HLS" + quality + ")", true, true);
        RoCatUI.addAlert("Stream HLS siap diputar" + quality + ".", "success");
        return true;
    }
    if (mp4 !== null) {
        RoCatUI.addVideo(mp4.url, title + " (" + mp4.quality + ")", false, true);
        RoCatUI.addAlert("Video siap diputar (" + mp4.quality + ").", "success");
        return true;
    }
    return false;
}

// ---------------------------------------------------------------------------
// Parsing kartu katalog (home & hasil pencarian memakai markup yang sama)
// ---------------------------------------------------------------------------

function parseCards(html) {
    var root = RoCatDOM.parse(html);
    var blocks = root.find(".thumb-block");
    var items = [];
    var seen = {};
    for (var i = 0; i < blocks.length; i++) {
        var el = blocks[i];
        var href = el.attrOf(".thumb-under .title a", "href") || el.attrOf(".title a", "href") ||
            el.attrOf("a", "href");
        var url = absoluteUrl(href);
        if (url === "" || seen[url]) continue;
        var title = cleanTitle(el.textOf(".thumb-under .title a") || el.textOf(".title a"));
        if (title === "") continue;
        seen[url] = true;
        items.push({
            title: title,
            image: absoluteUrl(el.attrOf("img", "src") || el.attrOf("img", "data-src")),
            url: url
        });
    }
    return items;
}

function drawSearchForm(alertMessage) {
    var items = [
        { type: "clear" },
        { type: "input", id: "query", hint: "Cari video..." },
        { type: "button", label: "🔍 Cari", fn: "doSearch" }
    ];
    if (alertMessage) {
        items.push({ type: "alert", message: alertMessage, level: "info" });
    }
    RoCat.render(items);
}

// ---------------------------------------------------------------------------
// Lifecycle kanvas
// ---------------------------------------------------------------------------

function onLaunch() {
    try {
        drawSearchForm("Menampilkan video terbaru. Ketuk kartu untuk detail.");
        var res = fetch(BASE + "/", "GET", {}, null);
        if (!res || !res.ok) {
            RoCatUI.addAlert("Gagal memuat home (" + (res ? res.status : 0) + ").", "error");
            return;
        }
        var items = parseCards(res.text());
        if (items.length === 0) {
            RoCatUI.addAlert("Tidak ada kartu di home — gunakan pencarian di atas.", "warning");
            return;
        }
        RoCatUI.addGrid(3, JSON.stringify(items), "openDetail");
    } catch (e) {
        RoCatUI.log("onLaunch gagal: " + e.message);
    }
}

function doSearch(inputs) {
    try {
        var q = trimText(inputs && inputs.query);
        if (q === "") {
            drawSearchForm(null);
            RoCatUI.addAlert("Masukkan kata kunci pencarian.", "warning");
            return;
        }
        drawSearchForm("Hasil pencarian untuk \"" + q + "\"");
        var res = fetch(BASE + "/?k=" + encodeURIComponent(q), "GET", {}, null);
        if (!res || !res.ok) {
            RoCatUI.addAlert("Pencarian gagal (" + (res ? res.status : 0) + ").", "error");
            return;
        }
        var items = parseCards(res.text());
        if (items.length === 0) {
            RoCatUI.addAlert("Tidak ada hasil untuk \"" + q + "\".", "info");
            return;
        }
        RoCatUI.addGrid(3, JSON.stringify(items), "openDetail");
    } catch (e) {
        RoCatUI.log("doSearch gagal: " + e.message);
    }
}

function openDetail(payload) {
    try {
        var item = parsePayload(payload);
        if (!item || !item.url) {
            RoCatUI.addAlert("Item grid tidak valid.", "error");
            return;
        }
        RoCatUI.clear();
        RoCatUI.addButton("← Kembali", "onLaunch");

        var res = fetch(item.url, "GET", {}, null);
        if (!res || !res.ok) {
            RoCatUI.addAlert("Detail gagal dimuat (" + (res ? res.status : 0) + ").", "error");
            return;
        }
        var doc = RoCatDOM.parse(res.text());
        var title = cleanTitle(doc.attrOf('meta[property="og:title"]', "content") ||
            doc.textOf("h2.page-title") || item.title) || "Tanpa Judul";
        var cover = absoluteUrl(doc.attrOf('meta[property="og:image"]', "content") || item.image);
        if (cover !== "") RoCatUI.addImage(cover, title, true);

        var uploader = trimText(doc.textOf(".main-uploader .name"));
        if (uploader !== "") RoCatUI.log("Uploader: " + uploader);

        var keywords = doc.textsOf("a.is-keyword");
        var badges = [];
        for (var i = 0; i < keywords.length; i++) {
            var kw = trimText(keywords[i]);
            if (kw !== "" && badges.indexOf(kw) < 0) badges.push(kw);
        }
        if (badges.length > 0) {
            RoCat.render([{ type: "badges", badges: badges }]);
        }

        CURRENT_VIDEO = { url: item.url, title: title, image: cover };
        RoCatUI.addButton("▶️ Putar Video", "openVideo");
    } catch (e) {
        RoCatUI.log("openDetail gagal: " + e.message);
    }
}

function openVideo(payload) {
    try {
        var item = parsePayload(payload);
        if (!item || !item.url) {
            RoCatUI.addAlert("Payload video tidak valid.", "error");
            return;
        }
        RoCatUI.clear();
        RoCatUI.addButton("← Kembali", "onLaunch");

        var html = "";
        var res = fetch(item.url, "GET", {}, null);
        if (res && res.ok) html = res.text();

        var title = cleanTitle(item.title);
        if (title === "" && html !== "") {
            title = cleanTitle(RoCatDOM.selectAttr(html, 'meta[property="og:title"]', "content"));
        }
        if (title === "") title = "Video";
        RoCatUI.log("Menyiapkan video: " + title);

        var sources = html !== "" ? extractSources(html) : [];
        if (sources.length > 0) {
            presentSources(sources, title, "Sumber Video");
            return;
        }

        // Player mungkin di-generate JavaScript: coba WebView headless.
        var headlessSources = extractSourcesHeadless(item.url);
        if (headlessSources.length > 0) {
            presentSources(headlessSources, title, "Mode Interaktif (WebView)");
            return;
        }
        RoCatUI.addAlert("Tidak ada sumber video yang bisa diekstrak dari halaman ini.", "error");
    } catch (e) {
        RoCatUI.addAlert("openVideo gagal: " + e.message, "error");
    }
}
