package com.vibecoding.voice.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vibecoding.voice.VibeUiState
import com.vibecoding.voice.model.CenterDeckMode
import com.vibecoding.voice.model.ConnectionState
import com.vibecoding.voice.model.KeyAction
import com.vibecoding.voice.model.MacTarget
import com.vibecoding.voice.model.MouseButtonAction
import com.vibecoding.voice.model.TalkMode
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VibeVoiceScreen(
    state: VibeUiState,
    onSelectTarget: (MacTarget) -> Unit,
    onSelectMode: (TalkMode) -> Unit,
    onSelectDeckMode: (CenterDeckMode) -> Unit,
    onSetGyroClutch: (Boolean) -> Unit,
    onMouseMove: (dx: Float, dy: Float) -> Unit,
    onMouseScroll: (dx: Int, dy: Int) -> Unit,
    onMouseButton: (MouseButtonAction) -> Unit,
    onTapHaptic: () -> Unit,
    onHeavyHaptic: () -> Unit,
    onScrollTickHaptic: () -> Unit,
    onToggleKeepAwake: () -> Unit,
    onToggleVolumePtt: () -> Unit,
    onToggleVolUpWord: (Boolean) -> Unit,
    onToggleTerminalMode: (Boolean) -> Unit,
    onOpenSettings: () -> Unit,
    onDismissSettings: () -> Unit,
    onSaveSettings: (tokenOrUrl: String, proUrl: String, airUrl: String) -> Boolean,
    onStartTalk: () -> Unit,
    onStopTalk: () -> Unit,
    onCancelOrEsc: () -> Unit,
    onEditAction: (action: KeyAction, count: Int, isRepeat: Boolean, cumulative: Int) -> Unit
) {
    val canTalk = state.connectionState == ConnectionState.CONNECTED && state.accessibilityTrusted
    val canPointer = canTalk
    val canEdit = canTalk && !state.recording && !state.startingRecording

    val ambientGlowColor by animateColorAsState(
        targetValue = when {
            state.recording -> VibeColors.CoralCore.copy(alpha = 0.20f)
            state.connectionState == ConnectionState.CONNECTED -> VibeColors.SapphireCore.copy(alpha = 0.15f)
            else -> VibeColors.AmberWarm.copy(alpha = 0.08f)
        },
        animationSpec = tween(350),
        label = "ambient"
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(VibeColors.ObsidianBg)
            .background(
                brush = Brush.radialGradient(
                    colors = listOf(ambientGlowColor, Color.Transparent),
                    center = Offset(540f, 880f),
                    radius = 960f
                )
            )
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 18.dp, vertical = 12.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // ─── 1. Top Bar: Dual-Mac Switcher + Utility Toggles + Telemetry ───
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MacTargetSegmentedBar(
                        targets = state.targets,
                        selectedUrl = state.currentTargetUrl,
                        onSelect = onSelectTarget,
                        modifier = Modifier.weight(1f)
                    )
                    TopUtilityPill(
                        label = "常亮",
                        active = state.keepScreenAwake,
                        onClick = onToggleKeepAwake
                    )
                    TopUtilityPill(
                        label = "音量键",
                        active = state.volumeKeyPtt,
                        onClick = onToggleVolumePtt
                    )
                    TopGearButton(
                        needsAttention = !state.hasToken || state.connectionState == ConnectionState.AUTH_ERROR,
                        onClick = onOpenSettings
                    )
                }

                StatusTelemetryPill(state = state)

                AnimatedVisibility(visible = !state.bannerMessage.isNullOrBlank()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0x26F59E0B))
                            .border(1.dp, Color(0x66F59E0B), RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = state.bannerMessage.orEmpty(),
                            color = Color(0xFFFDE68A),
                            fontSize = 12.sp,
                            lineHeight = 17.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }

            // ─── 2. Center Deck: Touchpad / Gyro Air-Mouse / Classic Sonic Orb ───
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .padding(vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CompactVoiceAndModeHeader(
                    canTalk = canTalk,
                    recording = state.recording,
                    elapsedMs = state.recordingElapsedMs,
                    waveformLevels = state.waveformHistory,
                    deckMode = state.deckMode,
                    gyroAvailable = state.gyroAvailable,
                    onToggleTalk = {
                        if (state.recording) onStopTalk() else onStartTalk()
                    },
                    onSelectDeckMode = onSelectDeckMode
                )

                when (state.deckMode) {
                    CenterDeckMode.TOUCHPAD -> {
                        GlassTouchpadDeck(
                            enabled = canPointer,
                            onMouseMove = onMouseMove,
                            onMouseScroll = onMouseScroll,
                            onMouseButton = onMouseButton,
                            onTapHaptic = onTapHaptic,
                            onHeavyHaptic = onHeavyHaptic,
                            onScrollTickHaptic = onScrollTickHaptic,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    CenterDeckMode.AIR_MOUSE -> {
                        GyroAirMouseDeck(
                            enabled = canPointer,
                            tiltX = state.gyroTiltX,
                            tiltY = state.gyroTiltY,
                            onEngageGyro = onSetGyroClutch,
                            onMouseScroll = onMouseScroll,
                            onMouseButton = onMouseButton,
                            onTapHaptic = onTapHaptic,
                            onHeavyHaptic = onHeavyHaptic,
                            onScrollTickHaptic = onScrollTickHaptic,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    CenterDeckMode.VOICE_ORB -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            TalkModeCapsule(
                                mode = state.talkMode,
                                onSelect = onSelectMode
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            SonicTalkOrb(
                                enabled = canTalk,
                                recording = state.recording,
                                starting = state.startingRecording,
                                talkMode = state.talkMode,
                                voiceLevel = state.voiceLevel,
                                elapsedMs = state.recordingElapsedMs,
                                onStartTalk = onStartTalk,
                                onStopTalk = onStopTalk
                            )
                            MirroredWaveformStrip(
                                levels = state.waveformHistory,
                                recording = state.recording
                            )
                        }
                    }
                }
            }

            // ─── 3. Thumb Ergonomic Edit & Session Deck ───
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Floating micro-feedback toast pill
                Box(
                    modifier = Modifier.height(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    androidx.compose.animation.AnimatedVisibility(
                        visible = state.toastFeedback != null,
                        enter = fadeIn(tween(120)),
                        exit = fadeOut(tween(220))
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(Color(0xFF1E293B))
                                .border(1.dp, VibeColors.HairlineBorder, RoundedCornerShape(999.dp))
                                .padding(horizontal = 12.dp, vertical = 3.dp)
                        ) {
                            Text(
                                text = state.toastFeedback.orEmpty(),
                                color = Color(0xFFE2E8F0),
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }

                // Precision Delete & Undo Dock (Right-thumb prioritized)
                EditDeleteDock(
                    enabled = canEdit,
                    terminalMode = state.terminalMode,
                    rttMs = state.rttMs ?: 60L,
                    onEditAction = onEditAction
                )

                // Primary Cancel & Confirm Send Row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    val cancelEnabled = state.connectionState == ConnectionState.CONNECTED
                    TactileActionCard(
                        enabled = cancelEnabled,
                        weight = 1f,
                        backgroundBrush = Brush.linearGradient(
                            listOf(Color(0xFF3B151E), Color(0xFF231017))
                        ),
                        borderColor = Color(0xFF7F1D1D).copy(alpha = 0.75f),
                        onClick = onCancelOrEsc
                    ) {
                        Text(
                            text = if (state.recording) "✕  取消本次" else "✕  取消 / Esc",
                            color = Color(0xFFFECDD3),
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    TactileActionCard(
                        enabled = canEdit,
                        weight = 1.45f,
                        backgroundBrush = Brush.linearGradient(
                            listOf(Color(0xFF2563EB), Color(0xFF1D4ED8))
                        ),
                        borderColor = Color(0xFF60A5FA).copy(alpha = 0.75f),
                        onClick = { onEditAction(KeyAction.ENTER, 1, false, 1) }
                    ) {
                        Text(
                            text = "⏎  确认发送",
                            color = Color.White,
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.3.sp
                        )
                    }
                }

                if (state.volumeKeyPtt) {
                    val upSingleLabel = if (state.volUpSingleDeleteWord) "删词" else "退格"
                    Text(
                        text = "盲操：音量- 单击开关录音 · 双击发送 ｜ 音量+ $upSingleLabel · 按住连删 · 双击删行 · 三击撤销",
                        color = VibeColors.TextMuted,
                        fontSize = 10.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        if (state.showSettingsSheet) {
            SettingsPairingSheet(
                state = state,
                onDismiss = onDismissSettings,
                onToggleVolUpWord = onToggleVolUpWord,
                onToggleTerminalMode = onToggleTerminalMode,
                onSave = onSaveSettings
            )
        }
    }
}

@Composable
private fun MacTargetSegmentedBar(
    targets: List<MacTarget>,
    selectedUrl: String,
    onSelect: (MacTarget) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .height(42.dp)
            .clip(RoundedCornerShape(13.dp))
            .background(VibeColors.GlassSurface)
            .border(
                width = 1.dp,
                brush = Brush.verticalGradient(listOf(VibeColors.SpecularTop, VibeColors.SpecularBottom)),
                shape = RoundedCornerShape(13.dp)
            )
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        targets.forEach { target ->
            val selected = target.url == selectedUrl
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxSize()
                    .clip(RoundedCornerShape(10.dp))
                    .background(
                        if (selected) Brush.linearGradient(
                            listOf(Color(0xFF2563EB), Color(0xFF1E40AF))
                        ) else Brush.linearGradient(
                            listOf(Color.Transparent, Color.Transparent)
                        )
                    )
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { onSelect(target) },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = target.name.replace(Regex("^[^\\s]{1,12}的(?=[A-Za-z])"), ""),
                    color = if (selected) Color.White else VibeColors.TextSecondary,
                    fontSize = 12.5.sp,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun TopUtilityPill(
    label: String,
    active: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .height(42.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (active) Color(0xFF142E2B) else VibeColors.GlassSurface)
            .border(
                width = 1.dp,
                color = if (active) VibeColors.EmeraldOk.copy(alpha = 0.55f) else VibeColors.HairlineBorder,
                shape = RoundedCornerShape(12.dp)
            )
            .clickable { onClick() }
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (active) Color(0xFFA7F3D0) else VibeColors.TextSecondary,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun TopGearButton(
    needsAttention: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(42.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(VibeColors.GlassSurface)
            .border(
                width = 1.dp,
                color = if (needsAttention) VibeColors.AmberWarm else VibeColors.HairlineBorder,
                shape = RoundedCornerShape(12.dp)
            )
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = "⚙",
            color = if (needsAttention) VibeColors.AmberWarm else VibeColors.TextPrimary,
            fontSize = 17.sp,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun StatusTelemetryPill(state: VibeUiState) {
    val dotColor = when {
        state.recording -> VibeColors.CoralBright
        state.connectionState == ConnectionState.CONNECTED && state.accessibilityTrusted -> VibeColors.EmeraldOk
        state.connectionState == ConnectionState.CONNECTING -> VibeColors.AmberWarm
        else -> Color(0xFFF87171)
    }

    val channelTag = when {
        state.udpFastPath && state.wsReady -> "WS+UDP极速"
        state.wsReady -> "WS 16kHz"
        else -> "HTTP 16kHz"
    }
    val rttTag = state.rttMs?.let { " · ${it}ms" } ?: ""

    val text = when (state.connectionState) {
        ConnectionState.UNPAIRED -> "未配对密钥 · 点击右上角 ⚙ 配置"
        ConnectionState.CONNECTING -> "正在连接 ${state.connectedDeviceName}..."
        ConnectionState.AUTH_ERROR -> "访问密钥错误 (401)"
        ConnectionState.FORBIDDEN_IP -> "Tailscale IP 未在白名单 (403)"
        ConnectionState.OFFLINE -> "${state.connectedDeviceName} 离线 · 重连中..."
        ConnectionState.CONNECTED -> {
            if (!state.accessibilityTrusted) {
                "${state.connectedDeviceName} · 缺少辅助功能权限"
            } else if (state.recording) {
                "${state.connectedDeviceName} · 实时传音中 ($channelTag)"
            } else {
                "${state.connectedDeviceName} · $channelTag$rttTag"
            }
        }
    }

    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(Color(0x990F172A))
            .border(1.dp, VibeColors.HairlineBorder, RoundedCornerShape(999.dp))
            .padding(horizontal = 13.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        Box(
            modifier = Modifier
                .size(7.5.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Text(
            text = text,
            style = TextStyle(
                color = VibeColors.TextSecondary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                fontFeatureSettings = "tnum"
            )
        )
    }
}

@Composable
private fun TalkModeCapsule(
    mode: TalkMode,
    onSelect: (TalkMode) -> Unit
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(VibeColors.GlassSurface)
            .border(1.dp, VibeColors.HairlineBorder, RoundedCornerShape(999.dp))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        listOf(TalkMode.HOLD to "按住说话", TalkMode.TAP to "点击开关").forEach { (m, title) ->
            val active = mode == m
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(if (active) Color(0xFF28354D) else Color.Transparent)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) { onSelect(m) }
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = title,
                    color = if (active) VibeColors.TextPrimary else VibeColors.TextSecondary,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

/**
 * Ergonomic 4-key Edit & Delete Dock:
 * [ ↶ 撤销 ]  [ ⌘⌫ 删行 (长按全清) ]  [ ⌥⌫ 删词 (长按连删) ]  [ ⌫ 退格 (大键·长按加速) ]
 */
@Composable
private fun EditDeleteDock(
    enabled: Boolean,
    terminalMode: Boolean,
    rttMs: Long,
    onEditAction: (action: KeyAction, count: Int, isRepeat: Boolean, cumulative: Int) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(VibeColors.GlassSurface)
            .border(
                width = 1.dp,
                brush = Brush.verticalGradient(listOf(VibeColors.SpecularTop, VibeColors.SpecularBottom)),
                shape = RoundedCornerShape(18.dp)
            )
            .padding(6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        // 1. Undo (⌘Z)
        HoldableKeyCell(
            enabled = enabled,
            weight = 0.92f,
            onTap = { onEditAction(KeyAction.UNDO, 1, false, 1) }
        ) {
            UndoGlyph(size = 17.dp, tint = VibeColors.TextPrimary)
            Spacer(modifier = Modifier.height(3.dp))
            Text("撤销", color = VibeColors.TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.Medium)
        }

        // 2. Delete Line (⌘⌫ / ⌃U) + Long-press Clear All (⌘A⌫)
        HoldableKeyCell(
            enabled = enabled,
            weight = 1.08f,
            onTap = { onEditAction(KeyAction.DELETE_LINE, 1, false, 1) },
            onLongPressOnce = { onEditAction(KeyAction.CLEAR_ALL, 1, false, 1) }
        ) {
            Text(
                text = if (terminalMode) "⌃U 清行" else "删行",
                color = VibeColors.TextPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "长按全清",
                color = Color(0xFFFCA5A5).copy(alpha = 0.8f),
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium
            )
        }

        // 3. Delete Word (⌥⌫ / ⌃W) — supports hold-to-repeat!
        HoldableKeyCell(
            enabled = enabled,
            weight = 1.08f,
            repeatInitialDelayMs = 310L,
            repeatIntervalMs = { 145L },
            onTap = { onEditAction(KeyAction.DELETE_WORD, 1, false, 1) },
            onRepeatTick = { step ->
                onEditAction(KeyAction.DELETE_WORD, 1, true, step + 1)
            }
        ) {
            Text(
                text = if (terminalMode) "⌃W 删词" else "删词",
                color = VibeColors.TextPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "可长按",
                color = VibeColors.TextMuted,
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium
            )
        }

        // 4. Primary Right-Thumb Backspace (⌫) — supports accelerating hold-to-repeat!
        HoldableKeyCell(
            enabled = enabled,
            weight = 1.42f,
            highlighted = true,
            repeatInitialDelayMs = 280L,
            repeatIntervalMs = { step ->
                when {
                    step < 10 -> 65L
                    step < 24 -> 48L
                    else -> 40L
                }
            },
            onTap = { onEditAction(KeyAction.BACKSPACE, 1, false, 1) },
            onRepeatTick = { step ->
                // Accelerate smoothly after holding > 1.2s (or on high-RTT DERP links)
                val batch = when {
                    step >= 24 -> 3
                    step >= 12 || rttMs > 220L -> 2
                    else -> 1
                }
                onEditAction(KeyAction.BACKSPACE, batch, true, step + 1)
            }
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                BackspaceGlyph(size = 19.dp, tint = Color.White)
                Text(
                    text = "退格",
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "长按连删",
                color = Color(0xFFBFDBFE).copy(alpha = 0.82f),
                fontSize = 10.sp,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

@Composable
private fun RowScope.HoldableKeyCell(
    enabled: Boolean,
    weight: Float,
    highlighted: Boolean = false,
    repeatInitialDelayMs: Long = 0L,
    repeatIntervalMs: ((step: Int) -> Long)? = null,
    onTap: () -> Unit,
    onLongPressOnce: (() -> Unit)? = null,
    onRepeatTick: ((step: Int) -> Unit)? = null,
    content: @Composable () -> Unit
) {
    val scope = rememberCoroutineScope()
    var pressed by remember { mutableStateOf(false) }

    val currentEnabled by rememberUpdatedState(enabled)
    val currentOnTap by rememberUpdatedState(onTap)
    val currentOnLongOnce by rememberUpdatedState(onLongPressOnce)
    val currentOnRepeat by rememberUpdatedState(onRepeatTick)

    val bg = when {
        pressed && highlighted -> Color(0xFF2B3D63)
        pressed -> VibeColors.GlassSurfacePressed
        highlighted -> Color(0xFF1E2B45)
        else -> Color(0xFF151D2E)
    }

    Column(
        modifier = Modifier
            .weight(weight)
            .height(58.dp)
            .scale(if (pressed) 0.96f else 1f)
            .alpha(if (enabled) 1f else 0.36f)
            .clip(RoundedCornerShape(13.dp))
            .background(bg)
            .border(
                width = 1.dp,
                color = if (highlighted) Color(0xFF3B82F6).copy(alpha = 0.38f) else VibeColors.HairlineBorder,
                shape = RoundedCornerShape(13.dp)
            )
            .pointerInput(repeatInitialDelayMs, onLongPressOnce != null, onRepeatTick != null) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!currentEnabled) return@awaitEachGesture
                    down.consume()
                    pressed = true

                    var longTriggered = false
                    var holdJob: Job? = null

                    if (currentOnRepeat != null && repeatIntervalMs != null) {
                        // Immediate single action on finger-down like a real physical keyboard!
                        currentOnTap()
                        longTriggered = true
                        holdJob = scope.launch {
                            delay(repeatInitialDelayMs)
                            var step = 1
                            while (isActive) {
                                currentOnRepeat?.invoke(step)
                                delay(repeatIntervalMs(step))
                                step++
                            }
                        }
                    } else if (currentOnLongOnce != null) {
                        holdJob = scope.launch {
                            delay(430L)
                            if (isActive) {
                                longTriggered = true
                                currentOnLongOnce?.invoke()
                            }
                        }
                    }

                    val up = try {
                        waitForUpOrCancellation()
                    } finally {
                        holdJob?.cancel()
                        pressed = false
                    }

                    if (up != null && !longTriggered) {
                        currentOnTap()
                    }
                }
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        content()
    }
}

@Composable
private fun RowScope.TactileActionCard(
    enabled: Boolean,
    weight: Float,
    backgroundBrush: Brush,
    borderColor: Color,
    onClick: () -> Unit,
    content: @Composable () -> Unit
) {
    Box(
        modifier = Modifier
            .weight(weight)
            .height(54.dp)
            .alpha(if (enabled) 1f else 0.36f)
            .clip(RoundedCornerShape(15.dp))
            .background(backgroundBrush)
            .border(1.2.dp, borderColor, RoundedCornerShape(15.dp))
            .clickable(enabled = enabled) { onClick() },
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsPairingSheet(
    state: VibeUiState,
    onDismiss: () -> Unit,
    onToggleVolUpWord: (Boolean) -> Unit,
    onToggleTerminalMode: (Boolean) -> Unit,
    onSave: (tokenOrUrl: String, proUrl: String, airUrl: String) -> Boolean
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val clipboard = LocalClipboardManager.current

    var tokenInput by remember { mutableStateOf("") }
    var proUrl by remember {
        mutableStateOf(
            state.targets.firstOrNull { it.id == "pro" }?.url ?: MacTarget.DEFAULTS[0].url
        )
    }
    var airUrl by remember {
        mutableStateOf(
            state.targets.firstOrNull { it.id == "air" }?.url ?: MacTarget.DEFAULTS[1].url
        )
    }
    var errorHint by remember { mutableStateOf<String?>(null) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Color(0xFF111827),
        contentColor = VibeColors.TextPrimary
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "配对与盲操设置",
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                color = VibeColors.TextPrimary
            )

            // Visual Cheat-Sheet for Dual Volume Rocker Blind Control
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF162033))
                    .border(1.dp, Color(0xFF2563EB).copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Text(
                    text = "物理双键全闭环盲操（眼睛无需看手机）",
                    color = VibeColors.SapphireBright,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "• 音量下键 (Vol-)：单击开始录音（直接开口零等待），再单击结束 ｜ 双击 = ⏎ 发送",
                    color = VibeColors.TextPrimary,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp
                )
                Text(
                    text = "• 音量上键 (Vol+)：单击 = ${if (state.volUpSingleDeleteWord) "⌥⌫ 删词" else "⌫ 退格"} ｜ 按住 = 加速连删 ｜ 双击 = 删整行 ｜ 三击 = ⌘Z 撤销",
                    color = VibeColors.TextPrimary,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp
                )
                Text(
                    text = "• 录音中悔棋：录音期间点一下音量+ = ✕ 立即取消本次语音不上屏",
                    color = Color(0xFFFCA5A5),
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF1E293B))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "音量+ 单击直接按词删 (⌥⌫)",
                        color = VibeColors.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "关闭时单击退 1 字，开启后单击删 1 个词（按住仍为连续退格）",
                        color = VibeColors.TextSecondary,
                        fontSize = 11.5.sp
                    )
                }
                Switch(
                    checked = state.volUpSingleDeleteWord,
                    onCheckedChange = onToggleVolUpWord,
                    colors = SwitchDefaults.colors(checkedTrackColor = VibeColors.SapphireCore)
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF1E293B))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "终端快捷键模式 (⌃W / ⌃U)",
                        color = VibeColors.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "纯命令行终端下用 ⌃W 删词、⌃U 清行替代 ⌥⌫ / ⌘⌫",
                        color = VibeColors.TextSecondary,
                        fontSize = 11.5.sp
                    )
                }
                Switch(
                    checked = state.terminalMode,
                    onCheckedChange = onToggleTerminalMode,
                    colors = SwitchDefaults.colors(checkedTrackColor = VibeColors.SapphireCore)
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (state.hasToken) "访问密钥（已加密保存，留空保持不变）" else "访问密钥 / 配对链接",
                        color = VibeColors.TextSecondary,
                        fontSize = 12.sp
                    )
                    TextButton(
                        onClick = {
                            val clip = clipboard.getText()?.text?.trim().orEmpty()
                            if (clip.isNotEmpty()) {
                                tokenInput = clip
                                errorHint = null
                            }
                        }
                    ) {
                        Text("从剪贴板粘贴", color = VibeColors.SapphireBright, fontSize = 12.sp)
                    }
                }

                OutlinedTextField(
                    value = tokenInput,
                    onValueChange = {
                        tokenInput = it
                        errorHint = null
                    },
                    placeholder = {
                        Text(
                            text = if (state.hasToken) "已配置 64 位密钥（硬件 Keystore 加密）" else "粘贴 64 位 Token 或 #token=... 链接",
                            color = VibeColors.TextMuted,
                            fontSize = 12.5.sp
                        )
                    },
                    singleLine = true,
                    textStyle = TextStyle(
                        color = VibeColors.TextPrimary,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.sp
                    ),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = VibeColors.SapphireBright,
                        unfocusedBorderColor = Color(0xFF334155)
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            OutlinedTextField(
                value = proUrl,
                onValueChange = { proUrl = it },
                label = { Text("MacBook Pro 地址", fontSize = 12.sp) },
                singleLine = true,
                textStyle = TextStyle(
                    color = VibeColors.TextPrimary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.5.sp
                ),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = VibeColors.SapphireBright,
                    unfocusedBorderColor = Color(0xFF334155)
                ),
                modifier = Modifier.fillMaxWidth()
            )

            OutlinedTextField(
                value = airUrl,
                onValueChange = { airUrl = it },
                label = { Text("MacBook Air 地址", fontSize = 12.sp) },
                singleLine = true,
                textStyle = TextStyle(
                    color = VibeColors.TextPrimary,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.5.sp
                ),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = VibeColors.SapphireBright,
                    unfocusedBorderColor = Color(0xFF334155)
                ),
                modifier = Modifier.fillMaxWidth()
            )

            if (errorHint != null) {
                Text(
                    text = errorHint.orEmpty(),
                    color = Color(0xFFF87171),
                    fontSize = 12.sp
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 16.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onDismiss) {
                    Text("取消", color = VibeColors.TextSecondary)
                }
                Spacer(modifier = Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(11.dp))
                        .background(VibeColors.SapphireCore)
                        .clickable {
                            val ok = onSave(tokenInput, proUrl, airUrl)
                            if (!ok) {
                                errorHint = "请输入有效的访问密钥（至少 32 位字符）或配对链接"
                            }
                        }
                        .padding(horizontal = 20.dp, vertical = 10.dp)
                ) {
                    Text("保存并连接", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                }
            }
        }
    }
}
