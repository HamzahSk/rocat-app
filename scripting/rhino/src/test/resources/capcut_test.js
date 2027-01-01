// ==UserScript==
// @name         CapCut Native Touch
// @version      9.0.0
// @description  Buka halaman signup CapCut, tap tombol "Continue with email" secara native, verifikasi form email muncul.
// @author       RoCat AI
// @category     Contoh
// @match        https://www.capcut.com/*
// ==/UserScript==
//
// Tahap 30 (v9) — klik NATIVE TOUCH, bukan klik sintetis.
//
// Versi lama mengklik lewat rantai page.evaluate yang memanggil el.click() di
// dalam halaman. Event itu untrusted (isTrusted === false) dan diabaikan SPA /
// anti-bot seperti CapCut. Versi ini:
//   1. mencari tombol dari teks terlihatnya ("Continue with email" /
//      "Lanjutkan dengan alamat email") lewat page.evaluate,
//   2. menandainya dengan atribut data-rocat-click="1",
//   3. memanggil page.click('[data-rocat-click="1"]') yang di sisi aplikasi
//      mengirim tap sungguhan (MotionEvent ACTION_DOWN/ACTION_UP) ke pusat
//      elemen di WebView — event trusted yang diterima React/anti-bot.
//
// Semua panggilan page.* sinkron (Rhino 1.7.15, tanpa async/await).
// Fixture ini juga dipakai unit test CapCutNativeClickTest (fake
// ScriptBrowserBridge), jadi urutan panggilan page.* di bawah adalah kontraknya.

var CAPCUT_SIGNUP_URL = "https://www.capcut.com/signup";

// Teks tombol yang dicari, huruf kecil semua (pencocokan case-insensitive,
// substring). Urutan = prioritas bahasa yang paling mungkin tampil.
var EMAIL_BUTTON_TEXTS = [
    "continue with email",
    "lanjutkan dengan alamat email",
    "lanjutkan dengan email",
    "sign up with email",
    "daftar dengan email",
    "use email",
    "gunakan email"
];

// ---------------------------------------------------------------------------
// onLaunch — hanya menggambar UI. TIDAK boleh menyentuh browser (page.*).
// ---------------------------------------------------------------------------
function onLaunch() {
    RoCatUI.clear();
    RoCatUI.addAlert("CapCut: tap native tombol \"Continue with email\" di halaman signup.", "info");
    RoCatUI.addInput("email", "Email (opsional, untuk catatan hasil)");
    RoCatUI.addButton("▶ Buat Akun (tap native)", "createAccount");
    RoCatUI.addButton("📄 Cek Statis (fetch)", "checkStatic");
}

// ---------------------------------------------------------------------------
// findAndTagButton — cari elemen klikabel dari teks terlihatnya, tandai
// dengan data-rocat-click="1", kembalikan { success, text, tag }.
// PENTING: fungsi ini hanya MENANDAI; kliknya sendiri lewat page.click()
// (native touch), bukan el.click() di dalam evaluate.
// ---------------------------------------------------------------------------
function findAndTagButton(texts) {
    var tagged = page.evaluate(function (wanted) {
        var candidates = document.querySelectorAll("button, a, [role='button']");
        for (var i = 0; i < candidates.length; i++) {
            var el = candidates[i];
            var text = (el.textContent || "").replace(/\s+/g, " ").trim();
            var lower = text.toLowerCase();
            for (var j = 0; j < wanted.length; j++) {
                if (lower.indexOf(wanted[j]) !== -1) {
                    el.setAttribute("data-rocat-click", "1");
                    return { success: true, text: text, tag: el.tagName || "" };
                }
            }
        }
        return { success: false, text: "", tag: "" };
    }, [texts]);
    return tagged || { success: false, text: "", tag: "" };
}

// ---------------------------------------------------------------------------
// probeEmailForm — apakah form email sudah tampil? Menghitung input
// email/password yang terlihat (offsetParent !== null) di DOM hidup.
// Mengembalikan { hasEmailInput, emailInputs, continueButtons,
//                 totalEmailInputs, totalPasswordInputs }.
// ---------------------------------------------------------------------------
function probeEmailForm() {
    var form = page.evaluate(function () {
        var inputs = document.querySelectorAll("input");
        var emailInputs = [];
        var totalEmailInputs = 0;
        var totalPasswordInputs = 0;
        for (var i = 0; i < inputs.length; i++) {
            var el = inputs[i];
            var type = (el.getAttribute("type") || "text").toLowerCase();
            var visible = el.offsetParent !== null;
            if (!visible) continue;
            if (type === "email") {
                totalEmailInputs++;
                emailInputs.push({
                    type: type,
                    placeholder: el.getAttribute("placeholder") || "",
                    name: el.getAttribute("name") || "",
                    id: el.getAttribute("id") || ""
                });
            } else if (type === "password") {
                totalPasswordInputs++;
            }
        }
        var buttons = document.querySelectorAll("button");
        var continueButtons = [];
        for (var b = 0; b < buttons.length; b++) {
            var label = (buttons[b].textContent || "").replace(/\s+/g, " ").trim().toLowerCase();
            if (label.indexOf("continue") !== -1 || label.indexOf("lanjut") !== -1) {
                continueButtons.push(label);
            }
        }
        return {
            hasEmailInput: totalEmailInputs > 0,
            emailInputs: emailInputs,
            continueButtons: continueButtons,
            totalEmailInputs: totalEmailInputs,
            totalPasswordInputs: totalPasswordInputs
        };
    });
    return form || {
        hasEmailInput: false,
        emailInputs: [],
        continueButtons: [],
        totalEmailInputs: 0,
        totalPasswordInputs: 0
    };
}

// ---------------------------------------------------------------------------
// probeOtp — apakah halaman sudah meminta kode verifikasi (OTP)?
// Mengembalikan { hasOTP }.
// ---------------------------------------------------------------------------
function probeOtp() {
    var otp = page.evaluate(function () {
        var inputs = document.querySelectorAll("input");
        for (var i = 0; i < inputs.length; i++) {
            var el = inputs[i];
            var hint = ((el.getAttribute("name") || "") + " " +
                (el.getAttribute("id") || "") + " " +
                (el.getAttribute("autocomplete") || "") + " " +
                (el.getAttribute("placeholder") || "")).toLowerCase();
            if (hint.indexOf("otp") !== -1 || hint.indexOf("one-time-code") !== -1) {
                return { hasOTP: true };
            }
        }
        return { hasOTP: false };
    });
    return otp || { hasOTP: false };
}

// ---------------------------------------------------------------------------
// createAccount — alur penuh: buka signup -> tandai tombol email -> tap
// native -> verifikasi form email -> screenshot + laporan detail.
// ---------------------------------------------------------------------------
function createAccount(inputs) {
    var email = (inputs && inputs.email) ? String(inputs.email).trim() : "";

    RoCatUI.clear();
    RoCatUI.addButton("← Kembali", "onLaunch");
    RoCatUI.addAlert("Membuka " + CAPCUT_SIGNUP_URL + " di WebView headless...", "info");

    try {
        // 1) Buka halaman signup dan tunggu selesai dimuat.
        page.goto(CAPCUT_SIGNUP_URL, { waitUntil: "load", timeout: 30000 });
        page.waitForTimeout(1000);

        // 2) Cari tombol "Continue with email" dari teksnya dan tandai.
        var tagged = findAndTagButton(EMAIL_BUTTON_TEXTS);
        if (!tagged.success) {
            RoCatUI.addAlert("Tombol \"Continue with email\" tidak ditemukan di halaman signup.", "error");
            return;
        }
        RoCatUI.log("Tombol ditemukan: \"" + tagged.text + "\" <" + tagged.tag + ">, men-tap secara native...");

        // 3) Tap NATIVE lewat bridge (MotionEvent), bukan el.click() sintetis.
        var clickResult = page.click('[data-rocat-click="1"]');
        var berhasilTap = !!(clickResult && clickResult.success);
        page.waitForTimeout(1500);

        // 4) Tunggu form email ter-render (best-effort: probe di bawah yang
        //    menentukan hasil akhir, jadi timeout di sini tidak fatal).
        try {
            page.waitForSelector('input[type="email"]', 10000);
        } catch (ignored) {
            RoCatUI.log("Input email belum terlihat setelah tap, memeriksa DOM langsung...");
        }

        // 5) Verifikasi form email benar-benar muncul; poll sebentar karena
        //    SPA bisa terlambat me-render setelah tap.
        var form = probeEmailForm();
        var attempts = 0;
        while (!form.hasEmailInput && attempts < 5) {
            page.waitForTimeout(1000);
            form = probeEmailForm();
            attempts++;
        }
        var otp = probeOtp();

        // 6) Bukti visual + posisi halaman saat ini.
        var shot = page.screenshot({ quality: 90 });
        var currentUrl = page.evaluate("location.href") || page.url();

        var detail = {
            berhasil_tap: berhasilTap,
            tombol: tagged.text,
            tag: tagged.tag,
            email: email,
            has_email_input: !!form.hasEmailInput,
            email_inputs: form.totalEmailInputs,
            password_inputs: form.totalPasswordInputs,
            continue_buttons: form.continueButtons || [],
            has_otp: !!otp.hasOTP,
            url: currentUrl,
            title: page.title(),
            screenshot: shot
        };
        RoCatUI.addJsonLog(detail, "📊 Detail Hasil", true);

        if (berhasilTap && form.hasEmailInput) {
            RoCatUI.addAlert("Tap native berhasil: form email CapCut sudah tampil.", "success");
        } else if (berhasilTap) {
            RoCatUI.addAlert("Tap terkirim, tapi form email belum tampil. Cek screenshot/detail.", "warning");
        } else {
            RoCatUI.addAlert("Tap native gagal dikirim ke halaman.", "error");
        }
    } catch (e) {
        RoCatUI.addAlert("Gagal membuka signup CapCut: " + (e && e.message ? e.message : e), "error");
    } finally {
        // Selalu lepas WebView headless, sukses maupun gagal.
        page.close();
    }
}

// ---------------------------------------------------------------------------
// checkStatic — fallback statis lama: fetch() + RoCatDOM saja, tanpa
// WebView. Berguna untuk cek cepat apakah halaman signup bisa diakses;
// tombol email di dalamnya TIDAK bisa diklik dari mode ini (butuh page.*).
// ---------------------------------------------------------------------------
function checkStatic() {
    RoCatUI.clear();
    RoCatUI.addButton("← Kembali", "onLaunch");
    RoCatUI.addAlert("Mode statis: fetch " + CAPCUT_SIGNUP_URL + " tanpa WebView...", "info");

    try {
        var res = fetch(CAPCUT_SIGNUP_URL, { method: "GET" });
        var html = res.text();
        var doc = RoCatDOM.parse(html);

        RoCatUI.addJsonLog({
            status: res.status,
            ok: res.ok,
            title: doc.textOf("title"),
            url: res.url || CAPCUT_SIGNUP_URL,
            contentLength: html.length
        }, "📄 Hasil Statis", true);

        if (res.ok) {
            RoCatUI.addAlert("Halaman signup terakses secara statis (status " + res.status + ").", "success");
        } else {
            RoCatUI.addAlert("Fetch statis selesai dengan status " + res.status + ".", "warning");
        }
    } catch (e) {
        RoCatUI.addAlert("Mode statis gagal: " + (e && e.message ? e.message : e), "error");
    }
}
