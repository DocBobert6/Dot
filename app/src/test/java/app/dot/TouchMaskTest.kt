package app.dot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The D-pad stick regression (Phase 1.8, Robert's device report:
 * "when I use the dpad, the button stick. Keeps walking until I
 * press other button").
 *
 * Cause: OverlayControls.updateBits merged against the touchMask
 * value captured at first composition, and the controls'
 * pointerInput coroutines never restart when callback lambdas
 * change, so every control kept merging against the stale mask.
 * Press Right: merge(0) -> RIGHT, reported. Release: merge(stale
 * 0) -> 0, equal to the stale mask, so nothing was reported and
 * RIGHT stayed latched in the session. Pressing another button
 * computed from the same stale 0 and overwrote the mask — exactly
 * the reported symptom. A/B and Start/Select shared the bug.
 *
 * The behavioural half pins press-then-release clearing when the
 * merge reads the current mask. The source half pins
 * rememberUpdatedState at every capture site, because host tests
 * cannot drive real pointer input through the overlay; without it
 * the stale capture returns silently.
 */
class TouchMaskTest {

    private val dirs = Bridge.Input.UP or Bridge.Input.DOWN or
        Bridge.Input.LEFT or Bridge.Input.RIGHT

    @Test
    fun pressThenReleaseClears() {
        val pressed = TouchMask.merge(0, dirs, Bridge.Input.RIGHT)
        assertEquals(Bridge.Input.RIGHT, pressed)
        // Release merges against the CURRENT mask: it must report 0.
        assertEquals(0, TouchMask.merge(pressed!!, dirs, 0))
    }

    @Test
    fun releaseOfOneControlKeepsAnotherHeld() {
        var mask = TouchMask.merge(0, dirs, Bridge.Input.RIGHT)!!
        mask = TouchMask.merge(mask, Bridge.Input.A, Bridge.Input.A)!!
        assertEquals(
            Bridge.Input.A,
            TouchMask.merge(mask, dirs, 0),
        )
        assertEquals(0, TouchMask.merge(Bridge.Input.A, Bridge.Input.A, 0))
    }

    @Test
    fun unchangedMergeReportsNothing() {
        assertNull(TouchMask.merge(Bridge.Input.RIGHT, dirs, Bridge.Input.RIGHT))
        assertNull(TouchMask.merge(0, Bridge.Input.START, 0))
    }

    @Test
    fun overlayReadsCurrentMaskAndCallbacks() {
        val candidates = listOf(
            File("src/main/java/app/dot/OverlayControls.kt"),
            File("app/src/main/java/app/dot/OverlayControls.kt"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: throw AssertionError(
                "OverlayControls.kt not found from ${File(".").absolutePath}",
            )
        val source = file.readText()
        assertTrue(
            "updateBits must merge against rememberUpdatedState(touchMask)",
            source.contains("rememberUpdatedState(touchMask)"),
        )
        assertTrue(
            "DPadCross must read the current onDirections",
            source.contains("rememberUpdatedState(onDirections)"),
        )
        assertTrue(
            "holdButton must read the current onDown/onUp",
            source.contains("rememberUpdatedState(onDown)") &&
                source.contains("rememberUpdatedState(onUp)"),
        )
    }
}
