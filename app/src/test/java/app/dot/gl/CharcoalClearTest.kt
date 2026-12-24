package app.dot.gl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The charcoal-clear contract (Phase 1.7): clearing the screen must
 * bind the default framebuffer first.
 *
 * Why a source test: host tests cannot run real GL, and this exact
 * missing bind blacked the screen from Phase 1.1 to 1.6 while every
 * behavioural test stayed green. The clear wiped whatever
 * framebuffer was bound; the RCAS surround clear and the bisection
 * bypass call it while a chain target's FBO is still bound, so the
 * clear erased the picture about to be presented — the RCAS input
 * in normal play, the stage target in the bisection. That is why
 * the Upload bisect showed the test pattern (no FBO pass had run
 * yet, so the default framebuffer was still bound) and the Invert
 * bisect showed charcoal. This test pins the bind inside the
 * function and pins the clear to this one function, so the
 * regression cannot return silently.
 */
class CharcoalClearTest {

    private fun rendererSource(): String {
        val candidates = listOf(
            File("src/main/java/app/dot/gl/GlRenderer.kt"),
            File("app/src/main/java/app/dot/gl/GlRenderer.kt"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: throw AssertionError(
                "GlRenderer.kt not found from ${File(".").absolutePath}",
            )
        return file.readText()
    }

    private fun clearFunctionBody(source: String): String {
        val start = source.indexOf("fun clearCharcoalFull()")
        assertTrue("clearCharcoalFull must exist", start >= 0)
        val open = source.indexOf('{', start)
        var depth = 0
        for (i in open until source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open, i + 1)
                }
            }
        }
        throw AssertionError("clearCharcoalFull body not closed")
    }

    @Test
    fun charcoalClearBindsDefaultFramebufferBeforeClearing() {
        val body = clearFunctionBody(rendererSource())
        val bind = body.indexOf("glBindFramebuffer")
        val clear = body.indexOf("glClear(")
        assertTrue(
            "clearCharcoalFull must bind the default framebuffer " +
                "(without the bind it erases the chain target still " +
                "bound from the previous pass — the 1.1-1.6 black screen)",
            bind >= 0,
        )
        assertTrue(
            "the bind must target framebuffer 0 (the screen)",
            body.contains("GL_FRAMEBUFFER, 0"),
        )
        assertTrue(
            "the bind must come before the clear",
            clear >= 0 && bind < clear,
        )
    }

    @Test
    fun theOnlyClearInTheRendererIsTheCharcoalClear() {
        val source = rendererSource()
        val clears = Regex("""glClear\(""").findAll(source).count()
        assertEquals(
            "every clear must go through clearCharcoalFull, which " +
                "binds the default framebuffer first",
            1, clears,
        )
    }
}
