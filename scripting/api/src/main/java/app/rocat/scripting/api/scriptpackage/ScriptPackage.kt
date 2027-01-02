package app.rocat.scripting.api.scriptpackage

import app.rocat.scripting.api.DomainPolicy
import app.rocat.scripting.api.model.Script
import app.rocat.scripting.api.network.TcpPolicy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Base64
import java.util.zip.ZipInputStream

/** A package validation failure; the message names the exact violation. */
class ScriptPackageException(message: String) : IllegalArgumentException(message)

/**
 * A validated ZIP script package: parsed `manifest.json` plus the package's
 * text [files] (POSIX relative paths, `manifest.json` included). Binary image
 * files are not kept in [files]; the manifest icon, when it points at a
 * bundled image, is inlined as a `data:` URI in [icon].
 *
 * The raw manifest stays available as `files["manifest.json"]`, so optional
 * declarations we do not interpret yet (e.g. `settings`) are preserved
 * verbatim; [settings] exposes that raw JSON subtree when present.
 */
data class ScriptPackage(
    val id: String,
    val name: String,
    val version: String,
    val description: String = "",
    val author: String = "",
    /** Icon URL, or a `data:` URI inlined from a bundled image file. */
    val icon: String = "",
    val category: String = "",
    /** Entry file path inside [files]; always a `.js` file that exists. */
    val entryPath: String = "main.js",
    /** Text files keyed by POSIX relative path, manifest included. */
    val files: Map<String, String>,
    /** Normalized `permissions.domains`; empty = unrestricted. */
    val allowedDomains: List<String> = emptyList(),
    val matches: List<String> = emptyList(),
    /** Raw `settings` declaration from the manifest, when present. */
    val settings: JsonElement? = null,
    /** Declared `permissions.browser`, when present (not yet enforced). */
    val browserPermission: Boolean? = null,
    /** Declared `permissions.storage`, when present (not yet enforced). */
    val storagePermission: Boolean? = null,
    /**
     * Declared `permissions.tcp`, when present. Enforced: raw TCP
     * (`RoCat.tcp` / `require("net")`) requires it to be `true`.
     */
    val tcpPermission: Boolean? = null,
    /**
     * Normalized `permissions.tcpHosts`; empty = any host (only meaningful
     * with [tcpPermission] `true`).
     */
    val tcpHosts: List<String> = emptyList(),
) {
    /** Entry source; becomes [Script.source]. */
    val entrySource: String get() = files.getValue(entryPath)

    fun toScript(enabled: Boolean = true, updatedAt: Long = System.currentTimeMillis()): Script =
        Script(
            id = id,
            name = name,
            version = version,
            description = description,
            author = author,
            icon = icon,
            category = category,
            source = entrySource,
            matches = matches,
            enabled = enabled,
            updatedAt = updatedAt,
            files = files,
            allowedDomains = allowedDomains,
            entryPath = entryPath,
            tcpAllowed = tcpPermission == true,
            tcpHosts = tcpHosts,
        )
}

/**
 * Pure-JVM parser/validator for ZIP script packages (`.zip` / `.rocat`).
 *
 * Format: a zip whose root (or single wrapping folder) contains
 * `manifest.json`:
 * ```json
 * {
 *   "id": "manus-ai",                 // required, [a-z0-9][a-z0-9._-]*
 *   "name": "Manus AI",               // required
 *   "version": "1.0.0",               // required
 *   "entry": "main.js",               // optional, default main.js, must be .js
 *   "description": "...",             // optional
 *   "author": "...",                  // optional
 *   "icon": "icon.png",               // optional: bundled image or http(s) URL
 *   "category": "AI",                 // optional
 *   "engine": "quickjs",              // optional; packages always run QuickJS
 *   "matches": ["https://manus.im/…"],// optional
 *   "permissions": {
 *     "domains": ["manus.im"],        // optional; empty/absent = unrestricted
 *     "browser": true,                // optional, recorded only
 *     "storage": true,                // optional, recorded only
 *     "tcp": true,                    // optional; required for RoCat.tcp/net
 *     "tcpHosts": ["example.com"]     // optional; absent = any TCP host
 *   },
 *   "settings": [ ... ]               // optional, kept raw in manifest.json
 * }
 * ```
 *
 * Safety limits: at most [MAX_FILES] files, [MAX_FILE_BYTES] per file and
 * [MAX_TOTAL_BYTES] uncompressed in total; only whitelisted extensions;
 * absolute/traversal paths rejected. Nothing is ever extracted to disk, so
 * zip-slip cannot write outside the package map by construction — the path
 * checks additionally keep the in-memory keys canonical.
 */
object ScriptPackageParser {

    const val MAX_TOTAL_BYTES: Long = 10L * 1024 * 1024
    const val MAX_FILE_BYTES: Long = 2L * 1024 * 1024
    const val MAX_FILES: Int = 200
    const val MAX_INPUT_BYTES: Long = 12L * 1024 * 1024
    const val MANIFEST_NAME: String = "manifest.json"

    private val idPattern = Regex("^[a-z0-9][a-z0-9._-]*$")
    private val textExtensions = setOf("js", "mjs", "json", "txt", "md", "html", "css", "svg")
    private val imageExtensions = setOf("png", "jpg", "jpeg", "webp", "gif")
    private val allowedExtensions = textExtensions + imageExtensions
    private val forbiddenExtensions = setOf(
        "exe", "so", "dll", "class", "dex", "apk", "jar", "sh", "bat",
    )

    private val json = Json { ignoreUnknownKeys = true }

    /** Parses and validates [bytes]; throws [ScriptPackageException] on any violation. */
    fun parse(bytes: ByteArray): ScriptPackage {
        if (bytes.isEmpty()) fail("Package file is empty")
        if (bytes.size > MAX_INPUT_BYTES) {
            fail("Package file is ${bytes.size} bytes; the limit is $MAX_INPUT_BYTES bytes")
        }
        if (!isZip(bytes)) {
            fail("Not a ZIP package (missing PK zip signature); expected a .zip/.rocat package")
        }
        val rawEntries = readEntries(bytes)
        val entries = unwrapSingleFolder(rawEntries)
        return buildPackage(entries)
    }

    /** True when [bytes] starts with a zip local-file/empty-archive signature. */
    fun isZip(bytes: ByteArray): Boolean =
        bytes.size >= 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte() &&
            ((bytes[2] == 3.toByte() && bytes[3] == 4.toByte()) ||
                (bytes[2] == 5.toByte() && bytes[3] == 6.toByte()) ||
                (bytes[2] == 7.toByte() && bytes[3] == 8.toByte()))

    // ------------------------------------------------------------------ zip

    private fun readEntries(bytes: ByteArray): Map<String, ByteArray> {
        val entries = linkedMapOf<String, ByteArray>()
        var totalBytes = 0L
        try {
            ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val rawName = entry.name
                    if (isJunkEntry(rawName)) {
                        zip.closeEntry()
                        continue
                    }
                    val path = validateEntryPath(rawName)
                    if (entry.isDirectory || rawName.endsWith("/")) {
                        zip.closeEntry()
                        continue
                    }
                    if (entries.size >= MAX_FILES) {
                        fail("Package has more than $MAX_FILES files")
                    }
                    if (path in entries) {
                        fail("Package contains duplicate file \"$path\"")
                    }
                    val extension = path.substringAfterLast('.', "").lowercase()
                    if (extension in forbiddenExtensions) {
                        fail("File \"$path\" has forbidden extension \".$extension\"; " +
                            "executables/native code are not allowed in script packages")
                    }
                    if (extension !in allowedExtensions) {
                        fail("File \"$path\" has unsupported extension " +
                            (if (extension.isEmpty()) "(none)" else "\".$extension\"") +
                            "; allowed: " + allowedExtensions.sorted().joinToString(", ") { ".$it" })
                    }
                    val content = readEntryBytes(zip, path)
                    totalBytes += content.size
                    if (totalBytes > MAX_TOTAL_BYTES) {
                        fail("Package is larger than $MAX_TOTAL_BYTES bytes uncompressed " +
                            "(limit exceeded at \"$path\")")
                    }
                    entries[path] = content
                    zip.closeEntry()
                }
            }
        } catch (e: ScriptPackageException) {
            throw e
        } catch (e: Exception) {
            fail("Cannot read ZIP package: ${e.message ?: e.javaClass.simpleName}")
        }
        if (entries.isEmpty()) fail("Package contains no files")
        return entries
    }

    private fun readEntryBytes(zip: ZipInputStream, path: String): ByteArray {
        val buffer = ByteArray(16 * 1024)
        val out = java.io.ByteArrayOutputStream()
        while (true) {
            val read = zip.read(buffer)
            if (read < 0) break
            if (out.size() + read > MAX_FILE_BYTES) {
                fail("File \"$path\" is larger than $MAX_FILE_BYTES bytes (per-file limit)")
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    /** macOS/Windows zip junk that should not sink an otherwise valid package. */
    private fun isJunkEntry(rawName: String): Boolean {
        val name = rawName.replace('\\', '/')
        val base = name.substringAfterLast('/')
        return name.startsWith("__MACOSX/") || name.contains("/__MACOSX/") ||
            base == ".DS_Store" || base == "Thumbs.db"
    }

    private fun validateEntryPath(rawName: String): String {
        if (rawName.contains('\\')) {
            fail("File path \"$rawName\" contains backslashes; package paths must use \"/\"")
        }
        if (rawName.startsWith("/") || Regex("^[A-Za-z]:").containsMatchIn(rawName)) {
            fail("File path \"$rawName\" is absolute; package paths must be relative")
        }
        // Zip-slip: any ".." segment is rejected outright, even one that would
        // normalize back inside, so the stored keys stay obviously canonical.
        if (rawName.split('/').any { it == ".." }) {
            fail("File path \"$rawName\" escapes the package (\"..\" segment); zip-slip is rejected")
        }
        val normalized = PackagePaths.normalize(rawName.removeSuffix("/"))
            ?: fail("File path \"$rawName\" is not a valid package-relative path")
        return normalized
    }

    /**
     * Accepts zips created by compressing a folder (`mypkg/manifest.json`,
     * `mypkg/main.js`, ...) by stripping the single wrapping folder when no
     * root manifest exists and every file lives under that one folder.
     */
    private fun unwrapSingleFolder(entries: Map<String, ByteArray>): Map<String, ByteArray> {
        if (MANIFEST_NAME in entries) return entries
        val roots = entries.keys.map { it.substringBefore('/') }.toSet()
        if (roots.size == 1) {
            val root = roots.single()
            if ("$root/$MANIFEST_NAME" in entries) {
                return entries.mapKeys { (path, _) -> path.removePrefix("$root/") }
            }
        }
        return entries
    }

    // -------------------------------------------------------------- manifest

    private fun buildPackage(entries: Map<String, ByteArray>): ScriptPackage {
        val manifestBytes = entries[MANIFEST_NAME]
            ?: fail("Package has no $MANIFEST_NAME at its root; manifest.json is required")
        val manifestText = decodeUtf8(MANIFEST_NAME, manifestBytes)
        val manifest = try {
            json.parseToJsonElement(manifestText) as? JsonObject
                ?: fail("$MANIFEST_NAME must contain a JSON object")
        } catch (e: ScriptPackageException) {
            throw e
        } catch (e: Exception) {
            fail("$MANIFEST_NAME is not valid JSON: ${e.message ?: e.javaClass.simpleName}")
        }

        val id = requiredString(manifest, "id")
        if (id.length > 128 || !idPattern.matches(id)) {
            fail("manifest id \"$id\" is invalid; use lowercase letters, digits, '.', '_' or '-' " +
                "starting with a letter or digit ([a-z0-9][a-z0-9._-]*)")
        }
        val name = requiredString(manifest, "name")
        if (name.length > 200) fail("manifest name is longer than 200 characters")
        val version = requiredString(manifest, "version")
        if (version.length > 64) fail("manifest version \"$version\" is longer than 64 characters")

        val engine = optionalString(manifest, "engine")?.lowercase()
        when (engine) {
            null, "quickjs", "modern" -> Unit
            "rhino", "legacy" -> fail(
                "manifest engine \"$engine\" is not supported for packages; " +
                    "ZIP packages always run on QuickJS (remove \"engine\" or set it to \"quickjs\")",
            )
            else -> fail("manifest engine \"$engine\" is unknown; use \"quickjs\" or omit it")
        }

        val entryRaw = optionalString(manifest, "entry") ?: "main.js"
        val entryPath = PackagePaths.normalize(entryRaw)
            ?: fail("manifest entry \"$entryRaw\" is not a valid package-relative path")
        if (!entryPath.endsWith(".js")) {
            fail("manifest entry \"$entryPath\" must be a .js file")
        }
        if (entryPath !in entries) {
            fail("manifest entry \"$entryPath\" does not exist in the package")
        }

        val permissions = manifest["permissions"]?.let { element ->
            element as? JsonObject
                ?: fail("manifest permissions must be an object like {\"domains\": [\"example.com\"]}")
        }
        val allowedDomains = parseDomains(permissions)
        val browserPermission = optionalBoolean(permissions, "browser")
        val storagePermission = optionalBoolean(permissions, "storage")
        val tcpPermission = optionalBoolean(permissions, "tcp")
        val tcpHosts = parseTcpHosts(permissions)

        val settings = manifest["settings"]?.also { element ->
            if (element !is JsonArray && element !is JsonObject) {
                fail("manifest settings must be an array or object of setting declarations")
            }
        }

        val matches = optionalStringList(manifest, "matches")

        // Text files go into the package map; bundled images only serve as icon.
        val files = linkedMapOf<String, String>()
        for ((path, content) in entries) {
            val extension = path.substringAfterLast('.', "").lowercase()
            if (extension in textExtensions) {
                files[path] = decodeUtf8(path, content)
            }
        }

        val icon = resolveIcon(optionalString(manifest, "icon"), entries)

        return ScriptPackage(
            id = id,
            name = name,
            version = version,
            description = optionalString(manifest, "description") ?: "",
            author = optionalString(manifest, "author") ?: "",
            icon = icon,
            category = optionalString(manifest, "category") ?: "",
            entryPath = entryPath,
            files = files,
            allowedDomains = allowedDomains,
            matches = matches,
            settings = settings,
            browserPermission = browserPermission,
            storagePermission = storagePermission,
            tcpPermission = tcpPermission,
            tcpHosts = tcpHosts,
        )
    }

    private fun parseDomains(permissions: JsonObject?): List<String> =
        parseHostList(
            permissions = permissions,
            field = "domains",
            isValid = DomainPolicy::isValidDomainEntry,
            normalize = DomainPolicy::normalizeDomainEntry,
            hint = "use e.g. \"manus.im\" or \"*.manus.im\", without scheme, port or path",
        )

    private fun parseTcpHosts(permissions: JsonObject?): List<String> =
        parseHostList(
            permissions = permissions,
            field = "tcpHosts",
            isValid = TcpPolicy::isValidHostEntry,
            normalize = TcpPolicy::normalizeHostEntry,
            hint = "use e.g. \"example.com\", \"*.example.com\" or an IP literal, " +
                "without scheme, port or path",
        )

    private fun parseHostList(
        permissions: JsonObject?,
        field: String,
        isValid: (String) -> Boolean,
        normalize: (String) -> String,
        hint: String,
    ): List<String> {
        val element = permissions?.get(field) ?: return emptyList()
        val array = element as? JsonArray
            ?: fail("manifest permissions.$field must be an array of host strings")
        val hosts = array.map { item ->
            val raw = (item as? JsonPrimitive)?.contentOrNull
                ?: fail("manifest permissions.$field entries must be strings")
            if (!isValid(raw)) {
                fail("manifest permissions.$field entry \"$raw\" is not a valid host ($hint)")
            }
            normalize(raw)
        }
        return hosts.distinct()
    }

    private fun resolveIcon(iconRaw: String?, entries: Map<String, ByteArray>): String {
        val icon = iconRaw?.trim().orEmpty()
        if (icon.isEmpty()) return ""
        if (icon.startsWith("https://") || icon.startsWith("http://")) return icon
        val path = PackagePaths.normalize(icon)
            ?: fail("manifest icon \"$icon\" is not a valid package-relative path or http(s) URL")
        val content = entries[path]
            ?: fail("manifest icon \"$path\" does not exist in the package")
        val mime = when (path.substringAfterLast('.', "").lowercase()) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "svg" -> "image/svg+xml"
            else -> fail("manifest icon \"$path\" must be a png/jpg/jpeg/webp/gif/svg image")
        }
        return "data:$mime;base64," + Base64.getEncoder().encodeToString(content)
    }

    // ---------------------------------------------------------------- helpers

    private fun decodeUtf8(path: String, bytes: ByteArray): String {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
        } catch (e: CharacterCodingException) {
            fail("File \"$path\" is not valid UTF-8 text")
        }
    }

    private fun requiredString(manifest: JsonObject, key: String): String {
        val value = optionalString(manifest, key)
        if (value.isNullOrBlank()) {
            fail("manifest.json is missing required \"$key\" (non-empty string)")
        }
        return value.trim()
    }

    private fun optionalString(manifest: JsonObject, key: String): String? {
        val element = manifest[key] ?: return null
        val primitive = element as? JsonPrimitive
            ?: fail("manifest \"$key\" must be a string")
        if (!primitive.isString) fail("manifest \"$key\" must be a string")
        return primitive.content
    }

    private fun optionalBoolean(obj: JsonObject?, key: String): Boolean? {
        val element = obj?.get(key) ?: return null
        return (element as? JsonPrimitive)?.booleanOrNull
            ?: fail("manifest permissions.$key must be true or false")
    }

    private fun optionalStringList(manifest: JsonObject, key: String): List<String> {
        val element = manifest[key] ?: return emptyList()
        val array = element as? JsonArray
            ?: fail("manifest \"$key\" must be an array of strings")
        return array.map {
            (it as? JsonPrimitive)?.contentOrNull
                ?: fail("manifest \"$key\" entries must be strings")
        }.map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun fail(message: String): Nothing = throw ScriptPackageException(message)
}
