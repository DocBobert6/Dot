package app.dot.gl

// Dot — the sRGB EOTF pair and the palette's linear-light values
// (GL-CHAIN-SPEC §4.1). All blends and averages in the chain happen in
// linear light; code values are only for storage and display.
// Copyright (c) 2026 Dot contributors. All rights reserved.

object LinearLight {
    /** sRGB code value in [0,1] -> linear light in [0,1]. */
    fun decode(c: Float): Float =
        if (c <= 0.04045f) c / 12.92f
        else Math.pow(((c + 0.055f) / 1.055f).toDouble(), 2.4).toFloat()

    /** Linear light in [0,1] -> sRGB code value in [0,1]. */
    fun encode(lin: Float): Float =
        if (lin <= 0.0031308f) 12.92f * lin
        else (1.055f * Math.pow(lin.toDouble(), 1.0 / 2.4).toFloat() - 0.055f)

    /** 8-bit sRGB code (0..255) -> linear light. */
    fun decode8(code: Int): Float = decode(code / 255f)

    /**
     * Linear light -> 8-bit sRGB code, rounded half-to-even
     * (Math.rint, matching NumPy), clamped to 0..255.
     */
    fun encode8(lin: Float): Int {
        val v = Math.rint((encode(lin.coerceIn(0f, 1f)) * 255.0)).toInt()
        return v.coerceIn(0, 255)
    }

    /**
     * The gameplay palette (Robert's ruling 2026-12-24, Phase 1.8):
     * the Micro-paper hybrid — warm paper white #FAF7F0, light mid
     * #B6B0A4, dark mid #615D55, Vantablack #000000. It replaces
     * the retired Micro-hybrid 255/180/90/0 outright; no toggle.
     */
    val PALETTE_RGB = intArrayOf(
        0xFFFAF7F0.toInt(), 0xFFB6B0A4.toInt(),
        0xFF615D55.toInt(), 0xFF000000.toInt(),
    )

    /** The 4 palette shades' green codes (gate/classification). */
    val PALETTE_SRGB = intArrayOf(247, 176, 93, 0)

    /** The 4 palette shades in linear light, green channel (§4.1). */
    val PALETTE_LINEAR = floatArrayOf(0.9301f, 0.4342f, 0.1095f, 0.0f)

    /**
     * The linear-light average of palette shades [a] and [b] at density
     * [fA] (fraction of A), sRGB-encoded to an 8-bit code. A is the
     * darker shade. Worked examples (Micro-paper hybrid greens):
     * 50/50 of 0+3 -> 182, 50/50 of 1+2 -> 142,
     * 25% of 0 + 75% of 3 -> 132.
     */
    fun averageShade(a: Int, b: Int, fA: Float): Int {
        val lin = fA * PALETTE_LINEAR[a] + (1f - fA) * PALETTE_LINEAR[b]
        return encode8(lin)
    }
}


/**
 * The shade LUT: core palette members become the Micro-paper
 * hybrid exactly; non-members (deband ramp values) pass through —
 * the ramp already interpolates toward the palette endpoints, and
 * the dither-invert shader's gate reads the remapped warm greens
 * (247/176/93/0), so the whole chain sees consistent endpoints.
 * Classification stays on the core's delivered greens
 * (251/170/81/0, ShadePlane) before this point.
 */
object PaletteRemap {
    fun remap(argb: IntArray): IntArray {
        val out = IntArray(argb.size)
        for (i in argb.indices) {
            val g = (argb[i] shr 8) and 0xFF
            out[i] = if (ShadePlane.isPaletteMember(g)) {
                LinearLight.PALETTE_RGB[ShadePlane.shadeOfGreen(g)]
            } else {
                argb[i]
            }
        }
        return out
    }
}
