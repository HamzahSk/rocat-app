package app.rocat.scripting.api.model

import kotlinx.serialization.Serializable

/**
 * A user-supplied custom script, conceptually similar to a Tampermonkey userscript
 * or a mihon extension descriptor.
 *
 * A script is either a single `.js` file ([files] empty, the historical shape) or a
 * ZIP script package ([files] non-empty): [files] then holds the package's text
 * files keyed by POSIX relative path (`manifest.json`, `lib/util.js`, ...),
 * [source] is the content of the entry file at [entryPath], and [allowedDomains]
 * carries the manifest's domain permissions. Packages always run on QuickJS.
 */
@Serializable
data class Script(
    val id: String,
    val name: String,
    val version: String = "0.0.0",
    val description: String = "",
    /** Script author from the userscript metadata block. */
    val author: String = "",
    /** Icon URL from the userscript metadata block, or a `data:` URI for packages. */
    val icon: String = "",
    /** Grouping label from `@category`/`@group`; blank scripts fall into "Others". */
    val category: String = "",
    /** The JavaScript source code. For a package this is the entry file's content. */
    val source: String,
    /** URL patterns (or host allow-list) this script is allowed to run against. */
    @Serializable(with = StringListSerializer::class)
    val matches: List<String> = emptyList(),
    /** Listed as installed/enabled by the user. */
    val enabled: Boolean = true,
    /** Epoch millis of the last install/update. */
    val updatedAt: Long = 0L,
    /**
     * Package text files keyed by POSIX relative path; empty for single-file
     * scripts. A non-empty map is what makes this script a ZIP package.
     */
    val files: Map<String, String> = emptyMap(),
    /**
     * Manifest domain permissions for packages. Empty means unrestricted
     * (single-file scripts and packages that declare no domains). Non-empty:
     * `fetch`/`fetchAsync` and page `open`/`goto` may only reach hosts that
     * equal an entry or are subdomains of it (`*.x.com` = subdomains only).
     */
    val allowedDomains: List<String> = emptyList(),
    /** Entry file path inside [files] for packages; `main.js` by default. */
    val entryPath: String = "main.js",
    /**
     * Manifest `permissions.tcp` for packages. Unlike [allowedDomains], TCP
     * is opt-in: `false` (single-file scripts, packages without the field)
     * means `RoCat.tcp` / `require("net")` connections are rejected.
     */
    val tcpAllowed: Boolean = false,
    /**
     * Manifest `permissions.tcpHosts`. Empty with [tcpAllowed] = any host
     * (runtime-assigned hosts cannot be listed ahead of time); non-empty
     * restricts TCP targets with the same subdomain rules as
     * [allowedDomains].
     */
    val tcpHosts: List<String> = emptyList(),
) {
    /** True when this script is a ZIP package rather than a single `.js` file. */
    val isPackage: Boolean get() = files.isNotEmpty()
}
