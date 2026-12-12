package com.airplay.tv.network.http

import java.io.BufferedInputStream
import java.io.IOException
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** V-02/V-03: stop() must close accepted connections, and long sessions must not time out. */
class HttpServerLifecycleTest {

    private fun startServer(handler: (HttpRequest) -> HttpResponse?): Pair<HttpServer, Int> {
        val server = HttpServer(0, handler)
        assertTrue(server.start())
        return server to server.boundPort
    }

    @Test
    fun stopClosesOpenConnectionsAndResetsCounter() {
        val requestLatch = CountDownLatch(1)
        val (server, port) = startServer {
            requestLatch.countDown()
            HttpResponse.empty()
        }
        val socket = Socket("127.0.0.1", port)
        socket.soTimeout = 3000
        socket.getOutputStream().write("GET /info HTTP/1.1\r\nCSeq: 1\r\n\r\n".toByteArray())
        socket.getOutputStream().flush()
        assertTrue("request was not handled", requestLatch.await(3, TimeUnit.SECONDS))
        // Drain the keep-alive response so the following read only sees the socket close.
        val input = BufferedInputStream(socket.getInputStream())
        readResponse(input)
        assertEquals(1, server.connectionCount)

        server.stop()

        // The established socket is closed by stop(): read returns -1 / throws instead of
        // blocking forever (old code only closed the listening socket).
        val closed = try {
            val read = input.read()
            read == -1
        } catch (expected: IOException) {
            true
        }
        assertTrue("accepted socket stayed open after stop()", closed)
        socket.close()
        // The connection thread decrements the counter asynchronously.
        val deadline = System.currentTimeMillis() + 3000
        while (server.connectionCount != 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertEquals(0, server.connectionCount)
        assertFalse(server.isRunning)
    }

    @Test
    fun establishedConnectionIsNotKilledByIdleTimeout() {
        val handled = AtomicInteger(0)
        val (server, port) = startServer {
            handled.incrementAndGet()
            HttpResponse.empty()
        }
        val socket = Socket("127.0.0.1", port)
        socket.soTimeout = 3000
        val output = socket.getOutputStream()
        val input = BufferedInputStream(socket.getInputStream())
        output.write("GET /info HTTP/1.1\r\nCSeq: 1\r\n\r\n".toByteArray())
        output.flush()
        readResponse(input)
        // Simulate a long mirroring session: no control traffic for a while, then reuse the
        // same keep-alive connection. The old 120 s soTimeout is gone, so it must still answer.
        Thread.sleep(300)
        output.write("GET /info HTTP/1.1\r\nCSeq: 2\r\n\r\n".toByteArray())
        output.flush()
        readResponse(input)
        assertEquals(2, handled.get())
        socket.close()
        server.stop()
    }

    private fun readResponse(input: BufferedInputStream) {
        val header = StringBuilder()
        while (!header.endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b < 0) error("EOF while reading response headers")
            header.append(b.toChar())
        }
        val length = Regex("(?i)content-length:\\s*(\\d+)").find(header)?.groupValues?.get(1)?.toInt() ?: 0
        repeat(length) {
            if (input.read() < 0) error("EOF in response body")
        }
    }
}
