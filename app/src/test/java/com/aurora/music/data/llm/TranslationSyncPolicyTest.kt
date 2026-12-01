package com.aurora.music.data.llm

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 条目数不同才拉全量；对端上次拉过之后数量没变就不再重复传整个库。 */
class TranslationSyncPolicyTest {

    @Test
    fun equalCountsNeverPull() {
        assertFalse(TranslationSyncPolicy.shouldPull(localCount = 0, peerCount = 0, lastPulledPeerCount = null))
        assertFalse(TranslationSyncPolicy.shouldPull(localCount = 100, peerCount = 100, lastPulledPeerCount = null))
        // 即使上次拉到过别的数量，现在一致了也不拉。
        assertFalse(TranslationSyncPolicy.shouldPull(localCount = 100, peerCount = 100, lastPulledPeerCount = 90))
    }

    @Test
    fun differentCountsPullOnce() {
        assertTrue(TranslationSyncPolicy.shouldPull(localCount = 100, peerCount = 120, lastPulledPeerCount = null))
        // 对端比本机少也要拉：并集里可能仍有本机缺的条目。
        assertTrue(TranslationSyncPolicy.shouldPull(localCount = 120, peerCount = 100, lastPulledPeerCount = null))
        // 本机清空后对端有内容 → 拉。
        assertTrue(TranslationSyncPolicy.shouldPull(localCount = 0, peerCount = 8, lastPulledPeerCount = null))
    }

    @Test
    fun unchangedPeerDoesNotRepull() {
        // 已经拉过 120 条那版，对端还是 120 → 再拉也拿不到新条目。
        assertFalse(TranslationSyncPolicy.shouldPull(localCount = 100, peerCount = 120, lastPulledPeerCount = 120))
        // 对端数量又变了（通常是它把本机条目合过去了）→ 再拉一次。
        assertTrue(TranslationSyncPolicy.shouldPull(localCount = 100, peerCount = 135, lastPulledPeerCount = 120))
        // 对端删了条目：数量变了但本机保留自己的，只会拉这一次。
        assertTrue(TranslationSyncPolicy.shouldPull(localCount = 100, peerCount = 80, lastPulledPeerCount = 120))
    }
}
