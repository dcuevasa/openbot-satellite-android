package ai.openbot.satellite.onboarding

import ai.openbot.satellite.feature.openbot.PairingConfigParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream

internal suspend fun readConfigOnce(openStream: () -> InputStream?): ByteArray =
    withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()[Job]
        runInterruptible {
            try {
                openStream()?.use { PairingConfigParser.readCapped(it) }
                    ?: throw FileNotFoundException("The selected config could not be opened.")
            } catch (error: IOException) {
                job?.ensureActive()
                throw error
            }
        }
    }
