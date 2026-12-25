package app.dot

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
// NOTE: awaitPointerEvent() is a member of the AwaitPointerEventScope
// receiver inside awaitEachGesture — it takes no import. Importing it
// from either gestures or ui.input.pointer fails the build.
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.TextUnit
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

// Copyright (c) 2026 Dot contributors. All rights reserved.
//
// Dot — the touch-controls layer (SHELL-SPEC §4).
//
// A full-screen layer over the player. Each control sits at its
// layout fraction (LayoutStore: centres as fractions of the full
// screen, sizes in dp), so a layout survives rotation and screen
// sizes, and a control may sit anywhere — including over the game.
// The layer itself takes no touches; only the controls do.
//
// D-pad ONLY: one cross, never a stick. The cross tracks every
// pointer on it at once (multi-pointer OR), the direction follows
// the §4.3 ratio rule (0.22 dead zone, 0.35 diagonal ratio), and a
// pointer that slides off the cross releases its direction. The
// mask clears the moment the direction goes empty; only the
// release haptic waits for lift-off.
//
// Opacity is the whole layout's: at 0 the controls are invisible
// AND non-interactive. Gamepad presses fire no haptics (SHELL-SPEC
// §5) — haptics come only from these touch controls.

/** The D-pad direction bits, for masking the shared input mask. */
private const val DIRS_MASK =
    Bridge.Input.UP or Bridge.Input.DOWN or Bridge.Input.LEFT or Bridge.Input.RIGHT

@Composable
fun OverlayControls(
    session: PlayerSession,
    layout: ControlLayout,
    haptics: HapticsEngine,
    ffVisible: Boolean,
    slowVisible: Boolean,
    rewindVisible: Boolean,
    /** The touch mask portion, owned by the player screen. */
    touchMask: Int,
    /** Fires when the touch mask portion changes; the player screen
     *  merges it with the gamepad mask before the session. */
    onTouchMaskChanged: (Int) -> Unit,
    rewindHolding: Boolean,
    onRewindStart: () -> Unit,
    onRewindEnd: () -> Unit,
    isForeground: Boolean,
    isPaused: Boolean,
    modifier: Modifier = Modifier,
) {
    // Each control owns its bits; the overlay merges them into the
    // touch mask portion and reports it up (the session's emu loop
    // is the single pusher to the core). The report fires only when
    // the mask actually changes (C10 #5).
    // Phase 1.8 D-pad stick fix: merge against the CURRENT mask
    // and report through the CURRENT callback. The controls'
    // pointerInput coroutines capture these lambdas once and do
    // not restart when they change, so reading the plain captured
    // touchMask made every release merge against a stale mask,
    // see "no change", and never report the clear.
    val touchMaskState = rememberUpdatedState(touchMask)
    val onTouchMaskChangedState = rememberUpdatedState(onTouchMaskChanged)
    fun updateBits(bits: Int, value: Int) {
        TouchMask.merge(touchMaskState.value, bits, value)
            ?.let { onTouchMaskChangedState.value(it) }
    }

    val inputEnabled = layout.opacity > 0
    val alpha = layout.opacity / 100f

    // Rewind hold loop: while the hold is live, the emu loop is
    // paused and this steps one snapshot back every 150 ms. A pause
    // cancels it, and so does the app backgrounding (GameScreen
    // clears rewindHolding on ON_PAUSE); an empty ring ends the
    // hold. The first step waits 50 ms so a frame already in flight
    // finishes before the first unserialise.
    LaunchedEffect(rewindHolding, isForeground) {
        if (!rewindHolding) return@LaunchedEffect
        delay(50)
        while (rewindHolding && session.isPaused() && isForeground) {
            if (!session.rewindStep()) break
            delay(150)
        }
    }

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val widthPx = with(density) { maxWidth.toPx() }
        val heightPx = with(density) { maxHeight.toPx() }
        fun place(spec: ControlSpec): IntOffset {
            val sizePx = spec.sizeDp * density.density
            return IntOffset(
                (spec.cx * widthPx - sizePx / 2f).roundToInt(),
                (spec.cy * heightPx - sizePx / 2f).roundToInt(),
            )
        }

        val dpadSpec = layout.controls.getValue("dpad")
        Box(Modifier.offset { place(dpadSpec) }) {
            DPadCross(
                spec = dpadSpec,
                haptics = haptics,
                onDirections = { dirs -> updateBits(DIRS_MASK, dirs) },
                enabled = inputEnabled,
                alpha = alpha,
                // While paused the highlight is forced to 0 in
                // composition, so it clears the moment the pause
                // overlay appears instead of waiting on the
                // pointer-input restart (§4.1).
                highlightDirs = if (isPaused) 0 else null,
            )
        }

        val aSpec = layout.controls.getValue("a")
        Box(Modifier.offset { place(aSpec) }) {
            RoundControlButton(
                label = "A",
                spec = aSpec,
                alpha = alpha,
                enabled = inputEnabled,
                onHold = { down ->
                    if (down) haptics.pressClick()
                    updateBits(Bridge.Input.A, if (down) Bridge.Input.A else 0)
                },
            )
        }

        val bSpec = layout.controls.getValue("b")
        Box(Modifier.offset { place(bSpec) }) {
            RoundControlButton(
                label = "B",
                spec = bSpec,
                alpha = alpha,
                enabled = inputEnabled,
                onHold = { down ->
                    if (down) haptics.pressClick()
                    updateBits(Bridge.Input.B, if (down) Bridge.Input.B else 0)
                },
            )
        }

        val startSpec = layout.controls.getValue("start")
        Box(Modifier.offset { place(startSpec) }) {
            PillControlButton(
                label = "START",
                spec = startSpec,
                alpha = alpha,
                enabled = inputEnabled,
                onHold = { down ->
                    if (down) haptics.lightClick()
                    updateBits(
                        Bridge.Input.START,
                        if (down) Bridge.Input.START else 0,
                    )
                },
            )
        }

        val selectSpec = layout.controls.getValue("select")
        Box(Modifier.offset { place(selectSpec) }) {
            PillControlButton(
                label = "SELECT",
                spec = selectSpec,
                alpha = alpha,
                enabled = inputEnabled,
                onHold = { down ->
                    if (down) haptics.lightClick()
                    updateBits(
                        Bridge.Input.SELECT,
                        if (down) Bridge.Input.SELECT else 0,
                    )
                },
            )
        }

        if (ffVisible) {
            val ffSpec = layout.controls.getValue("ff")
            Box(Modifier.offset { place(ffSpec) }) {
                RoundControlButton(
                    label = "FF",
                    spec = ffSpec,
                    alpha = alpha,
                    enabled = inputEnabled,
                    labelSize = 14.sp,
                    utility = true,
                    onHold = { down ->
                        if (down) haptics.utilityClick()
                        else haptics.utilityReleaseTick()
                        session.ffHeld = down
                    },
                )
            }
        }

        if (slowVisible) {
            val slowSpec = layout.controls.getValue("slow")
            Box(Modifier.offset { place(slowSpec) }) {
                var slowOn by remember { mutableStateOf(session.slowOn) }
                RoundControlButton(
                    label = "½×",
                    spec = slowSpec,
                    alpha = alpha,
                    enabled = inputEnabled,
                    labelSize = 14.sp,
                    utility = true,
                    active = slowOn,
                    onHold = { down ->
                        // A toggle, not a hold: the press flips it.
                        if (down) {
                            slowOn = !slowOn
                            session.slowOn = slowOn
                            haptics.toggleClick()
                        }
                    },
                )
            }
        }

        if (rewindVisible) {
            val rwSpec = layout.controls.getValue("rw")
            Box(Modifier.offset { place(rwSpec) }) {
                RoundControlButton(
                    label = "RW",
                    spec = rwSpec,
                    alpha = alpha,
                    enabled = inputEnabled,
                    labelSize = 14.sp,
                    utility = true,
                    active = rewindHolding,
                    onHold = { down ->
                        if (down) {
                            haptics.utilityClick()
                            onRewindStart()
                        } else {
                            haptics.utilityReleaseTick()
                            onRewindEnd()
                        }
                    },
                )
            }
        }
    }
}

// -- the single-cross D-pad ------------------------------------------

@Composable
internal fun DPadCross(
    spec: ControlSpec,
    haptics: HapticsEngine,
    onDirections: (Int) -> Unit,
    enabled: Boolean,
    alpha: Float,
    /** When non-null, the highlight is forced to this mask instead
     *  of the live gesture state (the pause overlay forces 0). */
    highlightDirs: Int? = null,
) {
    var activeDirs by remember { mutableIntStateOf(0) }
    val onDirectionsState = rememberUpdatedState(onDirections)
    val hapticsState = rememberUpdatedState(haptics)
    val density = LocalDensity.current
    val sizePx = with(density) { spec.sizeDp.dp.toPx() }
    val half = sizePx / 2f
    val hysteresisPx = with(density) { 8.dp.toPx() }
    Box(
        modifier = Modifier
            .size(spec.sizeDp.dp)
            .alpha(alpha)
            .pointerInput(enabled, sizePx) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val pointers = LinkedHashMap<PointerId, Offset>()
                    val first = awaitFirstDown()
                    pointers[first.id] = first.position
                    var lastDirs = mergedDirs(pointers, half)
                    if (lastDirs != 0) {
                        onDirectionsState.value(lastDirs)
                        activeDirs = lastDirs
                        hapticsState.value.directionTick(0, lastDirs)
                    }
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            for (change in event.changes) {
                                if (!change.pressed) {
                                    pointers.remove(change.id)
                                } else {
                                    // Slide-off release: a pointer
                                    // that leaves the cross (plus
                                    // 8 dp of hysteresis) stops
                                    // counting, without lifting.
                                    val off = change.position - Offset(half, half)
                                    if (abs(off.x) > half + hysteresisPx ||
                                        abs(off.y) > half + hysteresisPx
                                    ) {
                                        pointers.remove(change.id)
                                    } else {
                                        pointers[change.id] = change.position
                                    }
                                }
                            }
                            val dirs = mergedDirs(pointers, half)
                            if (dirs != lastDirs) {
                                onDirectionsState.value(dirs)
                                activeDirs = dirs
                                if (dirs != 0) {
                                    hapticsState.value.directionTick(lastDirs, dirs)
                                }
                                lastDirs = dirs
                            }
                            // The gesture ends when no pointer is
                            // left on the cross — not when one event
                            // happens to list no pressed change (a
                            // move event may only carry the other
                            // finger while this one still holds).
                            if (pointers.isEmpty()) break
                        }
                    } finally {
                        // Lift-off: the mask clears here, and the
                        // release haptic fires once, here — never on
                        // a slide back to neutral while still held.
                        pointers.clear()
                        if (lastDirs != 0) onDirectionsState.value(0)
                        activeDirs = 0
                        hapticsState.value.releaseTick()
                    }
                }
            },
    ) {
        CrossCanvas(
            activeDirs = highlightDirs ?: activeDirs,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

private fun mergedDirs(pointers: Map<PointerId, Offset>, half: Float): Int {
    var mask = 0
    for (pos in pointers.values) {
        mask = mask or DpadMath.directionMask(pos.x - half, pos.y - half, half)
    }
    return mask
}

/** The cross itself (§4.1): a silver well with a charcoal cross —
 *  the DMG's own D-pad, dark on the silver faceplate; a held arm
 *  brightens to near-white. */
@Composable
private fun CrossCanvas(activeDirs: Int, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val s = size.minDimension
        val arm = s * 0.36f
        val r = s * 0.10f
        val armRest = DotSkin.CharcoalDeep
        val armLit = DotSkin.SilverBright
        fun armBrush(bit: Int): Brush =
            if (activeDirs and bit != 0) {
                Brush.verticalGradient(
                    listOf(Color.White, armLit, DotSkin.Silver),
                )
            } else {
                // Molded charcoal plastic, light from top-left.
                Brush.verticalGradient(
                    listOf(Color(0xFF3A3A3A), armRest, Color(0xFF101010)),
                )
            }
        val corner = androidx.compose.ui.geometry.CornerRadius(r * 2f, r * 2f)
        // Ambient occlusion where the well meets the faceplate.
        drawRoundRect(
            color = Color.Black.copy(alpha = 0.18f),
            topLeft = Offset(0f, s * 0.012f),
            size = Size(s, s),
            cornerRadius = corner,
        )
        // The molded well: recessed, shadowed at the top inner
        // wall, catching light on the bottom inner wall.
        drawRoundRect(
            brush = Brush.verticalGradient(
                listOf(
                    Color(0xFFA8A8A8),
                    DotSkin.FaceplateShade,
                    Color(0xFFCFCFCF),
                ),
            ),
            topLeft = Offset.Zero,
            size = Size(s, s),
            cornerRadius = corner,
        )
        drawRoundRect(
            color = Color.Black.copy(alpha = 0.16f),
            topLeft = Offset(s * 0.008f, s * 0.008f),
            size = Size(s * 0.984f, s * 0.984f),
            cornerRadius = corner,
            style = Stroke(width = s * 0.016f),
        )
        drawRoundRect(
            color = Color.White.copy(alpha = 0.35f),
            topLeft = Offset(s * 0.008f, s * 0.020f),
            size = Size(s * 0.984f, s * 0.984f),
            cornerRadius = corner,
            style = Stroke(width = s * 0.008f),
        )
        // Contact shadow of the cross on the well floor.
        val shadow = Color.Black.copy(alpha = 0.28f)
        drawRoundRect(
            color = shadow,
            topLeft = Offset((s - arm) / 2f, s * 0.014f),
            size = Size(arm, s),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r),
        )
        drawRoundRect(
            color = shadow,
            topLeft = Offset(0f, (s - arm) / 2f + s * 0.014f),
            size = Size(s, arm),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r),
        )
        // Centre square.
        drawRoundRect(
            brush = Brush.verticalGradient(
                listOf(Color(0xFF3A3A3A), armRest, Color(0xFF101010)),
            ),
            topLeft = Offset((s - arm) / 2f, (s - arm) / 2f),
            size = Size(arm, arm),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r),
        )
        // Up / down arms.
        drawRoundRect(
            brush = armBrush(Bridge.Input.UP),
            topLeft = Offset((s - arm) / 2f, 0f),
            size = Size(arm, (s - arm) / 2f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r),
        )
        drawRoundRect(
            brush = armBrush(Bridge.Input.DOWN),
            topLeft = Offset((s - arm) / 2f, (s + arm) / 2f),
            size = Size(arm, (s - arm) / 2f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r),
        )
        // Left / right arms.
        drawRoundRect(
            brush = armBrush(Bridge.Input.LEFT),
            topLeft = Offset(0f, (s - arm) / 2f),
            size = Size((s - arm) / 2f, arm),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r),
        )
        drawRoundRect(
            brush = armBrush(Bridge.Input.RIGHT),
            topLeft = Offset((s + arm) / 2f, (s - arm) / 2f),
            size = Size((s - arm) / 2f, arm),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(r, r),
        )
        // Direction triangles, one at the end of each arm —
        // charcoal on the silver well.
        val tri = s * 0.10f
        val cx = s / 2f
        fun triangle(tip: Offset, left: Offset, right: Offset) {
            drawPath(
                path = Path().apply {
                    moveTo(tip.x, tip.y)
                    lineTo(left.x, left.y)
                    lineTo(right.x, right.y)
                    close()
                },
                color = DotSkin.CharcoalDeep,
            )
        }
        val upY = s * 0.07f
        triangle(
            Offset(cx, upY),
            Offset(cx - tri, upY + tri * 1.4f),
            Offset(cx + tri, upY + tri * 1.4f),
        )
        val downY = s * 0.93f
        triangle(
            Offset(cx, downY),
            Offset(cx - tri, downY - tri * 1.4f),
            Offset(cx + tri, downY - tri * 1.4f),
        )
        val leftX = s * 0.07f
        triangle(
            Offset(leftX, cx),
            Offset(leftX + tri * 1.4f, cx - tri),
            Offset(leftX + tri * 1.4f, cx + tri),
        )
        val rightX = s * 0.93f
        triangle(
            Offset(rightX, cx),
            Offset(rightX - tri * 1.4f, cx - tri),
            Offset(rightX - tri * 1.4f, cx + tri),
        )
        // Centre pivot dimple, molded into the cross.
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(Color(0xFF0C0C0C), Color(0xFF2E2E2E)),
                center = Offset(cx - s * 0.012f, cx - s * 0.012f),
                radius = s * 0.055f,
            ),
            radius = s * 0.042f,
            center = Offset(cx, cx),
        )
        drawArc(
            color = Color.White.copy(alpha = 0.28f),
            startAngle = 20f,
            sweepAngle = 130f,
            useCenter = false,
            topLeft = Offset(cx - s * 0.042f, cx - s * 0.042f),
            size = Size(s * 0.084f, s * 0.084f),
            style = Stroke(width = s * 0.006f),
        )
    }
}

// -- round / pill control buttons ------------------------------------

@Composable
internal fun RoundControlButton(
    label: String,
    spec: ControlSpec,
    alpha: Float,
    enabled: Boolean,
    labelSize: TextUnit = 22.sp,
    active: Boolean = false,
    /** FF / 0.5x / RW render as muted steel-dark circles (§4.1). */
    utility: Boolean = false,
    onHold: (Boolean) -> Unit,
) {
    var pressed by remember { mutableStateOf(false) }
    // Silver fill when pressed or active, charcoal otherwise;
    // utility (FF / 0.5x / RW) renders as a muted steel-dark
    // circle (§4.1). The label is dark on silver, white on
    // charcoal.
    val silver = DotSkin.Silver
    val lit = pressed || active
    Box(
        modifier = Modifier
            .size(spec.sizeDp.dp)
            .alpha(alpha)
            .holdButton(
                enabled = enabled,
                onDown = { pressed = true; onHold(true) },
                onUp = { pressed = false; onHold(false) },
            ),
        contentAlignment = Alignment.Center,
    ) {
        // Molded hardware (Phase 1.9): a recessed circular well
        // in the faceplate, the button cap sitting in it with
        // contact shadow, light catching its top-left edge.
        // Touch target unchanged — the well is visual only.
        Canvas(Modifier.fillMaxSize()) {
            val c = Offset(size.width / 2f, size.height / 2f)
            val wellR = size.minDimension / 2f
            val capR = wellR * if (lit) 0.90f else 0.92f
            // Well floor, shadowed at the top inner wall.
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color(0xFFB4B4B4),
                        Color(0xFF9E9E9E),
                    ),
                    center = c + Offset(0f, wellR * 0.25f),
                    radius = wellR * 1.15f,
                ),
                radius = wellR,
                center = c,
            )
            drawArc(
                color = Color.Black.copy(alpha = 0.22f),
                startAngle = 180f,
                sweepAngle = 180f,
                useCenter = false,
                topLeft = c - Offset(wellR * 0.97f, wellR * 0.97f),
                size = Size(wellR * 1.94f, wellR * 1.94f),
                style = Stroke(width = wellR * 0.06f),
            )
            drawArc(
                color = Color.White.copy(alpha = 0.40f),
                startAngle = 15f,
                sweepAngle = 150f,
                useCenter = false,
                topLeft = c - Offset(wellR * 0.97f, wellR * 0.97f),
                size = Size(wellR * 1.94f, wellR * 1.94f),
                style = Stroke(width = wellR * 0.045f),
            )
            // Contact shadow under the cap.
            drawCircle(
                color = Color.Black.copy(alpha = 0.30f),
                radius = capR,
                center = c + Offset(0f, wellR * 0.045f),
            )
            // The cap: matte molded plastic, one light top-left.
            drawCircle(
                brush = Brush.radialGradient(
                    colors = when {
                        lit -> listOf(
                            Color.White, silver, Color(0xFF9A9A9A),
                        )
                        utility -> listOf(
                            Color(0xFF555555),
                            Color(0xFF3A3A3A),
                            Color(0xFF222222),
                        )
                        else -> listOf(
                            Color(0xFF4A4A4A),
                            DotSkin.ControlDark,
                            Color(0xFF141414),
                        )
                    },
                    center = c + Offset(-capR * 0.38f, -capR * 0.42f),
                    radius = capR * 1.55f,
                ),
                radius = capR,
                center = c,
            )
            // A/B silver ring, kept from the 1.8 skin.
            if (!utility && !lit) {
                drawCircle(
                    color = silver.copy(alpha = 0.7f),
                    radius = capR * 0.985f,
                    center = c,
                    style = Stroke(width = 1.5.dp.toPx()),
                )
            }
            // Soft edge highlight where the cap curves away.
            drawArc(
                color = Color.White.copy(alpha = if (lit) 0.5f else 0.30f),
                startAngle = 160f,
                sweepAngle = 150f,
                useCenter = false,
                topLeft = c - Offset(capR * 0.96f, capR * 0.96f),
                size = Size(capR * 1.92f, capR * 1.92f),
                style = Stroke(width = capR * 0.05f),
            )
        }
        Text(
            label,
            color = if (pressed || active) DotSkin.TextOnSilver else Color.White,
            fontSize = labelSize,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
internal fun PillControlButton(
    label: String,
    spec: ControlSpec,
    alpha: Float,
    enabled: Boolean,
    onHold: (Boolean) -> Unit,
) {
    var pressed by remember { mutableStateOf(false) }
    // The placement square is spec.sizeDp on a side, and the pill
    // is centred on it, so its centre lands exactly on the layout
    // fraction. The square is only the anchor: the pill's width
    // grows to fit the label (min the placement size), measured
    // against the overlay's own constraints — a plain Box would cap
    // the pill at the square's width, and the old fixed 64 dp pill
    // with 20 dp of horizontal padding left 24 dp for a 13 sp
    // label, so START / SELECT wrapped and clipped into unreadable
    // fragments ("CT" / "CEI" on device, Phase 1.2). A wider pill
    // overflows the square equally on both sides, centre unchanged.
    // (No size modifier on the Layout: it must see the overlay's
    // constraints, and it reports the square as its own size.)
    Layout(
        content = {
            Box(
                modifier = Modifier
                    .height((spec.sizeDp / 2).dp)
                    .widthIn(min = spec.sizeDp.dp)
                    .alpha(alpha)
                    .clip(RoundedCornerShape(12.dp))
                    .background(
                        if (pressed) {
                            Brush.verticalGradient(
                                listOf(
                                    Color.White,
                                    DotSkin.Silver,
                                    Color(0xFF9A9A9A),
                                ),
                            )
                        } else {
                            Brush.verticalGradient(
                                listOf(
                                    Color(0xFF454545),
                                    DotSkin.ControlDark,
                                    Color(0xFF161616),
                                ),
                            )
                        },
                    )
                    .border(
                        1.dp,
                        Color.Black.copy(alpha = 0.35f),
                        RoundedCornerShape(12.dp),
                    )
                    .holdButton(
                        enabled = enabled,
                        onDown = { pressed = true; onHold(true) },
                        onUp = { pressed = false; onHold(false) },
                    )
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                // Label in muted silver-grey; pressed is silver with a
                // dark label (§4.1). Single line, never wrapped: the
                // pill is wide enough to hold it whole.
                Text(
                    label,
                    color = if (pressed) DotSkin.TextOnSilver else DotSkin.TextMuted,
                    fontSize = 13.sp,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        },
    ) { measurables, constraints ->
        // Measure the pill against the overlay's width, not the
        // square's: it may grow wider than the square.
        val pill = measurables.first().measure(
            constraints.copy(minWidth = 0, minHeight = 0),
        )
        val squarePx = with(density) { spec.sizeDp.dp.roundToPx() }
        layout(squarePx, squarePx) {
            pill.place(
                x = (squarePx - pill.width) / 2,
                y = (squarePx - pill.height) / 2,
            )
        }
    }
}

/**
 * Press-and-hold input (C10 #2, #3). Each button tracks its own
 * down pointer's id and releases when it lifts OR its position
 * exits the button bounds, past 8 dp of hysteresis — a finger
 * sliding off no longer stays held forever. The `finally` is
 * load-bearing: without it a gesture cancelled mid-press (e.g. a
 * pointer-input restart on pause) leaves the button stuck down.
 * The down itself is inside the try, so a restart with no finger
 * down fires nothing.
 */
@Composable
fun Modifier.holdButton(
    enabled: Boolean = true,
    onDown: () -> Unit,
    onUp: () -> Unit,
): Modifier {
    // Current callbacks, not the ones captured when the gesture
    // coroutine launched (Phase 1.8 stick fix — same stale-capture
    // bug as the D-pad, shared by A/B and Start/Select).
    val onDownState = rememberUpdatedState(onDown)
    val onUpState = rememberUpdatedState(onUp)
    return pointerInput(enabled) {
        if (!enabled) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown()
            val id = down.id
            try {
                onDownState.value()
                while (true) {
                    val event = awaitPointerEvent()
                    // Only the tracked pointer decides: an event
                    // carrying only the other finger must not end
                    // this hold.
                    val change = event.changes.firstOrNull { it.id == id }
                    if (change != null) {
                        if (!change.pressed) break
                        val hyst = 8.dp.toPx()
                        val pos = change.position
                        if (pos.x < -hyst || pos.x > size.width + hyst ||
                            pos.y < -hyst || pos.y > size.height + hyst
                        ) {
                            break
                        }
                    }
                }
            } finally {
                onUpState.value()
            }
        }
    }
}
