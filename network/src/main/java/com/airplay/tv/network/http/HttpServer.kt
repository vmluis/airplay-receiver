package com.airplay.tv.network.http

import com.airplay.tv.core.Logs
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Small, dependency free HTTP/RTSP server used for the AirPlay control channel (port 7000)
 * and for helper endpoints. One daemon thread per connection, keep-alive aware.
 *
 * Session lifecycle details that matter for AirPlay:
 *  - [stop] closes every accepted connection (not only the listening socket) and the server
 *    discards pending connections, so old control connections cannot keep being served after a
 *    receiver restart.
 *  - There is no 120 s read timeout on established control connections: a mirroring session can
 *    be idle on the control channel for minutes while the medium keeps flowing. Only the first
 *    request of a new connection has a short timeout, and it is removed as soon as the
 *    connection proves to be a real client (first request parsed).
 */
class HttpServer(
    private val requestedPort: Int,
    private val handler: (HttpRequest) -> HttpResponse?,
) {

    interface Listener {
        fun onRequest(request: HttpRequest) {}
        fun onResponse(request: HttpRequest, response: HttpResponse) {}
        fun onError(error: Throwable) {}
        fun onConnectionOpened(remote: String) {}
        fun onConnectionClosed(remote: String) {}
    }

    @Volatile var listener: Listener? = null

    private val running = AtomicBoolean(false)
    private val activeConnections = AtomicInteger(0)
    private val openSockets: MutableSet<Socket> = Collections.newSetFromMap(ConcurrentHashMap())
    @Volatile private var executor: java.util.concurrent.ExecutorService? = null
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null

    val isRunning: Boolean get() = running.get()
    val connectionCount: Int get() = activeConnections.get()

    /** Port actually bound after [start]; may differ from the requested one if it was busy. */
    @Volatile var boundPort: Int = -1
        private set

    @Synchronized
    fun start(): Boolean {
        if (running.get()) return true
        val candidates = buildList {
            add(requestedPort)
            addAll(FALLBACK_PORTS.filter { it != requestedPort })
        }
        var socket: ServerSocket? = null
        for (candidate in candidates) {
            try {
                val candidateSocket = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(candidate), 32)
                }
                socket = candidateSocket
                boundPort = candidateSocket.localPort
                break
            } catch (e: IOException) {
                Logs.w("HttpServer", "Port $candidate not available: ${e.message}")
            }
        }
        if (socket == null) {
            val error = IOException("No available port for AirPlay control server")
            Logs.e("HttpServer", "Cannot bind any port", error)
            listener?.onError(error)
            return false
        }
        if (boundPort != requestedPort) {
            Logs.w("HttpServer", "Requested port $requestedPort busy, bound to $boundPort instead")
        }
        serverSocket = socket
        running.set(true)
        executor = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "airplay-http-conn").apply { isDaemon = true }
        }
        acceptThread = Thread({ acceptLoop(socket) }, "airplay-http-accept").apply {
            isDaemon = true
            start()
        }
        Logs.i("HttpServer", "Listening on 0.0.0.0:$boundPort")
        return true
    }

    @Synchronized
    fun stop() {
        val wasRunning = running.getAndSet(false)
        val boundAtStop = boundPort
        runCatching { serverSocket?.close() }
        serverSocket = null
        // Closing every accepted socket is what unblocks the per-connection threads: otherwise
        // an idle control connection keeps its thread (and its protocol state) alive forever.
        val sockets = ArrayList(openSockets)
        openSockets.clear()
        for (socket in sockets) runCatching { socket.close() }
        val accept = acceptThread
        acceptThread = null
        if (accept != null && accept !== Thread.currentThread()) {
            runCatching { accept.join(ACCEPT_JOIN_TIMEOUT_MS) }
        }
        runCatching { executor?.shutdownNow() }
        executor = null
        if (wasRunning) Logs.i("HttpServer", "Stopped control server on port $boundAtStop (${sockets.size} connection(s) closed)")
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get()) {
            val client = try {
                socket.accept()
            } catch (e: SocketException) {
                break
            } catch (e: IOException) {
                if (running.get()) listener?.onError(e)
                break
            }
            if (activeConnections.incrementAndGet() > MAX_CONNECTIONS) {
                activeConnections.decrementAndGet()
                runCatching { client.close() }
                Logs.w("HttpServer", "Connection limit reached, dropping ${client.remoteSocketAddress}")
                continue
            }
            openSockets.add(client)
            val executor = executor
            if (executor == null || executor.isShutdown) {
                activeConnections.decrementAndGet()
                openSockets.remove(client)
                runCatching { client.close() }
                break
            }
            try {
                executor.execute { handleConnection(client) }
            } catch (e: java.util.concurrent.RejectedExecutionException) {
                // The server is shutting down: drop the connection instead of crashing.
                activeConnections.decrementAndGet()
                openSockets.remove(client)
                runCatching { client.close() }
                break
            }
        }
    }

    private fun handleConnection(socket: Socket) {
        val remote = "${socket.inetAddress?.hostAddress}:${socket.port}"
        listener?.onConnectionOpened(remote)
        Logs.d("HttpServer", "Connection opened from $remote")
        var currentRequest: HttpRequest? = null
        try {
            socket.tcpNoDelay = true
            // Only the very first request has a read timeout: it protects against half-open
            // probes that never send anything. Real control connections become long-lived
            // (timeout 0) after the first parsed request so multi-minute sessions survive.
            socket.soTimeout = FIRST_REQUEST_TIMEOUT_MS
            runCatching { socket.keepAlive = true }
            val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
            val output = BufferedOutputStream(socket.getOutputStream(), 16 * 1024)
            var firstRequest = true
            while (running.get()) {
                val request = try {
                    HttpParser.parse(input, socket.inetAddress?.hostAddress ?: "?", socket.port)
                } catch (e: HttpParser.RequestTooLargeException) {
                    Logs.w("HttpServer", "Rejected oversized request from $remote: ${e.message}")
                    runCatching { writeError(output, 413, "Payload Too Large") }
                    break
                } catch (e: HttpParser.BadRequestException) {
                    Logs.w("HttpServer", "Rejected malformed request from $remote: ${e.message}")
                    runCatching { writeError(output, 400, "Bad Request") }
                    break
                } catch (e: SocketTimeoutException) {
                    // Idle connection that never completed a request: normal probe, just close.
                    break
                } catch (e: IOException) {
                    if (running.get()) Logs.d("HttpServer", "Read error from $remote: ${e.message}")
                    break
                } ?: break
                currentRequest = request
                if (firstRequest) {
                    firstRequest = false
                    socket.soTimeout = 0
                }
                listener?.onRequest(request)
                val response = try {
                    handler(request)
                } catch (e: Throwable) {
                    Logs.e("HttpServer", "Handler failed for ${request.method} ${request.target}", e)
                    listener?.onError(e)
                    HttpResponse.empty(500, "Internal Server Error")
                } ?: break
                if (response.protocol == "HTTP/1.1" && request.protocol.startsWith("RTSP")) {
                    response.protocol = request.protocol
                }
                if (!response.headers.containsKey("CSeq")) {
                    response.headers["CSeq"] = request.header("cseq") ?: "0"
                }
                val keepAlive = request.header("connection")?.equals("close", true) != true &&
                    response.status !in 400..599
                listener?.onResponse(request, response)
                try {
                    output.write(response.serialize(keepAlive))
                    output.flush()
                } catch (e: IOException) {
                    Logs.d("HttpServer", "Write error to $remote: ${e.message}")
                    break
                } finally {
                    HttpParser.release(request)
                    currentRequest = null
                }
                if (!keepAlive) break
            }
        } catch (e: Throwable) {
            Logs.d("HttpServer", "Connection with $remote ended: ${e.message}")
        } finally {
            val unclaimed = currentRequest
            if (unclaimed != null) HttpParser.release(unclaimed)
            activeConnections.decrementAndGet()
            openSockets.remove(socket)
            runCatching { socket.close() }
            listener?.onConnectionClosed(remote)
        }
    }

    private fun writeError(output: BufferedOutputStream, status: Int, reason: String) {
        val body = reason.toByteArray(Charsets.US_ASCII)
        val head = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: text/plain\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Connection: close\r\n" +
            "CSeq: 0\r\n\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        output.write(body)
        output.flush()
    }

    companion object {
        private val FALLBACK_PORTS = intArrayOf(0, 7001, 7101, 7102, 7103, 5000 + (System.currentTimeMillis() % 1000).toInt())

        /** Concurrent control connections; the TV heap is small (256 MB). */
        private const val MAX_CONNECTIONS = 24

        /** Timeout for a connection that has not sent a complete request yet (ms). */
        private const val FIRST_REQUEST_TIMEOUT_MS = 30_000

        /** Bound for joining the accept thread on stop (ms); the socket is already closed. */
        private const val ACCEPT_JOIN_TIMEOUT_MS = 500L
    }
}
