package com.airplay.tv.network.http

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/**
 * Incremental HTTP/1.1 & RTSP/1.0 request parser working directly on a socket stream.
 * AirPlay senders may omit the protocol version in some RTSP messages, so parsing is lenient.
 *
 * Hardening (unauthenticated LAN endpoint):
 *  - `Content-Length` must be a non-negative number and never larger than the per-endpoint cap.
 *  - The body is read in small chunks into a growing buffer; the declared length is never used
 *    to pre-allocate memory before the bytes actually arrive.
 *  - `Transfer-Encoding: chunked` validates every chunk size (positive, <= MAX_CHUNK) and the
 *    accumulated size without integer overflow.
 *  - A process-wide [BODY_BUDGET] caps the bytes reserved by all in-flight request bodies, so
 *    many concurrent connections cannot exhaust the (small) TV heap together.
 */
object HttpParser {

    private const val MAX_LINE_BYTES = 16 * 1024
    private const val MAX_HEADERS = 128

    /** Absolute cap for any request body (the largest legitimate payload, /photo, is a JPEG). */
    const val MAX_BODY_BYTES = 4 * 1024 * 1024

    /** Control plists (pairing, FairPlay, SETUP) are tiny; anything bigger is hostile. */
    private const val MAX_CONTROL_BODY_BYTES = 256 * 1024

    /** Default cap for unknown/plist endpoints. */
    private const val MAX_DEFAULT_BODY_BYTES = 1024 * 1024

    /** Chunks larger than this are rejected without allocating them. */
    private const val MAX_CHUNK_BYTES = 1024 * 1024

    private const val READ_CHUNK = 32 * 1024

    /** Thrown when the request is syntactically invalid; the connection answers 400 and closes. */
    class BadRequestException(message: String) : IOException(message)

    /** Thrown when a body exceeds its endpoint/global limit; the connection answers 413. */
    class RequestTooLargeException(message: String) : IOException(message)

    /**
     * Process-wide in-flight body budget. Every body reserves its size before it is read and
     * releases it once the request has been handled (see [release]).
     */
    private object BODY_BUDGET {
        private const val MAX_IN_FLIGHT_BYTES = 24L * 1024 * 1024
        private val inFlight = AtomicLong(0)

        fun reserve(bytes: Long): Boolean {
            while (true) {
                val current = inFlight.get()
                if (bytes < 0 || current + bytes > MAX_IN_FLIGHT_BYTES) return false
                if (inFlight.compareAndSet(current, current + bytes)) return true
            }
        }

        fun release(bytes: Long) {
            if (bytes > 0) inFlight.addAndGet(-bytes)
        }

        fun inFlightBytes(): Long = inFlight.get()
    }

    fun release(request: HttpRequest) = BODY_BUDGET.release(request.reservedBodyBytes.toLong())

    fun parse(input: BufferedInputStream, remoteIp: String, remotePort: Int): HttpRequest? {
        val requestLine = readLine(input) ?: return null
        if (requestLine.isBlank()) return null
        val parts = requestLine.trim().split(' ').filter { it.isNotEmpty() }
        if (parts.size < 2) throw BadRequestException("Malformed request line")
        val method = parts[0]
        val target = parts[1]
        val protocol = if (parts.size >= 3) parts[2] else "HTTP/1.1"
        val maxBody = maxBodyBytes(method, target)

        val headers = LinkedHashMap<String, String>()
        var count = 0
        while (true) {
            val line = readLine(input) ?: throw EOFException("Unexpected EOF in headers")
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx <= 0) throw BadRequestException("Malformed header line")
            headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            if (++count > MAX_HEADERS) throw BadRequestException("Too many headers")
        }

        val transferEncoding = headers["transfer-encoding"]?.lowercase()
        if (transferEncoding != null && transferEncoding.contains("chunked")) {
            val chunked = readChunkedBody(input, maxBody)
            return HttpRequest(
                method, target, protocol, headers, chunked, remoteIp, remotePort,
                reservedBodyBytes = chunked.size,
            )
        }

        val rawLength = headers["content-length"]?.trim()
        val length = when {
            rawLength.isNullOrEmpty() -> 0L
            else -> rawLength.toLongOrNull()
                ?: throw BadRequestException("Invalid Content-Length: $rawLength")
        }
        if (length < 0) throw BadRequestException("Negative Content-Length: $length")
        if (length > maxBody) throw RequestTooLargeException("Body of $length B exceeds limit $maxBody B")
        if (length == 0L) {
            return HttpRequest(method, target, protocol, headers, ByteArray(0), remoteIp, remotePort)
        }
        if (length > Int.MAX_VALUE) throw RequestTooLargeException("Body too large")
        if (!BODY_BUDGET.reserve(length)) {
            throw RequestTooLargeException("In-flight request body budget exhausted")
        }
        val body = try {
            readBody(input, length.toInt())
        } catch (t: Throwable) {
            BODY_BUDGET.release(length)
            throw t
        }
        return HttpRequest(
            method, target, protocol, headers, body, remoteIp, remotePort,
            reservedBodyBytes = body.size,
        )
    }

    /**
     * Per-endpoint body cap: control plists are tiny, `/photo` may carry a JPEG, everything else
     * is limited to 1 MB. Methods that never carry a meaningful body get a small cap too.
     */
    private fun maxBodyBytes(method: String, target: String): Int {
        val path = target.substringBefore('?')
        return when {
            method.equals("GET", true) || method.equals("OPTIONS", true) -> 8 * 1024
            path.contains("pair") || path.contains("fp-setup") -> MAX_CONTROL_BODY_BYTES
            path == "/photo" -> MAX_BODY_BYTES
            else -> MAX_DEFAULT_BODY_BYTES
        }
    }

    private fun readBody(input: BufferedInputStream, length: Int): ByteArray {
        if (length <= 0) return ByteArray(0)
        val out = ByteArrayOutputStream(length)
        val buffer = ByteArray(READ_CHUNK)
        var remaining = length
        while (remaining > 0) {
            val toRead = minOf(buffer.size, remaining)
            val read = input.read(buffer, 0, toRead)
            if (read < 0) throw EOFException("EOF while reading body")
            out.write(buffer, 0, read)
            remaining -= read
        }
        return out.toByteArray()
    }

    private fun readChunkedBody(input: BufferedInputStream, maxBody: Int): ByteArray {
        val out = ByteArrayOutputStream()
        var reserved = 0L
        try {
            while (true) {
                val sizeLine = readLine(input) ?: throw EOFException("EOF in chunk size")
                val rawSize = sizeLine.substringBefore(';').trim()
                val size = rawSize.toLongOrNull(16)
                    ?: throw BadRequestException("Invalid chunk size")
                if (size == 0L) {
                    // consume trailers
                    while (true) {
                        val trailer = readLine(input) ?: break
                        if (trailer.isEmpty()) break
                    }
                    return out.toByteArray()
                }
                if (size < 0) throw BadRequestException("Negative chunk size")
                if (size > MAX_CHUNK_BYTES.toLong()) throw RequestTooLargeException("Chunk of $size B is too large")
                // Overflow-safe check: size + accumulated must stay within the endpoint cap.
                if (size > (maxBody - out.size()).toLong()) throw RequestTooLargeException("Chunked body too large")
                if (!BODY_BUDGET.reserve(size)) throw RequestTooLargeException("In-flight request body budget exhausted")
                reserved += size
                val chunk = ByteArray(size.toInt())
                readFully(input, chunk)
                out.write(chunk)
                readLine(input) // trailing CRLF
            }
        } catch (t: Throwable) {
            BODY_BUDGET.release(reserved)
            throw t
        }
    }

    fun readLine(input: BufferedInputStream): String? {
        val sb = StringBuilder(64)
        while (true) {
            val b = input.read()
            if (b < 0) {
                if (sb.isEmpty()) return null
                break
            }
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb.last() == '\r') sb.setLength(sb.length - 1)
                return sb.toString()
            }
            sb.append(b.toChar())
            if (sb.length > MAX_LINE_BYTES) throw BadRequestException("Line too long")
        }
        return sb.toString()
    }

    fun readFully(input: BufferedInputStream, target: ByteArray) {
        var offset = 0
        while (offset < target.size) {
            val read = input.read(target, offset, target.size - offset)
            if (read < 0) throw EOFException("EOF while reading body")
            offset += read
        }
    }

    /** Bytes this module currently has reserved for in-flight request bodies (diagnostics). */
    fun inFlightBodyBytes(): Long = BODY_BUDGET.inFlightBytes()

    /**
     * Releases the budget of a request whose body was read but never handed to [HttpServer]
     * (e.g. an exception between parsing and dispatch). Tests use it to assert no leak.
     */
    fun releaseUnclaimed(request: HttpRequest) = release(request)
}
