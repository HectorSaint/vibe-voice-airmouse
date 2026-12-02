package com.vibecoding.voice

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vibecoding.voice.ui.VibeVoiceScreen
import com.vibecoding.voice.ui.VibeVoiceTheme

class MainActivity : ComponentActivity() {

    private val viewModel: VibeVoiceViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)

        setContent {
            val state by viewModel.uiState.collectAsStateWithLifecycle()

            LaunchedEffect(state.keepScreenAwake) {
                if (state.keepScreenAwake) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }

            val micPermLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestPermission()
            ) { granted ->
                if (granted) {
                    viewModel.startRecording()
                }
            }

            VibeVoiceTheme {
                VibeVoiceScreen(
                    state = state,
                    onSelectTarget = viewModel::selectTarget,
                    onSelectMode = viewModel::setTalkMode,
                    onSelectDeckMode = viewModel::setDeckMode,
                    onSetGyroClutch = viewModel::setGyroClutchActive,
                    onMouseMove = viewModel::sendPointerMove,
                    onMouseScroll = viewModel::sendPointerScroll,
                    onMouseButton = viewModel::sendPointerButton,
                    onTapHaptic = viewModel.haptics::keyTap,
                    onHeavyHaptic = viewModel.haptics::heavyAction,
                    onScrollTickHaptic = viewModel.haptics::keyRepeatTick,
                    onToggleKeepAwake = viewModel::toggleKeepScreenAwake,
                    onToggleVolumePtt = viewModel::toggleVolumeKeyPtt,
                    onToggleVolUpWord = viewModel::setVolUpSingleDeleteWord,
                    onToggleTerminalMode = viewModel::setTerminalMode,
                    onOpenSettings = { viewModel.setShowSettings(true) },
                    onDismissSettings = { viewModel.setShowSettings(false) },
                    onSaveSettings = viewModel::savePairingAndTargets,
                    onStartTalk = {
                        if (hasRecordAudioPermission()) {
                            viewModel.startRecording()
                        } else {
                            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    },
                    onStopTalk = viewModel::stopRecording,
                    onCancelOrEsc = viewModel::cancelOrEscape,
                    onEditAction = viewModel::triggerEditAction
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.reloadFromPrefsAndConnect()
    }

    override fun onStop() {
        super.onStop()
        viewModel.onAppBackgrounded()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val st = viewModel.uiState.value
        if (st.volumeKeyPtt && (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP)) {
            if (event?.repeatCount == 0) {
                if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                    if (hasRecordAudioPermission()) {
                        viewModel.volumeController.onVolumeDownPressed()
                    }
                } else {
                    viewModel.volumeController.onVolumeUpPressed()
                }
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        val st = viewModel.uiState.value
        if (st.volumeKeyPtt && (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP)) {
            if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                viewModel.volumeController.onVolumeDownReleased()
            } else {
                viewModel.volumeController.onVolumeUpReleased()
            }
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }
}
