package com.aurora.music.data.siri

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.util.Log
import androidx.core.content.ContextCompat
import com.aurora.music.tts.TtsWav
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.sqrt

internal fun siriMicrophoneLevel(rms: Float, noiseFloor: Float): Float {
    val quiet = maxOf(.008f, noiseFloor * 2f)
    val loud = maxOf(.09f, quiet * 4f)
    return sqrt(((rms - quiet) / (loud - quiet)).coerceIn(0f, 1f))
}
internal fun siriRecordingWav(pcm: ByteArray): ByteArray = TtsWav.encodeWav(16000, 1, 16, pcm)

internal data class SiriFrame(val samples: ShortArray, val voice: Boolean, val level: Float)

@SuppressLint("MissingPermission")
internal suspend fun captureSiri(
    context: Context, model: File?, emit: suspend (SiriFrame) -> Unit,
) = withContext(Dispatchers.IO) {
    check(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED) { "请允许 Siri 使用麦克风。" }
    // A held button supplies both endpoints. Start capturing without loading a VAD.
    if (model == null) return@withContext captureInput(null, MediaRecorder.AudioSource.MIC, emit)
    // Some devices return silent buffers with their voice processing enabled.
    try {
        captureInput(model, MediaRecorder.AudioSource.VOICE_COMMUNICATION, emit)
    } catch (failure: InputUnavailable) {
        currentCoroutineContext().ensureActive()
        Log.w("SiriInput", "Switching to microphone input: ${failure.message}")
        captureInput(model, MediaRecorder.AudioSource.MIC, emit)
    }
}

private class InputUnavailable(message: String) : IllegalStateException(message)

@SuppressLint("MissingPermission")
private suspend fun captureInput(
    model: File?, source: Int, emit: suspend (SiriFrame) -> Unit,
) {
    val channel = AudioFormat.CHANNEL_IN_MONO
    val encoding = AudioFormat.ENCODING_PCM_16BIT
    val minimum = AudioRecord.getMinBufferSize(16000, channel, encoding)
    check(minimum > 0) { "麦克风无法录音。" }
    val recorder = try {
        AudioRecord(source, 16000, channel, encoding, maxOf(minimum, 8192))
    } catch (_: IllegalArgumentException) {
        throw InputUnavailable("设备不支持当前录音模式。")
    }
    var aec: AcousticEchoCanceler? = null
    var vad: Vad? = null
    try {
        if (recorder.state != AudioRecord.STATE_INITIALIZED) throw InputUnavailable("麦克风无法录音。")
        aec = runCatching {
            if (source != MediaRecorder.AudioSource.MIC && AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(recorder.audioSessionId) else null
        }.getOrNull()
        runCatching { aec?.enabled = true }
        try {
            recorder.startRecording()
        } catch (_: IllegalStateException) {
            throw InputUnavailable("麦克风无法启动。")
        }
        if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw InputUnavailable("麦克风无法录音。")
        if (model != null) vad = Vad(null, VadModelConfig().apply {
            sileroVadModelConfig = SileroVadModelConfig().apply {
                this.model = model.absolutePath
                windowSize = 512
            }
            sampleRate = 16000
            numThreads = 1
            provider = "cpu"
        })
        val gate = SiriVoiceGate()
        var floor = .005f
        var emptyFrames = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val samples = ShortArray(512)
            var n = 0
            while (n < samples.size) {
                val count = recorder.read(samples, n, samples.size - n)
                if (count <= 0) throw InputUnavailable("麦克风录音已中断。")
                n += count
            }
            val floats = FloatArray(n) { samples[it] / 32768f }
            val rms = sqrt(floats.sumOf { (it * it).toDouble() } / n).toFloat()
            if (vad == null) {
                emit(SiriFrame(samples, false, siriMicrophoneLevel(rms * 2f, .004f)))
                continue
            }
            emptyFrames = if (rms == 0f) emptyFrames + 1 else 0
            if (emptyFrames >= 64 && source != MediaRecorder.AudioSource.MIC) {
                throw InputUnavailable("连续两秒未收到麦克风信号")
            }
            // Boost quiet input for detection only. Preserve the original PCM for ASR and echo matching.
            val gain = (.025f / maxOf(rms, floor * 2f)).coerceIn(1f, 6f)
            val probability = vad.compute(if (gain == 1f) floats else FloatArray(n) {
                (floats[it] * gain).coerceIn(-1f, 1f)
            })
            val voice = gate.accept(probability, echo = false, playing = false)
            if (probability < .3f) floor = (floor * .98f + rms * .02f).coerceIn(.001f, .01f)
            val meterGain = (.006f / floor).coerceIn(1f, 6f)
            val level = siriMicrophoneLevel(rms * meterGain, if (voice) 0f else floor * meterGain)
            emit(SiriFrame(samples, voice, level))
        }
    } finally {
        runCatching { recorder.stop() }
        runCatching { aec?.release() }
        recorder.release()
        vad?.release()
    }
}

internal class SiriSpeaker(private val setDucking: (Boolean) -> Unit) {
    private var track: AudioTrack? = null

    @Synchronized fun stop() {
        val output = track ?: return
        track = null
        try {
            output.pause()
            output.flush()
        } finally {
            setDucking(false)
        }
    }

    // The embedded engine calls write serially on its synthesis thread. Blocking writes
    // bound the audio queued ahead of playback, and pause unblocks a pending write.
    suspend fun play(duckMusic: Boolean, synthesize: suspend ((Int, ByteArray) -> Unit) -> Unit) = withContext(Dispatchers.IO) {
        val ctx = currentCoroutineContext()
        var player: AudioTrack? = null
        var bytes = 0L
        try {
            synthesize { rate, pcm ->
                ctx.ensureActive()
                val output = player ?: synchronized(this@SiriSpeaker) {
                    ctx.ensureActive()
                    val channel = AudioFormat.CHANNEL_OUT_MONO
                    val format = AudioFormat.ENCODING_PCM_16BIT
                    val minimum = AudioTrack.getMinBufferSize(rate, channel, format)
                    check(minimum > 0) { "不支持语音采样率" }
                    AudioTrack.Builder()
                        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                        .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(channel)
                            .setEncoding(format).build())
                        .setBufferSizeInBytes(maxOf(minimum, rate / 5))
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build().also {
                            player = it
                            it.play()
                            track = it
                            if (duckMusic) setDucking(true)
                        }
                }
                var offset = 0
                while (offset < pcm.size) {
                    ctx.ensureActive()
                    val n = output.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_BLOCKING)
                    ctx.ensureActive()
                    check(n > 0) { "语音播放已中断" }
                    offset += n
                    bytes += n
                }
            }
            val output = checkNotNull(player)
            val deadline = android.os.SystemClock.elapsedRealtime() +
                output.bufferSizeInFrames * 1000L / output.sampleRate + 1500
            while (output.playbackHeadPosition < bytes / 2 && android.os.SystemClock.elapsedRealtime() < deadline) {
                delay(10)
            }
        } finally {
            synchronized(this@SiriSpeaker) {
                if (track === player) stop()
            }
            player?.release()
        }
    }
}
