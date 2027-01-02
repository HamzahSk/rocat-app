package app.rocat.scripting.api.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * A TCP read that produced no data within its timeout. The message is part of
 * the scripting contract (`RoCat.tcp` read rejects with it), so it always
 * names the peer and the timeout that fired.
 */
class TcpReadTimeoutException(message: String) : IOException(message)

/**
 * Host side of `RoCat.tcp` / the `net` shim: raw TCP sockets for package
 * scripts, one bridge instance per script run.
 *
 * Sockets are addressed by an opaque [Long] id because the QuickJS host
 * boundary only exchanges JSON; the prelude wraps an id in the socket object
 * scripts see. Payloads cross that boundary as base64 strings.
 *
 * Every blocking operation runs on [Dispatchers.IO]. Reads apply their
 * timeout through `SO_TIMEOUT` per read call; a timeout of 0 (or negative)
 * waits indefinitely, bounded by the engine wall clock and by [closeAll],
 * which the engine calls when the run ends or is cancelled — closing a
 * socket from another thread also unblocks a read/connect parked on it.
 *
 * Permission ([TcpPolicy]) is checked before any DNS or connect attempt.
 * [diagnostic] is invoked once per permitted connect attempt with host and
 * port only (never payloads), for the app diagnostic log.
 */
class ScriptTcpBridge(
    private val access: TcpAccess,
    private val diagnostic: (host: String, port: Int) -> Unit = { _, _ -> },
) {
    private val sockets = ConcurrentHashMap<Long, TcpSocketHandle>()
    private val sequence = AtomicLong(0)

    /**
     * Connects to [host]:[port] and returns the socket id.
     * [timeoutMs] <= 0 uses [DEFAULT_CONNECT_TIMEOUT_MS]; the connect timeout
     * bounds the TCP handshake (DNS resolution itself is not bounded by
     * `Socket.connect`, a known `java.net` limitation).
     *
     * @throws TcpNotAllowedException when the manifest does not permit it.
     * @throws IOException with a message naming the peer on failure/timeout.
     */
    suspend fun connect(host: String, port: Int, timeoutMs: Long = 0): Long {
        val targetHost = host.trim()
        require(targetHost.isNotEmpty()) { "RoCat.tcp.connect: host must not be empty" }
        require(port in 1..65535) { "RoCat.tcp.connect: port $port is out of range (1-65535)" }
        TcpPolicy.check(access, targetHost, port)
        try {
            diagnostic(targetHost, port)
        } catch (_: Throwable) {
            // Diagnostics must never break the script.
        }
        val effectiveTimeout = when {
            timeoutMs <= 0 -> DEFAULT_CONNECT_TIMEOUT_MS
            else -> timeoutMs.coerceAtMost(MAX_CONNECT_TIMEOUT_MS)
        }
        val handle = TcpSocketHandle(targetHost, port)
        val id = sequence.incrementAndGet()
        // Registered before connecting so closeAll() can abort a connect
        // that is still in flight when the run is cancelled.
        sockets[id] = handle
        try {
            withContext(Dispatchers.IO) { handle.connect(effectiveTimeout) }
        } catch (e: Throwable) {
            sockets.remove(id)
            handle.closeQuietly()
            throw e
        }
        return id
    }

    /** Writes the base64-decoded [dataBase64] and flushes. */
    suspend fun write(id: Long, dataBase64: String) {
        val bytes = decodeBase64(dataBase64, "RoCat.tcp write")
        if (bytes.size > MAX_WRITE_BYTES) {
            throw IllegalArgumentException(
                "RoCat.tcp write: ${bytes.size} bytes exceeds the $MAX_WRITE_BYTES byte limit",
            )
        }
        handle(id).write(bytes)
    }

    /**
     * Reads one chunk of at most [maxBytes] (default [DEFAULT_READ_BYTES],
     * clamped to [MAX_READ_BYTES]) and returns it base64-encoded, or `null`
     * on EOF (peer closed its write side). A chunk may be smaller than
     * [maxBytes]; framing is the script's job, exactly like Node `net`.
     *
     * [timeoutMs] <= 0 waits indefinitely; otherwise a read with no data in
     * time throws [TcpReadTimeoutException].
     */
    suspend fun read(id: Long, timeoutMs: Long = 0, maxBytes: Int = 0): String? {
        val effectiveMax = when {
            maxBytes <= 0 -> DEFAULT_READ_BYTES
            else -> maxBytes.coerceAtMost(MAX_READ_BYTES)
        }
        val bytes = handle(id).read(timeoutMs, effectiveMax) ?: return null
        return Base64.getEncoder().encodeToString(bytes)
    }

    /** Half-closes: sends FIN after queued writes; reads may continue to EOF. */
    fun shutdownOutput(id: Long) {
        sockets[id]?.shutdownOutput()
    }

    /** Closes the socket; unknown/already-closed ids are a no-op. */
    fun close(id: Long) {
        sockets.remove(id)?.closeQuietly()
    }

    /** True while the socket is connected and neither locally closed nor at EOF. */
    fun isOpen(id: Long): Boolean = sockets[id]?.isOpen() ?: false

    /** Closes every socket of this run; called by the engine on finish/cancel. */
    fun closeAll() {
        val open = sockets.values.toList()
        sockets.clear()
        open.forEach { it.closeQuietly() }
    }

    private fun handle(id: Long): TcpSocketHandle =
        sockets[id] ?: throw IllegalStateException(
            "RoCat.tcp: socket $id is closed or does not exist",
        )

    private fun decodeBase64(value: String, what: String): ByteArray =
        try {
            if (value.isEmpty()) ByteArray(0) else Base64.getDecoder().decode(value)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("$what: invalid base64 data", e)
        }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS: Long = 15_000L
        const val MAX_CONNECT_TIMEOUT_MS: Long = 120_000L
        const val DEFAULT_READ_BYTES: Int = 64 * 1024
        const val MAX_READ_BYTES: Int = 1024 * 1024
        const val MAX_WRITE_BYTES: Int = 4 * 1024 * 1024
    }
}

/** One connected (or connecting) socket plus its read/write serialization. */
private class TcpSocketHandle(
    private val host: String,
    private val port: Int,
) {
    private val socket = Socket()
    private val readMutex = Mutex()
    private val writeMutex = Mutex()

    @Volatile
    private var closedLocally = false

    @Volatile
    private var eof = false

    fun connect(timeoutMs: Long) {
        try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(host, port), timeoutMs.toInt())
        } catch (e: SocketTimeoutException) {
            throw IOException(
                "TCP connect to $host:$port timed out after ${timeoutMs}ms",
                e,
            )
        } catch (e: IOException) {
            throw IOException(
                "TCP connect to $host:$port failed: ${e.message ?: e.javaClass.simpleName}",
                e,
            )
        }
    }

    suspend fun write(bytes: ByteArray) {
        writeMutex.withLock {
            withContext(Dispatchers.IO) {
                if (closedLocally || socket.isClosed) {
                    throw IOException("TCP write to $host:$port failed: socket is closed")
                }
                try {
                    val out = socket.getOutputStream()
                    out.write(bytes)
                    out.flush()
                } catch (e: IOException) {
                    throw IOException(
                        "TCP write to $host:$port failed: " +
                            (e.message ?: e.javaClass.simpleName),
                        e,
                    )
                }
            }
        }
    }

    /** One chunk, or null on EOF. Serialized so concurrent reads never interleave. */
    suspend fun read(timeoutMs: Long, maxBytes: Int): ByteArray? =
        readMutex.withLock {
            withContext(Dispatchers.IO) {
                if (eof) return@withContext null
                if (closedLocally || socket.isClosed) {
                    throw IOException("TCP read from $host:$port failed: socket is closed")
                }
                try {
                    socket.soTimeout = if (timeoutMs <= 0) {
                        0
                    } else {
                        timeoutMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    }
                    val buffer = ByteArray(maxBytes)
                    val count = socket.getInputStream().read(buffer)
                    when {
                        count < 0 -> {
                            eof = true
                            null
                        }
                        count == buffer.size -> buffer
                        else -> buffer.copyOf(count)
                    }
                } catch (e: SocketTimeoutException) {
                    throw TcpReadTimeoutException(
                        "TCP read from $host:$port timed out after ${timeoutMs}ms " +
                            "with no data received",
                    )
                } catch (e: IOException) {
                    throw IOException(
                        "TCP read from $host:$port failed: " +
                            (e.message ?: e.javaClass.simpleName),
                        e,
                    )
                }
            }
        }

    fun shutdownOutput() {
        try {
            if (!socket.isClosed && socket.isConnected && !socket.isOutputShutdown) {
                socket.shutdownOutput()
            }
        } catch (_: IOException) {
            // Half-close is best-effort; close() remains available.
        }
    }

    fun isOpen(): Boolean =
        !closedLocally && !eof && socket.isConnected && !socket.isClosed

    fun closeQuietly() {
        closedLocally = true
        try {
            socket.close()
        } catch (_: IOException) {
            // Closing must never crash the caller.
        }
    }
}
