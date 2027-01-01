// ==UserScript==
// @name         Test Browserless
// @version      1.0.0
// @description  Demo API browserless (page.*) vs mode statis (fetch + RoCatDOM).
// @author       RoCat AI
// @category     Contoh
// @match        https://example.com/*
// ==/UserScript==
//
// Tahap 29 — demo end-to-end objek global `page` (facade Puppeteer-like di atas
// WebView headless). Semua panggilan page.* SINKRON: Rhino 1.7.15 tidak punya
// async/await, jadi alurnya ditulis berurutan seperti biasa.
//
// Dua mode dalam satu skrip (dual-mode):
//   - runDemo()   : interaktif — goto/type/click/scroll/evaluate/content/screenshot.
//   - runStatic() : statis — fetch() + RoCatDOM saja, WebView tidak pernah dibuat.
//
// Fixture ini juga dipakai unit test TestBrowserlessScraperTest (fake
// ScriptBrowserBridge), jadi urutan panggilan page.* di bawah adalah kontraknya.

// ---------------------------------------------------------------------------
// onLaunch — hanya menggambar UI. TIDAK boleh menyentuh browser (page.*),
// supaya membuka Canvas tidak langsung membuat WebView headless.
// ---------------------------------------------------------------------------
function onLaunch() {
    RoCatUI.clear();
    RoCatUI.addAlert("Demo browserless: pilih mode interaktif (page.*) atau statis (fetch).", "info");
    RoCatUI.addButton("▶ Demo Browserless (page.*)", "runDemo");
    RoCatUI.addButton("📄 Mode Statis (fetch + RoCatDOM)", "runStatic");
}

// ---------------------------------------------------------------------------
// runDemo — alur login interaktif penuh, sinkron dari awal sampai akhir.
// ---------------------------------------------------------------------------
function runDemo() {
    RoCatUI.clear();
    RoCatUI.addButton("← Kembali", "onLaunch");
    RoCatUI.addAlert("Membuka https://example.com/login di WebView headless...", "info");

    var typedUser = false;
    try {
        // 1) Buka halaman login dan tunggu selesai dimuat (readyState complete).
        page.goto("https://example.com/login", { waitUntil: "load", timeout: 20000 });

        // 2) Tunggu form login ter-render, lalu ketik username huruf demi huruf
        //    (page.type -> locator.type -> fill berulang + event input/change,
        //    ramah React/Vue) dan isi password sekaligus (page.fill).
        page.waitForSelector("#username", 10000);
        var typed = page.type("#username", "budi", 10);
        typedUser = !!(typed && typed.success);
        page.fill("#password", "rahasia123");

        // 3) Klik submit. page.click meneruskan ke bridge native: tap sungguhan
        //    (MotionEvent ACTION_DOWN/ACTION_UP), bukan el.click() sintetis.
        page.click("#submit");

        // 4) Tunggu dashboard muncul, lalu scroll: sedikit dulu, kemudian ke
        //    dasar dokumen untuk memicu lazy-load, beri jeda render.
        page.waitForSelector(".dashboard", 10000);
        page.scrollTo(0, 200);
        page.scrollBottom();
        page.waitForTimeout(500);

        // 5) Baca state halaman hidup lewat evaluate (fungsi + hasil native).
        var evalTitle = page.evaluate("document.title");
        var info = page.evaluate(function () {
            return {
                title: document.title,
                cards: document.querySelectorAll(".card").length,
                scrollY: window.scrollY,
                ready: document.readyState
            };
        }) || {};

        // 6) Ambil HTML hasil render JS, parse dengan RoCatDOM (Jsoup).
        var html = page.content();
        var doc = RoCatDOM.parse(html);
        var name = doc.textOf(".user-name");
        var cardTexts = doc.textsOf(".card");

        // 7) Screenshot bukti visual (path absolut file PNG).
        var shot = page.screenshot({ quality: 90 });

        var hasil = {
            typedUser: typedUser,
            name: name,
            title: info.title || evalTitle || page.title(),
            cards: (typeof info.cards === "number") ? info.cards : cardTexts.length,
            cardTexts: cardTexts,
            scrollY: (typeof info.scrollY === "number") ? info.scrollY : 0,
            ready: info.ready || "",
            url: page.url(),
            contentLength: html.length,
            screenshot: shot
        };
        RoCatUI.addJsonLog(hasil, "Hasil Browserless", true);

        if (typedUser && name) {
            RoCatUI.addAlert("Browserless berhasil: masuk sebagai " + name + ".", "success");
        } else {
            RoCatUI.addAlert("Browserless selesai, tapi nama pengguna tidak ditemukan.", "warning");
        }
    } catch (e) {
        RoCatUI.addAlert("Demo browserless gagal: " + (e && e.message ? e.message : e), "error");
    } finally {
        // Selalu lepas WebView headless, sukses maupun gagal.
        page.close();
    }
}

// ---------------------------------------------------------------------------
// runStatic — mode statis klasik: fetch() sinkron + RoCatDOM. Objek page
// tidak disentuh sama sekali, jadi tidak ada WebView yang dibuat.
// ---------------------------------------------------------------------------
function runStatic() {
    RoCatUI.clear();
    RoCatUI.addButton("← Kembali", "onLaunch");
    RoCatUI.addAlert("Mode statis: fetch https://example.com/ tanpa WebView...", "info");

    try {
        var res = fetch("https://example.com/", { method: "GET" });
        var html = res.text();
        var doc = RoCatDOM.parse(html);
        // example.com's current page may carry the heading only in <title>.
        var h1 = doc.textOf("h1") || doc.textOf("title");

        RoCatUI.addJsonLog({
            status: res.status,
            ok: res.ok,
            h1: h1,
            url: res.url || "https://example.com/",
            contentLength: html.length
        }, "Hasil Mode Statis", true);

        if (res.ok && h1) {
            RoCatUI.addAlert("Mode statis berhasil: " + h1, "success");
        } else {
            RoCatUI.addAlert("Mode statis selesai dengan status " + res.status + ".", "warning");
        }
    } catch (e) {
        RoCatUI.addAlert("Mode statis gagal: " + (e && e.message ? e.message : e), "error");
    }
}
