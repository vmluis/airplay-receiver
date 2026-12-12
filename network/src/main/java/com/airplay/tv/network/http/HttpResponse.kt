package com.airplay.tv.network.http

import java.io.ByteArrayOutputStream

/**
 * Minimal HTTP/RTSP response. AirPlay expects binary plists as body for most plist endpoints,
 * so the body is always kept as raw bytes.
 */
class HttpResponse(
    var status: Int,
    var reason: String,
    val headers: MutableMap<String, String> = linkedMapOf(),
    var body: ByteArray = EMPTY,
    var protocol: String = "HTTP/1.1",
) {
    fun header(name: String, value: String): HttpResponse {
        headers[name] = value
        return this
    }

    fun body(body: ByteArray, contentType: String): HttpResponse {
        this.body = body
        headers["Content-Type"] = contentType
        return this
    }

    fun serialize(keepAlive: Boolean): ByteArray {
        if (!headers.keys.any { it.equals("Content-Length", ignoreCase = true) } ) {
            headers["Content-Length"] = body.size.toString()
        }
        if (!headers.containsKey("Server")) {
            headers["Server"] = "AirPlay/220.68"
        }
        headers["Connection"] = if (keepAlive) "keep-alive" else "close"
        val out = ByteArrayOutputStream(256 + body.size)
        val statusLine = "$protocol $status $reason\r\n"
        out.write(statusLine.toByteArray(Charsets.ISO_8859_1))
        for ((k, v) in headers) {
            out.write("$k: $v\r\n".toByteArray(Charsets.ISO_8859_1))
        }
        out.write("\r\n".toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        return out.toByteArray()
    }

    companion object {
        val EMPTY = ByteArray(0)
        const val CT_BINARY_PLIST = "application/x-apple-binary-plist"
        const val CT_XML_PLIST = "text/x-apple-plist+xml"
        const val CT_OCTET_STREAM = "application/octet-stream"
        const val CT_TEXT = "text/plain"

        fun empty(status: Int = 200, reason: String = "OK"): HttpResponse =
            HttpResponse(status, reason)

        fun bytes(
            data: ByteArray,
            contentType: String = CT_OCTET_STREAM,
            status: Int = 200,
            reason: String = "OK",
        ): HttpResponse = HttpResponse(status, reason).body(data, contentType)
    }
}
