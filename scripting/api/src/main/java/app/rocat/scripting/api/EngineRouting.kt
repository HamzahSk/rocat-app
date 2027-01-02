package app.rocat.scripting.api

import app.rocat.scripting.api.model.Script

/** Which JS engine a script runs on. */
enum class ScriptEngineKind { LEGACY, MODERN }

/**
 * Pure routing decision for the dual-engine setup (Rhino legacy + QuickJS modern).
 *
 * An explicit `// @engine quickjs|modern|rhino|legacy` metadata line always wins.
 * Without it, source that uses syntax Rhino 1.7.15 cannot parse (top-level
 * import/export, async/await, class, optional chaining, nullish coalescing,
 * spread, logical assignment) goes to the modern engine; everything else stays
 * on Rhino exactly as before, so existing scripts never change behaviour.
 *
 * ZIP packages ([Script.files] non-empty) are the one exception: they always
 * run on QuickJS, because relative `require`/`import` of package files only
 * exists there. A `// @engine rhino` line inside a package entry is therefore
 * ignored (the manifest-level `"engine": "rhino"` is rejected at import time
 * instead, where the author sees the error immediately).
 */
object EngineDetection {

    private val engineTag = Regex("""(?im)^\s*//\s*@engine\s+(\S+)\s*$""")

    private val modernPatterns = listOf(
        Regex("""(?m)^\s*import\s+(?!\()"""),
        Regex("""(?m)^\s*export\s+"""),
        Regex("""\basync\s+function\b"""),
        Regex("""\basync\s*\([^)]*\)\s*=>"""),
        Regex("""\bawait\s+"""),
        Regex("""\bclass\s+[A-Za-z_$][\w$]*"""),
        Regex("""\?\."""),
        Regex("""\?\?"""),
        Regex("""(\|\|=|&&=|\?\?=)"""),
    )

    /** Routing for a whole [Script]: packages always go to QuickJS. */
    fun detect(script: Script): ScriptEngineKind =
        if (script.files.isNotEmpty()) ScriptEngineKind.MODERN else detect(script.source)

    fun detect(source: String): ScriptEngineKind {
        engineTag.find(source)?.groupValues?.getOrNull(1)?.lowercase()?.let { tag ->
            when (tag) {
                "quickjs", "modern" -> return ScriptEngineKind.MODERN
                "rhino", "legacy" -> return ScriptEngineKind.LEGACY
            }
        }
        val code = stripCommentsAndStrings(source)
        return if (modernPatterns.any { it.containsMatchIn(code) }) {
            ScriptEngineKind.MODERN
        } else {
            ScriptEngineKind.LEGACY
        }
    }

    fun isModule(source: String): Boolean {
        val code = stripCommentsAndStrings(source)
        return Regex("""(?m)^\s*(import\s+(?!\()|export\s+)""").containsMatchIn(code)
    }

    /**
     * Removes line/block comments and string/template literals so modern-syntax
     * tokens inside them (e.g. `"a?.b"` in a legacy scraper) do not reroute a
     * script. Template literal `${...}` expressions are dropped with the literal;
     * that only risks missing a modern token inside an interpolation, never a
     * false modern verdict for a legacy script.
     */
    internal fun stripCommentsAndStrings(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        val n = source.length
        while (i < n) {
            val c = source[i]
            val next = if (i + 1 < n) source[i + 1] else ' '
            when {
                c == '/' && next == '/' -> {
                    while (i < n && source[i] != '\n') i++
                }
                c == '/' && next == '*' -> {
                    i += 2
                    while (i + 1 < n && !(source[i] == '*' && source[i + 1] == '/')) {
                        if (source[i] == '\n') out.append('\n')
                        i++
                    }
                    i = minOf(i + 2, n)
                    out.append(' ')
                }
                c == '"' || c == '\'' || c == '`' -> {
                    val quote = c
                    i++
                    while (i < n && source[i] != quote) {
                        if (source[i] == '\\') i++
                        if (i < n && source[i] == '\n') out.append('\n')
                        i++
                    }
                    i = minOf(i + 1, n)
                    out.append(' ')
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }
}

/**
 * [ScriptEngine] that delegates per script to the legacy (Rhino) or modern
 * (QuickJS) engine using [EngineDetection]. Wired up by the host's script
 * manager; callers keep using the single [ScriptEngine] contract.
 */
class RoutingScriptEngine(
    private val legacy: ScriptEngine,
    private val modern: ScriptEngine,
) : ScriptEngine {

    override val name: String = "RoCat dual-engine (${legacy.name} + ${modern.name})"

    private fun engineFor(script: Script): ScriptEngine =
        if (EngineDetection.detect(script) == ScriptEngineKind.MODERN) modern else legacy

    override suspend fun execute(
        script: Script,
        environment: ScriptEnvironment,
        args: List<String>,
    ): ScriptResult = engineFor(script).execute(script, environment, args)

    override suspend fun invokeFunction(
        script: Script,
        environment: ScriptEnvironment,
        functionName: String,
        args: List<String>,
    ): ScriptResult = engineFor(script).invokeFunction(script, environment, functionName, args)

    override suspend fun invokeNamedFunction(
        script: Script,
        environment: ScriptEnvironment,
        functionName: String,
        inputs: Map<String, String>,
    ): ScriptResult = engineFor(script).invokeNamedFunction(script, environment, functionName, inputs)
}
