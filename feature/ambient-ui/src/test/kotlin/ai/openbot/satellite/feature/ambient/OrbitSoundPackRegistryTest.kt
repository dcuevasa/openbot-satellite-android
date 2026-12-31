package ai.openbot.satellite.feature.ambient

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class OrbitSoundPackRegistryTest {

    @Test
    fun kenneyCc0PackIsDefaultAndKeepsSynthesizedAlternatives() {
        assertEquals(OrbitSoundTheme.KENNEY_INTERFACE, OrbitSoundTheme.DEFAULT)
        assertEquals(SoundPackSource.BUNDLED_ASSET, OrbitSoundTheme.KENNEY_INTERFACE.source)
        val synthPacks = OrbitSoundTheme.entries.filter { it.source == SoundPackSource.PROCEDURAL_SYNTH }
        assertEquals(3, synthPacks.size)
        assertNull(OrbitBundledSoundPacks.assetPathFor(OrbitSoundTheme.ORBIT_GLASS, OrbitSoundCue.VOICE_WAKE))
    }

    @Test
    fun allBundledKenneyWavsAndLicenseExistAndAreValidPcm16() {
        val assetsRoot = locateAssetsRoot()
        val licenseFile = File(assetsRoot, OrbitBundledSoundPacks.KENNEY_LICENSE_ASSET_PATH)
        assertTrue("Missing LICENSE.txt at ${licenseFile.path}", licenseFile.exists())
        val licenseText = licenseFile.readText(Charsets.UTF_8)
        assertTrue(licenseText.contains("CC0"))
        assertTrue(licenseText.contains("Kenney"))

        for (cue in OrbitSoundCue.entries) {
            val rel = OrbitBundledSoundPacks.assetPathFor(OrbitSoundTheme.KENNEY_INTERFACE, cue)
            assertNotNull("Missing mapping for $cue", rel)
            val wavFile = File(assetsRoot, rel!!)
            assertTrue("Missing WAV asset for $cue at ${wavFile.path}", wavFile.exists())
            val bytes = wavFile.readBytes()
            assertTrue("$rel too small", bytes.size > 44)
            assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
            assertEquals("WAVE", String(bytes, 8, 4, Charsets.US_ASCII))

            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals("$rel must be PCM", 1, bb.getShort(20).toInt() and 0xFFFF)
            assertEquals("$rel must be 16-bit", 16, bb.getShort(34).toInt() and 0xFFFF)

            var maxAbs = 0
            var i = 44
            while (i + 1 < bytes.size) {
                val sample = abs(bb.getShort(i).toInt())
                if (sample > maxAbs) maxAbs = sample
                i += 2
            }
            assertTrue("$rel appears silent (peak=$maxAbs)", maxAbs > 500)
        }
    }

    private fun locateAssetsRoot(): File {
        val candidates = listOf(
            File("src/main/assets"),
            File("feature/ambient-ui/src/main/assets")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate feature/ambient-ui/src/main/assets from ${File(".").absolutePath}")
    }
}
