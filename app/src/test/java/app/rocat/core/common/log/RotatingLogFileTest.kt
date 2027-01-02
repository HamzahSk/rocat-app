package app.rocat.core.common.log

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RotatingLogFileTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun log(maxBytes: Long = 100): RotatingLogFile =
        RotatingLogFile(File(tempFolder.root, "logs"), maxBytes = maxBytes)

    @Test
    fun `backup name inserts 1 before extension`() {
        assertEquals("rocat-error.1.log", RotatingLogFile.backupName("rocat-error.log"))
        assertEquals("log.1", RotatingLogFile.backupName("log"))
    }

    @Test
    fun `append creates dir and file with newline`() {
        val log = log()
        assertTrue(log.append("first"))
        assertTrue(log.append("second\n"))
        assertEquals("first\nsecond\n", log.file.readText())
        assertEquals("rocat-error.log", log.file.name)
    }

    @Test
    fun `rotation keeps only current plus one backup`() {
        val log = log(maxBytes = 30)
        // Each entry is 11 bytes; the 3rd append crosses 30 and rotates.
        assertTrue(log.append("0123456789"))
        assertTrue(log.append("0123456789"))
        assertTrue(log.append("ABCDEFGHIJ"))
        assertEquals("ABCDEFGHIJ\n", log.file.readText())
        assertEquals("0123456789\n0123456789\n", log.backupFile.readText())
        assertEquals("rocat-error.1.log", log.backupFile.name)

        // Next rotation replaces the backup instead of accumulating files.
        assertTrue(log.append("0123456789"))
        assertTrue(log.append("KLMNOPQRST"))
        assertEquals("KLMNOPQRST\n", log.file.readText())
        assertEquals("ABCDEFGHIJ\n0123456789\n", log.backupFile.readText())
        assertEquals(
            setOf("rocat-error.log", "rocat-error.1.log"),
            log.file.parentFile!!.listFiles()!!.map { it.name }.toSet(),
        )
    }

    @Test
    fun `readTail returns newest bytes across backup and current`() {
        val log = log(maxBytes = 30)
        log.append("0123456789")
        log.append("0123456789")
        log.append("ABCDEFGHIJ")
        val tail = log.readTail(maxTailBytes = 12)
        assertEquals("ABCDEFGHIJ\n", tail)
        val all = log.readTail(maxTailBytes = 64 * 1024)
        assertEquals("0123456789\n0123456789\nABCDEFGHIJ\n", all)
    }

    @Test
    fun `readTail on missing log is empty and clear removes both files`() {
        val log = log(maxBytes = 30)
        assertEquals("", log.readTail())
        log.append("0123456789")
        log.append("0123456789")
        log.append("ABCDEFGHIJ")
        assertTrue(log.sizeBytes() > 0)
        assertTrue(log.clear())
        assertFalse(log.file.exists())
        assertFalse(log.backupFile.exists())
        assertEquals(0L, log.sizeBytes())
    }

    @Test
    fun `append never throws when dir is a file`() {
        val blocker = tempFolder.newFile("blocker")
        val log = RotatingLogFile(File(blocker, "logs"))
        assertFalse(log.append("entry"))
        assertEquals("", log.readTail())
    }
}
