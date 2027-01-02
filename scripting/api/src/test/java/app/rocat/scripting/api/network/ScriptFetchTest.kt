package app.rocat.scripting.api.network

import kotlinx.coroutines.runBlocking
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Transport contract for script fetch: multi-value response headers (above
 * all Set-Cookie) must reach script code whole, and a partial manual Cookie
 * header must not suppress the shared jar's session cookie.
 */
class ScriptFetchTest {

    private fun fakeResponse(
        request: Request,
        code: Int = 200,
        body: String = "ok",
        headers: Map<String, List<String>> = emptyMap(),
    ): Response {
        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code in 200..299) "OK" else "Status $code")
            .body(body.toResponseBody("text/plain".toMediaType()))
        headers.forEach { (name, values) -> values.forEach { builder.addHeader(name, it) } }
        return builder.build()
    }

    private fun jarOf(cookiesFor: (HttpUrl) -> List<Cookie>): CookieJar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
        override fun loadForRequest(url: HttpUrl): List<Cookie> = cookiesFor(url)
    }

    private fun cookie(name: String, value: String, domain: String = "example.com"): Cookie =
        Cookie.Builder().name(name).value(value).domain(domain).build()

    @Test
    fun `all set-cookie values reach the script joined, none dropped`() = runBlocking {
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                fakeResponse(
                    chain.request(),
                    headers = mapOf(
                        "Set-Cookie" to listOf(
                            "XSRF-TOKEN=tok123; Path=/",
                            "tmail_session=sess456; Expires=Wed, 21 Oct 2027 07:28:00 GMT; Path=/",
                        ),
                        "X-Multi" to listOf("one", "two"),
                    ),
                )
            }
            .build()

        val result = client.scriptFetch("https://example.com/")

        assertEquals(200, result.status)
        val setCookie = result.headers.entries
            .firstOrNull { it.key.equals("set-cookie", ignoreCase = true) }?.value.orEmpty()
        assertTrue(setCookie.contains("XSRF-TOKEN=tok123"))
        assertTrue(setCookie.contains("tmail_session=sess456"))
        val multi = result.headers.entries
            .firstOrNull { it.key.equals("x-multi", ignoreCase = true) }?.value
        assertEquals("one, two", multi)
    }

    @Test
    fun `partial manual cookie is merged with jar, manual value wins per name`() = runBlocking {
        val captured = mutableListOf<Request>()
        val client = OkHttpClient.Builder()
            .cookieJar(
                jarOf {
                    listOf(
                        cookie("tmail_session", "from-jar"),
                        cookie("XSRF-TOKEN", "stale-jar-token"),
                    )
                },
            )
            .addInterceptor { chain ->
                captured += chain.request()
                fakeResponse(chain.request())
            }
            .build()

        client.scriptFetch(
            "https://example.com/livewire/update",
            method = "POST",
            headers = mapOf("Cookie" to "XSRF-TOKEN=fresh-manual-token"),
            body = "{}",
        )

        val sent = captured.single().header("Cookie").orEmpty()
        // The session cookie only the jar held must not be suppressed.
        assertTrue(sent.contains("tmail_session=from-jar"))
        // The script's explicit value wins over the jar's stale one, once.
        assertTrue(sent.contains("XSRF-TOKEN=fresh-manual-token"))
        assertFalse(sent.contains("stale-jar-token"))
        assertEquals(1, sent.split("XSRF-TOKEN=").size - 1)
    }

    @Test
    fun `without manual cookie the jar is left to OkHttp`() = runBlocking {
        val captured = mutableListOf<Request>()
        val client = OkHttpClient.Builder()
            .cookieJar(jarOf { listOf(cookie("session", "from-jar")) })
            .addInterceptor { chain ->
                captured += chain.request()
                fakeResponse(chain.request())
            }
            .build()

        client.scriptFetch("https://example.com/")

        // Application interceptors run before OkHttp's bridge interceptor
        // loads the jar, so no Cookie header is baked into the request here.
        assertNull(captured.single().header("Cookie"))
    }

    @Test
    fun `guarded redirects merge jar cookies per hop host`() = runBlocking {
        val captured = mutableListOf<Request>()
        val client = OkHttpClient.Builder()
            .cookieJar(
                jarOf { url ->
                    when (url.host) {
                        "a.example" -> listOf(cookie("jar_a", "1", "a.example"))
                        "b.example" -> listOf(
                            cookie("jar_b", "2", "b.example"),
                            cookie("shared", "jar-b", "b.example"),
                        )
                        else -> emptyList()
                    }
                },
            )
            .addInterceptor { chain ->
                val request = chain.request()
                captured += request
                if (request.url.host == "a.example") {
                    fakeResponse(
                        request,
                        code = 302,
                        body = "",
                        headers = mapOf("Location" to listOf("https://b.example/final")),
                    )
                } else {
                    fakeResponse(request)
                }
            }
            .build()

        val result = client.scriptFetch(
            "https://a.example/start",
            headers = mapOf("Cookie" to "manual=1; shared=manual"),
            allowedDomains = listOf("a.example", "b.example"),
        )

        assertEquals(200, result.status)
        assertEquals(2, captured.size)
        val first = captured[0].header("Cookie").orEmpty()
        assertTrue(first.contains("jar_a=1"))
        assertTrue(first.contains("manual=1"))
        val second = captured[1].header("Cookie").orEmpty()
        assertTrue(second.contains("jar_b=2"))
        assertTrue(second.contains("manual=1"))
        assertTrue(second.contains("shared=manual"))
        assertFalse(second.contains("jar_a="))
        assertFalse(second.contains("shared=jar-b"))
    }

    @Test
    fun `empty header values are preserved, only blank names dropped`() = runBlocking {
        // Regression 2027-01-02: Livewire keys off the mere presence of
        // `X-Livewire:`; dropping its empty value made temp-mail.id answer
        // a full HTML page (HTTP 200) instead of JSON components on-device.
        val captured = mutableListOf<Request>()
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                captured += chain.request()
                fakeResponse(chain.request())
            }
            .build()

        client.scriptFetch(
            "https://example.com/livewire/update",
            method = "POST",
            headers = mapOf("X-Livewire" to "", "X-Csrf-Token" to "tok", "" to "ignored"),
            body = "{}",
        )

        val request = captured.single()
        assertEquals("", request.header("X-Livewire"))
        assertEquals("tok", request.header("X-Csrf-Token"))
        assertFalse(request.headers.names().any { it.isBlank() })
    }

    @Test
    fun `network failure surfaces as status 0 with error, never throws`() = runBlocking {
        val client = OkHttpClient.Builder()
            .addInterceptor { throw IOException("connection reset") }
            .build()

        val result = client.scriptFetch("https://example.com/")

        assertEquals(0, result.status)
        assertTrue(result.error.orEmpty().contains("connection reset"))
    }
}
