package com.ex30companion

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

class ReceiverReconnectTest {
    @Test fun receiverRetryDelayResetsAfterAConnectionAndCapsAtThirtySeconds() {
        assertEquals(1_000L, receiverRetryDelayMs(0))
        assertEquals(
            listOf(2_000L, 5_000L, 10_000L, 20_000L, 30_000L, 30_000L),
            (1..6).map(::receiverRetryDelayMs),
        )
        assertEquals(30_000L, receiverRetryDelayMs(100))
    }

    @Test(timeout = 5000) fun lateListenerAndPeerDisconnectRecoverOnTheSameAddress() = runBlocking {
        val loopback = InetAddress.getLoopbackAddress()
        val address = ServerSocket(0, 1, loopback).use { InetSocketAddress(loopback, it.localPort) }
        val retries = Channel<Int>(Channel.UNLIMITED)
        ServerSocket().use { listener ->
            listener.soTimeout = 1500
            val worker = launch(Dispatchers.IO) {
                maintainReceiverConnection(retryDelayMs = { failures ->
                    // The old policy stopped before this listener came online.
                    if (failures == 8 && !listener.isBound) listener.bind(address)
                    retries.trySend(failures)
                    5L
                }) {
                    Socket().use { client ->
                        try {
                            client.connect(address, 1000)
                        } catch (_: ConnectException) {
                            return@maintainReceiverConnection false
                        }
                        client.soTimeout = 2000
                        client.getOutputStream().write(1)
                        assertEquals(-1, client.getInputStream().read())
                        true
                    }
                }
            }
            try {
                for (attempt in 1..8) assertEquals(attempt, retries.receive())
                repeat(2) { session ->
                    listener.accept().use { peer ->
                        peer.soTimeout = 1000
                        assertEquals(1, peer.getInputStream().read())
                        if (session == 1) {
                            assertNull(withTimeoutOrNull(50) { retries.receive() })
                            listener.close()
                        }
                    }
                    // Closing the silent peer resets backoff for the next connection.
                    assertEquals(0, retries.receive())
                }
            } finally {
                worker.cancelAndJoin()
            }
        }
    }

    @Test(timeout = 3000) fun retiringRouteCancelsPendingRetry() = runBlocking {
        val backingOff = CompletableDeferred<Int>()
        var attempts = 0
        val worker = launch {
            maintainReceiverConnection(retryDelayMs = { failures ->
                backingOff.complete(failures)
                60_000L
            }) {
                attempts++
                false
            }
        }
        assertEquals(1, backingOff.await())
        worker.cancelAndJoin()
        assertEquals(1, attempts)
    }
}
