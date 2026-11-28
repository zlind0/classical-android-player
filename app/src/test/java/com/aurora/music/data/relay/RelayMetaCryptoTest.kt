package com.aurora.music.data.relay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayMetaCryptoTest {

    @Test
    fun metaRoundtripAndTamper() {
        val master = ByteArray(32) { it.toByte() }
        val fileId = ByteArray(16) { 3 }
        val plain = """{"kind":"ebook","path":"/books/a.epub"}""".toByteArray()
        val sealed = RelayCrypto.sealMeta(master, fileId, plain)
        assertArrayEquals(plain, RelayCrypto.openMeta(master, fileId, sealed))

        val broken = sealed.copyOf()
        broken[13] = (broken[13].toInt() xor 1).toByte()
        assertTrue(runCatching { RelayCrypto.openMeta(master, fileId, broken) }.isFailure)
        assertTrue(runCatching { RelayCrypto.openMeta(master, ByteArray(16) { 4 }, sealed) }.isFailure)
    }
}