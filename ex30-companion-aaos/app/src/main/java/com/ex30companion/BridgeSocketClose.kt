package com.ex30companion

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/** The shutdown owner must release both IO threads even when the peer stops reading. */
internal suspend fun closeBridgeSocket(
    socket: Socket, writeLock: ReentrantLock, timeoutMs: Long = 400, writeFinalFrames: () -> Unit,
) = withContext(NonCancellable + Dispatchers.IO) {
    val deadline = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
        delay(timeoutMs)
        socket.close()
    }
    try {
        if (writeLock.tryLock(timeoutMs, TimeUnit.MILLISECONDS)) {
            try {
                if (!socket.isClosed) writeFinalFrames()
            } finally {
                writeLock.unlock()
            }
        }
    } catch (_: IOException) {
        // The peer can disappear before the final frames have been flushed.
    } finally {
        try { socket.close() } finally { deadline.cancel() }
    }
}
