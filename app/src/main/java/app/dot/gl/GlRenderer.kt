package app.dot.gl

import android.content.Context
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLContext
import javax.microedition.khronos.opengles.GL10

// Dot — the GL picture chain renderer (GL-CHAIN-SPEC §1, §2, §9).
// Runs the locked chain once per emulated frame, on the GL thread:
// deband (CPU) -> dither-invert -> deflicker -> ScaleFX 3x -> rAA ->
// sharp-bilinear -> [Mitchell] -> RCAS (+ blue-noise output dither).
//
// Flip parity (§1.3) is computed from the passes actually run this
// frame, never a constant: inversion on = 10 FBO passes without
// Mitchell (12 with), inversion off = 9 (11 with); flip iff odd.
// Inversion is locked ON in Phase 1, so the parity is even (no
// flip) in practice — but the count is still computed, so a future
// toggle cannot silently mirror the picture (the alpha.65 lesson).
//
// A GL failure fails loudly (§9.3): the latch records it, the host
// is told, the report is written, and the surface clears to
// charcoal. There is no fallback picture.
// Copyright (c) 2026 Dot contributors. All rights reserved.

/** One frame posted to the renderer: the ARGB pixels, the shade plane, the content hash, and the deflicker mask. */
data class GlFrame(
    val argb: IntArray,
    val shades: ByteArray,
    val hash: Long,
    val deflickerMask: ByteArray,
)

/** The renderer's host (the view): failure + timing callbacks, and the pending-frame slot. */
interface GlChainHost {
    fun onGlFailed(where: String, program: String, e: Throwable)
    fun onDrawDurationNanos(nanos: Long)
    fun onChainLabel(label: String)
    fun glFailureGameTitle(): String?
    fun glFailureAppVersion(): String
    /** Reads and clears the pending frame; re-arms the render gate. Null when no frame is pending. */
    fun takePendingFrame(): GlFrame?
    /**
     * A delivered frame did not draw (charcoal), or the surface
     * was rebuilt: the next identical frame must be delivered
     * again, or the delivery gate would suppress it forever (the
     * 1.2 charcoal poisoning, moved upstream). The default is a
     * no-op so test hosts need not implement it.
     */
    fun onDeliveryInvalidated(reason: String) {}
    /**
     * Called after a frame actually drew (not on a charcoal
     * early-return, not on a hash-match skip): the presented-frame
     * tick for the benchmark's presented clock and the live FPS
     * counter. The default is a no-op so test hosts need not
     * implement it; production hosts must.
     */
    fun onFramePresented() {}
}

class GlRenderer(
    private val context: Context,
    private val host: GlChainHost,
    /** Returns the picture target: "1080p", "4k", or "auto". */
    private val pictureTarget: () -> String,
    /** The test-pattern diagnostic flag (Developer toggle, default off). Read live on every frame. */
    private val testPattern: () -> Boolean = { false },
    /** The direct-pattern diagnostic flag (Developer toggle, default off). Read live on every frame. */
    private val directPattern: () -> Boolean = { false },
    /** The chain-stage bisection selector (Developer setting, default off). Read live on every frame. */
    private val chainStage: () -> String = { "off" },
    /** The per-stage centre-pixel probes (Developer toggle, default off). Read live on every frame. */
    private val stageProbes: () -> Boolean = { false },
) : GLSurfaceView.Renderer {

    companion object {
        private const val TAG = "DotGl"
        private val CHARCOAL = floatArrayOf(26f / 255f, 25f / 255f, 30f / 255f, 1f)
        const val SRC_W = 160
        const val SRC_H = 144
        const val SCALEFX_W = 480
        const val SCALEFX_H = 432
        private const val BLUE_NOISE_SIZE = 64
        private val IDENTITY_MATRIX = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f,
        )
    }

    /** The failure latch (GlFailure.kt). */
    val latch = GlFailureLatch()

    /** The GPU renderer string, captured on the GL thread (null before the first surface creation). */
    @Volatile var gpuString: String? = null
        private set

    private val pool = FrameTargetPool()
    private val programs = mutableMapOf<Pair<String, String>, Int>()

    // Quad VBOs (unflipped + flipped), positions + texcoords interleaved.
    private var quadUnflippedVbo = 0
    private var quadFlippedVbo = 0

    // Persistent textures (not pooled): the debanded source, the
    // deflicker mask, and the blue-noise table.
    private var sourceTex = 0
    private var sourceTexAllocated = false
    private var maskTex = 0
    private var maskTexAllocated = false
    private var blueNoiseTex = 0

    // Pooled-target GL objects, keyed by the pool's target id.
    private data class TargetGl(val fbo: Int, val tex: Int)
    private val targetGl = mutableMapOf<Int, TargetGl>()

    // The held deflicker history target (a pooled target, excluded
    // from reuse while it is the history). -1 when there is none.
    private var historyTargetId = -1

    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var resolvedTargetHeight = 1080
    private var frameCount = 0

    /** The pure draw-decision state: owns lastHash, so a charcoal draw can never poison it. */
    private val drawDecision = DrawDecision()

    /** The per-stage probes collected for the frame in flight (probeStage appends; flushStageProbes logs). */
    private val frameProbes = mutableListOf<StageProbe>()

    /** True when the stage probes should be read back for the frame in flight. */
    private var doStageProbes = false

    /** True when the probe toggle just turned on: the next frame probes immediately instead of waiting for the 300-attempt tick. */
    private var stageProbeArmed = false

    /** The probe toggle's last-seen value (toggle-change detection). */
    private var lastStageProbesOn = false

    // ---- GLSurfaceView.Renderer --------------------------------------

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        val t0 = System.nanoTime()
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        gpuString = GLES30.glGetString(GLES30.GL_RENDERER)
        // A fresh GL context means every old ID is dead: drop them
        // (never delete dead IDs) and rebuild.
        programs.clear()
        targetGl.clear()
        pool.dropAll()
        historyTargetId = -1
        quadUnflippedVbo = 0
        quadFlippedVbo = 0
        sourceTex = 0
        sourceTexAllocated = false
        maskTex = 0
        maskTexAllocated = false
        blueNoiseTex = 0
        drawDecision.reset()
        GlDrawStats.reset()
        buildQuads()
        buildPersistentTextures()
        // The setup cost and the config actually chosen, for the
        // next bug report: the programs compile lazily on the first
        // draw (see getProgram), so this setup time plus the first
        // draw time is what the ~3 s first-redraw lag in the 1.3
        // bug report is made of.
        val setupMs = (System.nanoTime() - t0) / 1_000_000
        Log.d(TAG, "DotGl: surface created gpu=$gpuString setup=${setupMs}ms")
        logEglConfig(config)
        host.onDeliveryInvalidated("surface-created")
        // Clear the latch LAST: if anything above threw, it stays set.
        latch.clearOnSurfaceRebuilt()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        surfaceWidth = width
        surfaceHeight = height
        // A real size arriving resets the draw hash: a frame that
        // only ever drew charcoal on a 0-sized surface must draw
        // for real now, even with the identical hash.
        drawDecision.onSurfaceSized(width, height)
        if (width > 0 && height > 0) {
            host.onDeliveryInvalidated("surface-sized")
        }
        GlDrawStats.noteSurface(width, height)
        // The game target depends on surface size: drop every pooled
        // target (a stale pool across a change corrupts the chain).
        dropPooledTargets()
        resolvedTargetHeight = resolveTargetHeight()
    }

    override fun onDrawFrame(gl: GL10?) {
        GlDrawStats.noteAttempt()
        // The frame path, throttled to one line per 300 attempts
        // (about every 5 s at 60 fps): delivered/drawn/skipped,
        // so the next bug report shows the counts without a
        // benchmark run.
        val attempts = GlDrawStats.attemptedCount()
        if (attempts == 1L) {
            Log.d(TAG, "DotGl: first onDrawFrame surface=${surfaceWidth}x${surfaceHeight}")
        } else if (attempts % 300L == 0L) {
            Log.d(TAG, "DotGl: ${GlDrawStats.snapshot().replace("\n", " | ")}")
        }
        // The direct-pattern diagnostic (Phase 1.5): a checkerboard
        // computed in the fragment shader, drawn straight to the
        // default framebuffer — no texture upload, no FBO pass, no
        // chain. It runs FIRST, before the latch check and before
        // any pending frame is read, and it needs no pending frame:
        // that is the point — if the direct pattern shows while the
        // game does not, the chain's output is at fault; if the
        // direct pattern does not show either, the surface, the
        // swap, or the composition is at fault. A latched (failed)
        // chain must not block it.
        if (directPattern()) {
            drawDirectPattern()
            return
        }
        if (latch.isFailed) {
            GlDrawStats.noteCharcoal(CharcoalReason.Latch)
            clearCharcoalFull()
            return
        }
        val startNanos = System.nanoTime()
        try {
            val frame = host.takePendingFrame() ?: run {
                GlDrawStats.noteIdle()
                return
            }
            // The pure charcoal decision, before any GL call: a
            // frame that clears charcoal must NOT consume its hash.
            // On a static title screen every later frame has the
            // identical hash, so consuming it here froze the screen
            // on charcoal forever (Phase 1.2, device).
            val targetHeight = resolveTargetHeight()
            val reason = drawDecision.charcoalReason(
                surfaceWidth, surfaceHeight,
                internalGameArea(targetHeight), onScreenGameArea(targetHeight),
            )
            if (reason != null) {
                GlDrawStats.noteCharcoal(reason)
                host.onDeliveryInvalidated("charcoal-${reason.name}")
                clearCharcoalFull()
                return
            }
            // Static-frame reuse (GL-CHAIN-SPEC §8.4): an unchanged
            // frame needs no re-render; the previous output stays.
            // (The delivery gate normally stops such a frame before
            // it reaches here — this is the backstop.)
            if (!drawDecision.needsDraw(frame.hash)) {
                GlDrawStats.noteHashSkipped()
                return
            }
            // drawChain reports why it cleared charcoal instead of
            // drawing (a guard firing after the pre-check, e.g. the
            // surface resized mid-draw): the hash stays unconsumed.
            val drawReason = drawChain(frame)
            // The stage probes (Phase 1.6) are flushed on every
            // frame they ran for, drawn or charcoal — a partial
            // probe line still names where the chain stopped.
            flushStageProbes()
            if (drawReason == null) {
                drawDecision.markDrawn(frame.hash)
                GlDrawStats.noteDrawn()
                if (GlDrawStats.drawnCount() == 1L) {
                    val ms = (System.nanoTime() - startNanos) / 1_000_000
                    Log.d(TAG, "DotGl: first frame drew hash=${frame.hash} in ${ms}ms")
                }
                host.onFramePresented()
            } else {
                GlDrawStats.noteCharcoal(drawReason)
                host.onDeliveryInvalidated("charcoal-${drawReason.name}")
            }
        } catch (e: Throwable) {
            failGl("frame", "unknown", e)
        } finally {
            host.onDrawDurationNanos(System.nanoTime() - startNanos)
        }
    }

    /**
     * The direct-pattern diagnostic (Phase 1.5): the in-shader
     * magenta/cyan checkerboard, drawn straight to the default
     * framebuffer in the same centred on-screen rect the RCAS
     * pass uses — no texture upload, no FBO pass, no chain pass.
     * A failure here still fails loudly through the normal path.
     * It does NOT tick the benchmark's presented clock: that clock
     * is for game frames, and a diagnostic draw is not one.
     */
    private fun drawDirectPattern() {
        if (surfaceWidth <= 0 || surfaceHeight <= 0) return
        val targetHeight = resolveTargetHeight()
        val onScreen = onScreenGameArea(targetHeight)
        if (onScreen.first <= 0 || onScreen.second <= 0) return
        val offsetX = (surfaceWidth - onScreen.first) / 2
        val offsetY = (surfaceHeight - onScreen.second) / 2
        try {
            runPass(
                vert = "dot-common.vert", frag = "direct.frag",
                inputTex = 0, inputW = SRC_W, inputH = SRC_H,
                outFbo = 0, outW = onScreen.first, outH = onScreen.second,
                viewportX = offsetX, viewportY = offsetY,
            )
            GlDrawStats.noteDirectDrawn()
            if (GlDrawStats.directDrawnCount() == 1L) {
                Log.d(TAG, "DotGl: first direct pattern drew surface=${surfaceWidth}x${surfaceHeight}")
            }
            probePresentedPixel("direct")
        } catch (e: Throwable) {
            failGl("direct-pattern", "direct.frag", e)
        }
    }

    /**
     * The presented-pixel probe (Phase 1.5): reads the centre pixel
     * of the back buffer immediately after a draw, before
     * GLSurfaceView swaps it to the screen — the colour the swap
     * is about to present. Throttled (first draw of each kind, then
     * every 300th attempt): a readback on every frame would stall
     * the pipeline. A probe that reads the pattern/game colours
     * proves the draw wrote pixels; a probe that reads black proves
     * the chain output is black. Either way, what the swap presents
     * is now on record in the next bug report — GLSurfaceView owns
     * the swap itself, and its own failures log under its own tag.
     */
    private fun probePresentedPixel(where: String) {
        val attempts = GlDrawStats.attemptedCount()
        val firstDirect = where == "direct" && GlDrawStats.directDrawnCount() == 1L
        val firstChain = where == "chain" && GlDrawStats.drawnCount() == 1L
        val firstBisect = where.startsWith("bisect-") && GlDrawStats.bisectDrawnCount() == 1L
        if (!firstDirect && !firstChain && !firstBisect && attempts % 300L != 0L) return
        try {
            val px = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
            GLES30.glReadPixels(
                surfaceWidth / 2, surfaceHeight / 2, 1, 1,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, px,
            )
            Log.d(
                TAG,
                "DotGl: presented-pixel $where rgba=(${px.get(0).toInt() and 0xFF}," +
                    "${px.get(1).toInt() and 0xFF},${px.get(2).toInt() and 0xFF}," +
                    "${px.get(3).toInt() and 0xFF}) surface=${surfaceWidth}x${surfaceHeight}",
            )
        } catch (e: Throwable) {
            Log.d(TAG, "DotGl: presented-pixel probe failed: ${e.message}")
        }
    }

    /**
     * The bisection bypass (Phase 1.6): draws a chain stage's
     * target straight to the screen through the passthrough shader
     * — the same known-good path the direct pattern proved — with
     * the charcoal surround the real final pass draws. Returns
     * null when it drew (the caller marks the frame drawn, as for
     * the full chain); a charcoal reason when a guard fired, so the
     * hash stays unconsumed. The quad is unflipped, like the
     * direct pattern: the test pattern is flip-invariant, so the
     * discriminator is unaffected by orientation.
     */
    private fun bisectToScreen(tex: Int, w: Int, h: Int, stage: ChainStage): CharcoalReason? {
        if (surfaceWidth <= 0 || surfaceHeight <= 0) {
            clearCharcoalFull()
            return CharcoalReason.Surface
        }
        val targetHeight = resolveTargetHeight()
        val onScreen = onScreenGameArea(targetHeight)
        if (onScreen.first <= 0 || onScreen.second <= 0) {
            clearCharcoalFull()
            return CharcoalReason.Area
        }
        clearCharcoalFull()
        val offsetX = (surfaceWidth - onScreen.first) / 2
        val offsetY = (surfaceHeight - onScreen.second) / 2
        runPass(
            vert = "dot-common.vert", frag = "passthrough.frag",
            inputTex = tex, inputW = w, inputH = h,
            outFbo = 0, outW = onScreen.first, outH = onScreen.second,
            viewportX = offsetX, viewportY = offsetY,
            flipped = false,
        )
        frameCount++
        GlDrawStats.noteBisectDrawn()
        probePresentedPixel("bisect-${stage.pref}")
        checkGl("bisect-${stage.pref}")
        return null
    }

    /**
     * Reads the centre pixel of the framebuffer the last pass just
     * drew (still bound as the read framebuffer) and records it for
     * this frame's probe line. GL_FLOAT: the FBO targets are
     * RGBA16F first (RGBA8 on failure), and a UNSIGNED_BYTE
     * readback from a half-float target is invalid — it would read
     * back zeros and misreport every stage as black. A readback
     * failure is logged, never latched: a failed probe must not
     * fail the chain it is measuring.
     */
    private fun probeStage(name: String, w: Int, h: Int) {
        if (!doStageProbes) return
        try {
            val px = ByteBuffer.allocateDirect(16)
                .order(ByteOrder.nativeOrder()).asFloatBuffer()
            GLES30.glReadPixels(
                w / 2, h / 2, 1, 1,
                GLES30.GL_RGBA, GLES30.GL_FLOAT, px,
            )
            val r = (px.get(0) * 255f).toInt().coerceIn(0, 255)
            val g = (px.get(1) * 255f).toInt().coerceIn(0, 255)
            val b = (px.get(2) * 255f).toInt().coerceIn(0, 255)
            val a = (px.get(3) * 255f).toInt().coerceIn(0, 255)
            frameProbes += StageProbe(ChainStage.fromPref(name), r, g, b, a)
        } catch (e: Throwable) {
            Log.d(TAG, "DotGl: stage-probe $name failed: ${e.message}")
        }
    }

    /**
     * Logs this frame's stage probes and stores them for the
     * on-screen draw stats (Phase 1.6). Called from onDrawFrame
     * after drawChain returns, on every frame the probes ran for.
     * Names the first black stage in the log, so the next bug
     * report carries the bisection result.
     */
    private fun flushStageProbes() {
        if (!doStageProbes) return
        doStageProbes = false
        stageProbeArmed = false
        if (frameProbes.isEmpty()) return
        val line = frameProbes.joinToString(" ") {
            "${it.stage.pref}=(${it.r},${it.g},${it.b},${it.a})"
        }
        Log.d(TAG, "DotGl: stage-probes $line")
        GlDrawStats.noteStageProbes(frameProbes)
        val firstBlack = ChainBisect.firstBlackStage(frameProbes)
        if (firstBlack != null) {
            Log.d(TAG, "DotGl: stage-probes first black at ${firstBlack.pref}")
        }
    }

    // ---- the chain ----------------------------------------------------

    /**
     * Runs the chain for one frame. Returns null when the game
     * actually drew; returns the charcoal reason when a guard
     * fired instead — the caller must not consume the frame's hash
     * on that path (DrawDecision).
     */
    private fun drawChain(frame: GlFrame): CharcoalReason? {
        if (surfaceWidth <= 0 || surfaceHeight <= 0) {
            clearCharcoalFull()
            return CharcoalReason.Surface
        }
        val targetHeight = resolveTargetHeight()
        if (targetHeight != resolvedTargetHeight) {
            resolvedTargetHeight = targetHeight
            dropPooledTargets()
        }
        val internal = internalGameArea(targetHeight)
        val onScreen = onScreenGameArea(targetHeight)
        if (internal.first <= 0 || internal.second <= 0 ||
            onScreen.first <= 0 || onScreen.second <= 0
        ) {
            clearCharcoalFull()
            return CharcoalReason.Area
        }
        val useMitchell = internal.first > onScreen.first ||
            internal.second > onScreen.second
        val inversionOn = true // Locked ON in Phase 1.

        // Stage probes (Phase 1.6): armed on the first frame after
        // the toggle turns on, then every 300th attempt — the same
        // throttle as the presented-pixel probe, so a probed frame
        // costs a dozen 1-pixel readbacks at most twice a minute.
        val probesOn = stageProbes()
        if (probesOn && !lastStageProbesOn) stageProbeArmed = true
        lastStageProbesOn = probesOn
        doStageProbes = probesOn &&
            (stageProbeArmed || GlDrawStats.attemptedCount() % 300L == 0L)
        frameProbes.clear()

        // The chain label names what actually drew (§1.1). The
        // test-pattern diagnostic appends its mark, so a benchmark
        // or failure report can never be mistaken for a game
        // picture — and the bisection selector appends its stage,
        // so a bisect draw is never mistaken for the full chain.
        val patternOn = testPattern()
        val bisect = ChainStage.fromPref(chainStage())
        val label = ChainParity.chainLabel(useMitchell)
        val marks = buildList {
            if (patternOn) add("test-pattern")
            if (bisect != ChainStage.OFF) add("bisect-${bisect.pref}")
        }
        host.onChainLabel(
            if (marks.isEmpty()) label else "$label + ${marks.joinToString(" + ")}",
        )

        pool.beginFrame()
        val exclude = if (historyTargetId >= 0) setOf(historyTargetId) else emptySet()

        // 1. Deband the raw plane on CPU, upload as the source texture.
        // The test-pattern diagnostic enters here instead: its fixed
        // pixels go through the same uploadSource -> chain -> screen
        // path, but the CPU deband is skipped (it would re-interpret
        // the pattern's colours as a gradient).
        val debanded = if (patternOn) TestPattern.ARGB
            else PaletteRemap.remap(Deband.deband(frame.argb))
        uploadSource(debanded)
        uploadMask(frame.deflickerMask)
        // The upload probe is read on the CPU: the uploaded pixels
        // ARE debanded (or the pattern), and the source is a
        // texture, not a framebuffer — glReadPixels cannot read it
        // without binding it to a read target. The invert probe
        // below validates the texture path itself (it reads
        // sourceTex through the dither-invert pass).
        if (doStageProbes) {
            val centre = debanded[(SRC_H / 2) * SRC_W + (SRC_W / 2)]
            frameProbes += StageProbe(
                ChainStage.UPLOAD,
                (centre shr 16) and 0xFF, (centre shr 8) and 0xFF,
                centre and 0xFF, (centre ushr 24) and 0xFF,
            )
        }
        if (bisect == ChainStage.UPLOAD) {
            return bisectToScreen(sourceTex, SRC_W, SRC_H, bisect)
        }

        // FBO pass count (for the flip parity, §1.3). Counted from
        // the passes actually run this frame, not a constant — the
        // counter below must stay in step with ChainParity.
        var fboPasses = 0

        // 2. Dither-invert the debanded plane.
        val invertTarget = acquireGl(SRC_W, SRC_H, TargetFilter.NEAREST, exclude)
        runPass(
            vert = "dot-common.vert", frag = "dither-invert.frag",
            inputTex = sourceTex, inputW = SRC_W, inputH = SRC_H,
            outFbo = invertTarget.fbo, outW = SRC_W, outH = SRC_H,
        )
        fboPasses++
        probeStage("invert", SRC_W, SRC_H)
        if (bisect == ChainStage.INVERT) {
            return bisectToScreen(invertTarget.tex, SRC_W, SRC_H, bisect)
        }

        // 3. Deflicker-blend the inverted frame against the stored
        // inverted frame n-1 (the history target, or the inverted
        // frame itself on the first frame — blending a frame with
        // itself is a no-op).
        val prevTex = if (historyTargetId >= 0) {
            targetGl[historyTargetId]?.tex ?: invertTarget.tex
        } else {
            invertTarget.tex
        }
        val deflickerTarget = acquireGl(SRC_W, SRC_H, TargetFilter.NEAREST, exclude)
        runPass(
            vert = "dot-common.vert", frag = "deflicker.frag",
            inputTex = invertTarget.tex, inputW = SRC_W, inputH = SRC_H,
            extraTex = prevTex, extraName = "PrevTexture", extraW = SRC_W, extraH = SRC_H,
            maskTex = maskTex,
            outFbo = deflickerTarget.fbo, outW = SRC_W, outH = SRC_H,
        )
        fboPasses++
        probeStage("deflicker", SRC_W, SRC_H)
        if (bisect == ChainStage.DEFLICKER) {
            return bisectToScreen(deflickerTarget.tex, SRC_W, SRC_H, bisect)
        }
        // The current inverted frame becomes the history; the old
        // history target is released (no longer excluded).
        historyTargetId = invertTarget.id

        // The chain source for ScaleFX pass 4 is the frame as pass 0
        // saw it: the deflicker output.
        val chainSourceTex = deflickerTarget.tex

        // 4. ScaleFX passes 0-4.
        val metricTarget = acquireGl(SRC_W, SRC_H, TargetFilter.NEAREST, exclude)
        runPass(
            vert = "scalefx-pass0.vert", frag = "scalefx-pass0.frag",
            inputTex = deflickerTarget.tex, inputW = SRC_W, inputH = SRC_H,
            outFbo = metricTarget.fbo, outW = SRC_W, outH = SRC_H,
        )
        fboPasses++
        val strengthTarget = acquireGl(SRC_W, SRC_H, TargetFilter.NEAREST, exclude)
        runPass(
            vert = "scalefx-pass1.vert", frag = "scalefx-pass1.frag",
            inputTex = metricTarget.tex, inputW = SRC_W, inputH = SRC_H,
            outFbo = strengthTarget.fbo, outW = SRC_W, outH = SRC_H,
        )
        fboPasses++
        val junctionTarget = acquireGl(SRC_W, SRC_H, TargetFilter.NEAREST, exclude)
        runPass(
            vert = "scalefx-pass2.vert", frag = "scalefx-pass2.frag",
            inputTex = strengthTarget.tex, inputW = SRC_W, inputH = SRC_H,
            extraTex = metricTarget.tex, extraName = "PassPrev2Texture",
            extraW = SRC_W, extraH = SRC_H,
            outFbo = junctionTarget.fbo, outW = SRC_W, outH = SRC_H,
        )
        fboPasses++
        val tagTarget = acquireGl(SRC_W, SRC_H, TargetFilter.NEAREST, exclude)
        runPass(
            vert = "scalefx-pass3.vert", frag = "scalefx-pass3.frag",
            inputTex = junctionTarget.tex, inputW = SRC_W, inputH = SRC_H,
            outFbo = tagTarget.fbo, outW = SRC_W, outH = SRC_H,
        )
        fboPasses++
        val scalefxTarget = acquireGl(SCALEFX_W, SCALEFX_H, TargetFilter.NEAREST, exclude)
        runPass(
            vert = "scalefx-pass4.vert", frag = "scalefx-pass4.frag",
            inputTex = tagTarget.tex, inputW = SRC_W, inputH = SRC_H,
            extraTex = chainSourceTex, extraName = "PassPrev5Texture",
            extraW = SRC_W, extraH = SRC_H,
            outFbo = scalefxTarget.fbo, outW = SCALEFX_W, outH = SCALEFX_H,
        )
        fboPasses++
        probeStage("scalefx", SCALEFX_W, SCALEFX_H)
        if (bisect == ChainStage.SCALEFX) {
            return bisectToScreen(scalefxTarget.tex, SCALEFX_W, SCALEFX_H, bisect)
        }

        // 5. rAA passes 0-1 (horizontal, then vertical).
        val raa0Target = acquireGl(SCALEFX_W, SCALEFX_H, TargetFilter.NEAREST, exclude)
        runPass(
            vert = "raa-pass0.vert", frag = "raa-pass0.frag",
            inputTex = scalefxTarget.tex, inputW = SCALEFX_W, inputH = SCALEFX_H,
            outFbo = raa0Target.fbo, outW = SCALEFX_W, outH = SCALEFX_H,
        )
        fboPasses++
        val raa1Target = acquireGl(SCALEFX_W, SCALEFX_H, TargetFilter.NEAREST, exclude)
        runPass(
            vert = "raa-pass1.vert", frag = "raa-pass1.frag",
            inputTex = raa0Target.tex, inputW = SCALEFX_W, inputH = SCALEFX_H,
            outFbo = raa1Target.fbo, outW = SCALEFX_W, outH = SCALEFX_H,
        )
        fboPasses++
        probeStage("raa", SCALEFX_W, SCALEFX_H)
        if (bisect == ChainStage.RAA) {
            return bisectToScreen(raa1Target.tex, SCALEFX_W, SCALEFX_H, bisect)
        }

        // 6. Sharp-bilinear final resample to the internal game area
        // (the game target is LINEAR — it is downsampled by Mitchell
        // or sampled by RCAS).
        val gameTarget = acquireGl(
            internal.first, internal.second, TargetFilter.LINEAR, exclude,
        )
        runPass(
            vert = "dot-common.vert", frag = "sharp-bilinear.frag",
            inputTex = raa1Target.tex, inputW = SCALEFX_W, inputH = SCALEFX_H,
            outFbo = gameTarget.fbo, outW = internal.first, outH = internal.second,
        )
        fboPasses++
        probeStage("sharp", internal.first, internal.second)
        if (bisect == ChainStage.SHARP) {
            return bisectToScreen(gameTarget.tex, internal.first, internal.second, bisect)
        }

        // 7. Mitchell downscale, only when internal > screen.
        var rcasInputTex = gameTarget.tex
        var rcasInputW = internal.first
        var rcasInputH = internal.second
        if (useMitchell) {
            val s = internal.first.toFloat() / onScreen.first.toFloat()
            val mitchellH = acquireGl(
                onScreen.first, internal.second, TargetFilter.NEAREST, exclude,
            )
            runPass(
                vert = "dot-common.vert", frag = "mitchell-h.frag",
                inputTex = gameTarget.tex, inputW = internal.first, inputH = internal.second,
                downscale = s,
                outFbo = mitchellH.fbo, outW = onScreen.first, outH = internal.second,
            )
            fboPasses++
            val mitchellV = acquireGl(
                onScreen.first, onScreen.second, TargetFilter.NEAREST, exclude,
            )
            runPass(
                vert = "dot-common.vert", frag = "mitchell-v.frag",
                inputTex = mitchellH.tex, inputW = onScreen.first, inputH = internal.second,
                downscale = s,
                outFbo = mitchellV.fbo, outW = onScreen.first, outH = onScreen.second,
            )
            fboPasses++
            probeStage("mitchell", onScreen.first, onScreen.second)
            if (bisect == ChainStage.MITCHELL) {
                return bisectToScreen(mitchellV.tex, onScreen.first, onScreen.second, bisect)
            }
            rcasInputTex = mitchellV.tex
            rcasInputW = onScreen.first
            rcasInputH = onScreen.second
        }

        // 8. RCAS to the screen. The final flip is the parity of the
        // FBO passes actually run (§1.3) — and it must agree with
        // the pure table (ChainParity), which the tests pin.
        val flip = fboPasses % 2 == 1
        check(flip == ChainParity.needsFinalFlip(inversionOn, useMitchell)) {
            "FBO pass count $fboPasses disagrees with ChainParity " +
                "(expected ${ChainParity.fboPassCount(inversionOn, useMitchell)})"
        }
        clearCharcoalFull()
        val offsetX = (surfaceWidth - onScreen.first) / 2
        val offsetY = (surfaceHeight - onScreen.second) / 2
        runPass(
            vert = "rcas.vert", frag = "rcas.frag",
            inputTex = rcasInputTex, inputW = rcasInputW, inputH = rcasInputH,
            outFbo = 0, outW = onScreen.first, outH = onScreen.second,
            viewportX = offsetX, viewportY = offsetY,
            flipped = flip, blueNoise = true,
        )
        // The RCAS probe reads the default framebuffer's centre —
        // the pixels the swap is about to present. It is the last
        // entry of the frame's probe line, so the line names the
        // final pass too.
        probeStage("rcas", onScreen.first, onScreen.second)
        frameCount++
        probePresentedPixel("chain")
        checkGl("chain")
        return null
    }

    // ---- framing (§1.2, §1.5) ----------------------------------------

    /** The resolved target height for the picture setting. */
    fun resolveTargetHeight(): Int {
        return when (pictureTarget()) {
            "1080p" -> 1080
            "4k" -> 2160
            else -> {
                // Auto (and any unknown value): follow the display.
                if (surfaceWidth <= 0 || surfaceHeight <= 0) return 1080
                val scale = minOf(
                    surfaceWidth / SRC_W, surfaceHeight / SRC_H,
                ).coerceAtLeast(1)
                SRC_H * scale
            }
        }
    }

    /**
     * The internal game area (FBO) for a target height: never
     * smaller than the on-screen area (Phase 1.10), so Auto
     * sharp-bilinear resamples straight to the presented size.
     */
    fun internalGameArea(targetHeight: Int): Pair<Int, Int> =
        ResampleMath.internalArea(targetHeight, onScreenGameArea(targetHeight))

    /**
     * The on-screen game area: the largest 10:9 rect fitting the
     * surface — edge to edge (Phase 1.10; integer scaling here
     * was the inset-square defect Robert reported on 1.9).
     */
    fun onScreenGameArea(targetHeight: Int): Pair<Int, Int> =
        ResampleMath.onScreenArea(surfaceWidth, surfaceHeight)

    // ---- target acquisition (§1.4) ------------------------------------

    private data class AcquiredTarget(val id: Int, val fbo: Int, val tex: Int)

    private fun acquireGl(
        width: Int, height: Int, filter: TargetFilter, exclude: Set<Int>,
    ): AcquiredTarget {
        val t = pool.acquire(width, height, filter, exclude)
        val existing = targetGl[t.id]
        if (existing != null) return AcquiredTarget(t.id, existing.fbo, existing.tex)
        val created = createTarget(width, height, filter)
        targetGl[t.id] = created
        return AcquiredTarget(t.id, created.fbo, created.tex)
    }

    /** Allocates an FBO + texture: RGBA16F first, RGBA8 on failure, else throw loudly. */
    private fun createTarget(width: Int, height: Int, filter: TargetFilter): TargetGl {
        val glFilter = if (filter == TargetFilter.LINEAR) GLES30.GL_LINEAR else GLES30.GL_NEAREST
        for (format in listOf(GLES30.GL_RGBA16F to GLES30.GL_HALF_FLOAT, GLES30.GL_RGBA8 to GLES30.GL_UNSIGNED_BYTE)) {
            val (internalFormat, type) = format
            val texIds = IntArray(1)
            GLES30.glGenTextures(1, texIds, 0)
            val tex = texIds[0]
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, glFilter)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, glFilter)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, internalFormat, width, height, 0,
                GLES30.GL_RGBA, type, null,
            )
            val fboIds = IntArray(1)
            GLES30.glGenFramebuffers(1, fboIds, 0)
            val fbo = fboIds[0]
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D, tex, 0,
            )
            val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            if (status == GLES30.GL_FRAMEBUFFER_COMPLETE) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                return TargetGl(fbo, tex)
            }
            // Incomplete at this format: delete and try the fallback.
            GLES30.glDeleteFramebuffers(1, fboIds, 0)
            GLES30.glDeleteTextures(1, texIds, 0)
        }
        throw IllegalStateException("FBO incomplete at ${width}x$height")
    }

    private fun dropPooledTargets() {
        val fbos = targetGl.values.map { it.fbo }.toIntArray()
        val texs = targetGl.values.map { it.tex }.toIntArray()
        if (fbos.isNotEmpty()) GLES30.glDeleteFramebuffers(fbos.size, fbos, 0)
        if (texs.isNotEmpty()) GLES30.glDeleteTextures(texs.size, texs, 0)
        targetGl.clear()
        pool.dropAll()
        historyTargetId = -1
    }

    // ---- uploads -------------------------------------------------------

    private fun uploadSource(argb: IntArray) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sourceTex)
        val buf = ByteBuffer.allocateDirect(argb.size * 4)
            .order(ByteOrder.nativeOrder()).asIntBuffer()
        buf.put(argb).position(0)
        if (!sourceTexAllocated) {
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, SRC_W, SRC_H, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf,
            )
            sourceTexAllocated = true
        } else {
            GLES30.glTexSubImage2D(
                GLES30.GL_TEXTURE_2D, 0, 0, 0, SRC_W, SRC_H,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf,
            )
        }
    }

    private fun uploadMask(mask: ByteArray) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, maskTex)
        val buf = ByteBuffer.allocateDirect(mask.size)
            .order(ByteOrder.nativeOrder())
        buf.put(mask).position(0)
        if (!maskTexAllocated) {
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8, SRC_W, SRC_H, 0,
                GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, buf,
            )
            maskTexAllocated = true
        } else {
            GLES30.glTexSubImage2D(
                GLES30.GL_TEXTURE_2D, 0, 0, 0, SRC_W, SRC_H,
                GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, buf,
            )
        }
    }

    // ---- passes ---------------------------------------------------------

    /**
     * Runs one fullscreen pass. The main input is bound to unit 0
     * (samplers Texture / s_p / uTexture); the extra input, when
     * given, to unit 1 (PassPrev2Texture / PassPrev5Texture /
     * PrevTexture); the deflicker mask to unit 2 (BlendMask); the
     * blue-noise table to unit 1 for RCAS (BlueNoise). Uniforms
     * that a program does not declare are skipped (location < 0).
     */
    private fun runPass(
        vert: String, frag: String,
        inputTex: Int, inputW: Int, inputH: Int,
        extraTex: Int = 0, extraName: String = "", extraW: Int = 0, extraH: Int = 0,
        maskTex: Int = 0,
        outFbo: Int, outW: Int, outH: Int,
        viewportX: Int = 0, viewportY: Int = 0,
        flipped: Boolean = false,
        blueNoise: Boolean = false,
        downscale: Float = 0f,
    ) {
        val program = getProgram(vert, frag)
        GLES30.glUseProgram(program)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, outFbo)
        // The screen pass (RCAS) draws inside the on-screen rect;
        // every FBO pass draws at (0,0) of its target.
        GLES30.glViewport(viewportX, viewportY, outW, outH)

        // Texture units.
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, inputTex)
        setInt(program, "Texture", 0)
        setInt(program, "s_p", 0)
        setInt(program, "uTexture", 0)
        if (extraTex != 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, extraTex)
            if (extraName.isNotEmpty()) setInt(program, extraName, 1)
        }
        if (maskTex != 0) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, maskTex)
            setInt(program, "BlendMask", 2)
        }
        if (blueNoise) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, blueNoiseTex)
            setInt(program, "BlueNoise", 1)
            val (ox, oy) = ResampleMath.blueNoiseOffset(frameCount)
            setVec2(program, "BlueNoiseOffset", ox.toFloat(), oy.toFloat())
        }

        // Sizes (§2): TextureSize = InputSize = main input size;
        // OutputSize = output size; the PassPrev* sizes are the
        // extra texture's size when one is bound, else the input's.
        setVec2(program, "TextureSize", inputW.toFloat(), inputH.toFloat())
        setVec2(program, "InputSize", inputW.toFloat(), inputH.toFloat())
        setVec2(program, "OutputSize", outW.toFloat(), outH.toFloat())
        val prevW = if (extraTex != 0) extraW else inputW
        val prevH = if (extraTex != 0) extraH else inputH
        setVec2(program, "PassPrev5TextureSize", prevW.toFloat(), prevH.toFloat())
        setVec2(program, "PassPrev5InputSize", inputW.toFloat(), inputH.toFloat())
        setVec2(program, "PassPrev2TextureSize", prevW.toFloat(), prevH.toFloat())
        setInt(program, "FrameCount", frameCount)
        setInt(program, "FrameDirection", 1)
        setVec2(program, "uTexel", 1f / inputW, 1f / inputH)
        if (downscale > 0f) setFloat(program, "Downscale", downscale)

        // Identity MVP.
        val mvpLoc = GLES30.glGetUniformLocation(program, "MVPMatrix")
        if (mvpLoc >= 0) {
            GLES30.glUniformMatrix4fv(mvpLoc, 1, false, IDENTITY_MATRIX, 0)
        }

        // The quad (flipped for the screen pass when parity says so).
        val vbo = if (flipped) quadFlippedVbo else quadUnflippedVbo
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        val posLoc = GLES30.glGetAttribLocation(program, "VertexCoord")
        if (posLoc >= 0) {
            GLES30.glEnableVertexAttribArray(posLoc)
            GLES30.glVertexAttribPointer(posLoc, 4, GLES30.GL_FLOAT, false, 24, 0)
        }
        val texLoc = GLES30.glGetAttribLocation(program, "TexCoord")
        if (texLoc >= 0) {
            GLES30.glEnableVertexAttribArray(texLoc)
            GLES30.glVertexAttribPointer(texLoc, 2, GLES30.GL_FLOAT, false, 24, 16)
        }
        // The MIT shaders' COLOR attribute is a constant white.
        val colorLoc = GLES30.glGetAttribLocation(program, "COLOR")
        if (colorLoc >= 0) {
            GLES30.glDisableVertexAttribArray(colorLoc)
            GLES30.glVertexAttrib4f(colorLoc, 1f, 1f, 1f, 1f)
        }
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        if (posLoc >= 0) GLES30.glDisableVertexAttribArray(posLoc)
        if (texLoc >= 0) GLES30.glDisableVertexAttribArray(texLoc)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    // ---- programs ---------------------------------------------------------

    private fun getProgram(vertAsset: String, fragAsset: String): Int {
        val key = vertAsset to fragAsset
        programs[key]?.let { return it }
        // Programs compile lazily on the first draw, not in
        // onSurfaceCreated: this is the per-program time the ~3 s
        // first-redraw lag in the 1.3 bug report is made of.
        val t0 = System.nanoTime()
        val vertSrc = context.assets.open("shaders/$vertAsset").readBytes().toString(Charsets.UTF_8)
        val fragSrc = context.assets.open("shaders/$fragAsset").readBytes().toString(Charsets.UTF_8)
        val vert = compileShader(GLES30.GL_VERTEX_SHADER, vertAsset, vertSrc)
        val frag = compileShader(GLES30.GL_FRAGMENT_SHADER, fragAsset, fragSrc)
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vert)
        GLES30.glAttachShader(program, frag)
        GLES30.glLinkProgram(program)
        val linked = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, linked, 0)
        if (linked[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(program)
            GLES30.glDeleteProgram(program)
            throw IllegalStateException("Program link failed ($vertAsset + $fragAsset): $log")
        }
        val ms = (System.nanoTime() - t0) / 1_000_000
        Log.d(TAG, "DotGl: program $vertAsset + $fragAsset compiled+linked in ${ms}ms")
        GLES30.glDeleteShader(vert)
        GLES30.glDeleteShader(frag)
        programs[key] = program
        return program
    }

    private fun compileShader(type: Int, name: String, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            throw IllegalStateException("Shader compile failed ($name): $log")
        }
        return shader
    }

    // ---- quads and persistent textures ------------------------------------

    private fun buildQuads() {
        quadUnflippedVbo = createQuadVbo(flipped = false)
        quadFlippedVbo = createQuadVbo(flipped = true)
    }

    /** One fullscreen triangle strip (BL, BR, TL, TR), positions + texcoords interleaved. */
    private fun createQuadVbo(flipped: Boolean): Int {
        // Unflipped texcoords: top samples v=0 (bitmaps upload
        // top-row-first). Flipped swaps them (§1.3).
        val tc = if (flipped) {
            floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
        } else {
            floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)
        }
        val pos = floatArrayOf(
            -1f, -1f, 0f, 1f,
            1f, -1f, 0f, 1f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 0f, 1f,
        )
        val data = FloatArray(24)
        for (i in 0 until 4) {
            data[i * 6] = pos[i * 4]
            data[i * 6 + 1] = pos[i * 4 + 1]
            data[i * 6 + 2] = pos[i * 4 + 2]
            data[i * 6 + 3] = pos[i * 4 + 3]
            data[i * 6 + 4] = tc[i * 2]
            data[i * 6 + 5] = tc[i * 2 + 1]
        }
        val buf: FloatBuffer = ByteBuffer.allocateDirect(data.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        buf.put(data).position(0)
        val ids = IntArray(1)
        GLES30.glGenBuffers(1, ids, 0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, ids[0])
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, data.size * 4, buf, GLES30.GL_STATIC_DRAW)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        return ids[0]
    }

    private fun buildPersistentTextures() {
        // The debanded source (RGBA8, NEAREST, 160x144).
        val srcIds = IntArray(1)
        GLES30.glGenTextures(1, srcIds, 0)
        sourceTex = srcIds[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sourceTex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        // The deflicker mask (R8, NEAREST, 160x144).
        val maskIds = IntArray(1)
        GLES30.glGenTextures(1, maskIds, 0)
        maskTex = maskIds[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, maskTex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        // The blue-noise table (R8, REPEAT, 64x64).
        val noiseIds = IntArray(1)
        GLES30.glGenTextures(1, noiseIds, 0)
        blueNoiseTex = noiseIds[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, blueNoiseTex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_REPEAT)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_REPEAT)
        val noiseBuf = ByteBuffer.allocateDirect(BLUE_NOISE_64.size)
            .order(ByteOrder.nativeOrder())
        noiseBuf.put(BLUE_NOISE_64).position(0)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R8, BLUE_NOISE_SIZE, BLUE_NOISE_SIZE, 0,
            GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, noiseBuf,
        )
    }

    // ---- failure path (§9.3) ----------------------------------------------

    private fun failGl(where: String, program: String, e: Throwable) {
        latch.markFailed()
        GlDrawStats.noteLatchFailed()
        clearCharcoalFull()
        val failure = GlFailure(
            time = java.text.SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss z", java.util.Locale.US,
            ).format(java.util.Date()),
            appVersion = host.glFailureAppVersion(),
            device = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} (Android ${android.os.Build.VERSION.RELEASE})",
            gpu = gpuString,
            game = host.glFailureGameTitle(),
            where = where,
            program = program,
            fallbackEngaged = false,
            exceptionText = buildString {
                append(e.javaClass.name)
                append(": ")
                append(e.message)
                append("\n")
                for (line in e.stackTrace) append(line).append("\n")
            },
            drawStats = GlDrawStats.snapshot(),
        )
        try {
            GlFailureReport.write(context.filesDir, failure)
        } catch (_: Exception) {
            // The report write never throws (it swallows internally);
            // this is a second guard so a failing chain never dies twice.
        }
        host.onGlFailed(where, program, e)
    }

    /**
     * Clears the SCREEN (the default framebuffer) to charcoal.
     * Binds framebuffer 0 first, always: every caller means the
     * screen, but several call this while a chain target's FBO is
     * still bound (the RCAS surround clear, the bisection bypass),
     * and clearing with a target bound erases that target instead
     * of the screen — the very picture the next pass is about to
     * present. That missing bind is why the chain presented
     * charcoal from Phase 1.1 to 1.6: the surround clear wiped
     * the RCAS input (and, in the bisection, the stage target)
     * immediately before it was sampled, while the Upload bisect
     * showed the pattern because no FBO pass had run yet and the
     * default framebuffer was still bound. Never remove the bind;
     * CharcoalClearTest pins it.
     */
    private fun clearCharcoalFull() {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, surfaceWidth.coerceAtLeast(1), surfaceHeight.coerceAtLeast(1))
        GLES30.glClearColor(CHARCOAL[0], CHARCOAL[1], CHARCOAL[2], CHARCOAL[3])
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
    }

    /** A silent GL error (no throw): log it, do not latch (§9.3). */
    private fun checkGl(where: String) {
        val err = GLES30.glGetError()
        if (err != GLES30.GL_NO_ERROR) {
            Log.w(TAG, "GL error after $where: $err")
        }
    }

    /**
     * Logs the EGL config actually chosen (red/green/blue/alpha
     * bits), so the next bug report settles whether it matches the
     * surface format: the chooser asks for 8,8,8,8,0,0, but the
     * 1.3 bug report showed the surface format as 4 (RGB_565).
     * Logging only — a query failure never breaks drawing.
     */
    private fun logEglConfig(config: EGLConfig?) {
        try {
            val egl = EGLContext.getEGL() as? EGL10 ?: return
            val display = egl.eglGetCurrentDisplay() ?: return
            val cfg = config ?: return
            fun attr(name: Int): Int {
                val v = IntArray(1)
                return if (egl.eglGetConfigAttrib(display, cfg, name, v)) v[0] else -1
            }
            Log.d(
                TAG,
                "DotGl: EGL config R${attr(EGL10.EGL_RED_SIZE)} " +
                    "G${attr(EGL10.EGL_GREEN_SIZE)} B${attr(EGL10.EGL_BLUE_SIZE)} " +
                    "A${attr(EGL10.EGL_ALPHA_SIZE)} depth=${attr(EGL10.EGL_DEPTH_SIZE)} " +
                    "stencil=${attr(EGL10.EGL_STENCIL_SIZE)}",
            )
        } catch (e: Throwable) {
            Log.d(TAG, "DotGl: EGL config query failed: ${e.message}")
        }
    }

    // ---- uniform helpers (location < 0 is a no-op) --------------------------

    private fun setInt(program: Int, name: String, v: Int) {
        val loc = GLES30.glGetUniformLocation(program, name)
        if (loc >= 0) GLES30.glUniform1i(loc, v)
    }

    private fun setFloat(program: Int, name: String, v: Float) {
        val loc = GLES30.glGetUniformLocation(program, name)
        if (loc >= 0) GLES30.glUniform1f(loc, v)
    }

    private fun setVec2(program: Int, name: String, x: Float, y: Float) {
        val loc = GLES30.glGetUniformLocation(program, name)
        if (loc >= 0) GLES30.glUniform2f(loc, x, y)
    }
}
