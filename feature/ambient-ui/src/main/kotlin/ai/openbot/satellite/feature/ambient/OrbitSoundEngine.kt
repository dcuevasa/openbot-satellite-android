package ai.openbot.satellite.feature.ambient

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Low-latency optional earcon playback engine backed by `SoundPool`.
 *
 * - Uses [AudioAttributes.USAGE_ASSISTANT] + [AudioAttributes.CONTENT_TYPE_SONIFICATION] +
 *   [AudioAttributes.ALLOW_CAPTURE_BY_NONE] (`minSdk 29+`) so cues stay audible on devices
 *   whose ringer mode is `SILENT` and never steal `AudioFocus` from media or voice capture.
 * - Loads bundled studio WAV packs (Kenney Interface Sounds CC0 1.0) directly from
 *   uncompressed APK assets via `AssetFileDescriptor`, or lazily synthesizes/caches
 *   procedural WAVs on a single daemon background thread (`0 ms` main-thread I/O).
 */
class OrbitSoundEngine(context: Context) {

    private val appContext = context.applicationContext.createDeviceProtectedStorageContext()
    private val cacheDir = File(appContext.cacheDir, CACHE_SUBDIR)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var loaderExecutor: ExecutorService? = null
    private var soundPool: SoundPool? = null

    private val generation = AtomicInteger(0)
    private val loadedCueIds = ConcurrentHashMap<OrbitSoundCue, Int>()
    private val sampleIdToCue = ConcurrentHashMap<Int, OrbitSoundCue>()
    private val loadedReady = ConcurrentHashMap<Int, Boolean>()

    @Volatile
    private var loadedTheme: OrbitSoundTheme? = null

    @Volatile
    private var currentPrefs: AmbientUiPreferences = AmbientUiPreferences()

    @Volatile
    private var currentNightDim: Boolean = false

    @Volatile
    private var pendingPreviewTheme: OrbitSoundTheme? = null

    private var lastTickElapsedMs: Long = 0L
    private var pendingSecondPreviewRunnable: Runnable? = null

    fun configure(prefs: AmbientUiPreferences, isNightDimActive: Boolean) {
        currentPrefs = prefs
        currentNightDim = isNightDimActive
        if (!prefs.soundEffectsEnabled) {
            return
        }
        ensurePoolAndTheme(prefs.soundTheme)
    }

    fun onHostStart() {
        soundPool?.autoResume()
        if (currentPrefs.soundEffectsEnabled) {
            ensurePoolAndTheme(currentPrefs.soundTheme)
        }
    }

    fun onHostStop() {
        cancelPendingPreview()
        soundPool?.autoPause()
    }

    fun play(
        cue: OrbitSoundCue,
        rate: Float = 1.0f,
        forceAudiblePreview: Boolean = false
    ) {
        val prefs = currentPrefs
        val gain = OrbitSoundPolicy.computePlaybackGain(
            prefs = prefs,
            cue = cue,
            isNightDimActive = currentNightDim,
            forceAudiblePreview = forceAudiblePreview
        )
        if (gain <= 0.001f) return

        val pool = ensurePoolAndTheme(prefs.soundTheme) ?: return
        val sampleId = loadedCueIds[cue] ?: return
        if (loadedReady[sampleId] != true) return

        val priority = if (cue == OrbitSoundCue.TIMER_COMPLETE || cue == OrbitSoundCue.VOICE_WAKE) 2 else 1
        val clampedRate = rate.coerceIn(0.85f, 1.25f)
        runCatching {
            pool.play(sampleId, gain, gain, priority, 0, clampedRate)
        }.onFailure { err ->
            Log.w(TAG, "SoundPool playback failed for $cue: ${err.message}")
        }
    }

    fun playCarouselTick(index: Int, totalCount: Int) {
        val nowMs = SystemClock.elapsedRealtime()
        if (!OrbitSoundPolicy.shouldAllowTick(nowMs, lastTickElapsedMs)) return
        lastTickElapsedMs = nowMs
        val rate = OrbitSoundPolicy.computeCarouselPitchRate(index, totalCount)
        play(OrbitSoundCue.CAROUSEL_TICK, rate = rate)
    }

    fun previewTheme(theme: OrbitSoundTheme? = null) {
        val targetTheme = theme ?: currentPrefs.soundTheme
        cancelPendingPreview()
        ensurePoolAndTheme(targetTheme)

        val wakeSampleId = if (loadedTheme == targetTheme) loadedCueIds[OrbitSoundCue.VOICE_WAKE] else null
        if (wakeSampleId != null && loadedReady[wakeSampleId] == true) {
            pendingPreviewTheme = null
            playPreviewSequence()
        } else {
            pendingPreviewTheme = targetTheme
        }
    }

    fun release() {
        cancelPendingPreview()
        generation.incrementAndGet()
        loadedCueIds.clear()
        sampleIdToCue.clear()
        loadedReady.clear()
        loadedTheme = null
        pendingPreviewTheme = null
        soundPool?.release()
        soundPool = null
        loaderExecutor?.shutdownNow()
        loaderExecutor = null
    }

    private fun playPreviewSequence() {
        play(OrbitSoundCue.VOICE_WAKE, forceAudiblePreview = true)
        val followUp = Runnable {
            play(OrbitSoundCue.TOGGLE_ON, forceAudiblePreview = true)
        }
        pendingSecondPreviewRunnable = followUp
        mainHandler.postDelayed(followUp, 240L)
    }

    private fun cancelPendingPreview() {
        pendingPreviewTheme = null
        pendingSecondPreviewRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingSecondPreviewRunnable = null
    }

    private fun ensurePoolAndTheme(theme: OrbitSoundTheme): SoundPool? {
        val pool = soundPool ?: createSoundPool().also { soundPool = it }
        if (loadedTheme == theme && loadedCueIds.size == OrbitSoundCue.entries.size) {
            return pool
        }
        loadThemeAsync(pool, theme)
        return pool
    }

    private fun createSoundPool(): SoundPool {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
            .build()
        return SoundPool.Builder()
            .setMaxStreams(6)
            .setAudioAttributes(attrs)
            .build()
            .apply {
                setOnLoadCompleteListener { _, sampleId, status ->
                    if (status != 0) {
                        Log.w(TAG, "SoundPool failed to load sampleId=$sampleId status=$status")
                        return@setOnLoadCompleteListener
                    }
                    val cue = sampleIdToCue[sampleId] ?: return@setOnLoadCompleteListener
                    loadedReady[sampleId] = true
                    if (loadedReady.size == OrbitSoundCue.entries.size) {
                        Log.i(
                            TAG,
                            "Sound pack '${loadedTheme?.id}' ready: ${loadedReady.size}/${OrbitSoundCue.entries.size} samples (status=0)"
                        )
                    }
                    if (cue == OrbitSoundCue.VOICE_WAKE) {
                        val pending = pendingPreviewTheme
                        if (pending != null && pending == loadedTheme) {
                            pendingPreviewTheme = null
                            mainHandler.post { playPreviewSequence() }
                        }
                    }
                }
            }
    }

    private fun loadThemeAsync(pool: SoundPool, theme: OrbitSoundTheme) {
        val gen = generation.incrementAndGet()
        loadedTheme = theme
        val oldIds = loadedCueIds.values.toList()
        loadedCueIds.clear()
        sampleIdToCue.clear()
        loadedReady.clear()
        oldIds.forEach { oldId -> runCatching { pool.unload(oldId) } }

        val executor = loaderExecutor ?: Executors.newSingleThreadExecutor { r ->
            Thread(r, "orbit-sfx-loader").apply { isDaemon = true }
        }.also { loaderExecutor = it }

        executor.execute {
            if (generation.get() != gen) return@execute
            Log.i(TAG, "Loading sound pack '${theme.id}' source=${theme.source}")
            runCatching {
                if (!cacheDir.exists()) {
                    cacheDir.mkdirs()
                }
                for (cue in OrbitSoundCue.entries) {
                    if (generation.get() != gen) return@execute
                    val sampleId = loadCueSample(pool, theme, cue)
                    if (sampleId > 0) {
                        sampleIdToCue[sampleId] = cue
                        loadedCueIds[cue] = sampleId
                    } else {
                        Log.w(TAG, "SoundPool.load returned $sampleId for ${theme.id}/$cue")
                    }
                }
            }.onFailure { err ->
                Log.w(TAG, "Failed preparing sound theme ${theme.id}: ${err.message}")
            }
        }
    }

    private fun loadCueSample(pool: SoundPool, theme: OrbitSoundTheme, cue: OrbitSoundCue): Int {
        val assetPath = OrbitBundledSoundPacks.assetPathFor(theme, cue)
        if (assetPath != null) {
            val directId = runCatching {
                appContext.assets.openFd(assetPath).use { afd ->
                    pool.load(afd, 1)
                }
            }.getOrNull()
            if (directId != null && directId > 0) {
                return directId
            }

            // Fallback if an asset happens to be compressed inside a repackaged APK.
            val fallbackFile = File(cacheDir, "asset_${theme.id}_${cue.name.lowercase()}.wav")
            if (!fallbackFile.exists() || fallbackFile.length() <= 44L) {
                val bytes = appContext.assets.open(assetPath).use { it.readBytes() }
                writeFileAtomically(fallbackFile, bytes)
            }
            return pool.load(fallbackFile.absolutePath, 1)
        }

        val wavFile = File(cacheDir, "v1_${theme.id}_${cue.name.lowercase()}.wav")
        if (!wavFile.exists() || wavFile.length() <= 44L) {
            val bytes = OrbitSoundSynthesizer.synthesizeWav(theme, cue)
            writeFileAtomically(wavFile, bytes)
        }
        return pool.load(wavFile.absolutePath, 1)
    }

    private fun writeFileAtomically(target: File, bytes: ByteArray) {
        val tmpFile = File(cacheDir, "${target.name}.tmp")
        tmpFile.writeBytes(bytes)
        if (!tmpFile.renameTo(target)) {
            target.writeBytes(bytes)
            tmpFile.delete()
        }
    }

    companion object {
        private const val TAG = "OrbitSoundEngine"
        private const val CACHE_SUBDIR = "orbit_sfx"
    }
}
