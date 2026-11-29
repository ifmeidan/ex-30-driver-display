package com.ex30companion

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

class BridgeSocketCloseTest {
    @Test(timeout = 5000) fun blockedWriterCannotKeepSocketOrEofReaderAlive() = runBlocking {
        val loopback = InetAddress.getLoopbackAddress()
        ServerSocket(0, 1, loopback).use { server ->
            Socket(loopback, server.localPort).use { socket ->
                server.accept().use {
                    val lock = ReentrantLock()
                    val ready = CountDownLatch(1)
                    val release = CountDownLatch(1)
                    val writer = thread(isDaemon = true) { lock.withLock { ready.countDown(); release.await() } }
                    val reader = thread(isDaemon = true) {
                        try { socket.getInputStream().read() } catch (_: IOException) {}
                    }
                    try {
                        assertTrue(ready.await(1, TimeUnit.SECONDS))
                        closeBridgeSocket(socket, lock, 100) { fail("A busy writer owns the lock") }
                        reader.join(1000)
                        assertTrue(socket.isClosed)
                        assertFalse(reader.isAlive)
                    } finally {
                        release.countDown()
                        writer.join(1000)
                    }
                }
            }
        }
    }

    @Test(timeout = 5000) fun closesWhenPeerStopsReadingDuringFinalWrite() = runBlocking {
        val loopback = InetAddress.getLoopbackAddress()
        ServerSocket(0, 1, loopback).use { server ->
            Socket(loopback, server.localPort).use { socket ->
                socket.sendBufferSize = 4096
                server.accept().use { peer ->
                    peer.receiveBufferSize = 4096
                    var finishedWriting = false
                    closeBridgeSocket(socket, ReentrantLock(), 100) {
                        val chunk = ByteArray(64 * 1024)
                        repeat(2048) { socket.getOutputStream().write(chunk) }
                        finishedWriting = true
                    }
                    assertFalse(finishedWriting)
                    assertTrue(socket.isClosed)
                }
            }
        }
    }
}
