package app.rocat.scripting.quickjs

import app.rocat.scripting.api.FetchResult
import app.rocat.scripting.api.ScriptBrowserBridge
import app.rocat.scripting.api.ScriptResult
import app.rocat.scripting.api.ScriptSettingsBridge
import app.rocat.scripting.api.ScriptUiBridge
import app.rocat.scripting.api.model.DefaultScriptEnvironment
import app.rocat.scripting.api.model.Script
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class QuickJsScriptEngineTest {

    private lateinit var server: MockWebServer
    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.SECONDS)
        .build()
    private val engine = QuickJsScriptEngine(client)
    private val environment = DefaultScriptEnvironment(
        fetchImpl = { _, _, _, _ -> FetchResult(200, emptyMap(), "") },
    )

    private fun script(source: String) = Script(id = "test", name = "test.js", source = source)

    private fun successValue(result: ScriptResult): String {
        assertTrue("expected Success, got $result", result is ScriptResult.Success)
        return (result as ScriptResult.Success).value
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `modern syntax async class optional chaining spread`() = runBlocking {
        val source = """
            class Greeter {
                constructor(name) { this.name = name; }
                greet() { return "halo " + (this.name ?? "dunia"); }
            }
            async function main() {
                const parts = [..."abc"];
                const maybe = { deep: { value: parts.join("") } };
                await new Promise((resolve) => setTimeout(resolve, 10));
                return new Greeter(maybe?.deep?.value).greet();
            }
        """.trimIndent()
        assertEquals("halo abc", successValue(engine.execute(script(source), environment)))
    }

    @Test
    fun `last expression when no main`() = runBlocking {
        assertEquals("42", successValue(engine.execute(script("1 + 41"), environment)))
    }

    @Test
    fun `top level await in module with builtin import`() = runBlocking {
        val source = """
            import { createHash } from "crypto";
            const digest = createHash("sha256").update("abc").digest("hex");
            const delayed = await new Promise((resolve) => setTimeout(() => resolve("ok"), 10));
            returns(digest + ":" + delayed);
        """.trimIndent()
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad:ok",
            successValue(engine.execute(script(source), environment)),
        )
    }

    @Test
    fun `unknown module import fails with clear error`() = runBlocking {
        val result = engine.execute(
            script("""import fs from "fs"; returns(typeof fs);"""),
            environment,
        )
        assertTrue(result is ScriptResult.Failure)
        assertTrue((result as ScriptResult.Failure).error.contains("fs"))
        assertTrue(result.error.contains("ZIP"))
    }

    @Test
    fun `sync fetch compatible and fetchAsync promise`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"hello":"world"}"""),
        )
        server.enqueue(
            MockResponse().setResponseCode(201).setBody("created"),
        )
        val url = server.url("/data").toString()
        val source = """
            async function main() {
                const sync = fetch("$url");
                const asyncRes = await fetchAsync("$url", { method: "POST", body: { a: 1 } });
                return sync.status + ":" + sync.json().hello + ":" + asyncRes.status + ":" + asyncRes.text();
            }
        """.trimIndent()
        assertEquals("200:world:201:created", successValue(engine.execute(script(source), environment)))
        server.takeRequest()
        val post = server.takeRequest()
        assertEquals("POST", post.method)
        assertEquals("""{"a":1}""", post.body.readUtf8())
    }

    @Test
    fun `console timers buffer url require crypto`() = runBlocking {
        val logs = mutableListOf<String>()
        val ui = FakeUi(logs)
        val env = DefaultScriptEnvironment(
            fetchImpl = { _, _, _, _ -> FetchResult(200, emptyMap(), "") },
            ui = ui,
        )
        val source = """
            async function main() {
                console.log("mulai", { step: 1 });
                const buf = Buffer.from("héllo", "utf8");
                const roundTrip = Buffer.from(buf.toString("base64"), "base64").toString("utf8");
                const url = new URL("https://example.com:8443/path?q=1&q=2#frag");
                const uuid = require("node:crypto").randomUUID();
                let ticks = 0;
                await new Promise((resolve) => {
                    const id = setInterval(() => {
                        ticks++;
                        if (ticks === 3) { clearInterval(id); resolve(); }
                    }, 5);
                });
                return [roundTrip, url.host, url.searchParams.getAll("q").join(","), uuid.length, ticks].join("|");
            }
        """.trimIndent()
        assertEquals(
            "héllo|example.com:8443|1,2|36|3",
            successValue(engine.execute(script(source), env)),
        )
        assertTrue(logs.any { it.contains("mulai") })
    }

    @Test
    fun `require relative file gives clear zip error`() = runBlocking {
        val result = engine.execute(
            script("""async function main() { return typeof require("./lib/x"); }"""),
            environment,
        )
        assertTrue(result is ScriptResult.Failure)
        assertTrue((result as ScriptResult.Failure).error.contains("ZIP"))
    }

    @Test
    fun `legacy template script onLaunch and button handler`() = runBlocking {
        val logs = mutableListOf<String>()
        val ui = FakeUi(logs)
        val env = DefaultScriptEnvironment(
            fetchImpl = { _, _, _, _ -> FetchResult(200, emptyMap(), "") },
            ui = ui,
        )
        val source = """
            function onLaunch() {
                RoCat.render([
                    { type: "clear" },
                    { type: "input", id: "query", hint: "Cari..." },
                    { type: "button", label: "Cari", fn: "doSearch" }
                ]);
            }
            async function doSearch(inputs) {
                RoCatUI.log("mencari " + inputs.query);
                return { query: inputs.query };
            }
        """.trimIndent()
        val launch = engine.invokeNamedFunction(script(source), env, "onLaunch", emptyMap())
        assertEquals("", successValue(launch))
        assertTrue(ui.calls.contains("clear"))
        assertTrue(ui.calls.contains("addInput:query"))
        assertTrue(ui.calls.contains("addButton:Cari:doSearch"))

        val search = engine.invokeNamedFunction(
            script(source), env, "doSearch", mapOf("query" to "anime"),
        )
        assertEquals("""{"query":"anime"}""", successValue(search))
        assertTrue(logs.contains("mencari anime"))
    }

    @Test
    fun `rocatdom parse and find`() = runBlocking {
        val source = """
            async function main() {
                const doc = RoCatDOM.parse('<div><a href="/x">Satu</a><a href="/y">Dua</a></div>');
                const links = doc.find("a");
                return links.length + ":" + links[1].text + ":" + links[1].attr("href") +
                    ":" + RoCatDOM.selectText('<h1>Judul</h1>', "h1");
            }
        """.trimIndent()
        assertEquals("2:Dua:/y:Judul", successValue(engine.execute(script(source), environment)))
    }

    @Test
    fun `page bridge and serialized pageAsync`() = runBlocking {
        val browser = FakeBrowser()
        val env = DefaultScriptEnvironment(
            fetchImpl = { _, _, _, _ -> FetchResult(200, emptyMap(), "") },
            browser = browser,
        )
        val source = """
            async function main() {
                page.goto("https://example.com/login");
                page.fill("#user", "rocky");
                const results = await Promise.all([
                    pageAsync.click("#submit"),
                    pageAsync.url()
                ]);
                return browserState();
            }
            function browserState() {
                return RoCatPage.url() + "|" + RoCatPage.evaluate("document.title");
            }
        """.trimIndent()
        assertEquals(
            "https://example.com/login|Login Page",
            successValue(engine.execute(script(source), env)),
        )
        assertTrue(browser.calls.contains("open:https://example.com/login"))
        assertTrue(browser.calls.contains("click:#submit"))
    }

    @Test
    fun `settings and storage`() = runBlocking {
        val settings = FakeSettings()
        val env = DefaultScriptEnvironment(
            fetchImpl = { _, _, _, _ -> FetchResult(200, emptyMap(), "") },
            settings = settings,
        )
        val source = """
            async function main() {
                const before = RoCat.settings.quality + ":" + RoCat.settings.enabled;
                RoCat.settings.set("quality", "720p");
                RoCat.storage.set("bookmark", "chapter-9");
                return before + "|" + RoCat.settings.quality + "|" + RoCat.storage.get("bookmark");
            }
        """.trimIndent()
        assertEquals(
            "1080p:true|720p|chapter-9",
            successValue(engine.execute(script(source), env)),
        )
        assertEquals("720p", settings.values["quality"])
    }

    @Test
    fun `secure storage sync set get remove clear`() = runBlocking {
        val settings = FakeSettings()
        val env = DefaultScriptEnvironment(
            fetchImpl = { _, _, _, _ -> FetchResult(200, emptyMap(), "") },
            settings = settings,
        )
        val source = """
            async function main() {
                const missing = RoCat.secureStorage.get("token");
                RoCat.secureStorage.set("token", "s3cret");
                const got = RoCat.secureStorage.get("token");
                RoCat.secureStorage.remove("token");
                const afterRemove = RoCat.secureStorage.get("token");
                RoCat.secureStorage.set("a", "1");
                RoCat.secureStorage.clear();
                return [String(missing), got, String(afterRemove), String(RoCat.secureStorage.get("a"))].join("|");
            }
        """.trimIndent()
        assertEquals("null|s3cret|null|null", successValue(engine.execute(script(source), env)))
        assertTrue(settings.secure.isEmpty())
    }

    @Test
    fun `page show hide sync and pageAsync promises`() = runBlocking {
        val browser = FakeBrowser()
        val env = DefaultScriptEnvironment(
            fetchImpl = { _, _, _, _ -> FetchResult(200, emptyMap(), "") },
            browser = browser,
            settings = FakeSettings(),
        )
        val source = """
            async function main() {
                const shown = page.show();
                const visible = RoCatPage.isVisible();
                const hidden = page.hide();
                const asyncShown = await pageAsync.show();
                const waited = await pageAsync.waitForUser(1234);
                const asyncHidden = await pageAsync.hide();
                return [shown, visible, hidden, asyncShown, waited, asyncHidden].join("|");
            }
        """.trimIndent()
        assertEquals(
            "true|true|true|true|done|true",
            successValue(engine.execute(script(source), env)),
        )
        assertTrue(browser.calls.contains("waitForUser:1234"))
    }

    @Test
    fun `rocat browser open visible flow`() = runBlocking {
        val browser = FakeBrowser()
        val env = DefaultScriptEnvironment(
            fetchImpl = { _, _, _, _ -> FetchResult(200, emptyMap(), "") },
            browser = browser,
            settings = FakeSettings(),
        )
        val source = """
            async function main() {
                const b = await RoCat.browser.open("https://example.com/login");
                const parts = [];
                parts.push(await b.url());
                parts.push(await b.fill("#user", "rocky"));
                parts.push(await b.type("#pass", "pw"));
                parts.push(await b.evaluate("1 + 2"));
                const cookies = await b.cookies();
                parts.push(cookies[0].name + "=" + cookies[0].value + "@" + cookies[0].domain + cookies[0].path);
                parts.push(await b.waitForSelector("#go", 1000));
                parts.push(await b.click("#go"));
                parts.push(await b.waitForUrl("dashboard", 2000));
                parts.push(await b.waitForUrl("example\\.com/dash.*", 2000));
                parts.push(await b.waitForUrl("tidak-ada", 300));
                parts.push(await b.screenshot());
                parts.push(await b.waitForUser(5000));
                parts.push(await RoCat.browser.hide());
                parts.push(await RoCat.browser.show());
                parts.push(await RoCat.browser.waitForUser(5000));
                const again = await b.goto("https://example.com/other");
                parts.push(again === b);
                parts.push(await b.close());
                return parts.join("|");
            }
        """.trimIndent()
        assertEquals(
            "https://example.com/login|true|true|3|sid=abc@example.com/|true|true|" +
                "true|true|false|/tmp/shot.png|done|true|true|done|true|true",
            successValue(engine.execute(script(source), env)),
        )
        // open() shows the overlay before navigating.
        assertTrue(browser.calls.indexOf("show") in 0 until browser.calls.indexOf("open:https://example.com/login"))
    }

    @Test
    fun `rocat browser open show false stays headless and outcome polls`() = runBlocking {
        val browser = FakeBrowser()
        val env = DefaultScriptEnvironment(
            fetchImpl = { _, _, _, _ -> FetchResult(200, emptyMap(), "") },
            browser = browser,
            settings = FakeSettings(),
        )
        val source = """
            async function main() {
                // Background flow: navigate without showing the overlay.
                const b = await RoCat.browser.open("https://example.com/login", { show: false });
                const parts = [];
                parts.push(await b.isVisible());
                parts.push(await RoCat.browser.isVisible());
                parts.push(await b.url());
                // Challenge appears: show, poll outcome + probe, auto-hide.
                parts.push(await b.show());
                parts.push(await b.isVisible());
                const outcome = await b.lastUserWaitOutcome();
                parts.push(outcome.seq + ":" + outcome.outcome + ":" + outcome.atMs);
                const viaRoCat = await RoCat.browser.lastUserWaitOutcome();
                parts.push(viaRoCat.outcome);
                parts.push(page.lastUserWaitOutcome().outcome);
                parts.push(await b.hide());
                parts.push(await b.isVisible());
                // Default open still shows first (compatibility).
                const b2 = await RoCat.browser.open("https://example.com/other");
                parts.push(await b2.isVisible());
                return parts.join("|");
            }
        """.trimIndent()
        assertEquals(
            "false|false|https://example.com/login|true|true|" +
                "2:cancelled:1730000000000|cancelled|cancelled|true|false|true",
            successValue(engine.execute(script(source), env)),
        )
        // show:false navigated with no preceding show; the only shows are
        // the explicit challenge show and the default open at the end.
        val firstOpen = browser.calls.indexOf("open:https://example.com/login")
        assertTrue(firstOpen >= 0)
        assertTrue(browser.calls.subList(0, firstOpen).none { it == "show" })
        assertEquals(2, browser.calls.count { it == "show" })
        assertTrue(browser.calls.contains("lastUserWaitOutcome"))
    }

    @Test
    fun `watchdog interrupts infinite loop but not async waiting`() = runBlocking {
        val fastEngine = QuickJsScriptEngine(client, cpuTimeoutMillis = 500)
        val loop = fastEngine.execute(script("while (true) {}"), environment)
        assertTrue(loop is ScriptResult.Failure)
        assertTrue((loop as ScriptResult.Failure).error.contains("CPU limit"))

        // Waiting longer than the CPU budget on a timer must survive.
        val waiting = fastEngine.execute(
            script(
                """
                async function main() {
                    await new Promise((resolve) => setTimeout(resolve, 1200));
                    return "selesai";
                }
                """.trimIndent(),
            ),
            environment,
        )
        assertEquals("selesai", successValue(waiting))
    }

    @Test
    fun `handler parked on an await that never settles ends as failure not running forever`() = runBlocking {
        // Regression: interruptEvaluation() alone cannot stop JS that is
        // not executing, so this used to hang until the 30-minute wall
        // clock with the Canvas stuck on Running. The watchdog must cancel
        // the evaluation and surface a final Failure.
        val fastEngine = QuickJsScriptEngine(client, cpuTimeoutMillis = 500)
        val result = withTimeout(10_000) {
            fastEngine.invokeNamedFunction(
                script(
                    """
                    async function buatAkun(inputs) {
                        await new Promise(() => {});
                        return "tidak pernah";
                    }
                    """.trimIndent(),
                ),
                environment,
                "buatAkun",
                mapOf("email" to "a@b.c"),
            )
        }
        assertTrue("expected Failure, got $result", result is ScriptResult.Failure)
        assertTrue((result as ScriptResult.Failure).error.contains("CPU limit"))
    }

    @Test
    fun `handler async error is a failure with the message`() = runBlocking {
        val result = engine.invokeNamedFunction(
            script(
                """
                async function buatAkun(inputs) {
                    await new Promise((resolve) => setTimeout(resolve, 10));
                    throw new Error("otp gagal");
                }
                """.trimIndent(),
            ),
            environment,
            "buatAkun",
            mapOf("email" to "a@b.c"),
        )
        assertTrue("expected Failure, got $result", result is ScriptResult.Failure)
        assertTrue((result as ScriptResult.Failure).error.contains("otp gagal"))
    }

    @Test
    fun `cancelling a polling handler stops it as cancellation`() = runBlocking {
        var outcome: String? = null
        val job = launch(Dispatchers.Default) {
            try {
                engine.invokeNamedFunction(
                    script(
                        """
                        async function buatAkun(inputs) {
                            while (true) {
                                await new Promise((resolve) => setTimeout(resolve, 50));
                            }
                        }
                        """.trimIndent(),
                    ),
                    environment,
                    "buatAkun",
                    mapOf("email" to "a@b.c"),
                )
                outcome = "returned"
            } catch (e: CancellationException) {
                outcome = "cancelled"
                throw e
            }
        }
        delay(400)
        job.cancel()
        withTimeout(5_000) { job.join() }
        assertEquals("cancelled", outcome)
    }

    @Test
    fun `cancelling a handler waiting on fetchAsync cancels the call`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("lambat")
                .setHeadersDelay(2_500, TimeUnit.MILLISECONDS),
        )
        val url = server.url("/otp").toString()
        var outcome: String? = null
        val job = launch(Dispatchers.Default) {
            try {
                engine.invokeNamedFunction(
                    script(
                        """
                        async function buatAkun(inputs) {
                            const res = await fetchAsync("$url");
                            return res.status;
                        }
                        """.trimIndent(),
                    ),
                    environment,
                    "buatAkun",
                    mapOf("email" to "a@b.c"),
                )
                outcome = "returned"
            } catch (e: CancellationException) {
                outcome = "cancelled"
                throw e
            }
        }
        // The request is really in flight before Batal is pressed.
        assertTrue(server.takeRequest(5, TimeUnit.SECONDS) != null)
        job.cancel()
        withTimeout(5_000) { job.join() }
        assertEquals("cancelled", outcome)
    }

    @Test
    fun `fetchAsync timeoutMs cuts a hanging fetch while handler is parked`() = runBlocking {
        // The temp-mail timeout contract: a JS Promise.race timer does
        // NOT cut a hanging fetchAsync (this test proved it: the handler
        // finished only when the fetch settled), so fetchAsync carries a
        // host-enforced timeoutMs deadline that cancels the OkHttp call
        // and answers status 0 + error "timeout after ...ms".
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("lambat")
                .setHeadersDelay(2_500, TimeUnit.MILLISECONDS),
        )
        val url = server.url("/inbox").toString()
        val startedAt = System.currentTimeMillis()
        val result = withTimeout(5_000) {
            engine.invokeNamedFunction(
                script(
                    """
                    async function buatAkun(inputs) {
                        const res = await fetchAsync("$url", { timeoutMs: 100 });
                        return res.status === 0 && /timeout/.test(res.error || "")
                            ? "timeout" : "fetch:" + res.status;
                    }
                    """.trimIndent(),
                ),
                environment,
                "buatAkun",
                mapOf("email" to "a@b.c"),
            )
        }
        assertEquals("\"timeout\"", successValue(result))
        assertTrue(
            "host timeout must cut the hanging fetch, took ${System.currentTimeMillis() - startedAt}ms",
            System.currentTimeMillis() - startedAt < 2_000,
        )
    }

    @Test
    fun `fetchAsync longer than cpu budget does not trip the watchdog`() = runBlocking {
        // Legit polling waits are in flight and must survive; completing a
        // wait longer than the CPU budget must not leave a stale activity
        // timestamp that interrupts the script right after it resumes.
        server.enqueue(
            MockResponse().setResponseCode(200).setBody("jadi")
                .setHeadersDelay(1_200, TimeUnit.MILLISECONDS),
        )
        val url = server.url("/otp").toString()
        val fastEngine = QuickJsScriptEngine(client, cpuTimeoutMillis = 500)
        val result = fastEngine.invokeNamedFunction(
            script(
                """
                async function buatAkun(inputs) {
                    const res = await fetchAsync("$url");
                    return res.status + ":" + res.text();
                }
                """.trimIndent(),
            ),
            environment,
            "buatAkun",
            mapOf("email" to "a@b.c"),
        )
        // Named-invoke string results are JSON-encoded (serializeResult).
        assertEquals("\"200:jadi\"", successValue(result))
    }

    @Test
    fun `js error reports file and line`() = runBlocking {
        val result = engine.execute(
            script("async function main() {\n    throw new Error('boom');\n}"),
            environment,
        )
        assertTrue(result is ScriptResult.Failure)
        val error = (result as ScriptResult.Failure).error
        assertTrue(error.contains("boom"))
        assertTrue(error.contains("test.js:2"))
    }

    @Test
    fun `missing function is a failure not a crash`() = runBlocking {
        val result = engine.invokeFunction(script("function ada() {}"), environment, "tidakAda")
        assertTrue(result is ScriptResult.Failure)
        assertTrue((result as ScriptResult.Failure).error.contains("tidakAda"))
    }

    private class FakeUi(private val logs: MutableList<String>) : ScriptUiBridge {
        val calls = mutableListOf<String>()
        override fun addInput(id: String, hint: String) { calls += "addInput:$id" }
        override fun addButton(label: String, functionName: String) {
            calls += "addButton:$label:$functionName"
        }
        override fun thumbnailPreview(url: String) { calls += "thumbnailPreview" }
        override fun videoPreview(url: String) { calls += "videoPreview" }
        override fun addImage(url: String, title: String, allowDownload: Boolean, headers: Map<String, String>) {
            calls += "addImage"
        }
        override fun addVideo(
            url: String, title: String, isStreamHls: Boolean,
            allowDownload: Boolean, headers: Map<String, String>,
        ) { calls += "addVideo" }
        override fun clear() { calls += "clear" }
        override fun addGrid(
            columns: Int, itemsJsonString: String, onClickFunction: String,
            headers: Map<String, String>,
        ) { calls += "addGrid" }
        override fun log(text: String) { logs += text }
        override fun saveFile(fileName: String, content: String, mimeType: String): String =
            "content://fake/$fileName"
    }

    private class FakeBrowser : ScriptBrowserBridge {
        val calls = mutableListOf<String>()
        private var currentUrl = ""
        private var visible = false
        var userWaitResult = "done"
        override fun open(url: String, timeoutMs: Long): Boolean {
            calls += "open:$url"
            currentUrl = url
            return true
        }
        override fun type(selector: String, text: String): Boolean {
            calls += "type:$selector:$text"
            return true
        }
        override fun click(selector: String): Boolean {
            calls += "click:$selector"
            if (selector == "#go") currentUrl = "https://example.com/dashboard"
            return true
        }
        override fun waitForSelector(selector: String, timeoutMs: Long): Boolean = true
        override fun evaluate(script: String): String = when {
            script.contains("querySelector") && script.contains("!== null") -> "true"
            script.contains("querySelector") -> "{\"success\":true}"
            script.contains("document.title") -> "\"Login Page\""
            script.contains("1 + 2") || script.contains("1+2") -> "3"
            else -> "\"Login Page\""
        }
        override fun getHtml(): String = "<html><title>Login Page</title></html>"
        override fun close() { calls += "close"; visible = false }
        override fun url(): String = currentUrl
        override fun title(): String = "Login Page"
        override fun sleep(ms: Long): Boolean {
            Thread.sleep(ms)
            return true
        }
        override fun getCookies(): String =
            "[{\"name\":\"sid\",\"value\":\"abc\",\"domain\":\"example.com\",\"path\":\"/\"}]"
        override fun screenshot(path: String, quality: Int): String = "/tmp/shot.png"
        override fun show(): Boolean { calls += "show"; visible = true; return true }
        override fun hide(): Boolean { calls += "hide"; visible = false; return true }
        override fun isVisible(): Boolean = visible
        override fun waitForUser(timeoutMs: Long): String {
            calls += "waitForUser:$timeoutMs"
            visible = false
            return userWaitResult
        }
        var userWaitOutcomeJson = "{\"seq\":2,\"outcome\":\"cancelled\",\"atMs\":1730000000000}"
        override fun lastUserWaitOutcome(): String {
            calls += "lastUserWaitOutcome"
            return userWaitOutcomeJson
        }
    }

    private class FakeSettings : ScriptSettingsBridge {
        val values = mutableMapOf("quality" to "1080p", "enabled" to "true")
        private val storage = mutableMapOf<String, String>()
        val secure = mutableMapOf<String, String>()
        override fun snapshot(): Map<String, String> = values.toMap()
        override fun types(): Map<String, String> =
            mapOf("quality" to "string", "enabled" to "boolean")
        override fun setValue(key: String, value: String) { values[key] = value }
        override fun storageSet(key: String, value: String) { storage[key] = value }
        override fun storageGet(key: String): String? = storage[key]
        override fun storageRemove(key: String) { storage.remove(key) }
        override fun storageClear() { storage.clear() }
        override fun secureSet(key: String, value: String) { secure[key] = value }
        override fun secureGet(key: String): String? = secure[key]
        override fun secureRemove(key: String) { secure.remove(key) }
        override fun secureClear() { secure.clear() }
    }
}
