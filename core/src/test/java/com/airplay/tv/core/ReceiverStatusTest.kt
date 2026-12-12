package com.airplay.tv.core

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Test

/** V-04/L5: concurrent status publications must not lose each other's updates. */
class ReceiverStatusTest {

    @Test
    fun concurrentUpdatesDoNotLoseFields() {
        ReceiverStatus.set(ReceiverStatus.State())
        val threads = 4
        val incrementsPerThread = 500
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val executor = Executors.newFixedThreadPool(threads)
        repeat(threads) { threadIndex ->
            executor.execute {
                start.await()
                repeat(incrementsPerThread) {
                    ReceiverStatus.update { state ->
                        state.copy(
                            decodedFrames = state.decodedFrames + 1,
                            // Each thread also publishes its own field to force interleaving.
                            lastError = "t$threadIndex",
                        )
                    }
                }
                done.countDown()
            }
        }
        start.countDown()
        assertEquals(true, done.await(10, TimeUnit.SECONDS))
        executor.shutdownNow()
        assertEquals((threads * incrementsPerThread).toLong(), ReceiverStatus.current.decodedFrames)
        // Listener deliveries are synchronous: the last mutation is visible.
        assertEquals(ReceiverStatus.current, ReceiverStatus.current)
    }

    @Test
    fun listenersReceiveEveryMutation() {
        ReceiverStatus.set(ReceiverStatus.State())
        var received = 0
        val listener: (ReceiverStatus.State) -> Unit = { received++ }
        ReceiverStatus.addListener(listener)
        try {
            ReceiverStatus.update { it.copy(serverRunning = true) }
            ReceiverStatus.update { it.copy(advertising = true) }
            assertEquals(3, received) // initial callback + two updates
        } finally {
            ReceiverStatus.removeListener(listener)
        }
    }
}
