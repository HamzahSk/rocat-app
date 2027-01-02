package app.rocat.scripting.api.scriptpackage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ScriptPackageTest {

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, content) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun zipText(vararg entries: Pair<String, String>): ByteArray =
        zip(*entries.map { (name, content) -> name to content.toByteArray(Charsets.UTF_8) }
            .toTypedArray())

    private fun manifest(extra: String = ""): String =
        """{"id":"manus-ai","name":"Manus AI","version":"1.2.0"$extra}"""

    private fun parseError(bytes: ByteArray): String {
        val error = assertThrows(ScriptPackageException::class.java) {
            ScriptPackageParser.parse(bytes)
        }
        return error.message.orEmpty()
    }

    @Test
    fun `valid package parses manifest files icon and permissions`() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        val pkg = ScriptPackageParser.parse(
            zip(
                "manifest.json" to manifest(
                    ""","description":"Manus client","author":"Rocky","icon":"icon.png",""" +
                        """"category":"AI","permissions":{"domains":["Manus.IM","*.cdn.example.com"],""" +
                        """"browser":true,"storage":true},"settings":[{"key":"token","type":"text"}]""",
                ).toByteArray(),
                "main.js" to "const util = require('./lib/util');\nfunction onLaunch() {}".toByteArray(),
                "lib/util.js" to "module.exports = {};".toByteArray(),
                "data.json" to """{"a":1}""".toByteArray(),
                "icon.png" to png,
            ),
        )
        assertEquals("manus-ai", pkg.id)
        assertEquals("Manus AI", pkg.name)
        assertEquals("1.2.0", pkg.version)
        assertEquals("main.js", pkg.entryPath)
        assertEquals(listOf("manus.im", "*.cdn.example.com"), pkg.allowedDomains)
        assertEquals(true, pkg.browserPermission)
        assertEquals(true, pkg.storagePermission)
        assertTrue(pkg.settings != null)
        assertTrue(pkg.icon.startsWith("data:image/png;base64,"))
        // Text files only: the binary icon is inlined, not stored as a file.
        assertEquals(
            setOf("manifest.json", "main.js", "lib/util.js", "data.json"),
            pkg.files.keys,
        )
        val script = pkg.toScript()
        assertTrue(script.isPackage)
        assertEquals(pkg.files.getValue("main.js"), script.source)
        assertEquals(pkg.allowedDomains, script.allowedDomains)
    }

    @Test
    fun `single wrapping folder is unwrapped and custom entry honoured`() {
        val pkg = ScriptPackageParser.parse(
            zipText(
                "mypkg/manifest.json" to manifest(""","entry":"src/start.js""""),
                "mypkg/src/start.js" to "function main() { return 1; }",
                "mypkg/__MACOSX/._junk" to "junk",
            ),
        )
        assertEquals("src/start.js", pkg.entryPath)
        assertEquals(setOf("manifest.json", "src/start.js"), pkg.files.keys)
    }

    @Test
    fun `zip slip and absolute paths are rejected`() {
        assertTrue(
            parseError(
                zipText("manifest.json" to manifest(), "../evil.js" to "x", "main.js" to "x"),
            ).contains("zip-slip"),
        )
        assertTrue(
            parseError(
                zipText("manifest.json" to manifest(), "lib/../../evil.js" to "x", "main.js" to "x"),
            ).contains("escapes"),
        )
        assertTrue(
            parseError(
                zipText("manifest.json" to manifest(), "/abs.js" to "x", "main.js" to "x"),
            ).contains("absolute"),
        )
        assertTrue(
            parseError(
                zipText("manifest.json" to manifest(), "lib\\win.js" to "x", "main.js" to "x"),
            ).contains("backslash"),
        )
    }

    @Test
    fun `missing or broken manifest is rejected`() {
        assertTrue(parseError(zipText("main.js" to "x")).contains("manifest.json"))
        assertTrue(
            parseError(zipText("manifest.json" to "{not json", "main.js" to "x"))
                .contains("not valid JSON"),
        )
        assertTrue(
            parseError(zipText("manifest.json" to "[1,2]", "main.js" to "x"))
                .contains("JSON object"),
        )
        assertTrue(
            parseError(zipText("manifest.json" to """{"name":"X","version":"1"}""", "main.js" to "x"))
                .contains("\"id\""),
        )
        assertTrue(
            parseError(zipText("manifest.json" to """{"id":"x","version":"1"}""", "main.js" to "x"))
                .contains("\"name\""),
        )
    }

    @Test
    fun `invalid id domain and engine are rejected`() {
        assertTrue(
            parseError(
                zipText(
                    "manifest.json" to """{"id":"Bad Id!","name":"X","version":"1"}""",
                    "main.js" to "x",
                ),
            ).contains("id"),
        )
        assertTrue(
            parseError(
                zipText(
                    "manifest.json" to manifest(""","permissions":{"domains":["https://manus.im"]}"""),
                    "main.js" to "x",
                ),
            ).contains("permissions.domains"),
        )
        assertTrue(
            parseError(
                zipText(
                    "manifest.json" to manifest(""","permissions":{"domains":["*.com"]}"""),
                    "main.js" to "x",
                ),
            ).contains("permissions.domains"),
        )
        assertTrue(
            parseError(
                zipText("manifest.json" to manifest(""","engine":"rhino""""), "main.js" to "x"),
            ).contains("QuickJS"),
        )
    }

    @Test
    fun `missing entry and non-js entry are rejected`() {
        assertTrue(
            parseError(zipText("manifest.json" to manifest()))
                .contains("main.js"),
        )
        assertTrue(
            parseError(
                zipText(
                    "manifest.json" to manifest(""","entry":"lib/start.json""""),
                    "lib/start.json" to "{}",
                ),
            ).contains(".js"),
        )
        assertTrue(
            parseError(
                zipText(
                    "manifest.json" to manifest(""","entry":"../outside.js""""),
                    "main.js" to "x",
                ),
            ).contains("entry"),
        )
    }

    @Test
    fun `forbidden and unsupported extensions are rejected`() {
        for (bad in listOf("evil.exe", "lib.so", "run.sh", "classes.dex", "a.jar")) {
            assertTrue(
                bad,
                parseError(zipText("manifest.json" to manifest(), "main.js" to "x", bad to "x"))
                    .contains("forbidden"),
            )
        }
        assertTrue(
            parseError(zipText("manifest.json" to manifest(), "main.js" to "x", "notes.bin" to "x"))
                .contains("unsupported extension"),
        )
        assertTrue(
            parseError(zipText("manifest.json" to manifest(), "main.js" to "x", "LICENSE" to "x"))
                .contains("unsupported extension"),
        )
    }

    @Test
    fun `size and count limits are enforced`() {
        val bigFile = ByteArray((ScriptPackageParser.MAX_FILE_BYTES + 1).toInt()) { 'a'.code.toByte() }
        assertTrue(
            parseError(
                zip(
                    "manifest.json" to manifest().toByteArray(),
                    "main.js" to "x".toByteArray(),
                    "big.txt" to bigFile,
                ),
            ).contains("per-file limit"),
        )

        val many = mutableListOf<Pair<String, String>>(
            "manifest.json" to manifest(),
            "main.js" to "x",
        )
        repeat(ScriptPackageParser.MAX_FILES) { many += "f$it.txt" to "x" }
        assertTrue(parseError(zipText(*many.toTypedArray())).contains("more than"))

        // Six 2MB files stay under the per-file cap but break the total cap.
        val chunk = ByteArray((2 * 1024 * 1024).toInt()) { 'b'.code.toByte() }
        val totalEntries = mutableListOf<Pair<String, ByteArray>>(
            "manifest.json" to manifest().toByteArray(),
            "main.js" to "x".toByteArray(),
        )
        repeat(6) { totalEntries += "chunk$it.txt" to chunk }
        assertTrue(
            parseError(zip(*totalEntries.toTypedArray())).contains("uncompressed"),
        )
    }

    @Test
    fun `duplicate files and non-zip input are rejected`() {
        // ZipOutputStream refuses exact duplicate names, so use a path that
        // normalizes onto an existing one.
        assertTrue(
            parseError(
                zipText(
                    "manifest.json" to manifest(),
                    "main.js" to "x",
                    "./main.js" to "y",
                ),
            ).contains("duplicate"),
        )
        assertTrue(parseError("function main() {}".toByteArray()).contains("Not a ZIP"))
        assertTrue(parseError(ByteArray(0)).contains("empty"))
    }

    @Test
    fun `icon must exist and be an image, url icons pass through`() {
        assertTrue(
            parseError(
                zipText(
                    "manifest.json" to manifest(""","icon":"missing.png""""),
                    "main.js" to "x",
                ),
            ).contains("icon"),
        )
        val pkg = ScriptPackageParser.parse(
            zipText(
                "manifest.json" to manifest(""","icon":"https://example.com/i.png""""),
                "main.js" to "x",
            ),
        )
        assertEquals("https://example.com/i.png", pkg.icon)
    }

    @Test
    fun `tcp permission and tcpHosts parse into package and script`() {
        val pkg = ScriptPackageParser.parse(
            zipText(
                "manifest.json" to manifest(
                    ""","permissions":{"tcp":true,"tcpHosts":["Zone.Example.COM","*.cdn.example.com","127.0.0.1"]}""",
                ),
                "main.js" to "x",
            ),
        )
        assertEquals(true, pkg.tcpPermission)
        assertEquals(
            listOf("zone.example.com", "*.cdn.example.com", "127.0.0.1"),
            pkg.tcpHosts,
        )
        val script = pkg.toScript()
        assertTrue(script.tcpAllowed)
        assertEquals(pkg.tcpHosts, script.tcpHosts)

        // tcp:true without tcpHosts = any host (runtime-assigned zone hosts).
        val anyHost = ScriptPackageParser.parse(
            zipText(
                "manifest.json" to manifest(""","permissions":{"tcp":true}"""),
                "main.js" to "x",
            ),
        )
        assertTrue(anyHost.toScript().tcpAllowed)
        assertTrue(anyHost.tcpHosts.isEmpty())

        // Absent permission stays denied; tcpHosts alone does not grant TCP.
        val absent = ScriptPackageParser.parse(
            zipText("manifest.json" to manifest(), "main.js" to "x"),
        )
        assertEquals(null, absent.tcpPermission)
        assertTrue(!absent.toScript().tcpAllowed)
        val hostsOnly = ScriptPackageParser.parse(
            zipText(
                "manifest.json" to manifest(
                    ""","permissions":{"tcpHosts":["example.com"]}""",
                ),
                "main.js" to "x",
            ),
        )
        assertTrue(!hostsOnly.toScript().tcpAllowed)
        assertEquals(listOf("example.com"), hostsOnly.tcpHosts)
    }

    @Test
    fun `invalid tcp permission declarations are rejected`() {
        assertTrue(
            parseError(
                zipText(
                    "manifest.json" to manifest(""","permissions":{"tcp":"yes"}"""),
                    "main.js" to "x",
                ),
            ).contains("permissions.tcp"),
        )
        assertTrue(
            parseError(
                zipText(
                    "manifest.json" to manifest(
                        ""","permissions":{"tcp":true,"tcpHosts":["https://example.com"]}""",
                    ),
                    "main.js" to "x",
                ),
            ).contains("permissions.tcpHosts"),
        )
        assertTrue(
            parseError(
                zipText(
                    "manifest.json" to manifest(
                        ""","permissions":{"tcp":true,"tcpHosts":"example.com"}""",
                    ),
                    "main.js" to "x",
                ),
            ).contains("permissions.tcpHosts"),
        )
    }

    @Test
    fun `non utf8 text file is rejected`() {
        assertTrue(
            parseError(
                zip(
                    "manifest.json" to manifest().toByteArray(),
                    "main.js" to byteArrayOf(0xC3.toByte(), 0x28),
                ),
            ).contains("UTF-8"),
        )
    }
}
