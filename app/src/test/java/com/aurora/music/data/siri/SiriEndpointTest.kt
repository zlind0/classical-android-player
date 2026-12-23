package com.aurora.music.data.siri

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

class SiriEndpointTest {
    @Test fun pauseDependsOnPhraseAndRecentHesitation() {
        val endpoint = SiriEndpoint()
        assertEquals(350, endpoint.waitMs("下一首。"))
        assertTrue(endpoint.waitMs("我想听那个……") >= 3000)
        assertTrue(endpoint.waitMs("马勒的，") >= 3000)
        assertEquals(4000, endpoint.waitMs("嗯…"))
        val initial = endpoint.waitMs("第五交响曲")
        endpoint.resumedAfter(1500)
        assertTrue(endpoint.waitMs("第五交响曲") > initial)
        assertEquals(350, endpoint.waitMs("暂停"))
    }

    @Test fun interruptedRevisionCannotCommit() {
        val old = SiriRevision()
        val new = old.invalidate()
        assertFalse(old.confirmed.complete(Unit))
        assertTrue(new.confirmed.complete(Unit))
        assertNotSame(new, new.invalidate())
    }

    @Test fun echoAndTransientDoNotInterrupt() {
        val gate = SiriVoiceGate()
        repeat(20) { assertFalse(gate.accept(.99f, true, true)) }
        assertFalse(gate.checkShort)
        repeat(3) { assertFalse(gate.accept(.99f, false, true)) }
        assertFalse(gate.checkShort)
        repeat(3) { assertFalse(gate.accept(.1f, false, true)) }
        assertTrue(gate.checkShort)
        repeat(6) { assertFalse(gate.accept(.9f, false, true)) }
        assertTrue(gate.accept(.9f, false, true))
        repeat(3) { gate.accept(.1f, false, true) }
        assertFalse(gate.checkShort)
    }

    @Test fun intermittentSpeechDuringPlaybackNeverConfirmsAnInterruption() {
        val gate = SiriVoiceGate()
        repeat(10) {
            repeat(6) { assertFalse(gate.accept(.9f, false, true)) }
            repeat(3) { assertFalse(gate.accept(.9f, true, true)) }
        }
    }

    @Test fun delayedEchoIsDetectedButUnrelatedAudioPasses() {
        val random = Random(123)
        val reference = FloatArray(8000) { random.nextFloat() - .5f }
        val mic = FloatArray(512) { reference[it + 4200] * -.2f }
        assertTrue(siriEcho(mic, reference, 6000))
        assertFalse(siriEcho(FloatArray(512) { random.nextFloat() - .5f }, reference, 6000))
        assertFalse(siriEcho(FloatArray(512), reference, 0))
    }
}
