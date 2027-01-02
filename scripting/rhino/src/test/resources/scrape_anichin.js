// ==UserScript==
// @name         Anichin Scraper
// @version      2.0.0
// @description  Cari, baca detail, dan streaming HLS (.m3u8) anime/donghua dari
//               Anichin via RoCatUI.addVideo. Fixture untuk AnichinScraperTest.
// @author       RoCat AI
// @category     Anime
// @match        https://anichin.cafe/*
// @match        https://anichin.stream/*
// ==/UserScript==
//
// Alur kanvas: onLaunch -> doSearch -> openDetail -> openEpisode.
// Gaya Rhino 1.7.15 sinkron (ES5): tanpa async/await, class, optional chaining,
// atau spread. fetch() sinkron, parsing DOM lewat RoCatDOM (Jsoup native).

var BASE = "https://anichin.cafe";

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

/**
 * Dekode Base64 -> string UTF-8. Utamakan bridge native
 * `RoCatUI.decodeBase64` (Tahap 20.1, jauh lebih cepat untuk blob iframe
 * besar); decoder JS murni hanya fallback bila bridge tidak tersedia.
 * Tidak pernah throw: input rusak menghasilkan "".
 */
function decodeBase64(input) {
    var raw = trimText(input);
    if (raw === "") return "";
    if (typeof RoCatUI !== "undefined" && RoCatUI !== null &&
            typeof RoCatUI.decodeBase64 === "function") {
        return RoCatUI.decodeBase64(raw);
    }
    try {
        var alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        var clean = raw.replace(/[^A-Za-z0-9+\/=]/g, "");
        var bytes = [];
        var buffer = 0;
        var bits = 0;
        for (var i = 0; i < clean.length; i++) {
            var ch = clean.charAt(i);
            if (ch === "=") break;
            var value = alphabet.indexOf(ch);
            if (value < 0) continue;
            buffer = (buffer << 6) | value;
            bits += 6;
            if (bits >= 8) {
                bits -= 8;
                bytes.push((buffer >> bits) & 0xff);
            }
        }
        // Bytes -> UTF-8 string.
        var out = "";
        for (var j = 0; j < bytes.length; j++) {
            var b = bytes[j];
            if (b < 0x80) {
                out += String.fromCharCode(b);
            } else if (b >= 0xc2 && b < 0xe0 && j + 1 < bytes.length) {
                out += String.fromCharCode(((b & 0x1f) << 6) | (bytes[++j] & 0x3f));
            } else if (b >= 0xe0 && b < 0xf0 && j + 2 < bytes.length) {
                out += String.fromCharCode(
                    ((b & 0x0f) << 12) | ((bytes[j + 1] & 0x3f) << 6) | (bytes[j + 2] & 0x3f));
                j += 2;
            } else if (b >= 0xf0 && j + 3 < bytes.length) {
                var cp = ((b & 0x07) << 18) | ((bytes[j + 1] & 0x3f) << 12) |
                    ((bytes[j + 2] & 0x3f) << 6) | (bytes[j + 3] & 0x3f);
                j += 3;
                cp -= 0x10000;
                out += String.fromCharCode(0xd800 + (cp >> 10), 0xdc00 + (cp & 0x3ff));
            }
        }
        return out;
    } catch (e) {
        return "";
    }
}

/** Ambil atribut src dari HTML iframe hasil dekode mirror. */
function iframeSrc(html) {
    var m = String(html || "").match(/<iframe[^>]*\ssrc\s*=\s*["']([^"']+)["']/i);
    return m ? trimText(m[1]) : "";
}

/**
 * Turunkan URL master playlist HLS dari URL embed anichin.stream
 * (mis. https://anichin.stream/?id=abc -> https://anichin.stream/hls/abc/master.m3u8).
 * Mengembalikan "" bila URL bukan server HLS yang dikenal.
 */
function hlsMasterUrl(embedUrl) {
    var u = trimText(embedUrl);
    if (u.indexOf("anichin.stream") < 0) return "";
    if (/\.m3u8(\?|$)/i.test(u)) return u;
    var idMatch = u.match(/[?&]id=([^&#]+)/);
    if (idMatch) {
        return "https://anichin.stream/hls/" + decodeURIComponent(idMatch[1]) + "/master.m3u8";
    }
    return "";
}

/**
 * Parse master playlist m3u8 menjadi daftar varian VALID:
 * entri #EXT-X-STREAM-INF hanya dihitung bila baris URI berikutnya ada
 * (varian terakhir yang malformed tanpa URI dibuang).
 */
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
            if (next.charAt(0) === "#") break; // tidak ada URI -> varian malformed
            uri = next;
            break;
        }
        if (uri === "") continue;
        var bw = line.match(/BANDWIDTH=(\d+)/i);
        var res = line.match(/RESOLUTION=(\d+)x(\d+)/i);
        variants.push({
            url: resolvePlaylistUri(uri, masterUrl),
            bandwidth: bw ? parseInt(bw[1], 10) : 0,
            width: res ? parseInt(res[1], 10) : 0,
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

/** Varian terbaik = bandwidth terbesar (tie-break: resolusi tertinggi). */
function bestVariant(variants) {
    var best = null;
    for (var i = 0; i < variants.length; i++) {
        var v = variants[i];
        if (best === null || v.bandwidth > best.bandwidth ||
                (v.bandwidth === best.bandwidth && v.height > best.height)) {
            best = v;
        }
    }
    return best;
}

// ---------------------------------------------------------------------------
// Parsing kartu katalog (home & hasil pencarian memakai markup yang sama)
// ---------------------------------------------------------------------------

function parseCards(html) {
    var root = RoCatDOM.parse(html);
    var cards = root.find(".listupd article.bs");
    if (cards.length === 0) cards = root.find(".listupd .bsx");
    var items = [];
    var seen = {};
    for (var i = 0; i < cards.length; i++) {
        var el = cards[i];
        var url = absoluteUrl(el.attrOf("a", "href"));
        if (url === "" || seen[url]) continue;
        seen[url] = true;
        var title = trimText(el.textOf(".tt h2") || el.textOf("h2") || el.attrOf("a", "title"));
        if (title === "") continue;
        items.push({
            title: title,
            image: absoluteUrl(el.attrOf("img", "src") || el.attrOf("img", "data-src")),
            url: url
        });
    }
    return items;
}

function drawSearchForm() {
    RoCat.render([
        { type: "clear" },
        { type: "input", id: "query", hint: "Cari anime / donghua..." },
        { type: "button", label: "🔍 Cari", fn: "doSearch" }
    ]);
}

// ---------------------------------------------------------------------------
// Lifecycle kanvas
// ---------------------------------------------------------------------------

function onLaunch() {
    try {
        drawSearchForm();
        var res = fetch(BASE + "/", "GET", {}, null);
        if (!res || !res.ok) {
            RoCatUI.addAlert("Gagal memuat home Anichin (" + (res ? res.status : 0) + ").", "error");
            return;
        }
        var items = parseCards(res.text());
        if (items.length === 0) {
            RoCatUI.addAlert("Tidak ada rilisan di home — gunakan pencarian di atas.", "warning");
            return;
        }
        RoCatUI.log("Rilisan terbaru: " + items.length + " judul. Ketuk untuk detail.");
        RoCatUI.addGrid(3, JSON.stringify(items), "openDetail");
    } catch (e) {
        RoCatUI.log("onLaunch gagal: " + e.message);
    }
}

function doSearch(inputs) {
    try {
        var q = trimText(inputs && inputs.query);
        drawSearchForm();
        if (q === "") {
            RoCatUI.addAlert("Masukkan kata kunci pencarian.", "warning");
            return;
        }
        var url = BASE + "/page/1?s=" + encodeURIComponent(q);
        var res = fetch(url, "GET", {}, null);
        if (!res || !res.ok) {
            RoCatUI.addAlert("Pencarian gagal (" + (res ? res.status : 0) + ").", "error");
            return;
        }
        var items = parseCards(res.text());
        if (items.length === 0) {
            RoCatUI.addAlert("Tidak ada hasil untuk \"" + q + "\".", "info");
            return;
        }
        RoCatUI.log("Hasil pencarian \"" + q + "\": " + items.length + " judul.");
        RoCatUI.addGrid(3, JSON.stringify(items), "openDetail");
    } catch (e) {
        RoCatUI.log("doSearch gagal: " + e.message);
    }
}

function openDetail(payload) {
    try {
        var item = RoCat.safeParseJson(payload, {});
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
        var title = trimText(doc.textOf("h1.entry-title")) || trimText(item.title) || "Tanpa Judul";
        var cover = absoluteUrl(doc.attrOf(".bigcontent .thumb img", "src") ||
            doc.attrOf(".thumb img", "src") || item.image);
        if (cover !== "") RoCatUI.addImage(cover, title, true);

        var synopsis = trimText(doc.textOf(".synp .entry-content"));
        if (synopsis !== "") RoCatUI.addHtmlPreview(synopsis, "Sinopsis");

        var links = doc.find(".eplister ul li a");
        var episodes = [];
        for (var i = 0; i < links.length; i++) {
            var a = links[i];
            var epUrl = absoluteUrl(a.attr("href"));
            if (epUrl === "") continue;
            var num = trimText(a.textOf(".epl-num"));
            var date = trimText(a.textOf(".epl-date"));
            episodes.push({
                title: title + " - Ep " + (num !== "" ? num : String(i + 1)),
                image: cover,
                url: epUrl,
                date: date
            });
        }
        if (episodes.length === 0) {
            RoCatUI.addAlert("Tidak ada episode untuk judul ini.", "info");
            return;
        }
        RoCatUI.log(episodes.length + " episode tersedia. Ketuk untuk memutar.");
        RoCatUI.addGrid(3, JSON.stringify(episodes), "openEpisode");
    } catch (e) {
        RoCatUI.log("openDetail gagal: " + e.message);
    }
}

function openEpisode(payload) {
    try {
        var ep = RoCat.safeParseJson(payload, {});
        if (!ep || !ep.url) {
            RoCatUI.addAlert("Episode tidak valid.", "error");
            return;
        }
        var epTitle = trimText(ep.title) || "Episode";
        RoCatUI.clear();
        RoCatUI.addButton("← Kembali", "onLaunch");
        RoCatUI.log("Menyiapkan stream: " + epTitle);

        var res = fetch(ep.url, "GET", {}, null);
        if (!res || !res.ok) {
            RoCatUI.addAlert("Halaman episode gagal dimuat (" + (res ? res.status : 0) + ").", "error");
            return;
        }
        var doc = RoCatDOM.parse(res.text());
        var options = doc.find("select.mirror option");
        var mirrors = [];
        for (var i = 0; i < options.length; i++) {
            var raw = trimText(options[i].attr("value"));
            if (raw === "") continue; // opsi placeholder "Select Video Server"
            var server = trimText(options[i].text) || ("Server " + (mirrors.length + 1));
            var embed = iframeSrc(decodeBase64(raw));
            if (embed === "") {
                RoCatUI.log("Mirror " + server + " tidak bisa didekode, dilewati.");
                continue;
            }
            mirrors.push({ server: server, embed: embed });
        }
        if (mirrors.length === 0) {
            RoCatUI.addAlert("Tidak ada server video di episode ini.", "error");
            return;
        }

        var played = false;
        for (var k = 0; k < mirrors.length; k++) {
            var mirror = mirrors[k];
            var master = hlsMasterUrl(mirror.embed);
            if (master === "") {
                // Server non-HLS (mis. OK.ru) hanya dicatat, tidak dirender
                // sebagai kartu video karena player native butuh stream HLS.
                RoCatUI.log("Server non-HLS: " + mirror.server + " - " + mirror.embed);
                continue;
            }
            if (played) {
                RoCatUI.log("Server HLS alternatif: " + mirror.server + " - " + master);
                continue;
            }
            var playlistRes = fetch(master, "GET", {}, null);
            var variant = null;
            if (playlistRes && playlistRes.ok) {
                variant = bestVariant(parseHlsVariants(playlistRes.text(), master));
            }
            // Varian valid terbaik (mis. 720p) dipilih; bila playlist tidak
            // memuat varian valid, master-nya sendiri yang diserahkan.
            var streamUrl = variant ? variant.url : master;
            var quality = variant && variant.height > 0 ? " " + variant.height + "p" : "";
            RoCatUI.addVideo(streamUrl, epTitle + " - " + mirror.server + quality, true, true);
            RoCatUI.addAlert("Stream siap diputar (" + mirror.server + quality + ").", "success");
            played = true;
        }
        if (!played) {
            RoCatUI.addAlert("Tidak ada server HLS yang bisa diputar untuk episode ini.", "warning");
        }
    } catch (e) {
        RoCatUI.log("openEpisode gagal: " + e.message);
    }
}
