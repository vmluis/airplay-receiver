package com.airplay.tv.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM tests for the bounded, de-duplicating audio frame queue. */
class AudioPacketQueueTest {

    @Test
    fun `frames are returned in arrival order`() {
        val queue = AudioPacketQueue(capacity = 8)
        assertTrue(queue.offer(1, 480, byteArrayOf(1)))
        assertTrue(queue.offer(2, 960, byteArrayOf(2)))
        assertTrue(queue.offer(3, 1440, byteArrayOf(3)))
        assertEquals(3, queue.size)

        assertEquals(1, queue.poll()!!.sequenceNumber)
        assertEquals(2, queue.poll()!!.sequenceNumber)
        assertEquals(3, queue.poll()!!.sequenceNumber)
        assertNull(queue.poll())
    }

    @Test
    fun `repeated sequence numbers are rejected and counted`() {
        val queue = AudioPacketQueue(capacity = 8)
        assertTrue(queue.offer(42, 480, byteArrayOf(1)))
        // The AirPlay sender usually retransmits the same packet two or three times.
        assertFalse(queue.offer(42, 480, byteArrayOf(1)))
        assertFalse(queue.offer(42, 480, byteArrayOf(1)))
        assertTrue(queue.offer(43, 960, byteArrayOf(2)))

        assertEquals(2, queue.size)
        assertEquals(2L, queue.duplicates)
        assertEquals(2L, queue.offered)
        assertEquals(42, queue.poll()!!.sequenceNumber)
        assertEquals(43, queue.poll()!!.sequenceNumber)
    }

    @Test
    fun `duplicate detection survives sequence number wrap around`() {
        val queue = AudioPacketQueue(capacity = 8)
        assertTrue(queue.offer(65534, 0, byteArrayOf(1)))
        assertTrue(queue.offer(65535, 0, byteArrayOf(2)))
        assertTrue(queue.offer(0, 0, byteArrayOf(3)))
        assertFalse(queue.offer(65534, 0, byteArrayOf(4)))
        assertEquals(3, queue.size)
        assertEquals(1L, queue.duplicates)
    }

    @Test
    fun `oldest frame is dropped when the consumer falls behind`() {
        val queue = AudioPacketQueue(capacity = 4)
        for (sequence in 0 until 6) {
            assertTrue(queue.offer(sequence, sequence * 480L, byteArrayOf(sequence.toByte())))
        }
        assertEquals(4, queue.size)
        assertEquals(2L, queue.dropped)
        // Frames 0 and 1 were evicted.
        assertArrayEquals(byteArrayOf(2), queue.poll()!!.payload)
        assertArrayEquals(byteArrayOf(3), queue.poll()!!.payload)
        assertArrayEquals(byteArrayOf(4), queue.poll()!!.payload)
        assertArrayEquals(byteArrayOf(5), queue.poll()!!.payload)
        assertNull(queue.poll())
    }

    @Test
    fun `peek does not remove the frame`() {
        val queue = AudioPacketQueue(capacity = 4)
        queue.offer(7, 3360, byteArrayOf(7))
        val packet = queue.peek()
        assertNotNull(packet)
        assertEquals(7, packet!!.sequenceNumber)
        assertEquals(1, queue.size)
        assertEquals(7, queue.poll()!!.sequenceNumber)
    }

    @Test
    fun `clear drops frames but keeps duplicate window and counters`() {
        val queue = AudioPacketQueue(capacity = 4)
        assertTrue(queue.offer(10, 0, byteArrayOf(1)))
        queue.clear()
        assertEquals(0, queue.size)
        // Still a duplicate even after clear(): the frame is in flight, not lost history.
        assertFalse(queue.offer(10, 0, byteArrayOf(1)))
        assertEquals(1L, queue.duplicates)
    }

    @Test
    fun `reset clears frames, duplicate window and counters`() {
        val queue = AudioPacketQueue(capacity = 4)
        assertTrue(queue.offer(10, 0, byteArrayOf(1)))
        assertFalse(queue.offer(10, 0, byteArrayOf(2)))
        queue.reset()
        assertEquals(0, queue.size)
        assertEquals(0L, queue.duplicates)
        assertEquals(0L, queue.dropped)
        assertEquals(0L, queue.offered)
        assertTrue(queue.offer(10, 0, byteArrayOf(3)))
    }
}
