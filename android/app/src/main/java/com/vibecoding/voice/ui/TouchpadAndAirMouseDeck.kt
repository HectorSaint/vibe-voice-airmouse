package com.vibecoding.voice.ui

import android.os.SystemClock
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vibecoding.voice.model.CenterDeckMode
import com.vibecoding.voice.model.MouseButtonAction
import com.vibecoding.voice.util.PointerAcceleration
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot

@Composable
fun CompactVoiceAndModeHeader(
    canTalk: Boolean,
    recording: Boolean,
    elapsedMs: Long,
    waveformLevels: List<Float>,
    deckMode: CenterDeckMode,
    gyroAvailable: Boolean,
    onToggleTalk: () -> Unit,
    onSelectDeckMode: (CenterDeckMode) -> Unit,
    modifier: Modifier = Modifier
) {
    val pillBg by animateColorAsState(
        targetValue = if (recording) Color(0xFF7F1D1D) else Color(0xFF162238),
        animationSpec = tween(180),
        label = "voicePillBg"
    )
    val pillBorder by animateColorAsState(
        targetValue = if (recording) VibeColors.CoralBright else Color(0xFF3B82F6).copy(alpha = 0.45f),
        animationSpec = tween(180),
        label = "voicePillBorder"
    )

    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Compact Live Sonic Capsule (tappable to start/stop talk alongside Vol- hardware button)
        Row(
            modifier = Modifier
                .weight(1f)
                .height(38.dp)
                .alpha(if (canTalk) 1f else 0.42f)
                .clip(RoundedCornerShape(999.dp))
                .background(pillBg)
                .border(1.dp, pillBorder, RoundedCornerShape(999.dp))
                .clickable(enabled = canTalk) { onToggleTalk() }
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(if (recording) VibeColors.CoralBright else VibeColors.SapphireBright)
            )
            if (recording) {
                Text(
                    text = formatShortTimer(elapsedMs),
                    style = TextStyle(
                        color = Color.White,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Bold,
                        fontFeatureSettings = "tnum"
                    )
                )
                MiniInlineWaveform(
                    levels = waveformLevels.takeLast(12),
                    modifier = Modifier
                        .weight(1f)
                        .height(16.dp)
                )
            } else {
                Text(
                    text = "轻点或按音量-说话",
                    color = Color(0xFFBFDBFE),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
            }
        }

        // 3-Way Deck Mode Switcher (触控板 | 飞鼠 | 大球)
        Row(
            modifier = Modifier
                .height(38.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(VibeColors.GlassSurface)
                .border(1.dp, VibeColors.HairlineBorder, RoundedCornerShape(999.dp))
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val modes = buildList {
                add(CenterDeckMode.TOUCHPAD to "触控板")
                if (gyroAvailable) add(CenterDeckMode.AIR_MOUSE to "飞鼠")
                add(CenterDeckMode.VOICE_ORB to "大球")
            }
            modes.forEach { (m, label) ->
                val active = deckMode == m
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (active) Color(0xFF28354D) else Color.Transparent)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { onSelectDeckMode(m) }
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        color = if (active) VibeColors.TextPrimary else VibeColors.TextSecondary,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
private fun MiniInlineWaveform(
    levels: List<Float>,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val n = levels.size.coerceAtLeast(1)
        val gap = 2.5.dp.toPx()
        val bw = ((size.width - gap * (n - 1)) / n).coerceAtLeast(2.dp.toPx())
        val cy = size.height / 2f
        for (i in 0 until n) {
            val amp = levels[i].coerceIn(0.15f, 1f)
            val bh = (amp * size.height).coerceAtLeast(3.dp.toPx())
            val x = i * (bw + gap)
            drawRoundRect(
                color = Color(0xFFFECDD3),
                topLeft = Offset(x, cy - bh / 2f),
                size = Size(bw, bh),
                cornerRadius = CornerRadius(bw / 2f, bw / 2f)
            )
        }
    }
}

/**
 * Scheme A + KDE Connect gestures:
 *  - 1-finger glide: Non-linear accelerated cursor movement
 *  - 1-finger tap: Left click (0ms delay)
 *  - Double-tap & hold/slide 2nd tap: One-thumb drag (ldown -> drag -> lup)
 *  - Stationary hold (380ms) or 2-finger tap: Right click
 *  - 2-finger pan OR dedicated right-edge knurled strip: Pixel-smooth scrolling + haptic ticks
 */
@Composable
fun GlassTouchpadDeck(
    enabled: Boolean,
    onMouseMove: (dx: Float, dy: Float) -> Unit,
    onMouseScroll: (dx: Int, dy: Int) -> Unit,
    onMouseButton: (MouseButtonAction) -> Unit,
    onTapHaptic: () -> Unit,
    onHeavyHaptic: () -> Unit,
    onScrollTickHaptic: () -> Unit,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    val curEnabled by rememberUpdatedState(enabled)
    val curMove by rememberUpdatedState(onMouseMove)
    val curScroll by rememberUpdatedState(onMouseScroll)
    val curBtn by rememberUpdatedState(onMouseButton)
    val curTapHaptic by rememberUpdatedState(onTapHaptic)
    val curHeavyHaptic by rememberUpdatedState(onHeavyHaptic)
    val curScrollHaptic by rememberUpdatedState(onScrollTickHaptic)

    var touchRipplePos by remember { mutableStateOf<Offset?>(null) }
    var draggingLocked by remember { mutableStateOf(false) }
    var scrollPhasePx by remember { mutableFloatStateOf(0f) }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.38f)
            .clip(RoundedCornerShape(22.dp))
            .background(
                Brush.verticalGradient(
                    listOf(Color(0xFF0E1424), Color(0xFF090D18))
                )
            )
            .border(
                width = 1.dp,
                brush = Brush.verticalGradient(
                    listOf(
                        if (draggingLocked) VibeColors.SapphireBright.copy(alpha = 0.8f) else VibeColors.SpecularTop,
                        VibeColors.SpecularBottom
                    )
                ),
                shape = RoundedCornerShape(22.dp)
            )
    ) {
        // ─── Main Multi-Gesture Trackpad Surface ───
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .pointerInput(Unit) {
                    val slopPx = with(density) { 2.4.dp.toPx() }
                    val dpPerPx = 1f / density.density
                    var lastSingleTapUpMs = 0L
                    var lastRippleUiMs = 0L

                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (!curEnabled) return@awaitEachGesture
                        down.consume()

                        val downMs = SystemClock.uptimeMillis()
                        val isSecondTapCandidate = (downMs - lastSingleTapUpMs) <= 290L

                        var lastPos = down.position
                        var lastMoveMs = downMs
                        var totalTravelPx = 0f
                        var movedBeyondSlop = false
                        var twoFingerMode = false
                        var maxPointersSeen = 1
                        var rightClickFired = false
                        var isDragging = false

                        touchRipplePos = down.position

                        var longPressJob: Job? = scope.launch {
                            if (isSecondTapCandidate) {
                                // Holding 2nd tap engages one-thumb drag!
                                delay(160L)
                                if (isActive && !twoFingerMode && !isDragging) {
                                    isDragging = true
                                    draggingLocked = true
                                    curTapHaptic()
                                    curBtn(MouseButtonAction.LEFT_DOWN)
                                }
                            } else {
                                // Stationary hold -> Right Click!
                                delay(390L)
                                if (isActive && !movedBeyondSlop && !twoFingerMode && !isDragging) {
                                    rightClickFired = true
                                    curHeavyHaptic()
                                    curBtn(MouseButtonAction.RIGHT_CLICK)
                                }
                            }
                        }

                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val pressedChanges = event.changes.filter { it.pressed }
                                if (pressedChanges.isEmpty()) break

                                if (pressedChanges.size >= 2) {
                                    twoFingerMode = true
                                    if (pressedChanges.size > maxPointersSeen) {
                                        maxPointersSeen = pressedChanges.size
                                    }
                                    longPressJob?.cancel()
                                    // Two-finger centroid pan -> smooth scroll
                                    val curCentroid = Offset(
                                        pressedChanges.map { it.position.x }.average().toFloat(),
                                        pressedChanges.map { it.position.y }.average().toFloat()
                                    )
                                    val prevCentroid = Offset(
                                        pressedChanges.map { it.previousPosition.x }.average().toFloat(),
                                        pressedChanges.map { it.previousPosition.y }.average().toFloat()
                                    )
                                    val sdx = ((curCentroid.x - prevCentroid.x) * dpPerPx * 1.8f).toInt()
                                    val sdy = ((curCentroid.y - prevCentroid.y) * dpPerPx * 1.8f).toInt()
                                    if (abs(sdx) > 0 || abs(sdy) > 0) {
                                        movedBeyondSlop = true
                                        curScroll(sdx, sdy)
                                    }
                                    pressedChanges.forEach { it.consume() }
                                    continue
                                }

                                if (twoFingerMode) {
                                    pressedChanges.forEach { it.consume() }
                                    continue
                                }

                                val c = pressedChanges.first()
                                val nowMs = SystemClock.uptimeMillis()
                                val rawDxPx = c.position.x - lastPos.x
                                val rawDyPx = c.position.y - lastPos.y
                                val stepDist = hypot(rawDxPx, rawDyPx)
                                totalTravelPx += stepDist

                                if (!movedBeyondSlop && totalTravelPx >= slopPx) {
                                    movedBeyondSlop = true
                                    longPressJob?.cancel()
                                    if (isSecondTapCandidate && !isDragging) {
                                        // Double-tap + immediate slide -> engage one-thumb drag!
                                        isDragging = true
                                        draggingLocked = true
                                        curTapHaptic()
                                        curBtn(MouseButtonAction.LEFT_DOWN)
                                    }
                                }

                                if (movedBeyondSlop && !rightClickFired) {
                                    val dt = (nowMs - lastMoveMs).coerceAtLeast(4L)
                                    val (accDx, accDy) = PointerAcceleration.accelerateTouchDelta(
                                        dxDp = rawDxPx * dpPerPx,
                                        dyDp = rawDyPx * dpPerPx,
                                        dtMs = dt
                                    )
                                    curMove(accDx, accDy)
                                }

                                lastPos = c.position
                                lastMoveMs = nowMs
                                if (nowMs - lastRippleUiMs >= 16L) {
                                    lastRippleUiMs = nowMs
                                    touchRipplePos = c.position
                                }
                                c.consume()
                            }
                        } finally {
                            longPressJob?.cancel()
                            touchRipplePos = null
                            if (isDragging) {
                                draggingLocked = false
                                curBtn(MouseButtonAction.LEFT_UP)
                            }
                        }

                        val upMs = SystemClock.uptimeMillis()
                        val elapsed = upMs - downMs
                        if (isDragging || rightClickFired) return@awaitEachGesture

                        if (twoFingerMode && maxPointersSeen == 2 && !movedBeyondSlop && elapsed < 260L) {
                            curHeavyHaptic()
                            curBtn(MouseButtonAction.RIGHT_CLICK)
                        } else if (!twoFingerMode && !movedBeyondSlop && elapsed < 250L) {
                            curTapHaptic()
                            curBtn(MouseButtonAction.LEFT_CLICK)
                            lastSingleTapUpMs = if (isSecondTapCandidate) 0L else upMs
                        }
                    }
                }
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                // Subtle precision dot-matrix grid
                val step = 26.dp.toPx()
                var y = step
                while (y < size.height - step * 0.6f) {
                    var x = step
                    while (x < size.width - step * 0.6f) {
                        drawCircle(
                            color = Color.White.copy(alpha = 0.055f),
                            radius = 1.1.dp.toPx(),
                            center = Offset(x, y)
                        )
                        x += step
                    }
                    y += step
                }

                // Glowing radial halo under active thumb contact
                touchRipplePos?.let { pos ->
                    val glowColor = if (draggingLocked) VibeColors.CoralBright else VibeColors.SapphireBright
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                glowColor.copy(alpha = 0.30f),
                                glowColor.copy(alpha = 0.06f),
                                Color.Transparent
                            ),
                            center = pos,
                            radius = 58.dp.toPx()
                        ),
                        radius = 58.dp.toPx(),
                        center = pos
                    )
                    drawCircle(
                        color = glowColor.copy(alpha = 0.65f),
                        radius = 12.dp.toPx(),
                        center = pos,
                        style = Stroke(width = 1.5.dp.toPx())
                    )
                }
            }

            // Subtle corner watermark hint
            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) {
                Text(
                    text = if (draggingLocked) "拖拽中 · 松手释放" else "单指滑光标 · 轻点左键 · 双击按住拖拽 · 长按右键",
                    color = if (draggingLocked) VibeColors.SapphireBright else VibeColors.TextMuted.copy(alpha = 0.72f),
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        // ─── Right-Edge Knurled Thumb Scroll Wheel Strip ───
        EdgeScrollWheelStrip(
            enabled = enabled,
            scrollPhasePx = scrollPhasePx,
            onScrollDelta = { dyPx ->
                scrollPhasePx = (scrollPhasePx + dyPx) % 1000f
                val scrollUnits = (dyPx / density.density * 1.95f).toInt()
                if (scrollUnits != 0) {
                    // Natural trackpad direction: finger up (-dy) scrolls content down (-scroll)
                    curScroll(0, scrollUnits)
                }
            },
            onDetentTick = curScrollHaptic
        )
    }
}

/**
 * Scheme B: 100Hz Hardware Gyroscope Air-Mouse Deck with Thumb-Touch Clutch & Lock toggle!
 */
@Composable
fun GyroAirMouseDeck(
    enabled: Boolean,
    tiltX: Float,
    tiltY: Float,
    onEngageGyro: (Boolean) -> Unit,
    onMouseScroll: (dx: Int, dy: Int) -> Unit,
    onMouseButton: (MouseButtonAction) -> Unit,
    onTapHaptic: () -> Unit,
    onHeavyHaptic: () -> Unit,
    onScrollTickHaptic: () -> Unit,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current
    val curEnabled by rememberUpdatedState(enabled)
    val curEngage by rememberUpdatedState(onEngageGyro)
    val curBtn by rememberUpdatedState(onMouseButton)
    val curTapHaptic by rememberUpdatedState(onTapHaptic)
    val curHeavyHaptic by rememberUpdatedState(onHeavyHaptic)

    var gyroLockedAlwaysOn by remember { mutableStateOf(false) }
    var clutchPressed by remember { mutableStateOf(false) }
    var dragButtonHeld by remember { mutableStateOf(false) }
    var scrollPhasePx by remember { mutableFloatStateOf(0f) }

    val gyroActive = enabled && (gyroLockedAlwaysOn || clutchPressed || dragButtonHeld)

    DisposableEffect(gyroActive) {
        curEngage(gyroActive)
        onDispose {
            curEngage(false)
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.38f),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Laser Clutch Pad + Right Scroll Strip
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(22.dp))
                .background(
                    Brush.verticalGradient(
                        listOf(Color(0xFF0E1628), Color(0xFF080C17))
                    )
                )
                .border(
                    width = 1.dp,
                    color = if (gyroActive) VibeColors.CyanGlow.copy(alpha = 0.55f) else VibeColors.HairlineBorder,
                    shape = RoundedCornerShape(22.dp)
                )
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            if (!curEnabled) return@awaitEachGesture
                            down.consume()
                            val t0 = SystemClock.uptimeMillis()
                            clutchPressed = true
                            curTapHaptic()

                            var maxMove = 0f
                            try {
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    val pressed = ev.changes.filter { it.pressed }
                                    if (pressed.isEmpty()) break
                                    val c = pressed.first()
                                    val d = hypot(c.position.x - down.position.x, c.position.y - down.position.y)
                                    if (d > maxMove) maxMove = d
                                    c.consume()
                                }
                            } finally {
                                clutchPressed = false
                            }

                            val dur = SystemClock.uptimeMillis() - t0
                            if (dur < 220L && maxMove < with(density) { 10.dp.toPx() }) {
                                curBtn(MouseButtonAction.LEFT_CLICK)
                            }
                        }
                    }
            ) {
                // Live Gyro Laser Reticle Canvas
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val cx = size.width / 2f
                    val cy = size.height / 2f
                    val r1 = size.minDimension * 0.22f
                    val r2 = size.minDimension * 0.38f

                    drawCircle(
                        color = Color.White.copy(alpha = 0.06f),
                        radius = r2,
                        center = Offset(cx, cy),
                        style = Stroke(width = 1.dp.toPx())
                    )
                    drawCircle(
                        color = Color.White.copy(alpha = 0.09f),
                        radius = r1,
                        center = Offset(cx, cy),
                        style = Stroke(width = 1.dp.toPx())
                    )

                    val dotX = cx + tiltX * r2 * 0.85f
                    val dotY = cy + tiltY * r2 * 0.85f
                    val beamColor = if (gyroActive) VibeColors.CyanGlow else VibeColors.TextMuted

                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(beamColor.copy(alpha = 0.38f), Color.Transparent),
                            center = Offset(dotX, dotY),
                            radius = 34.dp.toPx()
                        ),
                        radius = 34.dp.toPx(),
                        center = Offset(dotX, dotY)
                    )
                    drawCircle(
                        color = beamColor,
                        radius = if (gyroActive) 6.5.dp.toPx() else 4.5.dp.toPx(),
                        center = Offset(dotX, dotY)
                    )
                }

                // Top-right Free-Lock switch pill
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (gyroLockedAlwaysOn) Color(0xFF164E63) else Color(0x991E293B))
                        .border(
                            1.dp,
                            if (gyroLockedAlwaysOn) VibeColors.CyanGlow else VibeColors.HairlineBorder,
                            RoundedCornerShape(999.dp)
                        )
                        .clickable {
                            curTapHaptic()
                            gyroLockedAlwaysOn = !gyroLockedAlwaysOn
                        }
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    Text(
                        text = if (gyroLockedAlwaysOn) "🔒 飞鼠常开中" else "按住离合 (点此常开)",
                        color = if (gyroLockedAlwaysOn) Color(0xFFA5F3FC) else VibeColors.TextSecondary,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                Text(
                    text = if (gyroActive) "手腕微转激光指点 · 轻点面板左键" else "拇指按住面板即可隔空移动鼠标（松手定住防飘）",
                    color = if (gyroActive) Color(0xFFA5F3FC) else VibeColors.TextMuted,
                    fontSize = 10.5.sp,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                )
            }

            EdgeScrollWheelStrip(
                enabled = enabled,
                scrollPhasePx = scrollPhasePx,
                onScrollDelta = { dyPx ->
                    scrollPhasePx = (scrollPhasePx + dyPx) % 1000f
                    val scrollUnits = (dyPx / density.density * 1.95f).toInt()
                    if (scrollUnits != 0) onMouseScroll(0, scrollUnits)
                },
                onDetentTick = onScrollTickHaptic
            )
        }

        // Physical-feel Left (Tap / Hold-Drag) & Right Click Triggers for Air Mouse
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .weight(1.4f)
                    .height(42.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(if (dragButtonHeld) Color(0xFF1E3A8A) else VibeColors.GlassSurface)
                    .border(1.dp, VibeColors.HairlineBorder, RoundedCornerShape(13.dp))
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            if (!curEnabled) return@awaitEachGesture
                            down.consume()
                            val t0 = SystemClock.uptimeMillis()
                            dragButtonHeld = true
                            curTapHaptic()
                            curBtn(MouseButtonAction.LEFT_DOWN)
                            try {
                                while (true) {
                                    val ev = awaitPointerEvent()
                                    if (ev.changes.none { it.pressed }) break
                                    ev.changes.forEach { it.consume() }
                                }
                            } finally {
                                dragButtonHeld = false
                                curBtn(MouseButtonAction.LEFT_UP)
                            }
                            if (SystemClock.uptimeMillis() - t0 < 180L) {
                                // Clean quick click already handled by LEFT_DOWN + LEFT_UP pair
                            }
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (dragButtonHeld) "拖拽中（转动手腕框选）" else "左键 · 按住隔空拖拽",
                    color = VibeColors.TextPrimary,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(42.dp)
                    .clip(RoundedCornerShape(13.dp))
                    .background(VibeColors.GlassSurface)
                    .border(1.dp, VibeColors.HairlineBorder, RoundedCornerShape(13.dp))
                    .clickable(enabled = enabled) {
                        curHeavyHaptic()
                        curBtn(MouseButtonAction.RIGHT_CLICK)
                    },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "右键菜单",
                    color = VibeColors.TextSecondary,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

@Composable
private fun EdgeScrollWheelStrip(
    enabled: Boolean,
    scrollPhasePx: Float,
    onScrollDelta: (dyPx: Float) -> Unit,
    onDetentTick: () -> Unit
) {
    val density = LocalDensity.current
    val curEnabled by rememberUpdatedState(enabled)
    val curOnScroll by rememberUpdatedState(onScrollDelta)
    val curTick by rememberUpdatedState(onDetentTick)

    var stripActive by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .width(40.dp)
            .fillMaxHeight()
            .background(if (stripActive) Color(0xFF17223B) else Color(0xFF0C1220))
            .pointerInput(Unit) {
                val detentPx = with(density) { 26.dp.toPx() }
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!curEnabled) return@awaitEachGesture
                    down.consume()
                    stripActive = true
                    curTick()

                    var lastY = down.position.y
                    var accumDetent = 0f

                    try {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val pressed = ev.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break
                            val c = pressed.first()
                            val dy = c.position.y - lastY
                            lastY = c.position.y
                            if (abs(dy) > 0.3f) {
                                curOnScroll(dy)
                                accumDetent += abs(dy)
                                if (accumDetent >= detentPx) {
                                    accumDetent %= detentPx
                                    curTick()
                                }
                            }
                            c.consume()
                        }
                    } finally {
                        stripActive = false
                    }
                }
            },
        contentAlignment = Alignment.Center
    ) {
        // Left hairline divider + knurled horizontal scroll ticks
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawLine(
                color = Color.White.copy(alpha = 0.08f),
                start = Offset(0f, 12.dp.toPx()),
                end = Offset(0f, size.height - 12.dp.toPx()),
                strokeWidth = 1.dp.toPx()
            )
            val tickSpacing = 14.dp.toPx()
            val offset = ((scrollPhasePx % tickSpacing) + tickSpacing) % tickSpacing
            var y = offset + 12.dp.toPx()
            while (y < size.height - 12.dp.toPx()) {
                val normCenter = 1f - abs((y - size.height / 2f) / (size.height / 2f))
                val alpha = (0.10f + normCenter * 0.25f) * (if (stripActive) 1.5f else 1f)
                val halfW = if (((y / tickSpacing).toInt() % 3) == 0) 8.dp.toPx() else 5.dp.toPx()
                drawLine(
                    color = (if (stripActive) VibeColors.SapphireBright else Color.White).copy(
                        alpha = alpha.coerceAtMost(0.65f)
                    ),
                    start = Offset(size.width / 2f - halfW, y),
                    end = Offset(size.width / 2f + halfW, y),
                    strokeWidth = 1.4.dp.toPx()
                )
                y += tickSpacing
            }
        }
    }
}

private fun formatShortTimer(ms: Long): String {
    val tenths = (ms / 100L).coerceAtLeast(0L) % 10L
    val sec = (ms / 1000L).coerceAtLeast(0L)
    val mm = (sec / 60L).toString().padStart(2, '0')
    val ss = (sec % 60L).toString().padStart(2, '0')
    return "$mm:$ss.$tenths"
}
