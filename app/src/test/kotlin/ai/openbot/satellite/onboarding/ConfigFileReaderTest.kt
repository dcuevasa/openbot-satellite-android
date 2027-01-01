package ai.openbot.satellite.onboarding

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

class ConfigFileReaderTest {
    @Test
    fun blockingProviderReadIsInterruptedAndClosedOnCancellation() = runBlocking {
        val executor = newReaderExecutor()
        val readStarted = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val stream = object : InputStream() {
            override fun read(): Int {
                readStarted.countDown()
                try {
                    CountDownLatch(1).await()
                } catch (error: InterruptedException) {
                    interrupted.countDown()
                    throw IOException("Read interrupted", error)
                }
                return -1
            }

            override fun close() {
                closed.countDown()
            }
        }

        try {
            val job = launch(Dispatchers.Default) { readConfigOnce(executor = executor) { stream } }
            assertTrue(readStarted.await(2, TimeUnit.SECONDS))
            job.cancelAndJoin()
            assertTrue(interrupted.await(2, TimeUnit.SECONDS))
            assertTrue(closed.await(2, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun interruptIgnoringProviderCannotHoldImportPastItsDeadline() = runBlocking {
        val executor = newReaderExecutor()
        val readStarted = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stream = object : InputStream() {
            override fun read(): Int {
                readStarted.countDown()
                while (true) {
                    try {
                        release.await()
                        return -1
                    } catch (_: InterruptedException) {
                        interrupted.countDown()
                    }
                }
            }
        }

        val startedAt = System.nanoTime()
        try {
            assertTrue(readConfigOnce(executor = executor) { ByteArrayInputStream(byteArrayOf()) }.isEmpty())
            val result = async(Dispatchers.Default) {
                runCatching { readConfigOnce(timeoutMs = 150L, executor = executor) { stream } }
            }
            assertTrue(readStarted.await(2, TimeUnit.SECONDS))
            assertTrue("read was not cancelled by its deadline", result.await().exceptionOrNull() is IOException)
            assertTrue("deadline was not enforced", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt) < 2_000)
            assertTrue("provider was not interrupted", interrupted.await(2, TimeUnit.SECONDS))
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    private fun newReaderExecutor() = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(1)
    )
}
