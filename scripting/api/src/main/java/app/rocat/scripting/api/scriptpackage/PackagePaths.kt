package app.rocat.scripting.api.scriptpackage

/**
 * POSIX relative-path handling shared by the package parser, the QuickJS host
 * (`package.read`) and the ES-module loader. The QuickJS prelude mirrors this
 * logic in JS for `require()`; keep the semantics identical.
 *
 * Package paths never start with `/`, never contain `\` or empty/`.`/`..`
 * segments once normalized, and can never escape the package root.
 */
object PackagePaths {

    /**
     * Normalizes [path] (`.`/`..` resolved, duplicate slashes collapsed).
     * Returns `null` when the path is absolute, empty, or escapes the package
     * root (`../x`, `lib/../../x`).
     */
    fun normalize(path: String): String? {
        val raw = path.replace('\\', '/').trim()
        if (raw.isEmpty() || raw.startsWith("/")) return null
        val segments = mutableListOf<String>()
        for (segment in raw.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> {
                    if (segments.isEmpty()) return null
                    segments.removeAt(segments.lastIndex)
                }
                else -> segments.add(segment)
            }
        }
        if (segments.isEmpty()) return null
        return segments.joinToString("/")
    }

    /** Directory part of a normalized package path, or `""` at the root. */
    fun dirname(path: String): String = path.substringBeforeLast('/', "")

    /**
     * Resolves a relative specifier (`./x`, `../x`) against the directory of
     * the importing module ([baseDir], `""` for the package root). Returns the
     * normalized package path, or `null` when it escapes the package.
     */
    fun resolveRelative(baseDir: String, specifier: String): String? {
        val spec = specifier.replace('\\', '/')
        val joined = if (baseDir.isEmpty()) spec else "$baseDir/$spec"
        return normalize(joined)
    }

    /**
     * Candidate files for a resolved module path, in resolution order: the
     * exact path, then `.js`/`.mjs`/`.json` suffixes, then `index.js`.
     */
    fun moduleCandidates(resolved: String): List<String> = listOf(
        resolved,
        "$resolved.js",
        "$resolved.mjs",
        "$resolved.json",
        "$resolved/index.js",
    ).distinct()

    /**
     * Resolves [specifier] relative to [baseDir] to an existing key of
     * [files], applying [moduleCandidates]. `null` when nothing matches or
     * the specifier escapes the package.
     */
    fun resolveModule(files: Map<String, String>, baseDir: String, specifier: String): String? {
        val resolved = resolveRelative(baseDir, specifier) ?: return null
        return moduleCandidates(resolved).firstOrNull { it in files }
    }
}
