package com.airplay.tv.protocol.stream

import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * V-01/V-02 regression: an explicitly replaced/stopped video receiver must close its accepted
 * socket, stop its thread and never report onStreamStopped() (which would tear down the
 * pipeline of the session that replaced it).
 */
class MirrorStreamReceiverTest {

    private class RecordingSink : MirrorStreamReceiver.Sink {
        val stopped = AtomicInteger(0)
        val latch = CountDownLatch(1)
        override fun onVideoFormat(width: Int, height: Int, spsPpsAnnexB: ByteArray) {}
        override fun onVideoFrame(data: ByteArray, presentationTimeUs: Long, isKeyFrame: Boolean) {}
        override fun onVideoPaused() {}
        override fun onVideoResumed() {}
        override fun onStreamStopped() {
            stopped.incrementAndGet()
            latch.countDown()
        }
    }

    @Test
    fun explicitStopDoesNotInvokeOnStreamStopped() {
        val sink = RecordingSink()
        val receiver = MirrorStreamReceiver(ByteArray(16) { 7 }, 1234L, sink)
        try {
            assertTrue(receiver.start())
            Socket("127.0.0.1", receiver.port).use {
                Thread.sleep(150) // let the accept loop own the socket
                receiver.stop()
            }
            assertFalse(
                "explicit stop must not call onStreamStopped()",
                sink.latch.await(700, TimeUnit.MILLISECONDS),
            )
            assertEquals(0, sink.stopped.get())
        } finally {
            receiver.stop()
        }
    }

    @Test
    fun senderDisconnectStillNotifiesTheSink() {
        val sink = RecordingSink()
        val receiver = MirrorStreamReceiver(ByteArray(16) { 9 }, 5678L, sink)
        try {
            assertTrue(receiver.start())
            Socket("127.0.0.1", receiver.port).use {
                Thread.sleep(100)
                // Close without sending a packet: the receive thread sees EOF.
            }
            assertTrue(
                "sender disconnect must notify onStreamStopped()",
                sink.latch.await(2, TimeUnit.SECONDS),
            )
            assertEquals(1, sink.stopped.get())
        } finally {
            receiver.stop()
        }
    }

    @Test
    fun stopClosesTheAcceptedSocketAndListeningPort() {
        val sink = RecordingSink()
        val receiver = MirrorStreamReceiver(ByteArray(16) { 3 }, 42L, sink)
        assertTrue(receiver.start())
        val client = Socket("127.0.0.1", receiver.port)
        client.soTimeout = 2000
        Thread.sleep(150)
        receiver.stop()
        // The accepted socket is closed by the receiver: the client sees EOF instead of blocking.
        val closed = try {
            client.getInputStream().read() == -1
        } catch (expected: java.io.IOException) {
            true
        }
        assertTrue("accepted socket stayed open after stop()", closed)
        client.close()
        // The listening port is gone: a new connection is refused.
        val refused = try {
            Socket("127.0.0.1", receiver.port).close()
            false
        } catch (expected: java.io.IOException) {
            true
        }
        assertTrue("listening port still open after stop()", refused)
    }
}
