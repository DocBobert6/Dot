package app.dot.gl

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Edge-to-edge framing (Phase 1.10): the on-screen area fills
 * the 10:9 display rect — no integer-scaled inset square.
 * Robert's Pixel 10a portrait rect is 1080x972.
 */
class FramingTest {

    @Test
    fun portraitRectIsFilledEdgeToEdge() {
        assertEquals(1080 to 972, ResampleMath.onScreenArea(1080, 972))
    }

    @Test
    fun autoInternalMatchesOnScreen() {
        // Auto target height at 1080x972 resolves to 864 (integer
        // scale 6); internal must still be the full presented
        // size, not 960x864.
        val onScreen = ResampleMath.onScreenArea(1080, 972)
        assertEquals(1080 to 972, ResampleMath.internalArea(864, onScreen))
    }

    @Test
    fun fourKInternalStaysIntegerTarget() {
        val onScreen = ResampleMath.onScreenArea(1080, 972)
        assertEquals(2400 to 2160, ResampleMath.internalArea(2160, onScreen))
    }

    @Test
    fun landscapeFitsHeight() {
        assertEquals(1200 to 1080, ResampleMath.onScreenArea(2424, 1080))
    }

    @Test
    fun degenerateSurfaceIsZero() {
        assertEquals(0 to 0, ResampleMath.onScreenArea(0, 972))
    }
}
