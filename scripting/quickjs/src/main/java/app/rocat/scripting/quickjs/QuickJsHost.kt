package app.rocat.scripting.quickjs

import app.rocat.core.common.log.AppLog
import app.rocat.scripting.api.DomainPolicy
import app.rocat.scripting.api.FetchResult
import app.rocat.scripting.api.JsoupBridge
import app.rocat.scripting.api.JsoupElement
import app.rocat.scripting.api.ScriptEnvironment
import app.rocat.scripting.api.ScriptZlib
import app.rocat.scripting.api.network.ScriptTcpBridge
import app.rocat.scripting.api.network.TcpAccess
import app.rocat.scripting.api.network.scriptFetch
import app.rocat.scripting.api.scriptpackage.PackagePaths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Host side of the QuickJS prelude. Every call crosses as one JSON string
 * `{"op": "...", "payload": {...}}` and returns `{"value": ...}` or
 * `{"__error": "..."}` (the prelude rethrows the latter as a JS Error).
 *
 * [lastJsActivityMillis] / [inFlightHostCalls] feed the engine watchdog: a
 * script that stops calling into the host and has nothing in flight for the
 * CPU budget is busy-looping in pure JS and gets interrupted, while a script
 * waiting on fetch/timer/page work is left alone.
 */
internal class QuickJsHost(
    private val client: OkHttpClient,
    private val environment: ScriptEnvironment,
    /** ZIP package text files (POSIX paths); empty for single-file scripts. */
    private val packageFiles: Map<String, String> = emptyMap(),
    /** Manifest `permissions.domains`; empty = unrestricted. */
    private val allowedDomains: List<String> = emptyList(),
    /** Manifest `permissions.tcp`/`tcpHosts`; default denies all TCP. */
    tcpAccess: TcpAccess = TcpAccess(),
) {
    /**
     * Raw TCP sockets of this run (`RoCat.tcp` / `net` shim). Each permitted
     * connect attempt is recorded in the diagnostic log with host+port only.
     */
    private val tcpBridge = ScriptTcpBridge(tcpAccess) { host, port ->
        AppLog.diagnostic("Tcp", mapOf("host" to host, "port" to port))
    }
    val result = AtomicReference<String?>(null)

    /**
     * Entry-point completion signal from the prelude (`__rocatFinish` /
     * `__rocatInvokeFn` finally). quickjs-kt `evaluate` returns as soon as
     * the entry IIFE parks on an await with no host job pending (the raw
     * value is a pending Promise), so the engine waits on this flag —
     * bounded by the watchdog/wall clock — instead of reporting Success
     * while the handler is still running.
     */
    val finished = java.util.concurrent.atomic.AtomicBoolean(false)
    val entryError = AtomicReference<String?>(null)
    val lastJsActivityMillis = AtomicLong(System.currentTimeMillis())
    val inFlightHostCalls = AtomicInteger(0)

    private val delayJobs = ConcurrentHashMap<Long, Job>()
    private val domElements = ConcurrentHashMap<Long, JsoupElement>()
    private val domSeq = AtomicLong(0)
    private val secureRandom = SecureRandom()

    fun touch() {
        lastJsActivityMillis.set(System.currentTimeMillis())
    }

    fun cancelAllDelays() {
        delayJobs.values.forEach { it.cancel() }
        delayJobs.clear()
    }

    /**
     * Closes every TCP socket of this run. The engine calls this when the
     * run finishes or is cancelled; closing also unblocks reads/connects
     * still parked on a socket.
     */
    fun closeAllSockets() {
        tcpBridge.closeAll()
    }

    /** Synchronous binding entry point (`__rocatHost`). */
    fun handleSync(requestJson: String): String {
        touch()
        inFlightHostCalls.incrementAndGet()
        return try {
            val (op, payload) = parseRequest(requestJson)
            encodeValue(dispatch(op, payload, async = false))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            encodeError(e)
        } finally {
            // Touch BEFORE dropping the in-flight count: the watchdog
            // fires on (inFlight == 0 && idle > budget), and a long sync
            // host call (waitForUser, page open) must not leave a stale
            // last-activity timestamp for it to trip on in between.
            touch()
            inFlightHostCalls.decrementAndGet()
        }
    }

    /** Async binding entry point (`__rocatHostAsync`); JS sees a Promise. */
    suspend fun handleAsync(requestJson: String): String {
        touch()
        inFlightHostCalls.incrementAndGet()
        return try {
            val (op, payload) = parseRequest(requestJson)
            val value = when (op) {
                "fetch" -> fetchValue(payload, suspendFetch(payload))
                "tcp.connect" -> buildJsonObject {
                    put(
                        "id",
                        tcpBridge.connect(
                            payload.str("host"),
                            payload.int("port"),
                            payload.long("timeoutMs", 0),
                        ),
                    )
                }
                "tcp.write" -> {
                    tcpBridge.write(payload.long("id", -1), payload.str("dataBase64"))
                    JsonNull
                }
                // Returns a base64 chunk, or JsonNull on EOF; a read timeout
                // throws and reaches JS as a rejected Promise (contract).
                "tcp.read" -> tcpBridge.read(
                    payload.long("id", -1),
                    payload.long("timeoutMs", 0),
                    payload.int("maxBytes"),
                )?.let { JsonPrimitive(it) } ?: JsonNull
                "delay" -> {
                    val ms = payload.long("ms", 0).coerceIn(0, MAX_DELAY_MS)
                    val id = payload.long("id", -1)
                    val job = currentCoroutineContext()[Job]
                    if (job != null && id >= 0) delayJobs[id] = job
                    try {
                        delay(ms)
                    } finally {
                        if (id >= 0) delayJobs.remove(id)
                    }
                    JsonNull
                }
                else -> dispatch(op, payload, async = true)
            }
            encodeValue(value)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            encodeError(e)
        } finally {
            // Same ordering as handleSync, and touch at all: without it a
            // fetchAsync/delay longer than the CPU budget left
            // last-activity at its start time, so the watchdog could
            // interrupt a healthy polling script the moment its long
            // wait completed and the in-flight count hit zero.
            touch()
            inFlightHostCalls.decrementAndGet()
        }
    }

    private fun parseRequest(requestJson: String): Pair<String, JsonObject> {
        val root = Json.parseToJsonElement(requestJson).jsonObject
        val op = root["op"]?.jsonPrimitive?.contentOrNull ?: error("missing op")
        val payload = (root["payload"] as? JsonObject) ?: JsonObject(emptyMap())
        return op to payload
    }

    private fun encodeValue(value: JsonElement): String =
        buildJsonObject { put("value", value) }.toString()

    private fun encodeError(e: Throwable): String =
        buildJsonObject { put("__error", e.message ?: e.javaClass.simpleName) }.toString()

    private fun dispatch(op: String, payload: JsonObject, async: Boolean): JsonElement {
        return when {
            op == "console" -> console(payload)
            op == "setResult" -> {
                result.set(payload.str("value"))
                JsonNull
            }
            op == "setError" -> {
                entryError.set(payload.str("value"))
                JsonNull
            }
            op == "finish" -> {
                finished.set(true)
                JsonNull
            }
            op == "cancelDelay" -> {
                delayJobs.remove(payload.long("id", -1))?.cancel()
                JsonNull
            }
            op == "fetch" -> {
                // Synchronous fetch, Rhino-compatible. The async path never
                // reaches here (handleAsync intercepts it).
                val fetched = runBlocking { suspendFetch(payload) }
                fetchValue(payload, fetched)
            }
            op == "package.read" -> packageRead(payload)
            op.startsWith("tcp.") -> tcpSync(op.removePrefix("tcp."), payload)
            op.startsWith("zlib.") -> zlib(op.removePrefix("zlib."), payload)
            op.startsWith("ui.") -> ui(op.removePrefix("ui."), payload)
            op.startsWith("dom.") -> dom(op.removePrefix("dom."), payload)
            op.startsWith("page.") -> page(op.removePrefix("page."), payload)
            op.startsWith("settings.") -> settings(op.removePrefix("settings."), payload)
            op.startsWith("crypto.") -> crypto(op.removePrefix("crypto."), payload)
            else -> error("Unknown host op: $op")
        }
    }

    private fun console(payload: JsonObject): JsonElement {
        val level = payload.str("level", "log")
        val text = payload.str("text")
        val prefix = when (level) {
            "warn" -> "[warn] "
            "error" -> "[error] "
            "debug" -> "[debug] "
            else -> ""
        }
        try {
            environment.ui?.log(prefix + text)
        } catch (_: Throwable) {
            // Logging must never break the script.
        }
        return JsonNull
    }

    /**
     * Reads one text file from the running ZIP package for the prelude's
     * relative `require()`. Returns `{path, content}`, or `null` when the
     * (normalized) path is not in the package so the prelude can try the next
     * resolution candidate. Paths escaping the package are an error, never a
     * silent miss.
     */
    private fun packageRead(payload: JsonObject): JsonElement {
        val requested = payload.str("path")
        val normalized = PackagePaths.normalize(requested)
            ?: error(
                "package.read(\"$requested\"): path escapes the script package " +
                    "or is not package-relative",
            )
        val content = packageFiles[normalized] ?: return JsonNull
        return buildJsonObject {
            put("path", normalized)
            put("content", content)
        }
    }

    /** Synchronous TCP ops; connect/write/read are async (see handleAsync). */
    private fun tcpSync(method: String, p: JsonObject): JsonElement = when (method) {
        "close" -> {
            tcpBridge.close(p.long("id", -1))
            JsonNull
        }
        "shutdown" -> {
            tcpBridge.shutdownOutput(p.long("id", -1))
            JsonNull
        }
        "isOpen" -> JsonPrimitive(tcpBridge.isOpen(p.long("id", -1)))
        else -> error("Unknown tcp method: $method")
    }

    /** Synchronous compression; base64 in, base64 out, errors throw to JS. */
    private fun zlib(method: String, p: JsonObject): JsonElement {
        val data = p.str("dataBase64")
        val maxOutputLength = p.int("maxOutputLength")
        return JsonPrimitive(
            when (method) {
                "zstdCompress" -> ScriptZlib.zstdCompressBase64(data, maxOutputLength)
                "zstdDecompress" -> ScriptZlib.zstdDecompressBase64(data, maxOutputLength)
                "inflate" -> ScriptZlib.inflateBase64(data, maxOutputLength)
                "deflate" -> ScriptZlib.deflateBase64(data, maxOutputLength)
                else -> error("Unknown zlib method: $method")
            },
        )
    }

    private suspend fun suspendFetch(payload: JsonObject): FetchResult {
        val url = payload.str("url")
        // Manifest domain permissions; scriptFetch re-checks and also guards
        // every redirect hop. Denial throws and reaches JS as an Error.
        DomainPolicy.checkUrl(allowedDomains, url, action = "fetch")
        val method = payload.str("method", "GET")
        val headers = payload.stringMap("headers")
        val body = payload["body"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
        val mime = headers.entries.firstOrNull { it.key.equals("Content-Type", true) }?.value
            ?: "application/json; charset=utf-8"
        // Host-enforced per-request timeout: a JS Promise.race timer does
        // NOT cut a hanging fetchAsync (quickjs-kt pumps async jobs only
        // as they settle — proven by CI test), so the deadline must live
        // here, where cancellation also cancels the OkHttp call.
        val timeoutMs = payload.long("timeoutMs", 0)
        if (timeoutMs <= 0) {
            return client.scriptFetch(url, method, headers, body, mime, allowedDomains)
        }
        return kotlinx.coroutines.withTimeoutOrNull(timeoutMs) {
            client.scriptFetch(url, method, headers, body, mime, allowedDomains)
        }
            ?: FetchResult(
                status = 0,
                headers = emptyMap(),
                body = "",
                error = "timeout after ${timeoutMs}ms",
            )
    }

    private fun fetchValue(payload: JsonObject, fetched: FetchResult): JsonElement =
        buildJsonObject {
            put("status", fetched.status)
            put("statusText", fetched.statusText)
            put("ok", fetched.ok)
            put("url", payload.str("url"))
            put("body", fetched.body)
            if (fetched.error != null) put("error", fetched.error) else put("error", JsonNull)
            putJsonObject("headers") {
                fetched.headers.forEach { (k, v) -> put(k, v) }
            }
        }

    private fun ui(method: String, p: JsonObject): JsonElement {
        val ui = environment.ui ?: return JsonNull
        return try {
            when (method) {
                "addInput" -> ui.addInput(p.str("id"), p.str("hint"))
                "addButton" -> ui.addButton(
                    p.str("label"), p.str("functionName"),
                    p.str("variant"), p.str("icon"), p.str("width"),
                )
                "thumbnailPreview" -> ui.thumbnailPreview(p.str("url"))
                "videoPreview" -> ui.videoPreview(p.str("url"))
                "addImage" -> ui.addImage(
                    p.str("url"), p.str("title"), p.bool("allowDownload", true),
                    p.stringMap("headers"), p.bool("seamless"),
                )
                "addVideo" -> ui.addVideo(
                    p.str("url"), p.str("title"), p.bool("isStreamHls"),
                    p.bool("allowDownload", true), p.stringMap("headers"),
                )
                "clear" -> ui.clear()
                "addGrid" -> ui.addGrid(
                    p.int("columns", 3), p.str("itemsJson"),
                    p.str("onClickFunction"), p.stringMap("headers"),
                )
                "log" -> ui.log(p.str("text"))
                "save" -> return JsonPrimitive(
                    ui.saveFile(p.str("fileName"), p.str("content"), p.str("mimeType", "text/plain")),
                )
                "decodeBase64" -> return JsonPrimitive(ui.decodeBase64(p.str("input")))
                "addJsonLog" -> ui.addJsonLog(p.str("dataJson"), p.str("title"), p.bool("allowCopy", true))
                "addHtmlPreview" -> ui.addHtmlPreview(p.str("htmlContent"), p.str("title"))
                "addAudio" -> ui.addAudio(
                    p.str("url"), p.str("title"), p.bool("allowDownload", true), p.stringMap("headers"),
                )
                "addAlert" -> ui.addAlert(p.str("message"), p.str("type", "info"))
                "addBadgeGroup" -> ui.addBadgeGroup(p.str("badgesJson"))
                "addText" -> ui.addText(p.str("content"), p.str("style", "body"))
                "addDivider" -> ui.addDivider(p.int("thickness", 1), p.str("color", "#cccccc"))
                "addCheckbox" -> ui.addCheckbox(p.str("id"), p.str("label"), p.bool("checked"))
                "addToggle" -> ui.addToggle(p.str("id"), p.str("label"), p.bool("checked"))
                "addDropdown" -> ui.addDropdown(
                    p.str("id"), p.stringList("options"), p.str("selected"), p.str("label"),
                )
                "addNumber" -> ui.addNumber(
                    p.str("id"), p.doubleOrNull("value"), p.doubleOrNull("min"),
                    p.doubleOrNull("max"), p.doubleOrNull("step"), p.str("label"),
                )
                "addColorPicker" -> ui.addColorPicker(p.str("id"), p.str("color", "#000000"), p.str("label"))
                "addTextArea" -> ui.addTextArea(p.str("id"), p.str("hint"), p.int("rows", 3), p.str("value"))
                "addAutocomplete" -> ui.addAutocomplete(
                    p.str("id"), p.str("hint"), p.stringList("suggestions"), p.str("historyKey"),
                    p.int("maxHistory", 20), p.bool("showHistory", true),
                    p.bool("showClearHistory", true), p.str("value"),
                )
                "addGroup" -> ui.addGroup(p.str("title"), p.bool("collapsed"), p.str("childrenJson"))
                "addLayout" -> ui.addLayoutOptions(
                    p.str("layout", "column"), p.int("columns", 2), p.int("padding"),
                    p.bool("divider"), p.str("childrenJson"), p.intOrNull("flex"),
                    p.int("margin", 16), p.int("spacing", 8), p.str("align", "start"),
                )
                else -> error("Unknown RoCatUI method: $method")
            }
            JsonNull
        } catch (e: Throwable) {
            // A UI bridge failure must never crash the script (Rhino parity).
            if (method == "save" || method == "decodeBase64") JsonPrimitive("") else JsonNull
        }
    }

    private fun dom(method: String, p: JsonObject): JsonElement {
        fun element(id: Long): JsoupElement =
            domElements[id] ?: error("RoCatDOM element $id is no longer available")
        return when (method) {
            "parse" -> descriptor(JsoupBridge.parse(p.str("html")))
            "select" -> JsonArray(
                JsoupBridge.select(p.str("html"), p.str("selector")).map { descriptor(it) },
            )
            "selectText" -> JsonPrimitive(JsoupBridge.selectText(p.str("html"), p.str("selector")))
            "selectAttr" -> JsonPrimitive(
                JsoupBridge.selectAttr(p.str("html"), p.str("selector"), p.str("name")),
            )
            "selectHtml" -> JsonPrimitive(JsoupBridge.selectHtml(p.str("html"), p.str("selector")))
            "hasHtml" -> JsonPrimitive(JsoupBridge.has(p.str("html"), p.str("selector")))
            "attr" -> JsonPrimitive(element(p.long("id", -1)).attr(p.str("name")))
            "has" -> JsonPrimitive(element(p.long("id", -1)).has(p.str("selector")))
            "contains" -> JsonPrimitive(element(p.long("id", -1)).contains(p.str("selector")))
            "find" -> JsonArray(
                element(p.long("id", -1)).find(p.str("selector")).map { descriptor(it) },
            )
            "textOf" -> JsonPrimitive(element(p.long("id", -1)).textOf(p.str("selector")))
            "attrOf" -> JsonPrimitive(element(p.long("id", -1)).attrOf(p.str("selector"), p.str("name")))
            "textsOf" -> JsonArray(
                element(p.long("id", -1)).textsOf(p.str("selector")).map { JsonPrimitive(it) },
            )
            "nextElement" -> element(p.long("id", -1)).nextElement(p.str("selector"))
                ?.let { descriptor(it) } ?: JsonNull
            else -> error("Unknown RoCatDOM method: $method")
        }
    }

    private fun descriptor(el: JsoupElement): JsonElement {
        if (domElements.size > MAX_DOM_ELEMENTS) domElements.clear()
        val id = domSeq.incrementAndGet()
        domElements[id] = el
        return buildJsonObject {
            put("id", id)
            put("text", el.text)
            put("html", el.html)
            put("innerHtml", el.innerHtml)
            putJsonObject("attrs") {
                el.attrNames.forEach { name -> put(name, el.attr(name)) }
            }
        }
    }

    private fun page(method: String, p: JsonObject): JsonElement {
        val browser = environment.browser ?: error("RoCatPage is not available in this execution")
        return when (method) {
            "open" -> {
                // Covers RoCatPage.open and page.goto (the browser wrapper
                // funnels goto through RoCatPage.open). Denial throws and
                // reaches JS as an Error naming the host + manifest domains.
                DomainPolicy.checkUrl(allowedDomains, p.str("url"), action = "page open/goto")
                JsonPrimitive(browser.open(p.str("url"), p.long("timeoutMs", DEFAULT_PAGE_TIMEOUT)))
            }
            "type" -> JsonPrimitive(browser.type(p.str("selector"), p.str("text")))
            "click" -> JsonPrimitive(browser.click(p.str("selector")))
            "waitForSelector" -> JsonPrimitive(
                browser.waitForSelector(p.str("selector"), p.long("timeoutMs", DEFAULT_PAGE_TIMEOUT)),
            )
            "interceptedResponse" -> JsonPrimitive(browser.interceptedResponse(p.str("urlPattern")))
            "evaluate" -> evaluateValue(browser.evaluate(p.str("script")))
            "getHtml" -> JsonPrimitive(browser.getHtml())
            "close" -> {
                browser.close()
                JsonNull
            }
            "sleep" -> JsonPrimitive(browser.sleep(p.long("ms", 0)))
            "url" -> JsonPrimitive(browser.url())
            "title" -> JsonPrimitive(browser.title())
            "goBack" -> JsonPrimitive(browser.goBack())
            "goForward" -> JsonPrimitive(browser.goForward())
            "reload" -> JsonPrimitive(browser.reload())
            "stop" -> JsonPrimitive(browser.stop())
            "waitForLoad" -> JsonPrimitive(
                browser.waitForLoad(p.str("state", "load"), p.long("timeoutMs", DEFAULT_PAGE_TIMEOUT)),
            )
            "screenshot" -> JsonPrimitive(browser.screenshot(p.str("path"), p.int("quality", 80)))
            "scrollTo" -> JsonPrimitive(browser.scrollTo(p.int("x"), p.int("y")))
            "scrollBottom" -> JsonPrimitive(browser.scrollBottom())
            "getCookies" -> JsonPrimitive(browser.getCookies())
            "setCookie" -> JsonPrimitive(browser.setCookie(p.str("cookieJson")))
            "clearCookies" -> JsonPrimitive(browser.clearCookies())
            "show" -> JsonPrimitive(browser.show())
            "hide" -> JsonPrimitive(browser.hide())
            "isVisible" -> JsonPrimitive(browser.isVisible())
            "waitForUser" -> JsonPrimitive(
                browser.waitForUser(p.long("timeoutMs", DEFAULT_USER_WAIT_TIMEOUT)),
            )
            "lastUserWaitOutcome" -> JsonPrimitive(browser.lastUserWaitOutcome())
            else -> error("Unknown RoCatPage method: $method")
        }
    }

    /** WebView evaluate returns a JSON-encoded string; decode it back to a value. */
    private fun evaluateValue(raw: String): JsonElement {
        val trimmed = raw.trim()
        if (trimmed == "undefined" || trimmed.isEmpty()) return JsonNull
        return try {
            Json.parseToJsonElement(trimmed)
        } catch (_: Exception) {
            JsonPrimitive(trimmed)
        }
    }

    private fun settings(method: String, p: JsonObject): JsonElement {
        val bridge = environment.settings ?: return JsonNull
        return try {
            when (method) {
                "setValue" -> bridge.setValue(p.str("key"), p.str("value"))
                "setTemp" -> bridge.setTemp(p.str("key"), p.str("value"))
                "getTemp" -> return bridge.getTemp(p.str("key"))?.let { JsonPrimitive(it) } ?: JsonNull
                "saveHistory" -> bridge.saveHistory(p.str("key"), p.str("value"))
                "clearHistory" -> bridge.clearHistory(p.str("key"))
                "storageSet" -> bridge.storageSet(p.str("key"), p.str("value"))
                "storageGet" -> return bridge.storageGet(p.str("key"))?.let { JsonPrimitive(it) } ?: JsonNull
                "storageRemove" -> bridge.storageRemove(p.str("key"))
                "storageClear" -> bridge.storageClear()
                "secureSet" -> bridge.secureSet(p.str("key"), p.str("value"))
                "secureGet" -> return bridge.secureGet(p.str("key"))?.let { JsonPrimitive(it) } ?: JsonNull
                "secureRemove" -> bridge.secureRemove(p.str("key"))
                "secureClear" -> bridge.secureClear()
                "openSettings" -> bridge.openSettings()
                "diagnostic" -> bridge.diagnostic(p.str("tag"), p.str("json"))
                else -> error("Unknown settings method: $method")
            }
            JsonNull
        } catch (_: Throwable) {
            JsonNull
        }
    }

    private fun crypto(method: String, p: JsonObject): JsonElement {
        return when (method) {
            "hash" -> {
                val digest = MessageDigest.getInstance(digestAlgorithm(p.str("algorithm")))
                val bytes = digest.digest(decodeBase64(p.str("dataBase64")))
                JsonPrimitive(Base64.getEncoder().encodeToString(bytes))
            }
            "hmac" -> {
                val algorithm = hmacAlgorithm(p.str("algorithm"))
                val mac = Mac.getInstance(algorithm)
                mac.init(SecretKeySpec(decodeBase64(p.str("keyBase64")), algorithm))
                val bytes = mac.doFinal(decodeBase64(p.str("dataBase64")))
                JsonPrimitive(Base64.getEncoder().encodeToString(bytes))
            }
            "randomBytes" -> {
                val size = p.int("size").coerceIn(0, MAX_RANDOM_BYTES)
                val bytes = ByteArray(size)
                secureRandom.nextBytes(bytes)
                JsonPrimitive(Base64.getEncoder().encodeToString(bytes))
            }
            "randomUUID" -> JsonPrimitive(UUID.randomUUID().toString())
            else -> error("Unknown crypto method: $method")
        }
    }

    private fun digestAlgorithm(name: String): String = when (name.lowercase().replace("-", "")) {
        "md5" -> "MD5"
        "sha1" -> "SHA-1"
        "sha224" -> "SHA-224"
        "sha256" -> "SHA-256"
        "sha384" -> "SHA-384"
        "sha512" -> "SHA-512"
        else -> error("Unsupported hash algorithm: $name (use md5/sha1/sha256/sha384/sha512)")
    }

    private fun hmacAlgorithm(name: String): String = when (name.lowercase().replace("-", "")) {
        "md5" -> "HmacMD5"
        "sha1" -> "HmacSHA1"
        "sha224" -> "HmacSHA224"
        "sha256" -> "HmacSHA256"
        "sha384" -> "HmacSHA384"
        "sha512" -> "HmacSHA512"
        else -> error("Unsupported HMAC algorithm: $name (use md5/sha1/sha256/sha384/sha512)")
    }

    private fun decodeBase64(value: String): ByteArray =
        if (value.isEmpty()) ByteArray(0) else Base64.getDecoder().decode(value)

    companion object {
        private const val DEFAULT_PAGE_TIMEOUT = 15_000L
        private const val DEFAULT_USER_WAIT_TIMEOUT = 5L * 60 * 1000
        private const val MAX_DELAY_MS = 24L * 60 * 60 * 1000
        private const val MAX_RANDOM_BYTES = 1024 * 1024
        private const val MAX_DOM_ELEMENTS = 5_000
    }
}

// ---- JsonObject payload accessors ----

private fun JsonObject.str(key: String, default: String = ""): String =
    (this[key] as? JsonPrimitive)?.contentOrNull ?: default

private fun JsonObject.bool(key: String, default: Boolean = false): Boolean {
    val prim = this[key] as? JsonPrimitive ?: return default
    return when {
        prim.isString -> prim.content.equals("true", true) || prim.content == "1"
        else -> prim.content.toBooleanStrictOrNull() ?: default
    }
}

private fun JsonObject.int(key: String, default: Int = 0): Int =
    (this[key] as? JsonPrimitive)?.doubleOrNull?.toInt() ?: default

private fun JsonObject.intOrNull(key: String): Int? =
    (this[key] as? JsonPrimitive)?.doubleOrNull?.toInt()

private fun JsonObject.long(key: String, default: Long): Long =
    (this[key] as? JsonPrimitive)?.longOrNull
        ?: (this[key] as? JsonPrimitive)?.doubleOrNull?.toLong()
        ?: default

private fun JsonObject.doubleOrNull(key: String): Double? =
    (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.doubleOrNull

private fun JsonObject.stringMap(key: String): Map<String, String> {
    val obj = this[key] as? JsonObject ?: return emptyMap()
    return obj.mapNotNull { (k, v) ->
        (v as? JsonPrimitive)?.contentOrNull?.let { k to it }
    }.toMap()
}

private fun JsonObject.stringList(key: String): List<String> {
    val arr = this[key] as? JsonArray ?: return emptyList()
    return arr.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
}
