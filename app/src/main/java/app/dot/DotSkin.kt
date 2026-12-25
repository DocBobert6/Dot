package app.dot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// Dot — the complete reskin (GB-PLAN §7 item 8, Phase 1.8).
//
// Hierarchy INVERTED from the 1.2 palette swap: bright silver is
// the dominant surface (library, settings, pause, dialogs — the
// faceplate), charcoal is contrast only (game surround, controls,
// ink). Buttons, shapes, menus and text are all DMG-era: cross
// D-pad, round A/B on the diagonal, dark Start/Select pills,
// chunky physical buttons, chunky rounded rectangles, dot-matrix
// bezel and display type, speaker-grille dots, OFF·ON switches,
// the power-light status lamp. A little Depthform seasons the
// material: layered depth and one consistent light (top-left) on
// the faceplate and hero surfaces, compactness in settings/lists,
// depth never costing legibility. Silver only for v1 — no dark
// variant, no theme toggle. No Nintendo trademark anywhere.
// Copyright (c) 2026 Dot contributors. All rights reserved.

object DotSkin {
    /** Faceplate silver — the dominant surface. */
    val Faceplate = Color(0xFFD6D6D6)

    /** Faceplate, lit step (panels, cart bodies, dialogs). */
    val FaceplateLight = Color(0xFFE9E9E9)

    /** Faceplate, shaded step (tray groove, wells). */
    val FaceplateShade = Color(0xFFBFBFBF)

    /** Groove / seam line on the faceplate. */
    val Groove = Color(0xFF9A9A9A)

    /** Silver faceplate chrome (controls' wells and rings). */
    val Silver = Color(0xFFC0C0C0)

    /** Silver, one step up (pressed chrome, containers). */
    val SilverLight = Color(0xFFD8D8D8)

    /** Silver highlight (pressed D-pad arm). */
    val SilverBright = Color(0xFFF2F2F2)

    /** Near-black charcoal (game surround, error screens). */
    val Charcoal = Color(0xFF141414)

    /** Charcoal, one step up (bezel, wells on charcoal). */
    val CharcoalDeep = Color(0xFF1E1E1E)

    /** Dark control bodies (A/B, pills, chunky buttons). */
    val ControlDark = Color(0xFF2B2B2B)

    /** Muted steel (utility controls, secondary marks). */
    val Steel = Color(0xFF8A8A8A)

    /** Ink text on silver. */
    val TextOnSilver = Color(0xFF161616)

    /** Muted ink text on silver. */
    val TextMutedOnSilver = Color(0xFF4D4D4D)

    /** White text on charcoal. */
    val TextWhite = Color(0xFFFFFFFF)

    /** Muted text on charcoal. */
    val TextMuted = Color(0xFFCCCCCC)

    // The power-light status lamp (settled 2026-12-24).
    val LampTeal = Color(0xFF00B8A9)
    val LampOrange = Color(0xFFF08A00)
    val LampGreen = Color(0xFF35C759)
    val LampRed = Color(0xFFE0342B)

    /** Legacy name: the lamp's in-game green. */
    val PowerGreen = LampGreen
}

/** The power light is a status lamp, not a decoration. */
enum class PowerLampState { CHARGING, LOW_BATTERY, IN_GAME, STANDBY }

object PowerLamp {
    /** Battery percentage at/below which the lamp warns in game. */
    const val LOW_PERCENT = 15

    /**
     * Precedence, highest first (Robert, 2026-12-24): teal =
     * plugged in and charging; orange = battery low (15%) while a
     * game is running, not plugged in; green = game loaded,
     * battery fine; red = standby, no game loaded.
     */
    fun resolve(
        charging: Boolean,
        batteryPercent: Int?,
        gameRunning: Boolean,
    ): PowerLampState = when {
        charging -> PowerLampState.CHARGING
        gameRunning && batteryPercent != null &&
            batteryPercent <= LOW_PERCENT -> PowerLampState.LOW_BATTERY
        gameRunning -> PowerLampState.IN_GAME
        else -> PowerLampState.STANDBY
    }

    fun color(state: PowerLampState): Color = when (state) {
        PowerLampState.CHARGING -> DotSkin.LampTeal
        PowerLampState.LOW_BATTERY -> DotSkin.LampOrange
        PowerLampState.IN_GAME -> DotSkin.LampGreen
        PowerLampState.STANDBY -> DotSkin.LampRed
    }
}

/** Live lamp state from the sticky battery broadcast. */
@Composable
fun rememberPowerLampState(gameRunning: Boolean): PowerLampState {
    val context = LocalContext.current
    var charging by remember { mutableStateOf(false) }
    var percent by remember { mutableStateOf<Int?>(null) }
    DisposableEffect(context) {
        fun apply(intent: Intent?) {
            if (intent == null) return
            val status = intent.getIntExtra(
                BatteryManager.EXTRA_STATUS, -1,
            )
            val plugged = intent.getIntExtra(
                BatteryManager.EXTRA_PLUGGED, 0,
            )
            charging = plugged != 0 &&
                (status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL)
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            percent = if (level >= 0 && scale > 0) {
                level * 100 / scale
            } else {
                null
            }
        }
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        apply(context.registerReceiver(null, filter))
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) = apply(intent)
        }
        context.registerReceiver(receiver, filter)
        onDispose { context.unregisterReceiver(receiver) }
    }
    return PowerLamp.resolve(charging, percent, gameRunning)
}

/** The power light: one small lamp dot in a dark bezel ring. */
@Composable
fun PowerLight(
    state: PowerLampState,
    modifier: Modifier = Modifier,
) {
    val color = PowerLamp.color(state)
    Box(
        modifier = modifier
            .size(14.dp)
            .clip(CircleShape)
            .background(DotSkin.CharcoalDeep),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color),
        )
    }
}

/**
 * The silver faceplate every non-player screen sits on: one light
 * source (top-left), a gentle vertical falloff, and the
 * speaker-grille dots in the bottom-right corner. Depth seasons
 * the material; the era identity stays in charge.
 */
@Composable
fun FaceplateBackground(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(modifier = modifier.fillMaxSize()) {
        HardwareFaceplateSurface(Modifier.fillMaxSize())
        SpeakerGrille(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 18.dp, bottom = 18.dp),
        )
        content()
    }
}

/**
 * The molded-hardware faceplate surface (Phase 1.9, Robert
 * 2026-12-24: "look more realistically like hardware"). Matte
 * silver plastic: one consistent light source (top-left), a
 * gentle vertical falloff, very fine deterministic grain, and
 * soft ambient occlusion toward the edges. No gloss, no glass,
 * no chrome — Depthform lifelike rendering, restrained.
 */
@Composable
fun HardwareFaceplateSurface(modifier: Modifier = Modifier) {
    val grain = ImageBitmap.imageResource(R.drawable.plastic_grain)
    Canvas(modifier) {
        // Base plastic: lit at the top, settling darker below.
        drawRect(
            brush = Brush.verticalGradient(
                listOf(
                    DotSkin.FaceplateLight,
                    DotSkin.Faceplate,
                    DotSkin.FaceplateShade,
                ),
            ),
        )
        // The one light source, top-left: a broad, soft lift.
        drawRect(
            brush = Brush.radialGradient(
                colors = listOf(
                    Color.White.copy(alpha = 0.20f),
                    Color.Transparent,
                ),
                center = Offset(size.width * 0.22f, size.height * 0.08f),
                radius = size.maxDimension * 0.85f,
            ),
        )
        // Ambient occlusion: the shell curves away at the edges.
        drawRect(
            brush = Brush.radialGradient(
                colors = listOf(
                    Color.Transparent,
                    Color.Black.copy(alpha = 0.10f),
                ),
                center = Offset(size.width * 0.5f, size.height * 0.42f),
                radius = size.maxDimension * 0.78f,
            ),
        )
        // Baked molded-plastic grain: a tileable procedural
        // texture (value-noise height field, normal shading
        // baked for the same top-left light), generated for Dot
        // — see the Licences screen. Overlay-blended so the
        // silver underneath keeps its colour; static bitmap,
        // no per-frame cost beyond the tile blits.
        val tile = 140.dp.toPx().toInt()
        var ty = 0
        while (ty < size.height) {
            var tx = 0
            while (tx < size.width) {
                drawImage(
                    image = grain,
                    dstOffset = IntOffset(tx, ty),
                    dstSize = IntSize(tile, tile),
                    alpha = 0.38f,
                    blendMode = BlendMode.Overlay,
                )
                tx += tile
            }
            ty += tile
        }
    }
}

/**
 * Speaker-grille holes with real depth: a lit lower rim where
 * the plastic curves into the hole, a dark bore, and shadow
 * inside the top of each hole (light from top-left).
 */
@Composable
fun SpeakerGrille(
    modifier: Modifier = Modifier,
    rows: Int = 5,
    cols: Int = 6,
) {
    Canvas(modifier.size((cols * 14).dp, (rows * 14).dp)) {
        val stepX = size.width / cols
        val stepY = size.height / rows
        for (row in 0 until rows) {
            for (col in 0 until cols) {
                val skew = (rows - 1 - row) * stepX * 0.35f
                val centre = Offset(
                    col * stepX + stepX / 2f - skew,
                    row * stepY + stepY / 2f,
                )
                val r = stepX * 0.20f
                // Lit rim: light catches the lower-right lip.
                drawCircle(
                    color = Color.White.copy(alpha = 0.45f),
                    radius = r,
                    center = centre + Offset(r * 0.22f, r * 0.30f),
                )
                // The bore.
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            Color(0xFF2E2E2E),
                            Color(0xFF101010),
                        ),
                        center = centre + Offset(-r * 0.25f, -r * 0.25f),
                        radius = r * 1.5f,
                    ),
                    radius = r,
                    center = centre,
                )
                // Shadow inside the top of the hole.
                drawArc(
                    color = Color.Black.copy(alpha = 0.55f),
                    startAngle = 180f,
                    sweepAngle = 180f,
                    useCenter = false,
                    topLeft = centre - Offset(r * 0.82f, r * 0.82f),
                    size = Size(r * 1.64f, r * 1.64f),
                    style = Stroke(width = r * 0.34f),
                )
            }
        }
    }
}

/**
 * A raised faceplate panel: chunky rounded rectangle, lit top
 * edge, soft shadow below — one hero surface per screen.
 */
@Composable
fun FaceplatePanel(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = modifier
            .shadow(6.dp, RoundedCornerShape(18.dp))
            .clip(RoundedCornerShape(18.dp))
            .background(
                Brush.verticalGradient(
                    listOf(DotSkin.FaceplateLight, DotSkin.Faceplate),
                ),
            )
            .border(1.dp, DotSkin.Groove, RoundedCornerShape(18.dp))
            .padding(16.dp),
    ) { content() }
}

/**
 * A chunky physical button: dark body, lit top edge, hard shadow
 * lip below — a DMG button, not a Material pill. [dark] false is
 * the silver variant for secondary actions on the faceplate.
 */
@Composable
fun ChunkyButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    dark: Boolean = true,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier = modifier
            .offset(y = if (enabled) 0.dp else 2.dp)
            .shadow(if (enabled) 4.dp else 0.dp, shape)
            .clip(shape)
            .background(
                when {
                    !enabled -> androidx.compose.ui.graphics.SolidColor(DotSkin.FaceplateShade)
                    dark -> Brush.verticalGradient(
                        listOf(Color(0xFF3D3D3D), DotSkin.ControlDark),
                    )
                    else -> Brush.verticalGradient(
                        listOf(DotSkin.SilverBright, DotSkin.Silver),
                    )
                },
            )
            .border(
                1.dp,
                if (dark) DotSkin.Charcoal else DotSkin.Groove,
                shape,
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.material3.LocalContentColor provides
                when {
                    !enabled -> DotSkin.TextMutedOnSilver
                    dark -> DotSkin.TextWhite
                    else -> DotSkin.TextOnSilver
                },
        ) { content() }
    }
}

/** A full-width era menu row (pause, dialogs, hold-menu). */
@Composable
fun MenuRowButton(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    ChunkyButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        dark = false,
    ) {
        Text(
            label,
            color = if (enabled) {
                DotSkin.TextOnSilver
            } else {
                DotSkin.TextMutedOnSilver
            },
            fontWeight = FontWeight.SemiBold,
            fontSize = 16.sp,
        )
    }
}

/**
 * The OFF·ON switch: a grooved track with a chunky thumb that
 * slides to the labelled side, like the DMG's power switch.
 */
@Composable
fun EraSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "OFF",
            color = if (checked) {
                DotSkin.TextMutedOnSilver
            } else {
                DotSkin.TextOnSilver
            },
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
        )
        Spacer(Modifier.width(6.dp))
        Box(
            modifier = Modifier
                .size(58.dp, 30.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(DotSkin.CharcoalDeep)
                .border(1.dp, DotSkin.Groove, RoundedCornerShape(8.dp))
                .clickable { onCheckedChange(!checked) }
                .padding(3.dp),
        ) {
            Box(
                modifier = Modifier
                    .align(
                        if (checked) {
                            Alignment.CenterEnd
                        } else {
                            Alignment.CenterStart
                        },
                    )
                    .size(26.dp, 24.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(
                        Brush.verticalGradient(
                            listOf(DotSkin.SilverBright, DotSkin.Silver),
                        ),
                    ),
            )
        }
        Spacer(Modifier.width(6.dp))
        Text(
            "ON",
            color = if (checked) {
                DotSkin.TextOnSilver
            } else {
                DotSkin.TextMutedOnSilver
            },
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

/**
 * Dot-matrix display type — headings and the boot mark only,
 * never body or settings text. Uppercase A–Z, 0–9, space, - and ·.
 */
@Composable
fun DotMatrixText(
    text: String,
    modifier: Modifier = Modifier,
    dotSize: Dp = 3.dp,
    color: Color = DotSkin.TextOnSilver,
) {
    val upper = text.uppercase()
    Canvas(
        modifier.size(
            width = dotSize * (upper.length * 6 - 1) * 1.35f,
            height = dotSize * 7 * 1.35f,
        ),
    ) {
        val step = dotSize.toPx() * 1.35f
        val radius = dotSize.toPx() / 2f
        upper.forEachIndexed { index, ch ->
            val glyph = DOT_GLYPHS[ch] ?: DOT_GLYPHS.getValue(' ')
            for (row in 0 until 7) {
                for (col in 0 until 5) {
                    if (glyph[row][col] == '#') {
                        drawCircle(
                            color = color,
                            radius = radius,
                            center = Offset(
                                (index * 6 + col) * step + radius,
                                row * step + radius,
                            ),
                        )
                    }
                }
            }
        }
    }
}

private val DOT_GLYPHS: Map<Char, List<String>> = mapOf(
    ' ' to listOf("     ", "     ", "     ", "     ", "     ", "     ", "     "),
    'A' to listOf(" ### ", "#   #", "#   #", "#####", "#   #", "#   #", "#   #"),
    'B' to listOf("#### ", "#   #", "#   #", "#### ", "#   #", "#   #", "#### "),
    'C' to listOf(" ####", "#    ", "#    ", "#    ", "#    ", "#    ", " ####"),
    'D' to listOf("#### ", "#   #", "#   #", "#   #", "#   #", "#   #", "#### "),
    'E' to listOf("#####", "#    ", "#    ", "#### ", "#    ", "#    ", "#####"),
    'F' to listOf("#####", "#    ", "#    ", "#### ", "#    ", "#    ", "#    "),
    'G' to listOf(" ####", "#    ", "#    ", "#  ##", "#   #", "#   #", " ### "),
    'H' to listOf("#   #", "#   #", "#   #", "#####", "#   #", "#   #", "#   #"),
    'I' to listOf(" ### ", "  #  ", "  #  ", "  #  ", "  #  ", "  #  ", " ### "),
    'J' to listOf("  ###", "    #", "    #", "    #", "    #", "#   #", " ### "),
    'K' to listOf("#   #", "#  # ", "# #  ", "##   ", "# #  ", "#  # ", "#   #"),
    'L' to listOf("#    ", "#    ", "#    ", "#    ", "#    ", "#    ", "#####"),
    'M' to listOf("#   #", "## ##", "# # #", "# # #", "#   #", "#   #", "#   #"),
    'N' to listOf("#   #", "##  #", "# # #", "#  ##", "#   #", "#   #", "#   #"),
    'O' to listOf(" ### ", "#   #", "#   #", "#   #", "#   #", "#   #", " ### "),
    'P' to listOf("#### ", "#   #", "#   #", "#### ", "#    ", "#    ", "#    "),
    'Q' to listOf(" ### ", "#   #", "#   #", "#   #", "# # #", "#  # ", " ## #"),
    'R' to listOf("#### ", "#   #", "#   #", "#### ", "# #  ", "#  # ", "#   #"),
    'S' to listOf(" ####", "#    ", "#    ", " ### ", "    #", "    #", "#### "),
    'T' to listOf("#####", "  #  ", "  #  ", "  #  ", "  #  ", "  #  ", "  #  "),
    'U' to listOf("#   #", "#   #", "#   #", "#   #", "#   #", "#   #", " ### "),
    'V' to listOf("#   #", "#   #", "#   #", "#   #", "#   #", " # # ", "  #  "),
    'W' to listOf("#   #", "#   #", "#   #", "# # #", "# # #", "## ##", "#   #"),
    'X' to listOf("#   #", " # # ", "  #  ", "  #  ", "  #  ", " # # ", "#   #"),
    'Y' to listOf("#   #", "#   #", " # # ", "  #  ", "  #  ", "  #  ", "  #  "),
    'Z' to listOf("#####", "    #", "   # ", "  #  ", " #   ", "#    ", "#####"),
    '0' to listOf(" ### ", "#  ##", "# # #", "##  #", "#   #", "#   #", " ### "),
    '1' to listOf("  #  ", " ##  ", "# #  ", "  #  ", "  #  ", "  #  ", " ### "),
    '2' to listOf(" ### ", "#   #", "    #", "   # ", "  #  ", " #   ", "#####"),
    '3' to listOf("#####", "   # ", "  #  ", "   # ", "    #", "#   #", " ### "),
    '4' to listOf("   # ", "  ## ", " # # ", "#  # ", "#####", "   # ", "   # "),
    '5' to listOf("#####", "#    ", "#### ", "    #", "    #", "#   #", " ### "),
    '6' to listOf("  #  ", " #   ", "#    ", "#### ", "#   #", "#   #", " ### "),
    '7' to listOf("#####", "    #", "   # ", "  #  ", "  #  ", "  #  ", "  #  "),
    '8' to listOf(" ### ", "#   #", "#   #", " ### ", "#   #", "#   #", " ### "),
    '9' to listOf(" ### ", "#   #", "#   #", " ####", "    #", "   # ", "  #  "),
    '-' to listOf("     ", "     ", "     ", "#####", "     ", "     ", "     "),
    '·' to listOf("     ", "     ", "     ", "  #  ", "     ", "     ", "     "),
)

/**
 * Dot's own mark: "DOT" in a 5x7 dot-matrix face, drawn as round
 * dots — the boot gesture reimagined, no Nintendo trademark.
 * [dotPx] is the dot diameter in pixels on the canvas; the mark
 * is 3 letters plus spacing, 17 dots wide, 7 dots tall.
 */
@Composable
fun DotMatrixMark(
    modifier: Modifier = Modifier,
    dotPx: Float = 14f,
    gapPx: Float = 6f,
    color: Color = DotSkin.TextOnSilver,
) {
    Canvas(modifier) {
        val step = dotPx + gapPx
        val w = 17 * step - gapPx
        val h = 7 * step - gapPx
        val ox = (size.width - w) / 2f
        val oy = (size.height - h) / 2f
        for (row in 0 until 7) {
            for (col in 0 until 17) {
                if (!DOT_MATRIX[row][col]) continue
                drawCircle(
                    color = color,
                    radius = dotPx / 2f,
                    center = Offset(
                        ox + col * step + dotPx / 2f,
                        oy + row * step + dotPx / 2f,
                    ),
                )
            }
        }
    }
}

/** 5x7 D, O, T with one blank column between letters (17 wide). */
private val DOT_MATRIX: Array<BooleanArray> = arrayOf(
    booleanArrayOf(
        true, true, true, true, false, false,
        false, true, true, true, false, false,
        true, true, true, true, true,
    ),
    booleanArrayOf(
        true, false, false, false, true, false,
        true, false, false, false, true, false,
        false, false, true, false, false,
    ),
    booleanArrayOf(
        true, false, false, false, true, false,
        true, false, false, false, true, false,
        false, false, true, false, false,
    ),
    booleanArrayOf(
        true, false, false, false, true, false,
        true, false, false, false, true, false,
        false, false, true, false, false,
    ),
    booleanArrayOf(
        true, false, false, false, true, false,
        true, false, false, false, true, false,
        false, false, true, false, false,
    ),
    booleanArrayOf(
        true, false, false, false, true, false,
        true, false, false, false, true, false,
        false, false, true, false, false,
    ),
    booleanArrayOf(
        true, true, true, true, false, false,
        false, true, true, true, false, false,
        false, false, true, false, false,
    ),
)
