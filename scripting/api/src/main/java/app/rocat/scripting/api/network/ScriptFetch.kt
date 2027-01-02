package app.rocat.scripting.api.network

import app.rocat.scripting.api.DomainNotAllowedException
import app.rocat.scripting.api.DomainPolicy
import app.rocat.scripting.api.FetchResult
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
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
    return try {
        if (allowedDomains.isEmpty()) {
            executeOnce(this, buildScriptRequest(url, method, headers, body, bodyMime))
        } else {
            executeWithGuardedRedirects(url, method, headers, body, bodyMime, allowedDomains)
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: DomainNotAllowedException) {
        throw e
    } catch (e: Exception) {
        FetchResult(
            status = 0,
            headers = emptyMap(),
            body = "",
            error = e.message ?: e.javaClass.simpleName,
        )
    }
}

private suspend fun executeOnce(client: OkHttpClient, request: Request): FetchResult {
    val response = client.newCall(request).awaitCancellable()
    return response.use { resp -> resp.toFetchResult() }
}

private fun Response.toFetchResult(): FetchResult = FetchResult(
    status = code,
    statusText = message,
    headers = headers.toMultimap().mapValues { (_, values) -> values.firstOrNull() ?: "" },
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
        val request = buildScriptRequest(currentUrl, currentMethod, currentHeaders, currentBody, bodyMime)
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
): Request {
    val builder = Request.Builder().url(url)
    val headerBuilder = Headers.Builder()
    headers.forEach { (key, value) ->
        if (key.isNotBlank() && value.isNotBlank()) headerBuilder.add(key, value)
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
