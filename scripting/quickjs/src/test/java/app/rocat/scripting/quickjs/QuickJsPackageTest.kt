package app.rocat.scripting.quickjs

import app.rocat.scripting.api.FetchResult
import app.rocat.scripting.api.ScriptBrowserBridge
import app.rocat.scripting.api.ScriptResult
import app.rocat.scripting.api.ScriptUiBridge
import app.rocat.scripting.api.model.DefaultScriptEnvironment
import app.rocat.scripting.api.model.Script
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class QuickJsPackageTest {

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

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun pkg(
        files: Map<String, String>,
        entryPath: String = "main.js",
        allowedDomains: List<String> = emptyList(),
        tcpAllowed: Boolean = false,
        tcpHosts: List<String> = emptyList(),
    ): Script = Script(
        id = "test-pkg",
        name = "Test Pkg",
        source = files.getValue(entryPath),
        files = files,
        allowedDomains = allowedDomains,
        entryPath = entryPath,
        tcpAllowed = tcpAllowed,
        tcpHosts = tcpHosts,
    )

    /** Loopback echo server; returns its port. Stays up until [closeEchoServer]. */
    private var echoServer: ServerSocket? = null

    private fun startEchoServer(): Int {
        val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        echoServer = server
        thread(isDaemon = true, name = "quickjs-test-echo") {
            try {
                while (true) {
                    val socket = server.accept()
                    thread(isDaemon = true) {
                        try {
                            val input = socket.getInputStream()
                            val output = socket.getOutputStream()
                            val buffer = ByteArray(4096)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                                output.flush()
                            }
                        } catch (_: IOException) {
                        } finally {
                            try {
                                socket.close()
                            } catch (_: IOException) {
                            }
                        }
                    }
                }
            } catch (_: IOException) {
                // Server closed by the test.
            }
        }
        return server.localPort
    }

    private fun closeEchoServer() {
        try {
            echoServer?.close()
        } catch (_: IOException) {
        }
        echoServer = null
    }

    private fun successValue(result: ScriptResult): String {
        assertTrue("expected Success, got $result", result is ScriptResult.Success)
        return (result as ScriptResult.Success).value
    }

    private fun failureError(result: ScriptResult): String {
        assertTrue("expected Failure, got $result", result is ScriptResult.Failure)
        return (result as ScriptResult.Failure).error
    }

    @Test
    fun `require relative resolution cache json and dirname`() = runBlocking {
        val script = pkg(
            mapOf(
                "manifest.json" to "{}",
                "main.js" to """
                    const a = require("./lib/counter");
                    const b = require("./lib/counter.js");
                    const helper = require("./lib");
                    const data = require("./data/config.json");
                    const nested = require("./lib/deep/nested");
                    function main() {
                        return [
                            a === b,
                            a.count(),
                            helper.name,
                            data.token,
                            nested.where,
                            nested.up,
                            __filename,
                            __dirname,
                            typeof require("crypto").createHash,
                            typeof require("node:path").join
                        ].join("|");
                    }
                """.trimIndent(),
                "lib/counter.js" to """
                    let n = 0;
                    n++;
                    exports.count = function () { return n; };
                    exports.dirname = __dirname;
                    exports.filename = __filename;
                """.trimIndent(),
                "lib/index.js" to "module.exports = { name: 'index-helper' };",
                "data/config.json" to """{"token":"abc123"}""",
                "lib/deep/nested.js" to """
                    const counter = require("../counter");
                    module.exports = {
                        where: __dirname + ":" + __filename,
                        up: counter.dirname + ":" + counter.filename
                    };
                """.trimIndent(),
            ),
        )
        assertEquals(
            "true|1|index-helper|abc123|lib/deep:lib/deep/nested.js|lib:lib/counter.js|" +
                "main.js|.|function|function",
            successValue(engine.execute(script, environment)),
        )
    }

    @Test
    fun `require circular sees partial exports`() = runBlocking {
        val script = pkg(
            mapOf(
                "main.js" to """
                    const a = require("./a");
                    function main() { return a.name + ":" + a.bName + ":" + a.bSawA; }
                """.trimIndent(),
                "a.js" to """
                    exports.name = "a";
                    const b = require("./b");
                    exports.bName = b.name;
                    exports.bSawA = b.sawA;
                """.trimIndent(),
                "b.js" to """
                    const a = require("./a");
                    exports.name = "b";
                    exports.sawA = a.name;
                """.trimIndent(),
            ),
        )
        assertEquals("a:b:a", successValue(engine.execute(script, environment)))
    }

    @Test
    fun `require escape missing and absolute give clear errors`() = runBlocking {
        val escape = pkg(
            mapOf("main.js" to "function main() { return require('../outside'); }"),
        )
        assertTrue(failureError(engine.execute(escape, environment)).contains("escapes"))

        val missing = pkg(
            mapOf("main.js" to "function main() { return require('./lib/nope'); }"),
        )
        val missingError = failureError(engine.execute(missing, environment))
        assertTrue(missingError.contains("not found in script package"))
        assertTrue(missingError.contains("lib/nope.js"))

        val absolute = pkg(
            mapOf("main.js" to "function main() { return require('/etc/passwd'); }"),
        )
        assertTrue(failureError(engine.execute(absolute, environment)).contains("absolute"))
    }

    @Test
    fun `esm import relative nested json text and builtin`() = runBlocking {
        val script = pkg(
            mapOf(
                "src/main.js" to """
                    import { greet } from "./lib/greet.js";
                    import config from "./data.json" with { type: "json" };
                    import plain from "./plain.json";
                    import note from "./note.txt" with { type: "text" };
                    import { createHash } from "crypto";
                    const digest = createHash("sha256").update("abc").digest("hex").slice(0, 8);
                    returns([greet("rocky"), config.token, plain.n, note.trim(), digest].join("|"));
                """.trimIndent(),
                "src/lib/greet.js" to """
                    import { shout } from "../util/shout.js";
                    export function greet(name) { return shout("halo " + name); }
                """.trimIndent(),
                "src/util/shout.js" to "export function shout(s) { return s.toUpperCase(); }",
                "src/data.json" to """{"token":"tok-1"}""",
                "src/plain.json" to """{"n":42}""",
                "src/note.txt" to "catatan paket\n",
            ),
            entryPath = "src/main.js",
        )
        assertEquals(
            "HALO ROCKY|tok-1|42|catatan paket|ba7816bf",
            successValue(engine.execute(script, environment)),
        )
    }

    @Test
    fun `esm unknown and missing specifiers give clear errors`() = runBlocking {
        val unknown = pkg(
            mapOf("main.js" to """import fs from "fs"; returns(typeof fs);"""),
        )
        val unknownError = failureError(engine.execute(unknown, environment))
        assertTrue(unknownError.contains("fs"))
        assertTrue(unknownError.contains("ZIP"))

        val missing = pkg(
            mapOf("main.js" to """import { x } from "./lib/nope.js"; returns(x);"""),
        )
        val missingError = failureError(engine.execute(missing, environment))
        assertTrue(missingError.contains("./lib/nope.js"))
        assertTrue(missingError.contains("not found in script package"))

        val escape = pkg(
            mapOf("main.js" to """import { x } from "../outside.js"; returns(x);"""),
        )
        assertTrue(failureError(engine.execute(escape, environment)).contains("escapes"))
    }

    @Test
    fun `package entry onLaunch and button handlers declaration and exports style`() = runBlocking {
        val logs = mutableListOf<String>()
        val ui = object : ScriptUiBridge {
            override fun addInput(id: String, hint: String) { logs += "input:$id" }
            override fun addButton(label: String, functionName: String) {
                logs += "button:$label:$functionName"
            }
            override fun thumbnailPreview(url: String) {}
            override fun videoPreview(url: String) {}
            override fun addImage(
                url: String, title: String, allowDownload: Boolean, headers: Map<String, String>,
            ) {}
            override fun addVideo(
                url: String, title: String, isStreamHls: Boolean,
                allowDownload: Boolean, headers: Map<String, String>,
            ) {}
            override fun clear() { logs += "clear" }
            override fun addGrid(
                columns: Int, itemsJsonString: String, onClickFunction: String,
                headers: Map<String, String>,
            ) {}
            override fun log(text: String) { logs += text }
            override fun saveFile(fileName: String, content: String, mimeType: String): String = ""
        }
        val env = DefaultScriptEnvironment(
            fetchImpl = { _, _, _, _ -> FetchResult(200, emptyMap(), "") },
            ui = ui,
        )
        val declarationStyle = pkg(
            mapOf(
                "main.js" to """
                    const lib = require("./lib");
                    function onLaunch() {
                        RoCatUI.clear();
                        RoCatUI.addButton(lib.label, "doSearch");
                    }
                    async function doSearch(inputs) { return lib.label + ":" + inputs.q; }
                """.trimIndent(),
                "lib.js" to "module.exports = { label: 'Cari' };",
            ),
        )
        assertEquals(
            "",
            successValue(engine.invokeNamedFunction(declarationStyle, env, "onLaunch", emptyMap())),
        )
        assertTrue(logs.contains("button:Cari:doSearch"))
        assertEquals(
            "\"Cari:anime\"",
            successValue(
                engine.invokeNamedFunction(
                    declarationStyle, env, "doSearch", mapOf("q" to "anime"),
                ),
            ),
        )

        val exportsStyle = pkg(
            mapOf(
                "main.js" to """
                    module.exports = {
                        onLaunch: function () { RoCatUI.log("launched"); },
                        main: function () { return "from-exports"; }
                    };
                """.trimIndent(),
            ),
        )
        assertEquals(
            "",
            successValue(engine.invokeNamedFunction(exportsStyle, env, "onLaunch", emptyMap())),
        )
        assertTrue(logs.contains("launched"))
        assertEquals("from-exports", successValue(engine.execute(exportsStyle, env)))
    }

    @Test
    fun `domain guard fetch sync async and redirects`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("ok-body"))
        server.enqueue(
            MockResponse().setResponseCode(302).setHeader("Location", "/final"),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("final-body"))
        server.enqueue(
            MockResponse().setResponseCode(302)
                .setHeader("Location", "https://evil.example/steal"),
        )
        val base = server.url("/").toString().trimEnd('/')
        val script = pkg(
            mapOf(
                "main.js" to """
                    async function main() {
                        const out = [];
                        out.push(fetch("$base/data").text());
                        out.push(fetch("$base/redir").text());
                        try { fetch("https://evil.example/x"); out.push("sync-allowed"); }
                        catch (e) { out.push("sync-denied:" + e.message); }
                        try { await fetchAsync("https://evil.example/y"); out.push("async-allowed"); }
                        catch (e) { out.push("async-denied:" + e.message); }
                        try { fetch("$base/redir-evil"); out.push("redir-allowed"); }
                        catch (e) { out.push("redir-denied:" + e.message); }
                        return out.join("\n");
                    }
                """.trimIndent(),
            ),
            allowedDomains = listOf("localhost", "127.0.0.1"),
        )
        val value = successValue(engine.execute(script, environment))
        val lines = value.lines()
        assertEquals("ok-body", lines[0])
        assertEquals("final-body", lines[1])
        assertTrue(lines[2].startsWith("sync-denied:"))
        assertTrue(lines[2].contains("evil.example"))
        assertTrue(lines[2].contains("permissions.domains"))
        assertTrue(lines[3].startsWith("async-denied:"))
        assertTrue(lines[3].contains("evil.example"))
        assertTrue(lines[4].startsWith("redir-denied:"))
        assertTrue(lines[4].contains("evil.example"))
        assertTrue(lines[4].contains("permissions.domains"))
    }

    @Test
    fun `domain guard page open and goto`() = runBlocking {
        val browser = FakeBrowser()
        val env = DefaultScriptEnvironment(
            fetchImpl = { _, _, _, _ -> FetchResult(200, emptyMap(), "") },
            browser = browser,
        )
        val script = pkg(
            mapOf(
                "main.js" to """
                    function main() {
                        const out = [];
                        out.push(RoCatPage.open("https://api.manus.im/login"));
                        try { page.goto("https://evil.example/login"); out.push("goto-allowed"); }
                        catch (e) { out.push("goto-denied:" + e.message); }
                        try { RoCatPage.open("https://manus.im.evil.example/"); out.push("open-allowed"); }
                        catch (e) { out.push("open-denied"); }
                        return out.join("\n");
                    }
                """.trimIndent(),
            ),
            allowedDomains = listOf("manus.im"),
        )
        val lines = successValue(engine.execute(script, env)).lines()
        assertEquals("true", lines[0])
        assertTrue(lines[1].startsWith("goto-denied:"))
        assertTrue(lines[1].contains("evil.example"))
        assertTrue(lines[1].contains("permissions.domains"))
        assertEquals("open-denied", lines[2])
        assertEquals(listOf("open:https://api.manus.im/login"), browser.calls)
    }

    @Test
    fun `unrestricted package fetches anywhere`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody("bebas"))
        val url = server.url("/x").toString()
        val script = pkg(
            mapOf("main.js" to "function main() { return fetch(\"$url\").text(); }"),
        )
        assertEquals("bebas", successValue(engine.execute(script, environment)))
    }

    @Test
    fun `rocat tcp and zlib plus net and zlib shims`() = runBlocking {
        val port = startEchoServer()
        try {
            val script = pkg(
                mapOf(
                    "main.js" to """
                        async function main() {
                            const out = [];
                            // RoCat.tcp contract: base64 write/read, EOF-free echo.
                            const sock = await RoCat.tcp.connect("127.0.0.1", $port, { timeoutMs: 3000 });
                            out.push("open:" + sock.isOpen());
                            await sock.write(Buffer.from("hello").toString("base64"));
                            const chunk = await sock.read({ timeoutMs: 3000, maxBytes: 2 });
                            out.push("chunk:" + Buffer.from(chunk, "base64").toString());
                            const rest = await sock.read({ timeoutMs: 3000 });
                            out.push("rest:" + Buffer.from(rest, "base64").toString());
                            try {
                                await sock.read({ timeoutMs: 120 });
                                out.push("timeout:none");
                            } catch (e) {
                                out.push("timeout:" + (e.message.indexOf("timed out") >= 0));
                            }
                            sock.close();
                            out.push("closed:" + !sock.isOpen());

                            // RoCat.zlib + require("zlib") roundtrips.
                            const data = Buffer.from("zlib-data-".repeat(40));
                            const zc = RoCat.zlib.zstdCompress(data.toString("base64"));
                            out.push("zstd:" + (Buffer.from(RoCat.zlib.zstdDecompress(zc), "base64").equals(data)));
                            const dc = RoCat.zlib.deflate(data.toString("base64"));
                            out.push("deflate:" + (Buffer.from(RoCat.zlib.inflate(dc), "base64").equals(data)));
                            const zlib = require("node:zlib");
                            out.push("shim-zstd:" + zlib.zstdDecompressSync(zlib.zstdCompressSync(data)).equals(data));
                            out.push("shim-inflate:" + zlib.inflateSync(zlib.deflateSync(data)).equals(data));
                            try {
                                zlib.inflateSync(Buffer.from(dc, "base64"), { maxOutputLength: 8 });
                                out.push("cap:none");
                            } catch (e) {
                                out.push("cap:" + (e.message.indexOf("maxOutputLength") >= 0));
                            }
                            try {
                                RoCat.zlib.inflate(Buffer.from("garbage!!").toString("base64"));
                                out.push("corrupt:none");
                            } catch (e) {
                                out.push("corrupt:threw");
                            }

                            // require("net"): events, Buffer data, end/close.
                            const net = require("net");
                            const netResult = await new Promise((resolve) => {
                                const events = [];
                                let received = "";
                                const client = net.connect({ host: "127.0.0.1", port: $port }, () => {
                                    events.push("connect");
                                    client.write("ping");
                                    client.setNoDelay(true);
                                });
                                client.on("data", (d) => {
                                    events.push("data:" + Buffer.isBuffer(d));
                                    received += d.toString();
                                    if (received === "ping") client.end();
                                });
                                client.on("end", () => events.push("end"));
                                client.on("error", (e) => events.push("error:" + e.message));
                                client.on("close", (hadError) => {
                                    events.push("close:" + hadError);
                                    resolve(events.join(","));
                                });
                            });
                            out.push("net:" + netResult);
                            return out.join("|");
                        }
                    """.trimIndent(),
                ),
                tcpAllowed = true,
            )
            assertEquals(
                "open:true|chunk:he|rest:llo|timeout:true|closed:true|" +
                    "zstd:true|deflate:true|shim-zstd:true|shim-inflate:true|" +
                    "cap:true|corrupt:threw|net:connect,data:true,end,close:false",
                successValue(engine.execute(script, environment)),
            )
        } finally {
            closeEchoServer()
        }
    }

    @Test
    fun `esm imports of net and zlib builtins`() = runBlocking {
        val port = startEchoServer()
        try {
            val script = pkg(
                mapOf(
                    "main.js" to """
                        import net from "node:net";
                        import { zstdCompressSync, zstdDecompressSync } from "node:zlib";
                        async function main() {
                            const data = Buffer.from("esm-zlib");
                            const roundtrip = zstdDecompressSync(zstdCompressSync(data)).equals(data);
                            const echoed = await new Promise((resolve, reject) => {
                                const client = net.connect($port, "127.0.0.1", () => {
                                    client.write("esm");
                                });
                                client.on("data", (d) => {
                                    client.destroy();
                                    resolve(d.toString());
                                });
                                client.on("error", reject);
                            });
                            return roundtrip + "|" + echoed;
                        }
                    """.trimIndent(),
                ),
                tcpAllowed = true,
            )
            assertEquals("true|esm", successValue(engine.execute(script, environment)))
        } finally {
            closeEchoServer()
        }
    }

    @Test
    fun `tcp denied without permission and restricted by tcpHosts`() = runBlocking {
        val port = startEchoServer()
        try {
            val source = """
                async function main() {
                    const out = [];
                    try {
                        await RoCat.tcp.connect("127.0.0.1", $port, { timeoutMs: 500 });
                        out.push("rocat:allowed");
                    } catch (e) {
                        out.push("rocat:" + e.message);
                    }
                    const net = require("net");
                    const netError = await new Promise((resolve) => {
                        const client = net.connect({ host: "127.0.0.1", port: $port });
                        client.on("error", (e) => resolve(e.message));
                        client.on("connect", () => resolve("allowed"));
                    });
                    out.push("net:" + netError);
                    return out.join("\n");
                }
            """.trimIndent()

            // Package without permissions.tcp.
            val denied = successValue(
                engine.execute(pkg(mapOf("main.js" to source)), environment),
            ).lines()
            assertTrue(denied[0].contains("TCP permission denied"))
            assertTrue(denied[0].contains("\"tcp\": true"))
            assertTrue(denied[1].contains("TCP permission denied"))

            // Single-file script (no manifest at all) is denied the same way.
            val singleFile = Script(
                id = "single",
                name = "Single",
                source = source,
            )
            val singleDenied = successValue(engine.execute(singleFile, environment)).lines()
            assertTrue(singleDenied[0].contains("TCP permission denied"))

            // tcp allowed but host outside permissions.tcpHosts.
            val restricted = successValue(
                engine.execute(
                    pkg(
                        mapOf("main.js" to source),
                        tcpAllowed = true,
                        tcpHosts = listOf("example.com"),
                    ),
                    environment,
                ),
            ).lines()
            assertTrue(restricted[0].contains("permissions.tcpHosts"))
            assertTrue(restricted[0].contains("example.com"))
        } finally {
            closeEchoServer()
        }
    }

    private class FakeBrowser : ScriptBrowserBridge {
        val calls = mutableListOf<String>()
        override fun open(url: String, timeoutMs: Long): Boolean {
            calls += "open:$url"
            return true
        }
        override fun type(selector: String, text: String): Boolean = true
        override fun click(selector: String): Boolean = true
        override fun waitForSelector(selector: String, timeoutMs: Long): Boolean = true
        override fun evaluate(script: String): String = "null"
        override fun getHtml(): String = ""
        override fun close() {}
        override fun url(): String = calls.lastOrNull()?.removePrefix("open:") ?: ""
        override fun title(): String = ""
    }
}
