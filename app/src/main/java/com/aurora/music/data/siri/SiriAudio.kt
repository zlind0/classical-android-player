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
import androidx.core.content.ContextCompat
import com.aurora.music.data.AiTaskId
import com.aurora.music.data.AppContainer
import com.aurora.music.data.subtitle.SubtitleEngine
import com.aurora.music.tts.TtsWav
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlin.math.sqrt

@SuppressLint("MissingPermission")
internal suspend fun recordSiri(
    context: Context,
    finish: () -> Boolean,
    onLevel: (Float) -> Unit,
    onStarted: suspend () -> Unit,
): ByteArray = withContext(Dispatchers.IO) {
    check(ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
        PackageManager.PERMISSION_GRANTED) { "请允许 Siri 使用麦克风。" }
    val rate = 16000
    val minimumFrames = rate * 4
    val channel = AudioFormat.CHANNEL_IN_MONO
    val encoding = AudioFormat.ENCODING_PCM_16BIT
    val minimum = AudioRecord.getMinBufferSize(rate, channel, encoding)
    check(minimum > 0) { "麦克风无法录音。" }
    val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, channel, encoding,
        maxOf(minimum, 3200))
    val samples = ShortArray(320)
    val chunk = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
    val pcm = ByteArrayOutputStream()
    var frames = 0
    var activeFrames = 0
    var lastVoice = 0
    var floor = 0.005f
    try {
        check(recorder.state == AudioRecord.STATE_INITIALIZED) { "麦克风无法录音。" }
        recorder.startRecording()
        check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "麦克风无法录音。" }
        onStarted()
        while (frames < rate * 30) {
            currentCoroutineContext().ensureActive()
            val count = recorder.read(samples, 0, samples.size)
            check(count > 0) { "麦克风录音已中断。" }
            chunk.clear()
            var sum = 0.0
            for (index in 0 until count) {
                val sample = samples[index]
                chunk.putShort(sample)
                val value = sample / 32768.0
                sum += value * value
            }
            pcm.write(chunk.array(), 0, count * 2)
            frames += count
            val rms = sqrt(sum / count).toFloat()
            onLevel(siriMicrophoneLevel(rms, floor))
            if (rms > maxOf(0.012f, floor * 3)) {
                activeFrames += count
                lastVoice = frames
            } else {
                floor = floor * 0.98f + rms * 0.02f
            }
            if (frames >= minimumFrames &&
                (finish() || (activeFrames >= rate / 7 && frames - lastVoice > rate * 9 / 10))
            ) break
            if (activeFrames < rate / 7 && frames >= rate * 8) break
        }
        pcm.toByteArray()
    } finally {
        runCatching { recorder.stop() }
        recorder.release()
        onLevel(0f)
    }
}

internal fun siriMicrophoneLevel(rms: Float, noiseFloor: Float): Float {
    val quiet = maxOf(.008f, noiseFloor * 2f)
    val loud = maxOf(.09f, quiet * 4f)
    return sqrt(((rms - quiet) / (loud - quiet)).coerceIn(0f, 1f))
}

internal suspend fun transcribeSiri(container: AppContainer, pcm: ByteArray): String = withContext(Dispatchers.IO) {
    val preferred = container.settingsStore.subtitlePrefs.first().modelId
    val model = container.asrModels.pickUsable(preferred)
        ?: error("请先在「AI智能 → 本地模型」安装语音识别模型。")
    val vad = container.asrModels.ensureVadModel()
    val threads = container.settingsStore.aiTaskPrefs(AiTaskId.AUDIOBOOK_SUBTITLE).first().threads
    SubtitleEngine(model, container.asrModels.modelDir(model), vad, threads).use { engine ->
        check(engine.prepare()) { "当前语音识别模型无法启动。" }
        val samples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val floats = FloatArray(samples.remaining()) { samples.get().toFloat() / 32768f }
        engine.feed(floats, flush = true).joinToString(" ") { it.text.trim() }.trim()
    }
}

internal fun siriRecordingWav(pcm: ByteArray): ByteArray = TtsWav.encodeWav(16000, 1, 16, pcm)

internal suspend fun playSiriSpeech(pcm: ByteArray) = withContext(Dispatchers.IO) {
    check(pcm.isNotEmpty()) { "内置语音没有生成音频。" }
    val track = AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setAudioFormat(AudioFormat.Builder().setSampleRate(48000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
        .setBufferSizeInBytes(pcm.size).setTransferMode(AudioTrack.MODE_STATIC).build()
    try {
        check(track.write(pcm, 0, pcm.size) == pcm.size) { "无法播放内置语音。" }
        track.play()
        val frames = pcm.size / 2
        val deadline = android.os.SystemClock.elapsedRealtime() + frames * 1000L / 48000 + 1500
        while (track.playbackHeadPosition < frames && android.os.SystemClock.elapsedRealtime() < deadline) delay(25)
    } finally {
        track.release()
    }
}
