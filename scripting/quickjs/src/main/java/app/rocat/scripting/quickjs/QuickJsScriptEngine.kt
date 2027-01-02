package app.rocat.scripting.quickjs

import app.rocat.scripting.api.EngineDetection
import app.rocat.scripting.api.RO_CAT_BROWSER_WRAPPER_JS
import app.rocat.scripting.api.RO_CAT_CORE_WRAPPER_JS
import app.rocat.scripting.api.RO_CAT_SETTINGS_WRAPPER_JS
import app.rocat.scripting.api.ScriptEngine
import app.rocat.scripting.api.ScriptEnvironment
import app.rocat.scripting.api.ScriptResult
import app.rocat.scripting.api.model.Script
import app.rocat.scripting.api.scriptpackage.PackagePaths
import app.rocat.scripting.api.typedSettingsJson
import com.dokar.quickjs.ModuleContent
import com.dokar.quickjs.ModuleImportType
import com.dokar.quickjs.ModuleLoader
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.QuickJsInterruptedException
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.moduleLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * [ScriptEngine] backed by QuickJS (via dokar3/quickjs-kt) for modern scripts:
 * ES2025 syntax, async/await, classes, ES modules with top-level await, and
 * the Node-style shims installed by [QUICKJS_PRELUDE_JS]. Legacy scripts keep
 * running on Rhino; [app.rocat.scripting.api.RoutingScriptEngine] picks.
 *
 * Every execution gets a fresh runtime (like Rhino's fresh scope per click),
 * so no state leaks between runs. The synchronous `fetch()` and the whole
 * RoCatUI/RoCatDOM/RoCatPage/settings surface match the Rhino engine; modern
 * scripts additionally get `fetchAsync`, timers, console, Buffer, URL,
 * `require()` builtins and ES module imports of those builtins.
 *
 * Watchdog: [cpuTimeoutMillis] bounds continuous pure-JS execution (no host
 * call and nothing in flight — see [QuickJsHost]); waiting on fetch, timers
 * or the page does not count against it, so long polling tasks survive.
 * [wallClockTimeoutMillis] bounds the whole task. Cancelling the calling
 * coroutine interrupts evaluation, including a busy loop.
 */
class QuickJsScriptEngine(
    private val client: OkHttpClient,
    private val cpuTimeoutMillis: Long = DEFAULT_CPU_TIMEOUT_MS,
    private val wallClockTimeoutMillis: Long = DEFAULT_WALL_CLOCK_TIMEOUT_MS,
    private val memoryLimitBytes: Long = DEFAULT_MEMORY_LIMIT_BYTES,
) : ScriptEngine {

    override val name: String = "QuickJS"

    override suspend fun execute(
        script: Script,
        environment: ScriptEnvironment,
        args: List<String>,
    ): ScriptResult {
        val isModule = EngineDetection.isModule(script.source)
        val hasMain = MAIN_DECLARATION.containsMatchIn(script.source)
        return if (isModule || hasMain || script.isPackage) {
            val argsJson = JsonArray(args.map { JsonPrimitive(it) }).toString()
            run(
                script, environment,
                // Entry handlers may be plain declarations (single-file style)
                // or CommonJS exports (module.exports.main) in a package.
                epilogue = "\n;__rocatFinish(typeof main !== \"undefined\" ? main : " +
                    "(globalThis.module && globalThis.module.exports ? globalThis.module.exports.main : null), " +
                    "$argsJson, \"execute\");",
                asModule = isModule,
            )
        } else {
            // No main(): Rhino parity — the value of the last expression.
            run(script, environment, epilogue = null, asModule = false)
        }
    }

    override suspend fun invokeFunction(
        script: Script,
        environment: ScriptEnvironment,
        functionName: String,
        args: List<String>,
    ): ScriptResult {
        val argsJson = JsonArray(args.map { JsonPrimitive(it) }).toString()
        return run(
            script, environment,
            epilogue = invokeEpilogue(functionName, argsJson, "invoke"),
            asModule = EngineDetection.isModule(script.source),
        )
    }

    override suspend fun invokeNamedFunction(
        script: Script,
        environment: ScriptEnvironment,
        functionName: String,
        inputs: Map<String, String>,
    ): ScriptResult {
        val inputsJson = buildJsonObject {
            inputs.forEach { (k, v) -> put(k, v) }
        }.toString()
        // Rhino passes no argument at all when inputs are empty.
        val argsJson = if (inputs.isEmpty()) "[]" else "[$inputsJson]"
        return run(
            script, environment,
            epilogue = invokeEpilogue(functionName, argsJson, "named"),
            asModule = EngineDetection.isModule(script.source),
        )
    }

    private fun invokeEpilogue(functionName: String, argsJson: String, mode: String): String {
        val nameJson = JsonPrimitive(functionName).toString()
        return if (IDENTIFIER.matches(functionName)) {
            // Same-scope reference so const/let arrow handlers are visible too;
            // package entries may instead export handlers via module.exports.
            "\n;__rocatInvokeFn(typeof $functionName !== \"undefined\" ? $functionName : " +
                "(globalThis.module && globalThis.module.exports ? globalThis.module.exports[$nameJson] : null), " +
                "$nameJson, $argsJson, \"$mode\");"
        } else {
            "\n;__rocatInvokeFn(globalThis[$nameJson], $nameJson, $argsJson, \"$mode\");"
        }
    }

    private suspend fun run(
        script: Script,
        environment: ScriptEnvironment,
        epilogue: String?,
        asModule: Boolean,
    ): ScriptResult = withContext(Dispatchers.Default) {
        val host = QuickJsHost(client, environment, script.files, script.allowedDomains)
        val failedModule = AtomicReference<String?>(null)
        val interruptedByWatchdog = AtomicBoolean(false)
        val quickJs = try {
            QuickJs.create(Dispatchers.Default, packageModuleLoader(script, failedModule))
        } catch (e: Throwable) {
            return@withContext ScriptResult.Failure(
                "QuickJS engine unavailable: ${e.message ?: e.javaClass.simpleName}",
            )
        }
        try {
            if (memoryLimitBytes > 0) quickJs.memoryLimit = memoryLimitBytes
            val configJson = installBindings(quickJs, host, environment, script)
            coroutineScope {
                val watchdog = launch(Dispatchers.Default) {
                    while (isActive) {
                        delay(WATCHDOG_POLL_MS)
                        val idleMs = System.currentTimeMillis() - host.lastJsActivityMillis.get()
                        if (host.inFlightHostCalls.get() == 0 && idleMs > cpuTimeoutMillis) {
                            interruptedByWatchdog.set(true)
                            quickJs.interruptEvaluation()
                            break
                        }
                    }
                }
                try {
                    withTimeout(wallClockTimeoutMillis) {
                        // quickjs-kt has no primitive global define; set the
                        // prelude config through a tiny evaluation instead.
                        // evaluate<Any?>, not <Unit>: these snippets' last
                        // expression is a String and quickjs-kt has no
                        // String -> Unit type converter.
                        quickJs.evaluate<Any?>(
                            "globalThis.__rocatConfigJson = " + JsonPrimitive(configJson) + ";",
                            "RoCatConfig.js",
                        )
                        quickJs.evaluate<Any?>(QUICKJS_PRELUDE_JS, "RoCatPrelude.js")
                        quickJs.evaluate<Any?>(RO_CAT_CORE_WRAPPER_JS, "RoCatCore.js")
                        if (environment.browser != null) {
                            quickJs.evaluate<Any?>(RO_CAT_BROWSER_WRAPPER_JS, "RoCatBrowser.js")
                        }
                        if (environment.settings != null) {
                            quickJs.evaluate<Any?>(RO_CAT_SETTINGS_WRAPPER_JS, "RoCatSettings.js")
                        }
                        host.touch()
                        val code = if (epilogue != null) script.source + epilogue else script.source
                        // Packages evaluate under their entry path so relative
                        // ES-module imports resolve against the entry's folder
                        // (and stack traces name package files).
                        val fileName = if (script.files.isNotEmpty()) script.entryPath else script.name
                        val raw = quickJs.evaluate<Any?>(code, fileName, asModule = asModule)
                        val value = host.result.get() ?: rawValueToString(raw)
                        ScriptResult.Success(value)
                    }
                } finally {
                    watchdog.cancel()
                }
            }
        } catch (e: TimeoutCancellationException) {
            ScriptResult.Failure(
                "Script task timed out after ${wallClockTimeoutMillis / 1000}s (wall-clock limit)",
            )
        } catch (e: QuickJsInterruptedException) {
            if (interruptedByWatchdog.get()) {
                ScriptResult.Failure(
                    "Script execution timed out (CPU limit ${cpuTimeoutMillis}ms without yielding; " +
                        "use await/fetchAsync/setTimeout for long work)",
                )
            } else {
                ScriptResult.Failure("JS error: ${formatJsError(e)}")
            }
        } catch (e: QuickJsException) {
            val moduleError = failedModule.get()
            if (moduleError != null) {
                ScriptResult.Failure(moduleError)
            } else {
                ScriptResult.Failure("JS error: ${formatJsError(e)}")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: StackOverflowError) {
            ScriptResult.Failure("Script caused a stack overflow (possible infinite recursion)")
        } catch (e: Throwable) {
            ScriptResult.Failure(e.message ?: e.javaClass.simpleName)
        } finally {
            host.cancelAllDelays()
            try {
                quickJs.close()
            } catch (_: Throwable) {
                // Closing must never crash the caller.
            }
        }
    }

    private fun installBindings(
        quickJs: QuickJs,
        host: QuickJsHost,
        environment: ScriptEnvironment,
        script: Script,
    ): String {
        val configJson = buildJsonObject {
            put("hasUi", environment.ui != null)
            put("hasBrowser", environment.browser != null)
            put("hasSettings", environment.settings != null)
            put("hasPackage", script.files.isNotEmpty())
            put("entryPath", script.entryPath)
            environment.settings?.let { put("settingsJson", typedSettingsJson(it)) }
        }.toString()
        quickJs.function("__rocatHost") { args ->
            host.handleSync(args.firstOrNull()?.toString() ?: "{}")
        }
        quickJs.asyncFunction("__rocatHostAsync") { args ->
            host.handleAsync(args.firstOrNull()?.toString() ?: "{}")
        }
        return configJson
    }

    private fun formatJsError(e: QuickJsException): String {
        val location = when {
            e.fileName != null && e.lineNumber != null ->
                "${e.fileName}:${e.lineNumber}${e.columnNumber?.let { ":$it" } ?: ""}: "
            e.fileName != null -> "${e.fileName}: "
            else -> ""
        }
        val message = e.message?.lineSequence()?.firstOrNull()?.trim().orEmpty()
        return location + message.ifEmpty { "unknown JS error" }
    }

    private fun rawValueToString(value: Any?): String = when (value) {
        null -> ""
        is String -> value
        is Double -> if (value.isFinite() && value == Math.floor(value)) {
            value.toLong().toString()
        } else {
            value.toString()
        }
        is Float -> value.toDouble().let {
            if (it.isFinite() && it == Math.floor(it)) it.toLong().toString() else it.toString()
        }
        is Map<*, *>, is List<*>, is Set<*> -> anyToJsonElement(value).toString()
        else -> value.toString()
    }

    private fun anyToJsonElement(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is String -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value.toDouble())
        is Map<*, *> -> JsonObject(
            value.entries.associate { (k, v) -> k.toString() to anyToJsonElement(v) },
        )
        is Iterable<*> -> JsonArray(value.map { anyToJsonElement(it) })
        else -> JsonPrimitive(value.toString())
    }

    companion object {
        /** Continuous pure-JS execution budget before the watchdog interrupts. */
        const val DEFAULT_CPU_TIMEOUT_MS: Long = 30_000L

        /** Whole-task wall-clock budget (polling/OTP waits included). */
        const val DEFAULT_WALL_CLOCK_TIMEOUT_MS: Long = 30L * 60 * 1000

        const val DEFAULT_MEMORY_LIMIT_BYTES: Long = 128L * 1024 * 1024

        private const val WATCHDOG_POLL_MS: Long = 250L
        private val IDENTIFIER = Regex("""[A-Za-z_$][A-Za-z0-9_$]*""")
        private val MAIN_DECLARATION = Regex(
            """(?m)(^\s*(async\s+)?function\s+main\s*\(|^\s*(const|let|var)\s+main\s*=|^\s*main\s*=\s*(async\s*)?(\(|function))""",
        )
    }
}

/** Builtin modules importable from ES module scripts, with named exports. */
internal val BUILTIN_MODULES: Map<String, List<String>> = mapOf(
    "crypto" to listOf("createHash", "createHmac", "randomBytes", "randomUUID", "getRandomValues"),
    "buffer" to listOf("Buffer"),
    "url" to listOf("URL", "URLSearchParams"),
    "util" to listOf("format", "inspect", "promisify", "deprecate"),
    "http" to listOf("request", "get"),
    "https" to listOf("request", "get"),
    "events" to listOf("EventEmitter"),
    "path" to listOf("join", "basename", "dirname", "extname", "resolve", "sep"),
    "querystring" to listOf("parse", "stringify"),
    "assert" to listOf("ok", "equal", "strictEqual", "deepStrictEqual"),
    "timers" to listOf("setTimeout", "setInterval", "clearTimeout", "clearInterval", "setImmediate"),
    "process" to emptyList(),
)

/**
 * ModuleLoader for ES-module scripts. Bare specifiers resolve to the builtin
 * shims (thin re-export modules over the prelude `require`); relative
 * specifiers (`./lib/x.js`, `../data.json`) resolve inside the ZIP package's
 * [Script.files] against the importing module's folder, with the same
 * candidate order as `require` (exact, `.js`, `.mjs`, `.json`, `/index.js`).
 * `with { type: "json" }` / `{ type: "text" }` map to the matching
 * [ModuleContent]; a `.json` file imported without the attribute is served as
 * a default-export module, and text-like files (`.txt`, `.md`, `.html`,
 * `.css`, `.svg`) default-export their content string.
 *
 * Every failure records a specific, actionable message in [failedModule] so
 * the engine can surface it instead of QuickJS's generic load error.
 */
internal fun packageModuleLoader(
    script: Script,
    failedModule: AtomicReference<String?>,
): ModuleLoader = moduleLoader {
    normalize { baseName, requestedName ->
        val key = requestedName.removePrefix("node:")
        when {
            key in BUILTIN_MODULES -> key
            isRelativeSpecifier(requestedName) -> {
                if (script.files.isEmpty()) {
                    failedModule.set(
                        "Module '$requestedName': relative file modules need a ZIP script " +
                            "package; this script was imported as a single file",
                    )
                    requestedName
                } else {
                    val baseDir = PackagePaths.dirname(baseName)
                    val resolved = PackagePaths.resolveModule(script.files, baseDir, requestedName)
                    if (resolved != null) {
                        resolved
                    } else {
                        val joined = PackagePaths.resolveRelative(baseDir, requestedName)
                        failedModule.set(
                            if (joined == null) {
                                "Module '$requestedName' imported from '$baseName' escapes " +
                                    "the script package"
                            } else {
                                "Module '$requestedName' not found in script package " +
                                    "(imported from '$baseName'; tried " +
                                    PackagePaths.moduleCandidates(joined).joinToString(", ") + ")"
                            },
                        )
                        joined ?: requestedName
                    }
                }
            }
            requestedName.startsWith("/") -> {
                failedModule.set(
                    "Module '$requestedName': absolute paths are not allowed; " +
                        "use a relative path inside the package",
                )
                requestedName
            }
            else -> {
                failedModule.set(
                    "Module '$requestedName' is not available in RoCat yet. " +
                        "Importable builtins: " + BUILTIN_MODULES.keys.joinToString(", ") +
                        ". Relative file modules arrive with ZIP script packages.",
                )
                requestedName
            }
        }
    }
    load { name, type ->
        val key = name.removePrefix("node:")
        val named = BUILTIN_MODULES[key]
        if (named != null) {
            if (type != ModuleImportType.Js) {
                failedModule.set("Module '$name' is a builtin shim and only supports JS imports")
                null
            } else {
                val exports = named.joinToString("\n") { "export const $it = __m.$it;" }
                ModuleContent.Source(
                    "const __m = globalThis.require(${JsonPrimitive(key)});\n" +
                        "export default __m;\n" + exports,
                )
            }
        } else {
            val content = script.files[name]
            if (content == null) {
                if (failedModule.get() == null) {
                    failedModule.set("Module '$name' not found in script package")
                }
                null
            } else {
                when (type) {
                    ModuleImportType.Json -> ModuleContent.Json(content)
                    ModuleImportType.Text -> ModuleContent.Text(content)
                    ModuleImportType.Bytes ->
                        ModuleContent.Bytes(content.toByteArray(Charsets.UTF_8))
                    ModuleImportType.Js -> when {
                        name.endsWith(".json", ignoreCase = true) ->
                            jsonModuleSource(name, content, failedModule)
                        name.endsWith(".js", ignoreCase = true) ||
                            name.endsWith(".mjs", ignoreCase = true) ->
                            ModuleContent.Source(content)
                        else -> ModuleContent.Source(
                            "export default " + JsonPrimitive(content) + ";",
                        )
                    }
                }
            }
        }
    }
    onLoadFailed { name, _ ->
        if (failedModule.get() == null) {
            failedModule.set("Module '$name' could not be loaded from the script package")
        }
    }
}

private fun isRelativeSpecifier(name: String): Boolean =
    name == "." || name == ".." || name.startsWith("./") || name.startsWith("../")

/** `.json` imported without `with { type: "json" }`: default-export the value. */
private fun jsonModuleSource(
    name: String,
    content: String,
    failedModule: AtomicReference<String?>,
): ModuleContent? = try {
    kotlinx.serialization.json.Json.parseToJsonElement(content)
    ModuleContent.Source("export default " + content.trim() + ";")
} catch (e: Exception) {
    failedModule.set("Module '$name' contains invalid JSON: ${e.message ?: e.javaClass.simpleName}")
    null
}
