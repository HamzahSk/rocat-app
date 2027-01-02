package app.rocat.data.script

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ScriptSourceFetcherTest {

    private val fetcher = ScriptSourceFetcher(OkHttpClient())

    @Test
    fun `normalizeUrl trims whitespace and injects https scheme for bare domains`() {
        assertEquals(
            "https://example.com/script.user.js",
            fetcher.normalizeUrl("  example.com/script.user.js  "),
        )
        assertEquals(
            "https://google.com",
            fetcher.normalizeUrl("google.com"),
        )
    }

    @Test
    fun `normalizeUrl keeps an explicit scheme`() {
        assertEquals("http://example.com/a.js", fetcher.normalizeUrl("http://example.com/a.js"))
        assertEquals("https://example.com/a.js", fetcher.normalizeUrl("https://example.com/a.js"))
    }

    @Test
    fun `normalizeUrl rewrites github blob links to raw`() {
        assertEquals(
            "https://raw.githubusercontent.com/owner/repo/main/path/script.js",
            fetcher.normalizeUrl("https://github.com/owner/repo/blob/main/path/script.js"),
        )
    }

    @Test
    fun `normalizeUrl rejects empty input`() {
        assertThrows(IllegalArgumentException::class.java) { fetcher.normalizeUrl("   ") }
        assertThrows(IllegalArgumentException::class.java) { fetcher.normalizeUrl("") }
    }

    @Test
    fun `package url and content type detection`() {
        assertTrue(fetcher.isPackageUrl("https://example.com/pkg.zip"))
        assertTrue(fetcher.isPackageUrl("https://example.com/pkg.rocat?dl=1"))
        assertTrue(fetcher.isPackageUrl("https://example.com/PKG.ZIP#frag"))
        assertFalse(fetcher.isPackageUrl("https://example.com/script.js"))
        assertFalse(fetcher.isPackageUrl("https://example.com/zip/script.js"))

        assertTrue(fetcher.isZipContentType("application/zip"))
        assertTrue(fetcher.isZipContentType("application/x-zip-compressed; charset=binary"))
        assertFalse(fetcher.isZipContentType("text/javascript"))
        assertFalse(fetcher.isZipContentType(null))
    }

    private fun packageBytes(): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write("""{"id":"x","name":"X","version":"1"}""".toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("main.js"))
            zip.write("function main() {}".toByteArray())
            zip.closeEntry()
        }
        return out.toByteArray()
    }

    @Test
    fun `fetch returns package bytes for zip url and zip content type`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val bytes = packageBytes()
            // Extension decides, even with a generic content type.
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setHeader("Content-Type", "application/octet-stream")
                    .setBody(Buffer().write(bytes)),
            )
            val byExtension = fetcher.fetch(server.url("/pkg.rocat").toString())
            assertTrue(byExtension is FetchedScript.Package)
            assertTrue(bytes.contentEquals((byExtension as FetchedScript.Package).bytes))

            // Content type decides when the URL has no package extension.
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setHeader("Content-Type", "application/zip")
                    .setBody(Buffer().write(bytes)),
            )
            val byContentType = fetcher.fetch(server.url("/download?id=7").toString())
            assertTrue(byContentType is FetchedScript.Package)

            // Plain source still comes back as source.
            server.enqueue(
                MockResponse().setResponseCode(200)
                    .setHeader("Content-Type", "text/javascript")
                    .setBody("function main() { return 1; }"),
            )
            val source = fetcher.fetch(server.url("/script.js").toString())
            assertTrue(source is FetchedScript.Source)
            assertEquals(
                "function main() { return 1; }",
                (source as FetchedScript.Source).source,
            )
        } finally {
            server.shutdown()
        }
    }
}
