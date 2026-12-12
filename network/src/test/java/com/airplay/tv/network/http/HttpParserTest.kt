package com.airplay.tv.network.http

import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** V-09: no negative/oversized bodies, no chunked overflow and no pre-allocation of memory. */
class HttpParserTest {

    private fun input(raw: String): BufferedInputStream =
        BufferedInputStream(ByteArrayInputStream(raw.toByteArray(Charsets.ISO_8859_1)))

    @Test
    fun parsesValidRequestWithBody() {
        val raw = "POST /pair-setup HTTP/1.1\r\nContent-Length: 4\r\n\r\nABCD"
        val request = HttpParser.parse(input(raw), "192.168.1.10", 5000)
        assertNotNull(request)
        assertEquals("POST", request!!.method)
        assertEquals("/pair-setup", request.path)
        assertEquals(4, request.body.size)
        assertEquals(4, request.reservedBodyBytes)
        HttpParser.release(request)
        assertEquals(0L, HttpParser.inFlightBodyBytes())
    }

    @Test
    fun negativeContentLengthIsRejected() {
        try {
            HttpParser.parse(input("POST /pair-setup HTTP/1.1\r\nContent-Length: -5\r\n\r\nAAAA"), "ip", 1)
            fail("negative Content-Length must be rejected")
        } catch (expected: HttpParser.BadRequestException) {
            assertEquals(0L, HttpParser.inFlightBodyBytes())
        }
    }

    @Test
    fun oversizedControlBodyIsRejectedWithoutReadingIt() {
        val raw = "POST /pair-setup HTTP/1.1\r\nContent-Length: 5242880\r\n\r\n"
        try {
            HttpParser.parse(input(raw), "ip", 1)
            fail("oversized body must be rejected")
        } catch (expected: HttpParser.RequestTooLargeException) {
            assertEquals(0L, HttpParser.inFlightBodyBytes())
        }
    }

    @Test
    fun negativeChunkSizeIsRejected() {
        val raw = "POST /pair-setup HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n-1\r\n"
        try {
            HttpParser.parse(input(raw), "ip", 1)
            fail("negative chunk size must be rejected")
        } catch (expected: HttpParser.BadRequestException) {
            assertEquals(0L, HttpParser.inFlightBodyBytes())
        }
    }

    @Test
    fun chunkedBodyIsParsedAndBudgetReleased() {
        val raw = "POST /pair-setup HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n4\r\nABCD\r\n0\r\n\r\n"
        val request = HttpParser.parse(input(raw), "ip", 1)
        assertNotNull(request)
        assertEquals("ABCD", String(request!!.body, Charsets.ISO_8859_1))
        HttpParser.release(request)
        assertEquals(0L, HttpParser.inFlightBodyBytes())
    }

    @Test
    fun chunkedOverflowAcrossChunksIsRejected() {
        // Two chunks that together exceed the control endpoint cap must fail without OOM.
        val chunk = "40000\r\n" + "A".repeat(0x40000) + "\r\n"
        val raw = "POST /pair-setup HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n" +
            chunk + chunk + chunk + chunk + chunk + chunk + chunk + "0\r\n\r\n"
        try {
            HttpParser.parse(input(raw), "ip", 1)
            fail("chunked body over the cap must be rejected")
        } catch (expected: HttpParser.RequestTooLargeException) {
            assertEquals(0L, HttpParser.inFlightBodyBytes())
        }
    }

    @Test
    fun malformedHeaderIsRejected() {
        try {
            HttpParser.parse(input("GET /info HTTP/1.1\r\nBadHeaderLine\r\n\r\n"), "ip", 1)
            fail("malformed header must be rejected")
        } catch (expected: HttpParser.BadRequestException) {
            assertTrue(true)
        }
    }

    @Test
    fun getRequestWithBodyIsRejectedByEndpointCap() {
        try {
            HttpParser.parse(input("GET /info HTTP/1.1\r\nContent-Length: 65536\r\n\r\nAAAA"), "ip", 1)
            fail("GET with a body over its cap must be rejected")
        } catch (expected: HttpParser.RequestTooLargeException) {
            assertEquals(0L, HttpParser.inFlightBodyBytes())
        }
    }
}
