package dev.proxmark.pocket

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioTest {
    @Test fun successfulCallKeepsLinkOpen() = runBlocking {
        val value = socketCall("Ping", 2_000, { error("Unexpected disconnect") }) { 42 }
        assertEquals(42, value)
    }

    @Test fun failureClosesLinkAndKeepsOriginalError() = runBlocking {
        val failure = IOException("Bad response")
        var closed = false
        val result = runCatching {
            socketCall<Int>("Ping", 2_000, { closed = true }) { throw failure }
        }
        // Coroutine stack-trace recovery may wrap the original exception in a copy.
        val thrown = result.exceptionOrNull()
        assertTrue(thrown is IOException)
        assertEquals(failure.message, thrown?.message)
        assertTrue(generateSequence(thrown) { it.cause }.any { it === failure })
        assertTrue(closed)
    }

    @Test(timeout = 5_000) fun deadlineReleasesBlockingRead() = runBlocking {
        val closed = CountDownLatch(1)
        val result = runCatching {
            socketCall("Ping", 40, closed::countDown) {
                closed.await(3, TimeUnit.SECONDS)
                throw IOException("Socket closed")
            }
        }
        assertTrue(result.exceptionOrNull() is IOException)
        assertTrue(result.exceptionOrNull()?.message.orEmpty().startsWith("Ping timed out"))
        assertEquals(0L, closed.count)
    }

    @Test(timeout = 5_000) fun cancellationReleasesBlockingRead() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val closed = CountDownLatch(1)
        val request = launch {
            socketCall("Antenna test", 15_000, closed::countDown) {
                started.complete(Unit)
                assertTrue(closed.await(3, TimeUnit.SECONDS))
            }
        }
        started.await()
        request.cancelAndJoin()
        assertTrue(request.isCancelled)
        assertEquals(0L, closed.count)
    }
}
