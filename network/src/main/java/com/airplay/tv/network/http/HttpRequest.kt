package com.airplay.tv.network.http

/**
 * A parsed AirPlay control request. AirPlay uses both HTTP/1.1 and RTSP/1.0 style requests
 * on the same port; unknown methods (SETUP, RECORD, FLUSH, TEARDOWN...) are kept verbatim.
 */
class HttpRequest(
    val method: String,
    val target: String,
    val protocol: String,
    private val headerMap: Map<String, String>,
    val body: ByteArray,
    val remoteIp: String,
    val remotePort: Int,
    /**
     * Number of bytes this request's body reserved in the global in-flight body budget.
     * [HttpServer] releases them after the request has been handled.
     */
    val reservedBodyBytes: Int = 0,
) {
    val path: String get() = target.substringBefore('?')

    val query: String? get() = target.substringAfter('?', "").ifEmpty { null }

    fun header(name: String): String? = headerMap[name.lowercase()]

    fun headers(): Map<String, String> = headerMap

    val cseq: Int? get() = header("cseq")?.trim()?.toIntOrNull()

    fun queryParam(name: String): String? {
        val q = query ?: return null
        for (pair in q.split('&')) {
            val idx = pair.indexOf('=')
            if (idx > 0 && pair.substring(0, idx) == name) return pair.substring(idx + 1)
        }
        return null
    }

    fun isBinaryPlist(): Boolean = header("content-type")?.contains("apple-binary-plist") == true

    val bodyText: String get() = body.toString(Charsets.UTF_8)

    override fun toString(): String = "$method $target $protocol body=${body.size}B"
}
