package app.rocat.domain.script

import app.rocat.scripting.api.model.Script
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ImportPackageTest {

    private class FakeRepository : ScriptRepository {
        val scripts = MutableStateFlow<List<Script>>(emptyList())
        override fun getAllScripts(): Flow<List<Script>> = scripts
        override suspend fun getScriptById(id: String): Script? =
            scripts.value.firstOrNull { it.id == id }
        override suspend fun upsertScript(script: Script) {
            scripts.value = scripts.value.filterNot { it.id == script.id } + script
        }
        override suspend fun deleteScript(id: String) {
            scripts.value = scripts.value.filterNot { it.id == id }
        }
        override suspend fun setEnabled(id: String, enabled: Boolean) {
            scripts.value = scripts.value.map {
                if (it.id == id) it.copy(enabled = enabled) else it
            }
        }
    }

    private fun packageZip(version: String, mainSource: String): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json"))
            zip.write(
                ("""{"id":"manus-ai","name":"Manus AI","version":"$version",""" +
                    """"permissions":{"domains":["manus.im"]}}""").toByteArray(),
            )
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("main.js"))
            zip.write(mainSource.toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("lib/util.js"))
            zip.write("module.exports = {};".toByteArray())
            zip.closeEntry()
        }
        return out.toByteArray()
    }

    @Test
    fun `package update replaces files but keeps enabled state`() = runBlocking {
        val repository = FakeRepository()
        val importer = ImportScript(repository)

        val v1 = importer.awaitPackage(packageZip("1.0.0", "function onLaunch() { return 1; }"))
        assertTrue(v1.isPackage)
        assertEquals(listOf("manus.im"), v1.allowedDomains)
        assertEquals("main.js", v1.entryPath)

        repository.setEnabled(v1.id, false)
        val v2 = importer.awaitPackage(packageZip("2.0.0", "function onLaunch() { return 2; }"))
        assertEquals("2.0.0", v2.version)
        assertFalse(v2.enabled)
        assertTrue(v2.source.contains("return 2"))
        assertEquals(1, repository.scripts.value.size)
    }

    @Test
    fun `editing package entry through upsert keeps the package`() = runBlocking {
        val repository = FakeRepository()
        ImportScript(repository).awaitPackage(
            packageZip("1.0.0", "function onLaunch() { return 1; }"),
        )
        val edited = UpsertScript(repository).await(
            id = "manus-ai",
            name = "Manus AI",
            source = "function onLaunch() { return 99; }",
        )
        assertTrue(edited.isPackage)
        assertEquals("1.0.0", edited.version)
        assertEquals(listOf("manus.im"), edited.allowedDomains)
        assertEquals(edited.source, edited.files.getValue("main.js"))
        assertTrue(edited.files.containsKey("lib/util.js"))
    }
}
