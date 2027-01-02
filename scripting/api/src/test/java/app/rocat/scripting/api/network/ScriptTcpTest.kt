package app.rocat.scripting.api.network

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class ScriptTcpTest {

    /** Loopback server running [handler] for the first accepted connection. */
    private class LoopbackServer(handler: (Socket) -> Unit) : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort
        private val worker = thread(isDaemon = true, name = "loopback-test-server") {
            try {
                server.accept().use(handler)
            } catch (_: IOException) {
                // Test finished / server closed.
            }
        }

        override fun close() {
            try {
                server.close()
            } catch (_: IOException) {
            }
            worker.join(2_000)
        }
    }

    private fun base64(text: String): String =
        Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

    private fun decode(base64: String?): String =
        String(Base64.getDecoder().decode(base64), Charsets.UTF_8)

    @Test
    fun `connect write read close over loopback`() = runBlocking {
        LoopbackServer { socket ->
            // Read the whole greeting first, then echo it in one write so
            // the client's chunking assertions are deterministic.
            val input = socket.getInputStream()
            val received = ByteArray(9)
            var offset = 0
            while (offset < received.size) {
                val count = input.read(received, offset, received.size - offset)
                if (count < 0) break
                offset += count
            }
            socket.getOutputStream().apply {
                write(received, 0, offset)
                flush()
            }
            // Keep the connection open until the client closes.
            try {
                input.read()
            } catch (_: IOException) {
            }
        }.use { server ->
            val diagnostics = CopyOnWriteArrayList<Pair<String, Int>>()
            val bridge = ScriptTcpBridge(TcpAccess(allowed = true)) { host, port ->
                diagnostics += host to port
            }
            val id = bridge.connect("127.0.0.1", server.port, timeoutMs = 2_000)
            assertTrue(bridge.isOpen(id))
            assertEquals(listOf("127.0.0.1" to server.port), diagnostics)

            bridge.write(id, base64("hello tcp"))
            // maxBytes caps the chunk; the rest arrives on the next read.
            assertEquals("hell", decode(bridge.read(id, timeoutMs = 2_000, maxBytes = 4)))
            assertEquals("o tcp", decode(bridge.read(id, timeoutMs = 2_000)))

            bridge.close(id)
            assertFalse(bridge.isOpen(id))
            // Reading a closed socket is a clear error, not a hang.
            val error = assertThrows(IllegalStateException::class.java) {
                runBlocking { bridge.read(id, timeoutMs = 100) }
            }
            assertTrue(error.message.orEmpty().contains("closed"))
            bridge.closeAll()
        }
    }

    @Test
    fun `eof resolves null and marks socket not open`() = runBlocking {
        LoopbackServer { socket ->
            socket.getOutputStream().apply {
                write("bye".toByteArray(Charsets.UTF_8))
                flush()
            }
            // Handler returns -> socket closes -> EOF for the client.
        }.use { server ->
            val bridge = ScriptTcpBridge(TcpAccess(allowed = true))
            val id = bridge.connect("127.0.0.1", server.port, timeoutMs = 2_000)
            assertEquals("bye", decode(bridge.read(id, timeoutMs = 2_000)))
            assertNull(bridge.read(id, timeoutMs = 2_000))
            assertFalse(bridge.isOpen(id))
            bridge.closeAll()
        }
    }

    @Test
    fun `read timeout throws a clear error`() = runBlocking {
        LoopbackServer { socket ->
            // Accept and stay silent until the client goes away.
            try {
                socket.getInputStream().read()
            } catch (_: IOException) {
            }
        }.use { server ->
            val bridge = ScriptTcpBridge(TcpAccess(allowed = true))
            val id = bridge.connect("127.0.0.1", server.port, timeoutMs = 2_000)
            val error = assertThrows(TcpReadTimeoutException::class.java) {
                runBlocking { bridge.read(id, timeoutMs = 150) }
            }
            assertTrue(error.message.orEmpty().contains("timed out after 150ms"))
            assertTrue(error.message.orEmpty().contains("127.0.0.1:${server.port}"))
            bridge.closeAll()
            assertFalse(bridge.isOpen(id))
        }
    }

    @Test
    fun `shutdown output half closes and reply still arrives`() = runBlocking {
        LoopbackServer { socket ->
            val received = socket.getInputStream().readBytes()
            socket.getOutputStream().apply {
                write("got:${String(received, Charsets.UTF_8)}".toByteArray(Charsets.UTF_8))
                flush()
            }
        }.use { server ->
            val bridge = ScriptTcpBridge(TcpAccess(allowed = true))
            val id = bridge.connect("127.0.0.1", server.port, timeoutMs = 2_000)
            bridge.write(id, base64("ping"))
            bridge.shutdownOutput(id)
            assertEquals("got:ping", decode(bridge.read(id, timeoutMs = 2_000)))
            assertNull(bridge.read(id, timeoutMs = 2_000))
            bridge.closeAll()
        }
    }

    @Test
    fun `connect refused fails with peer in message`() {
        val closedPort = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")).use {
            it.localPort
        }
        val bridge = ScriptTcpBridge(TcpAccess(allowed = true))
        val error = assertThrows(IOException::class.java) {
            runBlocking { bridge.connect("127.0.0.1", closedPort, timeoutMs = 2_000) }
        }
        assertTrue(error.message.orEmpty().contains("127.0.0.1:$closedPort"))
        assertTrue(error.message.orEmpty().contains("failed"))
    }

    @Test
    fun `tcp denied without manifest permission`() {
        // Default access = single-file script / package without permissions.tcp.
        val diagnostics = CopyOnWriteArrayList<Pair<String, Int>>()
        val bridge = ScriptTcpBridge(TcpAccess()) { host, port -> diagnostics += host to port }
        val error = assertThrows(TcpNotAllowedException::class.java) {
            runBlocking { bridge.connect("127.0.0.1", 12345, timeoutMs = 100) }
        }
        assertTrue(error.message.orEmpty().contains("\"tcp\": true"))
        assertTrue(error.message.orEmpty().contains("manifest.json"))
        // Denied attempts never reach the diagnostic log or the network.
        assertTrue(diagnostics.isEmpty())
    }

    @Test
    fun `tcpHosts restricts target hosts`() = runBlocking {
        LoopbackServer { socket ->
            socket.getOutputStream().apply {
                write("ok".toByteArray(Charsets.UTF_8))
                flush()
            }
        }.use { server ->
            val restricted = ScriptTcpBridge(
                TcpAccess(allowed = true, hosts = listOf("example.com")),
            )
            val error = assertThrows(TcpNotAllowedException::class.java) {
                runBlocking { restricted.connect("127.0.0.1", server.port, timeoutMs = 100) }
            }
            assertTrue(error.message.orEmpty().contains("permissions.tcpHosts"))
            assertTrue(error.message.orEmpty().contains("example.com"))

            val allowed = ScriptTcpBridge(
                TcpAccess(allowed = true, hosts = listOf("127.0.0.1")),
            )
            val id = allowed.connect("127.0.0.1", server.port, timeoutMs = 2_000)
            assertEquals("ok", decode(allowed.read(id, timeoutMs = 2_000)))
            allowed.closeAll()
        }
    }

    @Test
    fun `tcp host matching follows domain subdomain rules`() {
        assertTrue(TcpPolicy.isHostAllowed(emptyList(), "anything.example"))
        assertTrue(TcpPolicy.isHostAllowed(listOf("example.com"), "example.com"))
        assertTrue(TcpPolicy.isHostAllowed(listOf("example.com"), "zone.example.com"))
        assertFalse(TcpPolicy.isHostAllowed(listOf("example.com"), "badexample.com"))
        assertFalse(TcpPolicy.isHostAllowed(listOf("*.example.com"), "example.com"))
        assertTrue(TcpPolicy.isHostAllowed(listOf("*.example.com"), "zone.example.com"))
        assertTrue(TcpPolicy.isHostAllowed(listOf("127.0.0.1"), "127.0.0.1"))
        assertFalse(TcpPolicy.isHostAllowed(listOf("127.0.0.1"), "127.0.0.2"))
        assertTrue(TcpPolicy.isHostAllowed(listOf("[::1]"), "::1"))
        assertFalse(TcpPolicy.isHostAllowed(listOf("::1"), "::2"))
        assertTrue(TcpPolicy.isValidHostEntry("*.example.com"))
        assertTrue(TcpPolicy.isValidHostEntry("127.0.0.1"))
        assertTrue(TcpPolicy.isValidHostEntry("[2001:db8::1]"))
        assertFalse(TcpPolicy.isValidHostEntry("https://example.com"))
        assertFalse(TcpPolicy.isValidHostEntry("example.com:8080"))
        assertFalse(TcpPolicy.isValidHostEntry(""))
    }
}
