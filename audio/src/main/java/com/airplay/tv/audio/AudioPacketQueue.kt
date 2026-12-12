package com.airplay.tv.audio

/**
 * Bounded, sequence-number de-duplicating queue for decrypted AirPlay audio frames.
 *
 * The AirPlay sender transmits AAC-ELD frames with retransmission redundancy: the same RTP
 * packet (same sequence number) can arrive twice or three times, plus late retransmissions.
 * Feeding every copy to the decoder would play the frame that many times, so this queue keeps
 * only the first copy of each sequence number seen in a sliding window. When the consumer
 * falls behind (decoder/AudioTrack backpressure) the oldest frame is dropped so the added
 * latency stays bounded.
 */
class AudioPacketQueue(private val capacity: Int = DEFAULT_CAPACITY) {

    data class Packet(
        val sequenceNumber: Int,
        val rtpTimestamp: Long,
        val payload: ByteArray,
    ) {
        val size: Int get() = payload.size
    }

    private val lock = Any()
    private val packets = ArrayDeque<Packet>(capacity.coerceAtLeast(1))
    private val seenSequences = IntArray(SEQUENCE_WINDOW) { -1 }
    private var offeredCount = 0L
    private var duplicateCount = 0L
    private var droppedCount = 0L

    val size: Int get() = synchronized(lock) { packets.size }

    /** Number of packets rejected because their sequence number was already queued. */
    val duplicates: Long get() = synchronized(lock) { duplicateCount }

    /** Number of packets dropped because the queue was full. */
    val dropped: Long get() = synchronized(lock) { droppedCount }

    /** Total packets offered (including duplicates/dropped ones). */
    val offered: Long get() = synchronized(lock) { offeredCount }

    /**
     * Enqueues [payload] for [sequenceNumber]. Returns false when the sequence number was a
     * duplicate (nothing is enqueued). When the queue is full the oldest frame is evicted.
     */
    fun offer(sequenceNumber: Int, rtpTimestamp: Long, payload: ByteArray): Boolean {
        synchronized(lock) {
            val sequence = sequenceNumber and 0xFFFF
            val index = sequence % SEQUENCE_WINDOW
            if (seenSequences[index] == sequence) {
                duplicateCount++
                return false
            }
            seenSequences[index] = sequence
            offeredCount++
            if (packets.size >= capacity) {
                packets.removeFirst()
                droppedCount++
            }
            packets.addLast(Packet(sequence, rtpTimestamp, payload))
            return true
        }
    }

    /** Removes and returns the oldest queued frame, or null when empty. */
    fun poll(): Packet? = synchronized(lock) {
        if (packets.isEmpty()) null else packets.removeFirst()
    }

    /** Returns the oldest queued frame without removing it. */
    fun peek(): Packet? = synchronized(lock) { packets.firstOrNull() }

    /** Drops all queued frames but keeps the duplicate detection window. */
    fun clear() {
        synchronized(lock) { packets.clear() }
    }

    /** Drops all queued frames and resets duplicate detection and counters. */
    fun reset() {
        synchronized(lock) {
            packets.clear()
            seenSequences.fill(-1)
            offeredCount = 0
            duplicateCount = 0
            droppedCount = 0
        }
    }

    companion object {
        const val DEFAULT_CAPACITY = 32

        /** Sliding window (in packets) used for de-duplication: 512 frames ~= 5.6 s. */
        const val SEQUENCE_WINDOW = 512
    }
}
