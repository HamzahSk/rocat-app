package app.rocat.data.script

import app.rocat.core.common.network.GET
import app.rocat.core.common.network.awaitSuccess
import app.rocat.scripting.api.scriptpackage.ScriptPackageParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import javax.net.ssl.SSLException
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.UnknownHostException

/** What a script URL turned out to contain: raw JS source or a ZIP package. */
sealed interface FetchedScript {
    data class Source(val source: String) : FetchedScript
    class Package(val bytes: ByteArray) : FetchedScript
}

/**
 * Downloads a raw `.js` script — or a ZIP script package (`.zip`/`.rocat`) —
 * from a URL. The URL is normalised first (whitespace trimmed, `https://`
 * injected when the user only typed a domain) and GitHub blob URLs are
 * transparently rewritten to their `raw.githubusercontent.com` equivalent.
 *
 * A download is treated as a package when the URL path ends in `.zip`/`.rocat`
 * or the response content type is a zip type; package bytes are capped at
 * [ScriptPackageParser.MAX_INPUT_BYTES] while streaming. Plain sources are
 * validated to be text/JS (rejecting HTML error pages) before they are handed
 * to the importer. Network failures are rethrown as typed [IOException]s the
 * UI can map to friendly messages.
 */
class ScriptSourceFetcher(
    private val client: OkHttpClient,
) {
    /**
     * Downloads a script or package, always on [Dispatchers.IO].
     *
     * @throws IllegalArgumentException when the URL is malformed, the payload
     *   is not a script (HTML error page / empty body), or a package download
     *   exceeds the size cap.
     * @throws IOException on connectivity / TLS failures (`UnknownHostException`,
     *   `SSLException`, `SocketTimeoutException`, ...).
     */
    suspend fun fetch(url: String): FetchedScript = withContext(Dispatchers.IO) {
        val effectiveUrl = normalizeUrl(url)
        val response = client.newCall(GET(effectiveUrl, cacheControl = null)).awaitSuccess()
        response.use { res ->
            val contentType = res.header("Content-Type")
            if (isPackageUrl(effectiveUrl) || isZipContentType(contentType)) {
                val bytes = res.body?.readBytesCapped(
                    ScriptPackageParser.MAX_INPUT_BYTES,
                    effectiveUrl,
                ) ?: ByteArray(0)
                if (bytes.isEmpty()) {
                    throw IllegalArgumentException("URL returned an empty package: $effectiveUrl")
                }
                FetchedScript.Package(bytes)
            } else {
                val body = res.body?.string() ?: ""
                validateContentType(contentType, effectiveUrl)
                validateBody(body, effectiveUrl)
                FetchedScript.Source(body)
            }
        }
    }

    /** Downloads and validates a plain script source; packages are rejected. */
    suspend fun fetchSource(url: String): String = when (val fetched = fetch(url)) {
        is FetchedScript.Source -> fetched.source
        is FetchedScript.Package -> throw IllegalArgumentException(
            "URL is a ZIP script package, not a plain .js script: $url",
        )
    }

    /** True when the URL path (query/fragment ignored) ends in `.zip`/`.rocat`. */
    fun isPackageUrl(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return path.endsWith(".zip") || path.endsWith(".rocat")
    }

    /** True for zip-ish content types (`application/zip`, `...x-zip-compressed`, ...). */
    fun isZipContentType(contentType: String?): Boolean {
        val mime = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        // application/octet-stream alone is not proof of a zip; the URL
        // extension check above covers those downloads.
        return mime == "application/zip" ||
            mime == "application/x-zip" ||
            mime == "application/x-zip-compressed"
    }

    /**
     * Trims the input and guarantees a usable absolute URL:
     *  - bare domains (`google.com/path.js`) get `https://` prepended,
     *  - `http://` is kept (cleartext is allowed by network_security_config),
     *  - GitHub `blob/` links are rewritten to their raw equivalent.
     */
    fun normalizeUrl(raw: String): String {
        var url = raw.trim()
        if (url.isEmpty()) throw IllegalArgumentException("Enter a script URL first")

        if (!url.contains("://")) {
            url = "https://$url"
        }
        return rewriteUrl(url)
    }

    private fun ResponseBody.readBytesCapped(maxBytes: Long, url: String): ByteArray {
        val out = ByteArrayOutputStream()
        byteStream().use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (out.size() + read > maxBytes) {
                    throw IllegalArgumentException(
                        "Package download from $url exceeds the $maxBytes-byte limit",
                    )
                }
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    private fun validateContentType(contentType: String?, url: String) {
        val mime = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        if (mime.startsWith("text/html") || mime.contains("xml")) {
            throw IllegalArgumentException(
                "URL returned \"$mime\" instead of a script (expected plain text or JavaScript): $url",
            )
        }
    }

    private fun validateBody(body: String, url: String) {
        val trimmed = body.trimStart()
        if (trimmed.startsWith("<!DOCTYPE", ignoreCase = true) ||
            trimmed.startsWith("<html", ignoreCase = true)
        ) {
            throw IllegalArgumentException(
                "URL returned an HTML page instead of a script. " +
                    "Use a raw/link-to-file URL (e.g. raw.githubusercontent.com): $url",
            )
        }
        if (trimmed.isEmpty()) {
            throw IllegalArgumentException("URL returned an empty response: $url")
        }
    }

    private fun rewriteUrl(url: String): String {
        val githubBlob = Regex("^https?://github\\.com/([^/]+)/([^/]+)/blob/(.+)$")
        return githubBlob.replace(url) { match ->
            val (owner, repo, path) = match.destructured
            "https://raw.githubusercontent.com/$owner/$repo/$path"
        }
    }
}
