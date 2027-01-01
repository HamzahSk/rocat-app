# rocat-app

Aplikasi Android (Kotlin/Compose) untuk menjalankan script JavaScript
(userscript/scraper) dengan UI yang digambar script itu sendiri
(`RoCatUI`/`RoCat.render`), parsing DOM (`RoCatDOM`, Jsoup), `fetch()`
berbasis OkHttp, dan otomasi headless WebView (`page.*`).

## Engine script (dual-engine)

- **QuickJS** (`scripting/quickjs`, via dokar3/quickjs-kt) untuk script
  modern: async/await, class, ES Modules + top-level await, timer, console,
  dan shim Node builtin (`require('crypto')`, `Buffer`, `URL`, ...).
- **Rhino 1.7.15** (`scripting/rhino`) untuk script legacy sinkron; script
  lama berjalan persis seperti sebelumnya.

Pemilihan engine otomatis dari sintaks, atau paksa dengan
`// @engine quickjs` / `// @engine rhino`. Detail API: `DOCS_SCRIPTING.md`
(Bab 0 untuk engine modern).

## Modul

- `app` — UI Compose, Canvas script, browser, unduhan.
- `scripting/api` — kontrak engine + bridge + wrapper JS bersama.
- `scripting/rhino`, `scripting/quickjs` — implementasi engine.
- `core/common`, `core/viewmodel`, `domain`, `data` — jaringan, domain, data.

## Build

Butuh JDK 21. CI (`.github/workflows/build-rocat-app.yml`) menjalankan unit
test modul scripting/domain/data lalu membangun APK release arm64.

```bash
./gradlew :scripting:quickjs:testDebugUnitTest :app:assembleRelease
```
