package app.rocat.scripting.api.network

import app.rocat.core.common.log.AppLog
import app.rocat.scripting.api.DomainNotAllowedException
import app.rocat.scripting.api.DomainPolicy
import app.rocat.scripting.api.FetchResult
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Performs an HTTP request on behalf of script code, re-using the app's OkHttp client
 * so every request flows through the same interceptors / cookie jar as the app itself.
 *
 * Never throws on network errors: failures are surfaced through [FetchResult.error] so
 * a hanging or crashing script cannot take the app down. Timeouts are bounded by the
 * per-call timeouts configured on the script client.
 *
 * When [allowedDomains] is non-empty (ZIP package manifest permissions), the
 * initial URL and every redirect hop are checked against [DomainPolicy]:
 * redirects are followed manually (the shared client's automatic following is
 * disabled on a derived client) so a redirect to an undeclared host is denied
 * instead of silently followed. A denial throws [DomainNotAllowedException] —
 * a policy violation, not a network error — so script code sees a clear error
 * naming the denied host and the manifest permissions.
 *
 * Cookies: without a manual `Cookie` header, OkHttp loads the shared jar
 * (WebView `CookieManager` via `AndroidCookieJar`) itself. OkHttp suppresses
 * the jar entirely when a manual `Cookie` header is present, so a script
 * sending a partial manual header (e.g. only the cookies it managed to read
 * from `set-cookie`) would silently lose the session cookie the jar holds —
 * including cookies set on redirect hops, which script code never sees.
 * To keep the shared-login contract, a manual `Cookie` header is therefore
 * merged with the jar cookies for the request URL (per redirect hop):
 * jar cookies fill the gaps, the script's explicit value wins per cookie
 * name. Response cookies are saved into the jar by OkHttp either way.
 */
suspend fun OkHttpClient.scriptFetch(
    url: String,
    method: String = "GET",
    headers: Map<String, String> = emptyMap(),
    body: String? = null,
    bodyMime: String = "application/json; charset=utf-8",
    allowedDomains: List<String> = emptyList(),
): FetchResult {
    DomainPolicy.checkUrl(allowedDomains, url, action = "fetch")
    val result = try {
        if (allowedDomains.isEmpty()) {
            executeOnce(this, buildScriptRequest(url, method, headers, body, bodyMime, cookieJar))
        } else {
            executeWithGuardedRedirects(url, method, headers, body, bodyMime, allowedDomains)
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: DomainNotAllowedException) {
        // Host only in the log: the full URL may carry tokens in its query.
        AppLog.w(
            "ScriptFetch",
            "fetch ditolak domain policy host=${url.toHttpUrlOrNull()?.host ?: "?"} " +
                "method=${method.uppercase()}",
        )
        throw e
    } catch (e: Exception) {
        FetchResult(
            status = 0,
            headers = emptyMap(),
            body = "",
            error = e.message ?: e.javaClass.simpleName,
        )
    }
    if (result.status == 0 || result.status >= 400) {
        // Provider/network failures land in the error log with host +
        // status only (never the full URL, headers, or body).
        AppLog.w(
            "ScriptFetch",
            "fetch gagal host=${url.toHttpUrlOrNull()?.host ?: "?"} " +
                "method=${method.uppercase()} status=${result.status}" +
                (result.error?.let { " error=${it.replace(url, "<url>")}" } ?: ""),
        )
    }
    return result
}

private suspend fun executeOnce(client: OkHttpClient, request: Request): FetchResult {
    val response = client.newCall(request).awaitCancellable()
    return response.use { resp -> resp.toFetchResult() }
}

private fun Response.toFetchResult(): FetchResult = FetchResult(
    status = code,
    statusText = message,
    // FetchResult.headers is a flat Map<String, String>, so multi-value
    // headers are joined in RFC 7230 list form ("a, b"). This matters most
    // for Set-Cookie: a response commonly sets several cookies (e.g.
    // XSRF-TOKEN + session) and taking only the first silently drops the
    // session cookie, breaking every cookie-bound flow in script code.
    // Scripts split the joined Set-Cookie value themselves (a comma only
    // separates cookies when followed by "name=", so Expires= dates with
    // commas survive).
    headers = headers.toMultimap().mapValues { (_, values) -> values.joinToString(", ") },
    body = body?.string() ?: "",
)

/**
 * Manual redirect loop used only for domain-restricted packages. Mirrors
 * OkHttp's own rules: 303 (and 301/302 for non-GET/HEAD) switch to GET
 * without a body, 307/308 replay method and body, `Authorization` is dropped
 * when the host changes, at most [MAX_REDIRECTS] hops.
 */
private suspend fun OkHttpClient.executeWithGuardedRedirects(
    url: String,
    method: String,
    headers: Map<String, String>,
    body: String?,
    bodyMime: String,
    allowedDomains: List<String>,
): FetchResult {
    val noRedirectClient = newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    var currentUrl = url
    var currentMethod = method.uppercase()
    var currentBody = body
    var currentHeaders = headers
    repeat(MAX_REDIRECTS + 1) { hop ->
        val request = buildScriptRequest(currentUrl, currentMethod, currentHeaders, currentBody, bodyMime, cookieJar)
        val response = noRedirectClient.newCall(request).awaitCancellable()
        val location = response.header("Location")
        val isRedirect = response.code in REDIRECT_CODES && !location.isNullOrBlank()
        if (!isRedirect) {
            return response.use { it.toFetchResult() }
        }
        response.close()
        if (hop == MAX_REDIRECTS) {
            return FetchResult(
                status = 0,
                headers = emptyMap(),
                body = "",
                error = "Too many redirects (>$MAX_REDIRECTS) starting at $url",
            )
        }
        val nextUrl = currentUrl.toHttpUrlOrNull()?.resolve(location!!)?.toString()
            ?: throw DomainNotAllowedException(
                "Domain permission denied: redirect Location \"$location\" from $currentUrl " +
                    "cannot be resolved; manifest permissions.domains = " +
                    allowedDomains.joinToString(", ", "[", "]"),
            )
        DomainPolicy.checkUrl(allowedDomains, nextUrl, action = "fetch redirect")
        val switchToGet = response.code == 303 ||
            ((response.code == 301 || response.code == 302) &&
                currentMethod != "GET" && currentMethod != "HEAD")
        if (switchToGet) {
            if (currentMethod != "HEAD") currentMethod = "GET"
            currentBody = null
            currentHeaders = currentHeaders.filterKeys { key ->
                !key.equals("Content-Type", true) && !key.equals("Content-Length", true)
            }
        }
        val previousHost = currentUrl.toHttpUrlOrNull()?.host
        val nextHost = nextUrl.toHttpUrlOrNull()?.host
        if (previousHost != nextHost) {
            currentHeaders = currentHeaders.filterKeys { !it.equals("Authorization", true) }
        }
        currentUrl = nextUrl
    }
    // Unreachable: the loop returns or throws on the last hop.
    return FetchResult(status = 0, headers = emptyMap(), body = "", error = "Too many redirects")
}

private const val MAX_REDIRECTS = 10
private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

private fun buildScriptRequest(
    url: String,
    method: String,
    headers: Map<String, String>,
    body: String?,
    bodyMime: String,
    cookieJar: CookieJar,
): Request {
    val builder = Request.Builder().url(url)
    val headerBuilder = Headers.Builder()
    mergeJarCookies(url, headers, cookieJar).forEach { (key, value) ->
        // Empty values are preserved on purpose: some APIs key behavior off
        // a header's mere presence (Livewire's `X-Livewire:`), and dropping
        // a blank value silently changed the request's meaning — the
        // server answered a full HTML page instead of JSON (2027-01-02).
        // Only a blank header *name* is meaningless and skipped.
        if (key.isNotBlank()) headerBuilder.add(key, value)
    }
    builder.headers(headerBuilder.build())

    val verb = method.uppercase()
    if (verb == "GET" || verb == "HEAD") {
        builder.method(verb, null)
    } else {
        val mime = bodyMime.toMediaType()
        val requestBody = body?.toRequestBody(mime) ?: "".toRequestBody(mime)
        builder.method(verb, requestBody)
    }
    return builder.build()
}

/**
 * Merges a script-supplied manual `Cookie` header with the shared jar's
 * cookies for [url] (see the cookie contract on [scriptFetch]). Headers
 * without a manual `Cookie` entry are returned untouched so OkHttp's own
 * jar loading (and its redirect handling) stays in charge. The script's
 * explicit value wins per cookie name, so a script can still present a
 * different account's session than the one the WebView holds; jar cookies
 * only fill names the script did not send. A jar failure never breaks the
 * request — the manual header is sent as-is.
 */
private fun mergeJarCookies(
    url: String,
    headers: Map<String, String>,
    cookieJar: CookieJar,
): Map<String, String> {
    val manualKeys = headers.keys.filter { it.equals("Cookie", ignoreCase = true) }
    if (manualKeys.isEmpty()) return headers
    val httpUrl = url.toHttpUrlOrNull() ?: return headers
    val jarCookies = runCatching { cookieJar.loadForRequest(httpUrl) }.getOrDefault(emptyList())
    if (jarCookies.isEmpty()) return headers

    // name -> "name=value" pair, insertion-ordered, no duplicate names.
    val merged = LinkedHashMap<String, String>()
    jarCookies.forEach { cookie -> merged[cookie.name] = "${cookie.name}=${cookie.value}" }
    manualKeys.forEach { key ->
        headers[key].orEmpty().split(';').forEach { part ->
            val pair = part.trim()
            val name = pair.substringBefore('=').trim()
            if (pair.contains('=') && name.isNotEmpty()) merged[name] = pair
        }
    }
    if (merged.isEmpty()) return headers

    val result = LinkedHashMap<String, String>()
    var cookieWritten = false
    headers.forEach { (key, value) ->
        if (key.equals("Cookie", ignoreCase = true)) {
            if (!cookieWritten) {
                result[key] = merged.values.joinToString("; ")
                cookieWritten = true
            }
            // Further Cookie entries (differing only by case) are folded in above.
        } else {
            result[key] = value
        }
    }
    return result
}

/**
 * Cancellable variant of OkHttp's callback API so a cancelled coroutine also cancels
 * the underlying HTTP call.
 */
private suspend fun Call.awaitCancellable(): Response = suspendCancellableCoroutine { continuation ->
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) {
            continuation.resume(response)
        }

        override fun onFailure(call: Call, e: IOException) {
            continuation.resumeWithException(e)
        }
    })
    continuation.invokeOnCancellation { cancel() }
}
