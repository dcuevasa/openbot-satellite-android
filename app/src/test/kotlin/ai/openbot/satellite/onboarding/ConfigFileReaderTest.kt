package ai.openbot.satellite.onboarding

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ConfigFileReaderTest {
    @Test
    fun blockingProviderReadIsInterruptedAndClosedOnCancellation() = runBlocking {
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

        val job = launch(Dispatchers.Default) { readConfigOnce { stream } }
        assertTrue(readStarted.await(2, TimeUnit.SECONDS))
        job.cancelAndJoin()
        assertTrue(interrupted.await(2, TimeUnit.SECONDS))
        assertTrue(closed.await(2, TimeUnit.SECONDS))
    }
}
