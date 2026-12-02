package com.vibecoding.voice.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vibecoding.voice.model.TalkMode
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Centerpiece reactive Sonic Orb inspired by Wispr Flow / Superwhisper / Pixel Recorder.
 */
@Composable
fun SonicTalkOrb(
    enabled: Boolean,
    recording: Boolean,
    starting: Boolean,
    talkMode: TalkMode,
    voiceLevel: Float,
    elapsedMs: Long,
    onStartTalk: () -> Unit,
    onStopTalk: () -> Unit,
    modifier: Modifier = Modifier
) {
    var fingerDown by remember { mutableStateOf(false) }

    val currentEnabled by rememberUpdatedState(enabled)
    val currentMode by rememberUpdatedState(talkMode)
    val currentRecording by rememberUpdatedState(recording)
    val currentOnStart by rememberUpdatedState(onStartTalk)
    val currentOnStop by rememberUpdatedState(onStopTalk)

    val infinite = rememberInfiniteTransition(label = "sonic_breath")
    val breathPhase by infinite.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 3600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "phase"
    )

    val smoothLevel by animateFloatAsState(
        targetValue = if (recording) voiceLevel else 0f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "level"
    )

    val orbScale by animateFloatAsState(
        targetValue = when {
            !enabled -> 0.96f
            fingerDown -> 0.94f
            recording -> 1.0f + smoothLevel * 0.045f
            else -> 1.0f
        },
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "scale"
    )

    val coreTopColor by animateColorAsState(
        targetValue = if (recording || starting) Color(0xFFEF4444) else Color(0xFF2563EB),
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "coreTop"
    )
    val coreBottomColor by animateColorAsState(
        targetValue = if (recording || starting) Color(0xFF7F1D1D) else Color(0xFF0F172A),
        animationSpec = tween(220, easing = FastOutSlowInEasing),
        label = "coreBottom"
    )
    val haloColor by animateColorAsState(
        targetValue = if (recording || starting) Color(0xFFFB7185) else Color(0xFF60A5FA),
        animationSpec = tween(220),
        label = "halo"
    )

    Box(
        modifier = modifier.size(258.dp),
        contentAlignment = Alignment.Center
    ) {
        // 3-layer acoustic aura rings on high-FPS Canvas
        Canvas(modifier = Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val baseRadius = 96.dp.toPx()
            val idleBreath = (sin(breathPhase.toDouble()).toFloat() + 1f) * 0.5f

            if (enabled) {
                val rOuter = baseRadius + (if (recording) 28.dp.toPx() * (0.35f + smoothLevel * 0.9f) else 16.dp.toPx() * (0.3f + idleBreath * 0.4f))
                val rMid = baseRadius + (if (recording) 15.dp.toPx() * (0.3f + smoothLevel * 0.75f) else 8.dp.toPx() * (0.25f + idleBreath * 0.35f))

                // Soft ambient radial bloom
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            haloColor.copy(alpha = if (recording) 0.28f + smoothLevel * 0.22f else 0.14f),
                            haloColor.copy(alpha = 0.04f),
                            Color.Transparent
                        ),
                        center = center,
                        radius = rOuter * 1.18f
                    ),
                    radius = rOuter * 1.18f,
                    center = center
                )

                // Outer harmonic ring
                drawCircle(
                    color = haloColor.copy(alpha = if (recording) 0.26f + smoothLevel * 0.30f else 0.12f),
                    radius = rOuter,
                    center = center,
                    style = Stroke(width = 1.4.dp.toPx())
                )

                // Inner harmonic ring
                drawCircle(
                    color = haloColor.copy(alpha = if (recording) 0.45f + smoothLevel * 0.35f else 0.22f),
                    radius = rMid,
                    center = center,
                    style = Stroke(width = 1.8.dp.toPx())
                )
            }
        }

        // Physical tactile orb
        Box(
            modifier = Modifier
                .size(196.dp)
                .scale(orbScale)
                .alpha(if (enabled) 1f else 0.42f)
                .clip(CircleShape)
                .background(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            coreTopColor,
                            coreBottomColor
                        ),
                        center = Offset(140f, 110f),
                        radius = 420f
                    )
                )
                .border(
                    width = 1.8.dp,
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            haloColor.copy(alpha = if (recording) 0.85f else 0.55f),
                            Color.White.copy(alpha = 0.08f)
                        )
                    ),
                    shape = CircleShape
                )
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (!currentEnabled) return@awaitEachGesture
                        down.consume()
                        fingerDown = true

                        if (currentMode == TalkMode.HOLD) {
                            currentOnStart()
                            try {
                                waitForUpOrCancellation()
                            } finally {
                                fingerDown = false
                                currentOnStop()
                            }
                        } else {
                            val up = waitForUpOrCancellation()
                            fingerDown = false
                            if (up != null) {
                                if (!currentRecording) currentOnStart()
                                else currentOnStop()
                            }
                        }
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                MicrophoneOrWaveIcon(
                    recording = recording,
                    size = 42.dp,
                    tint = Color.White
                )
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    text = when {
                        starting -> "准备收音..."
                        recording -> "正在聆听"
                        talkMode == TalkMode.HOLD -> "按住说话"
                        else -> "轻点说话"
                    },
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.5.sp
                )
                Spacer(modifier = Modifier.height(5.dp))
                Text(
                    text = when {
                        recording -> formatTenthsTimer(elapsedMs)
                        !enabled -> "等待连接就绪"
                        talkMode == TalkMode.HOLD -> "松手自动识别上屏"
                        else -> "再次点击结束识别"
                    },
                    style = TextStyle(
                        color = if (recording) Color(0xFFFECDD3) else Color(0xFFBFDBFE),
                        fontSize = if (recording) 14.sp else 12.sp,
                        fontWeight = if (recording) FontWeight.SemiBold else FontWeight.Medium,
                        fontFeatureSettings = "tnum"
                    )
                )
            }
        }
    }
}

@Composable
fun MirroredWaveformStrip(
    levels: List<Float>,
    recording: Boolean,
    modifier: Modifier = Modifier
) {
    val barColor by animateColorAsState(
        targetValue = if (recording) VibeColors.CoralBright else VibeColors.SapphireBright.copy(alpha = 0.35f),
        animationSpec = tween(200),
        label = "waveColor"
    )

    Canvas(
        modifier = modifier
            .width(220.dp)
            .height(30.dp)
    ) {
        val count = levels.size.coerceAtLeast(1)
        val gap = 4.dp.toPx()
        val barWidth = ((size.width - gap * (count - 1)) / count).coerceAtLeast(2.dp.toPx())
        val centerY = size.height / 2f

        for (i in 0 until count) {
            // Taper edges so waveform forms a sleek spindle silhouette
            val normPos = (i.toFloat() / (count - 1).coerceAtLeast(1)) * 2f - 1f
            val envelope = 1f - 0.45f * normPos * normPos
            val amp = if (recording) {
                (levels[i] * envelope).coerceIn(0.08f, 1f)
            } else {
                0.10f
            }
            val barH = (amp * size.height).coerceAtLeast(3.dp.toPx())
            val x = i * (barWidth + gap)
            drawRoundRect(
                color = barColor.copy(alpha = if (recording) (0.45f + amp * 0.55f) else 0.32f),
                topLeft = Offset(x, centerY - barH / 2f),
                size = Size(barWidth, barH),
                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f)
            )
        }
    }
}

@Composable
fun MicrophoneOrWaveIcon(
    recording: Boolean,
    size: Dp,
    tint: Color
) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val stroke = Stroke(width = w * 0.075f, cap = StrokeCap.Round, join = StrokeJoin.Round)

        if (recording) {
            // Sleek rounded stop square inside active listening ring
            drawCircle(
                color = tint.copy(alpha = 0.22f),
                radius = w * 0.44f,
                center = Offset(w / 2f, h / 2f)
            )
            val sq = w * 0.34f
            drawRoundRect(
                color = tint,
                topLeft = Offset((w - sq) / 2f, (h - sq) / 2f),
                size = Size(sq, sq),
                cornerRadius = CornerRadius(w * 0.08f, w * 0.08f)
            )
        } else {
            // Crisp studio condenser capsule + cradle
            val capW = w * 0.28f
            val capH = h * 0.48f
            drawRoundRect(
                color = tint,
                topLeft = Offset((w - capW) / 2f, h * 0.10f),
                size = Size(capW, capH),
                cornerRadius = CornerRadius(capW / 2f, capW / 2f)
            )
            val arcMargin = w * 0.23f
            drawArc(
                color = tint,
                startAngle = 0f,
                sweepAngle = 180f,
                useCenter = false,
                topLeft = Offset(arcMargin, h * 0.26f),
                size = Size(w - arcMargin * 2f, h * 0.46f),
                style = stroke
            )
            drawLine(
                color = tint,
                start = Offset(w / 2f, h * 0.72f),
                end = Offset(w / 2f, h * 0.88f),
                strokeWidth = w * 0.075f,
                cap = StrokeCap.Round
            )
            drawLine(
                color = tint,
                start = Offset(w * 0.35f, h * 0.88f),
                end = Offset(w * 0.65f, h * 0.88f),
                strokeWidth = w * 0.075f,
                cap = StrokeCap.Round
            )
        }
    }
}

@Composable
fun BackspaceGlyph(size: Dp = 20.dp, tint: Color = VibeColors.TextPrimary) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val path = Path().apply {
            moveTo(w * 0.34f, h * 0.22f)
            lineTo(w * 0.88f, h * 0.22f)
            lineTo(w * 0.88f, h * 0.78f)
            lineTo(w * 0.34f, h * 0.78f)
            lineTo(w * 0.10f, h * 0.50f)
            close()
        }
        drawPath(
            path = path,
            color = tint,
            style = Stroke(width = w * 0.085f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
        drawLine(
            color = tint,
            start = Offset(w * 0.46f, h * 0.38f),
            end = Offset(w * 0.68f, h * 0.62f),
            strokeWidth = w * 0.085f,
            cap = StrokeCap.Round
        )
        drawLine(
            color = tint,
            start = Offset(w * 0.68f, h * 0.38f),
            end = Offset(w * 0.46f, h * 0.62f),
            strokeWidth = w * 0.085f,
            cap = StrokeCap.Round
        )
    }
}

@Composable
fun UndoGlyph(size: Dp = 18.dp, tint: Color = VibeColors.TextPrimary) {
    Canvas(modifier = Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val stroke = Stroke(width = w * 0.09f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val arrow = Path().apply {
            moveTo(w * 0.36f, h * 0.22f)
            lineTo(w * 0.16f, h * 0.40f)
            lineTo(w * 0.36f, h * 0.58f)
        }
        drawPath(arrow, color = tint, style = stroke)
        val curve = Path().apply {
            moveTo(w * 0.18f, h * 0.40f)
            lineTo(w * 0.60f, h * 0.40f)
            cubicTo(
                w * 0.86f, h * 0.40f,
                w * 0.86f, h * 0.78f,
                w * 0.58f, h * 0.78f
            )
            lineTo(w * 0.34f, h * 0.78f)
        }
        drawPath(curve, color = tint, style = stroke)
    }
}

private fun formatTenthsTimer(ms: Long): String {
    val totalTenths = (ms / 100L).coerceAtLeast(0L)
    val tenths = totalTenths % 10L
    val totalSec = totalTenths / 10L
    val mm = (totalSec / 60L).toString().padStart(2, '0')
    val ss = (totalSec % 60L).toString().padStart(2, '0')
    return "$mm:$ss.$tenths"
}
