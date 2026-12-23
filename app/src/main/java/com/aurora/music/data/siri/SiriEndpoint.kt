package com.aurora.music.data.siri

import kotlin.math.abs
import kotlin.math.sqrt

internal class SiriEndpoint {
    private var hesitation = 0
    fun resumedAfter(ms: Int) {
        if (ms >= 320) hesitation = (hesitation + ms.coerceAtMost(2000)) / 2
    }

    fun waitMs(text: String): Int {
        val words = text.replace(Regex("[\\p{P}\\s…]"), "")
        return when {
            words in setOf("上一首", "下一首", "暂停", "暂停播放", "继续播放", "停", "停止", "等等") -> 350
            words.isEmpty() -> 1200
            words.endsWith("嗯") || words.endsWith("呃") -> 4000
            listOf("的", "那个", "就是", "然后", "还有", "我想听", "帮我", "找一下", "播放", "换成", "要听")
                .any(words::endsWith) -> 3000
            words.endsWith("交响曲") || words.endsWith("协奏曲") || words.endsWith("奏鸣曲") -> 950 + hesitation
            words.startsWith("我想听") -> 1200 + hesitation
            else -> 640 + hesitation
        }
    }
}

/** One decision per 512 samples at 16 kHz. Keep playback gain constant until an interruption is confirmed. */
internal class SiriVoiceGate {
    private var consecutive = 0
    private var quiet = 0
    private var peak = 0
    var checkShort = false
        private set

    fun accept(probability: Float, echo: Boolean, playing: Boolean): Boolean {
        if (!echo && probability >= (if (playing) .65f else .5f)) {
            consecutive++
            quiet = 0
        } else {
            consecutive = 0
            quiet++
        }
        if (playing) peak = maxOf(peak, consecutive)
        checkShort = playing && quiet == 3 && peak in 3..6
        if (!playing || quiet >= 3) peak = 0
        return consecutive >= if (playing) 7 else 3
    }
}

// Compare a short microphone window with candidate render delays, including phase offsets.
internal fun siriEcho(mic: FloatArray, reference: FloatArray, head: Int): Boolean {
    var energy = 0f
    for (i in 0 until 384 step 3) energy += mic[i] * mic[i]
    if (energy < 1e-7f) return false
    for (offset in maxOf(0, head - 4096)..minOf(head, reference.size - 384) step 2) {
        var dot = 0f
        var power = 0f
        for (i in 0 until 384 step 3) {
            val x = reference[offset + i]
            dot += mic[i] * x
            power += x * x
        }
        if (power > 1e-7f && abs(dot) > .55f * sqrt(energy * power)) return true
    }
    return false
}

/** Only the main session loop can confirm a revision. Cancellation also invalidates queued results. */
internal class SiriRevision {
    val confirmed = kotlinx.coroutines.CompletableDeferred<Unit>()
    fun invalidate(): SiriRevision {
        confirmed.cancel()
        return SiriRevision()
    }
}
