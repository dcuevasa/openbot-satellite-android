package ai.openbot.satellite.feature.ambient

import kotlin.math.pow

enum class SoundPackSource {
    BUNDLED_ASSET,
    PROCEDURAL_SYNTH
}

enum class OrbitSoundTheme(
    val id: String,
    val displayName: String,
    val subtitle: String,
    val source: SoundPackSource
) {
    KENNEY_INTERFACE(
        id = "kenney_interface",
        displayName = "Kenney Interface (CC0)",
        subtitle = "Genuine studio UI sound pack by Kenney • CC0 1.0",
        source = SoundPackSource.BUNDLED_ASSET
    ),
    ORBIT_GLASS(
        id = "orbit_glass",
        displayName = "Orbit Glass",
        subtitle = "Synthesized — warm damped glass harmonics & airy bell shimmer",
        source = SoundPackSource.PROCEDURAL_SYNTH
    ),
    VELVET_PULSE(
        id = "velvet_pulse",
        displayName = "Velvet Pulse",
        subtitle = "Synthesized — soft low-octave felt pulses for quiet rooms",
        source = SoundPackSource.PROCEDURAL_SYNTH
    ),
    CRYSTAL_SYNTH(
        id = "crystal_synth",
        displayName = "Crystal Harmonic",
        subtitle = "Synthesized — crisp fifth & ninth intervals with luminous tail",
        source = SoundPackSource.PROCEDURAL_SYNTH
    );

    companion object {
        val DEFAULT: OrbitSoundTheme = KENNEY_INTERFACE

        fun fromId(id: String?): OrbitSoundTheme =
            entries.firstOrNull { it.id == id } ?: DEFAULT
    }
}

object OrbitBundledSoundPacks {
    const val KENNEY_SOURCE_URL: String = "https://kenney.nl/assets/interface-sounds"
    const val KENNEY_MIRROR_URL: String = "https://github.com/Calinou/kenney-interface-sounds"
    const val KENNEY_LICENSE: String = "CC0-1.0"
    const val KENNEY_ATTRIBUTION: String = "Created/distributed by Kenney (www.kenney.nl)"
    const val KENNEY_LICENSE_ASSET_PATH: String = "sfx/kenney_interface/LICENSE.txt"
    private const val KENNEY_DIR: String = "sfx/kenney_interface"

    private val kenneyFiles: Map<OrbitSoundCue, String> = mapOf(
        OrbitSoundCue.CAROUSEL_TICK to "tick_002.wav",
        OrbitSoundCue.CAROUSEL_SETTLE to "drop_002.wav",
        OrbitSoundCue.TAP_SOFT to "select_002.wav",
        OrbitSoundCue.TOGGLE_ON to "toggle_001.wav",
        OrbitSoundCue.TOGGLE_OFF to "toggle_002.wav",
        OrbitSoundCue.DRAWER_OPEN to "open_002.wav",
        OrbitSoundCue.DRAWER_CLOSE to "close_002.wav",
        OrbitSoundCue.VOICE_WAKE to "confirmation_001.wav",
        OrbitSoundCue.VOICE_THINKING to "pluck_001.wav",
        OrbitSoundCue.VOICE_SPEAKING to "glass_006.wav",
        OrbitSoundCue.VOICE_DISMISS to "back_002.wav",
        OrbitSoundCue.VOICE_ERROR to "error_002.wav",
        OrbitSoundCue.TIMER_COMPLETE to "confirmation_002.wav"
    )

    fun assetPathFor(theme: OrbitSoundTheme, cue: OrbitSoundCue): String? =
        if (theme == OrbitSoundTheme.KENNEY_INTERFACE) {
            kenneyFiles[cue]?.let { "$KENNEY_DIR/$it" }
        } else {
            null
        }
}

enum class OrbitSoundCategory(
    val id: String,
    val label: String
) {
    VOICE("voice", "Voice & Wake"),
    CAROUSEL("carousel", "Carousel Motion"),
    CONTROLS("controls", "Tactile Controls"),
    TIMERS("timers", "Timer Chime")
}

enum class NightSoundPolicy(
    val id: String,
    val label: String
) {
    ATTENUATE("attenuate", "Soften (35%)"),
    MUTE_UI("mute_ui", "Mute UI"),
    FULL("full", "Full");

    companion object {
        fun fromId(id: String?): NightSoundPolicy =
            entries.firstOrNull { it.id == id } ?: ATTENUATE
    }
}

enum class OrbitSoundCue(
    val category: OrbitSoundCategory,
    val baseBalance: Float
) {
    CAROUSEL_TICK(OrbitSoundCategory.CAROUSEL, 0.56f),
    CAROUSEL_SETTLE(OrbitSoundCategory.CAROUSEL, 0.48f),
    TAP_SOFT(OrbitSoundCategory.CONTROLS, 0.64f),
    TOGGLE_ON(OrbitSoundCategory.CONTROLS, 0.78f),
    TOGGLE_OFF(OrbitSoundCategory.CONTROLS, 0.72f),
    DRAWER_OPEN(OrbitSoundCategory.CONTROLS, 0.70f),
    DRAWER_CLOSE(OrbitSoundCategory.CONTROLS, 0.66f),
    VOICE_WAKE(OrbitSoundCategory.VOICE, 0.92f),
    VOICE_THINKING(OrbitSoundCategory.VOICE, 0.80f),
    VOICE_SPEAKING(OrbitSoundCategory.VOICE, 0.86f),
    VOICE_DISMISS(OrbitSoundCategory.VOICE, 0.74f),
    VOICE_ERROR(OrbitSoundCategory.VOICE, 0.86f),
    TIMER_COMPLETE(OrbitSoundCategory.TIMERS, 1.00f)
}

object OrbitSoundPolicy {
    const val MIN_TICK_INTERVAL_MS: Long = 55L

    fun computePlaybackGain(
        prefs: AmbientUiPreferences,
        cue: OrbitSoundCue,
        isNightDimActive: Boolean,
        forceAudiblePreview: Boolean = false
    ): Float {
        if (!forceAudiblePreview) {
            if (!prefs.soundEffectsEnabled) return 0f
            if (cue.category.id !in prefs.soundCategories) return 0f
        }
        val userTaper = (prefs.soundVolumePercent.coerceIn(10, 100) / 100f).pow(1.6f)
        val nightMul = if (!isNightDimActive || forceAudiblePreview) {
            1f
        } else {
            when (prefs.nightSoundPolicy) {
                NightSoundPolicy.ATTENUATE -> 0.35f
                NightSoundPolicy.MUTE_UI -> if (cue == OrbitSoundCue.TIMER_COMPLETE) 0.5f else 0f
                NightSoundPolicy.FULL -> 1f
            }
        }
        return (userTaper * cue.baseBalance * nightMul).coerceIn(0f, 1f)
    }

    fun computeCarouselPitchRate(index: Int, totalCount: Int): Float {
        if (totalCount <= 1) return 1.0f
        val clamped = index.coerceIn(0, totalCount - 1)
        val t = clamped.toFloat() / (totalCount - 1).toFloat()
        return 0.95f + t * 0.12f
    }

    fun shouldAllowTick(nowElapsedMs: Long, lastTickElapsedMs: Long): Boolean =
        lastTickElapsedMs <= 0L || (nowElapsedMs - lastTickElapsedMs) >= MIN_TICK_INTERVAL_MS
}
