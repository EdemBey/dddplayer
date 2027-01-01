package top.rootu.dddplayer.player

import android.util.Log
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class HttpRequest(val method: String, val target: String, val headers: Map<String, String>, readBody: () -> ByteArray) {
    /** A long one is read when it is asked for, after the checks. */
    val body by lazy(readBody)
}

/** @param length size of [body], -1 - unknown */
class HttpReply(val code: Int, val headers: Map<String, String> = emptyMap(), val body: InputStream? = null, val length: Long = 0) {
    constructor(code: Int, text: String) :
        this(code, mapOf("Content-Type" to "application/json; charset=utf-8"), text.toByteArray())
    constructor(code: Int, headers: Map<String, String>, bytes: ByteArray) : this(code, headers, bytes.inputStream(), bytes.size.toLong())
}

/** HTTP for the home network: one request per connection. [port] is taken if it is free, any other one otherwise. */
class MiniHttpServer(port: Int, private val handle: (HttpRequest) -> HttpReply) : Closeable {

    private val socket = ServerSocket().apply {
        reuseAddress = true
        try {
            bind(InetSocketAddress(port))
        } catch (_: IOException) {
            bind(InetSocketAddress(0))
        }
    }
    val port: Int get() = socket.localPort

    private val pool = ThreadPoolExecutor(0, MAX_CONNECTIONS, 30, TimeUnit.SECONDS, SynchronousQueue())

    init {
        thread(name = "MiniHttpServer", isDaemon = true) {
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (e: IOException) {
                    if (socket.isClosed) break
                    Thread.sleep(100) // out of descriptors
                    continue
                }
                try {
                    pool.execute { client.use { serve(it) } }
                } catch (_: RejectedExecutionException) {
                    runCatching { client.close() }
                }
            }
        }
    }

    private fun serve(client: Socket) {
        try {
            client.soTimeout = READ_TIMEOUT_MS
            client.tcpNoDelay = true
            val request = read(BufferedInputStream(client.getInputStream())) ?: return
            val reply = try {
                handle(request)
            } catch (e: Exception) {
                Log.w(TAG, "${request.method} failed: ${e.message}")
                HttpReply(502)
            } catch (e: VirtualMachineError) {
                // No memory, or JSON nested too deep: not a reason to crash the player
                HttpReply(503)
            }
            try {
                write(client.getOutputStream(), request.method, reply)
            } finally {
                runCatching { reply.body?.close() }
            }
        } catch (e: IOException) {
            // The other side has gone: a seek or a closed player
            Log.d(TAG, "connection: ${e.message}")
        }
    }

    private fun read(input: InputStream): HttpRequest? {
        var budget = MAX_HEAD
        fun line(): String? {
            val bytes = java.io.ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) return null
                if (--budget < 0) throw IOException("Headers are too long")
                if (b == '\n'.code) return bytes.toString("UTF-8").trimEnd('\r')
                bytes.write(b)
            }
        }
        val first = line()?.split(' ') ?: return null
        if (first.size < 3) return null
        val headers = HashMap<String, String>()
        while (true) {
            val line = line() ?: return null
            if (line.isEmpty()) break
            headers[line.substringBefore(':').trim().lowercase()] = line.substringAfter(':', "").trim()
        }
        val length = headers["content-length"]?.toLongOrNull() ?: 0
        if (length !in 0..MAX_BODY) throw IOException("The body is too long")
        return HttpRequest(first[0], first[1], headers) {
            ByteArray(length.toInt()).also { java.io.DataInputStream(input).readFully(it) }
        }.also { if (length <= MAX_HEAD) it.body } // otherwise a refusal is lost with the unread body
    }

    private fun write(out: OutputStream, method: String, reply: HttpReply) {
        // Chunks tell an end from a break: otherwise a stream cut off in the middle looks like a whole one
        val isChunked = reply.body != null && reply.length < 0
        val head = StringBuilder("HTTP/1.1 ${reply.code} ${if (reply.code < 400) "OK" else "Error"}\r\nConnection: close\r\n")
        if (isChunked) head.append("Transfer-Encoding: chunked\r\n") else head.append("Content-Length: ${reply.length}\r\n")
        reply.headers.forEach { (name, value) -> head.append("$name: ${value.replace(Regex("[\\r\\n]"), " ")}\r\n") }
        out.write(head.append("\r\n").toString().toByteArray())
        if (method == "HEAD" || reply.body == null) return out.flush()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = reply.body.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            if (isChunked) out.write("${Integer.toHexString(read)}\r\n".toByteArray())
            out.write(buffer, 0, read)
            if (isChunked) out.write("\r\n".toByteArray())
        }
        if (isChunked) out.write("0\r\n\r\n".toByteArray())
        out.flush()
    }

    override fun close() {
        runCatching { socket.close() }
        pool.shutdownNow()
    }

    private companion object {
        const val TAG = "MiniHttpServer"
        const val MAX_CONNECTIONS = 32
        const val READ_TIMEOUT_MS = 30_000
        const val MAX_HEAD = 64 * 1024
        const val MAX_BODY = 16L * 1024 * 1024
    }
}
