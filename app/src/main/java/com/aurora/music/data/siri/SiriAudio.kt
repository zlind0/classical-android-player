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
import androidx.core.content.ContextCompat
import com.aurora.music.tts.TtsWav
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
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

internal data class SiriFrame(val samples: ShortArray, val voice: Boolean, val level: Float, val checkShort: Boolean)

@SuppressLint("MissingPermission")
internal suspend fun captureSiri(
    context: Context, model: File, speaker: SiriSpeaker, emit: suspend (SiriFrame) -> Unit,
) = withContext(Dispatchers.IO) {
    check(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED) { "请允许 Siri 使用麦克风。" }
    val channel = AudioFormat.CHANNEL_IN_MONO
    val encoding = AudioFormat.ENCODING_PCM_16BIT
    val minimum = AudioRecord.getMinBufferSize(16000, channel, encoding)
    check(minimum > 0) { "麦克风无法录音。" }
    val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, channel, encoding,
        maxOf(minimum, 8192))
    var aec: AcousticEchoCanceler? = null
    var vad: Vad? = null
    try {
        check(recorder.state == AudioRecord.STATE_INITIALIZED) { "麦克风无法录音。" }
        aec = runCatching {
            if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(recorder.audioSessionId) else null
        }.getOrNull()
        runCatching { aec?.enabled = true }
        recorder.startRecording()
        check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "麦克风无法录音。" }
        vad = Vad(null, VadModelConfig().apply {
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
        while (true) {
            currentCoroutineContext().ensureActive()
            val samples = ShortArray(512)
            var n = 0
            while (n < samples.size) {
                val count = recorder.read(samples, n, samples.size - n)
                check(count > 0) { "麦克风录音已中断。" }
                n += count
            }
            val floats = FloatArray(n) { samples[it] / 32768f }
            val rms = sqrt(floats.sumOf { (it * it).toDouble() } / n).toFloat()
            val probability = vad.compute(floats)
            val output = speaker.snapshot()
            val echo = output != null && probability > .4f && siriEcho(floats, output.samples, output.head)
            val voice = gate.accept(probability, echo, output?.playing == true)
            if (probability < .3f) floor = floor * .98f + rms * .02f
            if (echo) samples.fill(0)
            emit(SiriFrame(samples, voice, siriMicrophoneLevel(rms, floor), gate.checkShort))
        }
    } finally {
        runCatching { recorder.stop() }
        runCatching { aec?.release() }
        recorder.release()
        vad?.release()
    }
}

internal class SiriSpeaker {
    private var track: AudioTrack? = null
    private var reference = FloatArray(0)

    data class Reference(val samples: FloatArray, val head: Int, val playing: Boolean)
    private var tail: Reference? = null
    private var tailUntil = 0L

    @Synchronized fun snapshot(): Reference? {
        track?.let { return Reference(reference, it.playbackHeadPosition / 3, true) }
        if (android.os.SystemClock.elapsedRealtime() >= tailUntil) tail = null
        return tail
    }

    @Synchronized fun stop() {
        track?.let {
            val end = (it.playbackHeadPosition / 3).coerceIn(0, reference.size)
            val last = reference.copyOfRange(maxOf(0, end - 4096), end)
            tail = Reference(last, last.size, false)
            tailUntil = android.os.SystemClock.elapsedRealtime() + 220
            it.pause()
        }
        track = null
        reference = FloatArray(0)
    }

    suspend fun play(pcm: ByteArray) = withContext(Dispatchers.IO) {
        check(pcm.isNotEmpty()) { "内置语音没有生成音频。" }
        val shorts = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val ref = FloatArray(shorts.limit() / 3) {
            (shorts.get() + shorts.get() + shorts.get()) / 98304f
        }
        val player = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(pcm.size).setTransferMode(AudioTrack.MODE_STATIC).build()
        try {
            check(player.write(pcm, 0, pcm.size) == pcm.size)
            val ctx = currentCoroutineContext()
            synchronized(this@SiriSpeaker) {
                ctx.ensureActive()
                track = player
                reference = ref
                player.play()
            }
            val deadline = android.os.SystemClock.elapsedRealtime() + pcm.size / 96L + 1500
            while (player.playbackHeadPosition < pcm.size / 2 && android.os.SystemClock.elapsedRealtime() < deadline) delay(20)
        } finally {
            synchronized(this@SiriSpeaker) { if (track === player) stop() }
            player.release()
        }
    }
}
