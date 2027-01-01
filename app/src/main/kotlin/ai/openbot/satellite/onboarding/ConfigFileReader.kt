package ai.openbot.satellite.onboarding

import ai.openbot.satellite.feature.openbot.PairingConfigParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

private const val CONFIG_READ_DEADLINE_MILLIS = 10_000L

private val configReader = ThreadPoolExecutor(
    1,
    1,
    0L,
    TimeUnit.MILLISECONDS,
    ArrayBlockingQueue(1),
    { task -> Thread(task, "reboot-config-reader").apply { isDaemon = true } }
)

internal suspend fun readConfigOnce(
    timeoutMs: Long = CONFIG_READ_DEADLINE_MILLIS,
    executor: ThreadPoolExecutor = configReader,
    openStream: () -> InputStream?
): ByteArray {
    val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    return withContext(Dispatchers.IO) {
        val readerThread = AtomicReference<Thread?>()
        val task = FutureTask {
            readerThread.set(Thread.currentThread())
            openStream()?.use { PairingConfigParser.readCapped(it) }
                ?: throw FileNotFoundException("The selected config could not be opened.")
        }
        try {
            executor.execute(task)
        } catch (error: RejectedExecutionException) {
            throw IOException("A config read is already in progress.", error)
        }

        try {
            runInterruptible {
                val remainingNanos = deadlineNanos - System.nanoTime()
                if (remainingNanos <= 0L) throw TimeoutException()
                try {
                    task.get(remainingNanos, TimeUnit.NANOSECONDS)
                } catch (error: ExecutionException) {
                    val cause = error.cause ?: error
                    if (cause is IOException) throw cause
                    throw IOException("The selected config could not be read.", cause)
                } catch (error: TimeoutException) {
                    throw IOException("The selected config took too long to read.", error)
                }
            }
        } finally {
            if (task.cancel(true)) readerThread.get()?.interrupt()
            executor.remove(task)
            executor.purge()
        }
    }
}
