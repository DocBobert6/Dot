package app.dot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Every on-screen control sends exactly its DMG hardware button
 * (Robert, 2026-12-24). Bits are libretro joypad ids, which the
 * bridge passes straight to the core: B=0, SELECT=2, START=3,
 * UP=4, DOWN=5, LEFT=6, RIGHT=7, A=8. No L/R/X/Y exist in Dot.
 */
class InputMappingTest {

    @Test
    fun bitsAreLibretroJoypadIdsAndDistinct() {
        assertEquals(1 shl 0, Bridge.Input.B)
        assertEquals(1 shl 2, Bridge.Input.SELECT)
        assertEquals(1 shl 3, Bridge.Input.START)
        assertEquals(1 shl 4, Bridge.Input.UP)
        assertEquals(1 shl 5, Bridge.Input.DOWN)
        assertEquals(1 shl 6, Bridge.Input.LEFT)
        assertEquals(1 shl 7, Bridge.Input.RIGHT)
        assertEquals(1 shl 8, Bridge.Input.A)
        val all = listOf(
            Bridge.Input.B, Bridge.Input.SELECT, Bridge.Input.START,
            Bridge.Input.UP, Bridge.Input.DOWN, Bridge.Input.LEFT,
            Bridge.Input.RIGHT, Bridge.Input.A,
        )
        assertEquals(all.size, all.toSet().size)
    }

    @Test
    fun dpadDirectionsTrueToCrossArms() {
        val half = 100f
        assertEquals(Bridge.Input.UP, DpadMath.directionMask(0f, -80f, half))
        assertEquals(Bridge.Input.DOWN, DpadMath.directionMask(0f, 80f, half))
        assertEquals(Bridge.Input.LEFT, DpadMath.directionMask(-80f, 0f, half))
        assertEquals(Bridge.Input.RIGHT, DpadMath.directionMask(80f, 0f, half))
        // Diagonals send both directions as pressed.
        assertEquals(
            Bridge.Input.UP or Bridge.Input.RIGHT,
            DpadMath.directionMask(70f, -70f, half),
        )
        assertEquals(
            Bridge.Input.DOWN or Bridge.Input.LEFT,
            DpadMath.directionMask(-70f, 70f, half),
        )
        // Centre is neutral.
        assertEquals(0, DpadMath.directionMask(0f, 0f, half))
    }

    @Test
    fun eachButtonPressAndReleaseTouchesOnlyItsBit() {
        val dirs = Bridge.Input.UP or Bridge.Input.DOWN or
            Bridge.Input.LEFT or Bridge.Input.RIGHT
        for (bit in listOf(
            Bridge.Input.A, Bridge.Input.B,
            Bridge.Input.START, Bridge.Input.SELECT,
        )) {
            val pressed = TouchMask.merge(0, bit, bit)
            assertEquals(bit, pressed)
            assertEquals(0, TouchMask.merge(pressed!!, bit, 0))
        }
        val pressed = TouchMask.merge(0, dirs, Bridge.Input.RIGHT)
        assertEquals(0, TouchMask.merge(pressed!!, dirs, 0))
    }

    @Test
    fun overlayWiringLabelsMatchBits() {
        val source = readSource("OverlayControls.kt")
        // A button labelled A sends A; B sends B (reskin diagonal
        // geometry must not swap them); pills likewise.
        assertTrue(source.contains("label = \"A\""))
        assertTrue(source.contains("updateBits(Bridge.Input.A"))
        assertTrue(source.contains("label = \"B\""))
        assertTrue(source.contains("updateBits(Bridge.Input.B"))
        assertTrue(source.contains("label = \"START\""))
        assertTrue(source.contains("Bridge.Input.START"))
        assertTrue(source.contains("label = \"SELECT\""))
        assertTrue(source.contains("Bridge.Input.SELECT"))
    }

    @Test
    fun gamepadIsDmgSetOnly() {
        val source = readSource("Gamepad.kt")
        for (bit in listOf("UP", "DOWN", "LEFT", "RIGHT", "A", "B", "START", "SELECT")) {
            assertTrue(bit, source.contains("Bridge.Input.$bit"))
        }
        assertTrue(!source.contains("KEYCODE_BUTTON_L"))
        assertTrue(!source.contains("KEYCODE_BUTTON_R"))
        assertTrue(!source.contains("KEYCODE_BUTTON_X"))
        assertTrue(!source.contains("KEYCODE_BUTTON_Y"))
    }

    private fun readSource(name: String): String {
        val candidates = listOf(
            File("src/main/java/app/dot/$name"),
            File("app/src/main/java/app/dot/$name"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: throw AssertionError("$name not found")
        return file.readText()
    }
}
