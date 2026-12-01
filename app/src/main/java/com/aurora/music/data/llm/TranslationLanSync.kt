package com.aurora.music.data.llm

import android.os.SystemClock
import android.util.Log
import com.aurora.music.data.SettingsStore
import com.aurora.music.data.cast.CastDevice
import com.aurora.music.data.cast.CastDeviceKind
import com.aurora.music.data.cast.CastDiscovery
import com.aurora.music.data.cast.CastIdentity
import com.aurora.music.data.cast.TranslationLibraryProvider
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import okhttp3.OkHttpClient
import okhttp3.Request

// ---- 协议 ----

/**
 * `GET /translation/stats?lang=` 的轻量响应。
 * `count` 是请求语言下的条数，双方只比这个值；`total` 只为调试展示。
 */
data class TranslationSyncStats(
    @SerializedName("v") val version: Int = TranslationSyncWire.VERSION,
    @SerializedName("deviceId") val deviceId: String = "",
    @SerializedName("lang") val lang: String = "",
    @SerializedName("count") val count: Int = 0,
    @SerializedName("total") val total: Int = 0,
)

/** 单条译文。短键是为了让整库传输小一点（原文最长 300 字，库可能有上万条）。 */
data class TranslationSyncEntry(
    @SerializedName("s") val source: String = "",
    @SerializedName("t") val translated: String = "",
)

/** `GET /translation/all?lang=` 的全量响应。 */
data class TranslationSyncPayload(
    @SerializedName("v") val version: Int = TranslationSyncWire.VERSION,
    @SerializedName("deviceId") val deviceId: String = "",
    @SerializedName("lang") val lang: String = "",
    @SerializedName("count") val count: Int = 0,
    @SerializedName("entries") val entries: List<TranslationSyncEntry> = emptyList(),
)

/**
 * 翻译库同步的线上格式（纯 JVM，便于单测）。
 *
 * 版本不一致时服务端/客户端都当没看到处理，老版本 App 收到新字段也不会出错。
 */
object TranslationSyncWire {
    const val VERSION = 1

    private val gson = Gson()

    fun statsJson(deviceId: String, lang: String, count: Int, total: Int): String = gson.toJson(
        TranslationSyncStats(
            version = VERSION,
            deviceId = deviceId,
            lang = lang,
            count = count,
            total = total,
        ),
    )

    fun entriesJson(deviceId: String, lang: String, entries: List<TranslationSyncEntry>): String =
        gson.toJson(
            TranslationSyncPayload(
                version = VERSION,
                deviceId = deviceId,
                lang = lang,
                count = entries.size,
                entries = entries,
            ),
        )

    fun parseStats(json: String?): TranslationSyncStats? {
        if (json.isNullOrBlank()) return null
        val stats = runCatching { gson.fromJson(json, TranslationSyncStats::class.java) }.getOrNull()
            ?: return null
        if (stats.version != VERSION || stats.count < 0) return null
        return stats
    }

    fun parsePayload(json: String?): TranslationSyncPayload? {
        if (json.isNullOrBlank()) return null
        val payload = runCatching { gson.fromJson(json, TranslationSyncPayload::class.java) }.getOrNull()
            ?: return null
        if (payload.version != VERSION) return null
        return payload
    }

    /** 转成数据库条目；丢掉空字段和语言对不上的条目（对端可能刚换了语言）。 */
    fun toEntries(payload: TranslationSyncPayload, lang: String): List<SongTranslationDb.Entry> {
        if (payload.lang.isNotBlank() && payload.lang != lang) return emptyList()
        return payload.entries
            .asSequence()
            .filter { it.source.isNotBlank() && it.translated.isNotBlank() }
            .map {
                SongTranslationDb.Entry(
                    source = it.source,
                    translated = it.translated,
                    targetLang = lang,
                    updatedMs = 0L,
                )
            }
            .toList()
    }
}

/** 什么时候值得拉一次全量。 */
object TranslationSyncPolicy {
    /**
     * 条目数不同才同步；`lastPulledPeerCount` 是上次拉取时对端报的数量。
     * 对端数量没变说明再拉一次也不会得到新条目（冲突永远保留本机，本机也不会更少），
     * 直接跳过，避免两台设备因为“数量天然差一条”而每轮都传整个库。
     */
    fun shouldPull(localCount: Int, peerCount: Int, lastPulledPeerCount: Int?): Boolean =
        peerCount != localCount && peerCount != lastPulledPeerCount
}

/** 设置页展示的同步状态。 */
data class TranslationSyncStatus(
    val enabled: Boolean = true,
    /** 本机当前语言的条目数。 */
    val localCount: Int = 0,
    /** 最近一轮看到的那台设备。 */
    val peerName: String = "",
    val peerCount: Int = 0,
    val lastSyncAt: Long = 0L,
    val lastImported: Int = 0,
    val lastDevice: String = "",
)

/**
 * 局域网翻译缓存同步（客户端 + 服务端实现）。
 *
 * 行为：
 * - 常驻发现里的其他设备 → 问 `/translation/stats?lang=`；
 * - 条目数和自己不同 → 拉 `/translation/all?lang=` 全量，逐条并入本机；
 * - 同源同语言永远保留本机，同源异语言用对端当前语言条目覆盖（见 [SongTranslationDb.mergeFromPeer]）；
 * - 两边都跑一遍合并后，当前语言的条目数会一致。
 *
 * 触发：新设备出现（1.5s 防抖）、30s 定时、换网立即重试。全局只有一个 pass 在跑。
 */
class TranslationLanSync(
    private val discovery: CastDiscovery,
    private val db: SongTranslationDb,
    private val controller: SongTranslationController,
    private val log: SongTranslationLogStore,
    private val identity: CastIdentity,
    private val settings: SettingsStore,
    private val networkChanges: StateFlow<Long>? = null,
) : TranslationLibraryProvider {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()
    private val passMutex = Mutex()

    /** 每台设备上次拉取时对端报的条目数；对端没变就不再拉全量。 */
    private val lastPulledPeerCount = ConcurrentHashMap<String, Int>()

    @Volatile private var enabled = true

    private val _status = MutableStateFlow(TranslationSyncStatus())
    val status: StateFlow<TranslationSyncStatus> = _status.asStateFlow()

    init {
        scope.launch {
            settings.songTranslationLanSync.collect { on ->
                enabled = on
                _status.update { it.copy(enabled = on) }
                if (on) requestPass()
            }
        }
        // 设备列表变化（新设备上/下线）→ 防抖后同步一轮。
        scope.launch {
            discovery.devices
                .map { list ->
                    list.filter { it.kind == CastDeviceKind.APP && it.port > 0 && it.id != identity.id }
                        .map { "${it.id}@${it.host}:${it.port}" }
                        .sorted()
                        .joinToString("|")
                }
                .distinctUntilChanged()
                .collectLatest {
                    delay(SETTLE_MS)
                    requestPass()
                }
        }
        // 定时兜底：设备一直在，但上一轮因为它自己还在写库没同步成功。
        scope.launch {
            delay(SETTLE_MS)
            while (scope.isActive) {
                requestPass()
                delay(REFRESH_MS)
            }
        }
        // 换网后立刻重试，不等 30 秒。
        networkChanges?.let { flow ->
            scope.launch {
                flow.drop(1).collect {
                    delay(NETWORK_SETTLE_MS)
                    requestPass()
                }
            }
        }
        // 换目标语言后立刻换口径：先刷新本机条数，再同步一轮新语言的条目。
        scope.launch {
            controller.targetLanguage.drop(1).collect {
                refreshLocalCount()
                requestPass()
            }
        }
        // 服务端查询也要有初始值，设置页一打开就能看到本机条数。
        scope.launch { refreshLocalCount() }
    }

    // ---- 服务端 ----

    override fun translationStatsJson(lang: String): String? {
        if (!enabled) return null
        val count = runCatching { db.count(lang) }.getOrDefault(0)
        val total = runCatching { db.countAll() }.getOrDefault(count)
        return TranslationSyncWire.statsJson(identity.id, lang, count, total)
    }

    override fun translationEntriesJson(lang: String): String? {
        if (!enabled) return null
        val entries = runCatching { db.all(lang) }.getOrDefault(emptyList())
            .map { TranslationSyncEntry(source = it.source, translated = it.translated) }
        return TranslationSyncWire.entriesJson(identity.id, lang, entries)
    }

    // ---- 客户端 ----

    private fun requestPass() {
        scope.launch {
            if (!passMutex.tryLock()) return@launch
            try {
                syncPass()
            } catch (t: Throwable) {
                Log.w(TAG, "translation sync pass failed", t)
            } finally {
                passMutex.unlock()
            }
        }
    }

    private suspend fun syncPass() {
        if (!enabled) return
        val lang = controller.targetLanguage.value
        if (lang.isBlank()) return
        val local = runCatching { db.count(lang) }.getOrDefault(0)
        _status.update { it.copy(localCount = local) }
        freshDevices().forEach { device -> syncDevice(device, lang) }
    }

    /**
     * 只留最近还在广播的设备：UDP 发现的对端离线后不会从列表里自动消失，
     * 不过滤的话每一轮都要在它身上等 3 秒连接超时。
     */
    private fun freshDevices(): List<CastDevice> {
        val now = SystemClock.elapsedRealtime()
        return runCatching { discovery.devices.value }.getOrDefault(emptyList())
            .filter { it.kind == CastDeviceKind.APP && it.port > 0 && it.id != identity.id }
            .filter { it.lastSeen <= 0L || now - it.lastSeen < DEVICE_FRESH_MS }
            .distinctBy { it.id }
    }

    private suspend fun syncDevice(device: CastDevice, lang: String) {
        val stats = TranslationSyncWire.parseStats(fetch(statsUrl(device, lang))) ?: return
        val local = runCatching { db.count(lang) }.getOrDefault(0)
        _status.update {
            it.copy(
                localCount = local,
                peerName = device.name,
                peerCount = stats.count,
            )
        }
        if (!TranslationSyncPolicy.shouldPull(local, stats.count, lastPulledPeerCount[device.id])) return

        val startedAt = System.currentTimeMillis()
        val payload = TranslationSyncWire.parsePayload(fetch(entriesUrl(device, lang))) ?: return
        val incoming = TranslationSyncWire.toEntries(payload, lang)
        val result = runCatching { db.mergeFromPeer(incoming) }.getOrNull() ?: return
        // 记的是「拉取前」对端的数量：下次只有当对端又变多（通常是把本机条目合过去了）才再拉。
        lastPulledPeerCount[device.id] = stats.count
        val now = System.currentTimeMillis()
        if (result.added > 0) {
            controller.onExternalTranslationsChanged()
            log.record(
                SongTranslationLogEntry(
                    timeMs = now,
                    backend = "LOCAL-${device.name}",
                    targetLanguage = lang,
                    batchSize = stats.count,
                    parsedCount = result.added,
                    durationMs = now - startedAt,
                ),
            )
            Log.i(TAG, "merged ${result.added} entries from ${device.name} (${stats.count} total, $lang)")
        }
        _status.update {
            it.copy(
                localCount = runCatching { db.count(lang) }.getOrDefault(local),
                peerName = device.name,
                peerCount = stats.count,
                lastSyncAt = now,
                lastImported = result.added,
                lastDevice = device.name,
            )
        }
    }

    private fun refreshLocalCount() {
        val lang = controller.targetLanguage.value
        if (lang.isBlank()) return
        val local = runCatching { db.count(lang) }.getOrDefault(0)
        _status.update { it.copy(localCount = local) }
    }

    private fun statsUrl(device: CastDevice, lang: String): String =
        "${device.baseUrl}/translation/stats?lang=${enc(lang)}"

    private fun entriesUrl(device: CastDevice, lang: String): String =
        "${device.baseUrl}/translation/all?lang=${enc(lang)}"

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun fetch(url: String): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("X-Aurora-Device-Id", identity.id)
            .get()
            .build()
        client.newCall(req).execute().use { r -> if (r.isSuccessful) r.body?.string() else null }
    }.getOrNull()

    private companion object {
        const val TAG = "AuroraTranslationSync"
        const val SETTLE_MS = 1_500L
        const val REFRESH_MS = 30_000L
        const val NETWORK_SETTLE_MS = 700L
        const val DEVICE_FRESH_MS = 120_000L
    }
}
