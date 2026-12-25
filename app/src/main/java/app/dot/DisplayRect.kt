package app.dot

import kotlin.math.abs

// Dot — manual display-area placement (Phase 1.8, Robert
// 2026-12-24): the game area can be moved and resized by hand,
// edge to edge if the user wants it, so a camera cutout never has
// to cut the picture off. Aspect is LOCKED at 10:9 — the GL chain
// area math depends on it, and distortion is not on offer.
//
// Placement is stored as fractions of the screen: centre x/y and
// width as a fraction of screen width. Height derives from the
// aspect lock. The default (no stored placement) respects the
// display cutout: the area starts below the cutout/status inset.
// A user placement overrides notch avoidance entirely — their
// choice, edge to edge included. Degenerate rects are clamped to
// the allowed range, never silently replaced.
// Copyright (c) 2026 Dot contributors. All rights reserved.

data class DisplayPlacement(
    val cx: Float,
    val cy: Float,
    val widthFraction: Float,
)

object DisplayRect {
    const val ASPECT_W = 10f
    const val ASPECT_H = 9f

    /** Smallest width, as a fraction of screen width. */
    const val MIN_WIDTH_FRACTION = 0.4f

    /** Largest width: full-bleed edge to edge. */
    const val MAX_WIDTH_FRACTION = 1.0f

    /** Centre-snap radius, as a screen fraction. */
    const val SNAP_RADIUS = 0.02f

    /**
     * Clamp a placement to the allowed range for a screen of
     * [screenW] x [screenH] (any unit): width in
     * [MIN_WIDTH_FRACTION, MAX_WIDTH_FRACTION] and small enough
     * that the locked-aspect height fits the screen height;
     * centre clamped so the rect stays on screen (edge to edge
     * allowed, off-screen not).
     */
    fun clamp(
        p: DisplayPlacement,
        screenW: Float,
        screenH: Float,
    ): DisplayPlacement {
        require(screenW > 0f && screenH > 0f) {
            "screen size must be positive, got ${screenW}x$screenH"
        }
        val maxByHeight = (screenH / screenW) * (ASPECT_W / ASPECT_H)
        val width = p.widthFraction.coerceIn(
            MIN_WIDTH_FRACTION,
            minOf(MAX_WIDTH_FRACTION, maxByHeight),
        )
        val heightFraction = width * (screenW / screenH) *
            (ASPECT_H / ASPECT_W)
        val cx = p.cx.coerceIn(width / 2f, 1f - width / 2f)
        val cy = p.cy.coerceIn(
            heightFraction / 2f, 1f - heightFraction / 2f,
        )
        return DisplayPlacement(cx, cy, width)
    }

    /** Snap the centre to the screen centre within [SNAP_RADIUS]. */
    fun snapCentre(p: DisplayPlacement): DisplayPlacement =
        p.copy(
            cx = if (abs(p.cx - 0.5f) <= SNAP_RADIUS) 0.5f else p.cx,
            cy = if (abs(p.cy - 0.5f) <= SNAP_RADIUS) 0.5f else p.cy,
        )

    /**
     * The cutout-aware default: full width (portrait) or full
     * height (landscape), centred horizontally, top edge below
     * [topInsetFraction] of the screen height (cutout + status).
     */
    fun defaultPlacement(
        screenW: Float,
        screenH: Float,
        topInsetFraction: Float,
    ): DisplayPlacement {
        val maxByHeight = (screenH / screenW) * (ASPECT_W / ASPECT_H)
        val width = minOf(MAX_WIDTH_FRACTION, maxByHeight)
        val heightFraction = width * (screenW / screenH) *
            (ASPECT_H / ASPECT_W)
        val cy = topInsetFraction + heightFraction / 2f
        return clamp(DisplayPlacement(0.5f, cy, width), screenW, screenH)
    }

    /**
     * The bottom bezel bar (Phase 1.9, Robert 2026-12-24): the
     * ONLY bezel. A full-width black strip directly below the
     * display rect, dividing the screen from the controls area,
     * carrying the power lamp and the DOT wordmark. It follows
     * the rect when the user moves/shrinks the display.
     * Returns left, top, width, height in screen units.
     */
    fun bezelBarRect(
        displayRect: FloatArray,
        screenW: Float,
        barHeight: Float,
    ): FloatArray =
        floatArrayOf(0f, displayRect[1] + displayRect[3], screenW, barHeight)

    /** Rect in screen units: left, top, width, height. */
    fun rect(
        p: DisplayPlacement,
        screenW: Float,
        screenH: Float,
    ): FloatArray {
        val w = p.widthFraction * screenW
        val h = w * ASPECT_H / ASPECT_W
        return floatArrayOf(p.cx * screenW - w / 2f, p.cy * screenH - h / 2f, w, h)
    }
}
