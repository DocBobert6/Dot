package app.dot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Display-area rect math (Phase 1.8): aspect lock, clamping,
 *  centre snap, cutout-aware default. */
class DisplayRectTest {

    // Portrait phone-ish: 1080 x 2424.
    private val w = 1080f
    private val h = 2424f

    @Test
    fun aspectLockedAtTenNine() {
        val r = DisplayRect.rect(DisplayPlacement(0.5f, 0.3f, 0.8f), w, h)
        assertEquals(10f / 9f, r[2] / r[3], 0.001f)
    }

    @Test
    fun edgeToEdgeAllowed() {
        val p = DisplayRect.clamp(DisplayPlacement(0.5f, 0.2f, 1.0f), w, h)
        assertEquals(1.0f, p.widthFraction, 0.001f)
        val r = DisplayRect.rect(p, w, h)
        assertEquals(0f, r[0], 0.5f)
        assertEquals(w, r[0] + r[2], 0.5f)
    }

    @Test
    fun degenerateClampedNotReplaced() {
        val p = DisplayRect.clamp(DisplayPlacement(-5f, 9f, 0.01f), w, h)
        assertEquals(DisplayRect.MIN_WIDTH_FRACTION, p.widthFraction, 0.001f)
        val r = DisplayRect.rect(p, w, h)
        assertTrue(r[0] >= -0.5f && r[1] >= -0.5f)
        assertTrue(r[0] + r[2] <= w + 0.5f && r[1] + r[3] <= h + 0.5f)
    }

    @Test
    fun landscapeHeightCapsWidth() {
        // 2424 x 1080 landscape: height caps the width fraction.
        val p = DisplayRect.clamp(
            DisplayPlacement(0.5f, 0.5f, 1.0f), 2424f, 1080f,
        )
        val r = DisplayRect.rect(p, 2424f, 1080f)
        assertTrue(r[3] <= 1080f + 0.5f)
        assertEquals(10f / 9f, r[2] / r[3], 0.001f)
    }

    @Test
    fun centreSnap() {
        val p = DisplayRect.snapCentre(DisplayPlacement(0.51f, 0.2f, 0.8f))
        assertEquals(0.5f, p.cx, 0.001f)
        assertEquals(0.2f, p.cy, 0.001f)
    }

    @Test
    fun defaultRespectsCutoutInset() {
        val inset = 0.05f
        val p = DisplayRect.defaultPlacement(w, h, inset)
        val r = DisplayRect.rect(p, w, h)
        assertTrue(
            "top ${r[1]} must clear inset ${inset * h}",
            r[1] >= inset * h - 0.5f,
        )
        assertEquals(0.5f, p.cx, 0.001f)
    }
}
