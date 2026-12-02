package com.vibecoding.voice.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Direct hardware 16kHz 16-bit Mono PCM streamer using Android AudioRecord.
 * Zero WebView overhead, zero 48k->16k resampling, attaches hardware DSP NS/AEC/AGC when available.
 */
class NativeAudioStreamer {

    companion object {
        const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = 1024 // 64ms per chunk (2048 bytes)
        private const val FRAME_BYTES = FRAME_SAMPLES * 2
    }

    private val running = AtomicBoolean(false)
    private var captureThread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start(onChunk: (pcmBytes: ByteArray, levelNorm: Float) -> Unit): Result<Unit> {
        if (running.getAndSet(true)) return Result.success(Unit)

        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            running.set(false)
            return Result.failure(IllegalStateException("AudioRecord 不支持 16kHz PCM 输入"))
        }

        val bufferSize = max(minBuf * 2, FRAME_BYTES * 4)
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        } catch (e: Exception) {
            running.set(false)
            return Result.failure(e)
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            running.set(false)
            return Result.failure(IllegalStateException("麦克风初始化失败，请确认权限或是否被其他通话占用"))
        }

        val sessionId = record.audioSessionId
        val ns = tryAttachNoiseSuppressor(sessionId)
        val aec = tryAttachEchoCanceler(sessionId)
        val agc = tryAttachAgc(sessionId)

        try {
            record.startRecording()
        } catch (e: Exception) {
            ns?.release()
            aec?.release()
            agc?.release()
            record.release()
            running.set(false)
            return Result.failure(e)
        }

        captureThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buf = ByteArray(FRAME_BYTES)
            var smoothedLevel = 0f

            try {
                while (running.get()) {
                    val read = record.read(buf, 0, buf.size)
                    if (read > 0) {
                        val copy = buf.copyOf(read)
                        val rawLevel = computePerceptualLevel(copy, read)
                        smoothedLevel = if (rawLevel > smoothedLevel) {
                            smoothedLevel * 0.35f + rawLevel * 0.65f
                        } else {
                            smoothedLevel * 0.72f + rawLevel * 0.28f
                        }
                        onChunk(copy, smoothedLevel)
                    } else if (read < 0) {
                        break
                    }
                }
            } finally {
                try { record.stop() } catch (_: Exception) {}
                try { ns?.release() } catch (_: Exception) {}
                try { aec?.release() } catch (_: Exception) {}
                try { agc?.release() } catch (_: Exception) {}
                try { record.release() } catch (_: Exception) {}
            }
        }, "VibeAudioCapture").apply {
            isDaemon = true
            start()
        }

        return Result.success(Unit)
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        val t = captureThread
        captureThread = null
        if (t != null && t !== Thread.currentThread()) {
            try {
                t.join(350)
            } catch (_: InterruptedException) {}
        }
    }

    private fun computePerceptualLevel(pcm16le: ByteArray, length: Int): Float {
        val sampleCount = length / 2
        if (sampleCount <= 0) return 0f
        var sumSq = 0.0
        var i = 0
        while (i + 1 < length) {
            val lo = pcm16le[i].toInt() and 0xFF
            val hi = pcm16le[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort().toDouble() / 32768.0
            sumSq += sample * sample
            i += 2
        }
        val rms = sqrt(sumSq / sampleCount)
        if (rms < 1e-5) return 0f
        // Map -48 dBFS .. -6 dBFS into 0f .. 1f for natural voice dynamics
        val db = 20.0 * log10(rms)
        val norm = ((db + 48.0) / 42.0).toFloat()
        return min(1f, max(0f, norm))
    }

    private fun tryAttachNoiseSuppressor(sessionId: Int): NoiseSuppressor? = try {
        if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(sessionId)?.apply { enabled = true } else null
    } catch (_: Exception) { null }

    private fun tryAttachEchoCanceler(sessionId: Int): AcousticEchoCanceler? = try {
        if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(sessionId)?.apply { enabled = true } else null
    } catch (_: Exception) { null }

    private fun tryAttachAgc(sessionId: Int): AutomaticGainControl? = try {
        if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(sessionId)?.apply { enabled = true } else null
    } catch (_: Exception) { null }
}
