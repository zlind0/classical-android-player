package com.aurora.music.data

import android.os.SystemClock
import android.util.Log
import com.aurora.music.data.cast.CastDevice
import com.aurora.music.data.cast.CastDeviceKind
import com.aurora.music.data.cast.CastDiscovery
import com.aurora.music.data.cast.CastIdentity
import com.aurora.music.data.cast.IntroCacheLibraryProvider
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

/** `GET /intro/stats` 的轻量响应，只比较条目数。 */
data class IntroSyncStats(
    @SerializedName("v") val version: Int = IntroSyncWire.VERSION,
    @SerializedName("deviceId") val deviceId: String = "",
    @SerializedName("count") val count: Int = 0,
    @SerializedName("detailed") val detailed: Int = 0,
    @SerializedName("brief") val brief: Int = 0,
)

/** 单条介绍：标题、类型（detailed / brief）、正文与生成模型。 */
data class IntroSyncEntry(
    @SerializedName("t") val title: String = "",
    @SerializedName("k") val kind: String = "",
    @SerializedName("c") val content: String = "",
    @SerializedName("m") val model: String = "",
    @SerializedName("s") val sections: String? = null,
    @SerializedName("ri") val requestId: String? = null,
    @SerializedName("rt") val requestTitle: String? = null,
    @SerializedName("mt") val movementTitle: String? = null,
    @SerializedName("mi") val movementIndex: Int? = null,
    @SerializedName("i") val identity: String? = null,
)

/** `GET /intro/all` 的全量响应。 */
data class IntroSyncPayload(
    @SerializedName("v") val version: Int = IntroSyncWire.VERSION,
    @SerializedName("deviceId") val deviceId: String = "",
    @SerializedName("count") val count: Int = 0,
    @SerializedName("entries") val entries: List<IntroSyncEntry> = emptyList(),
)

/** 介绍缓存同步的线上格式（纯 JVM，便于单测）。 */
object IntroSyncWire {
    const val VERSION = 1

    private val gson = Gson()

    fun statsJson(deviceId: String, count: Int, detailed: Int, brief: Int): String =
        gson.toJson(
            IntroSyncStats(
                version = VERSION,
                deviceId = deviceId,
                count = count,
                detailed = detailed,
                brief = brief,
            ),
        )

    fun entriesJson(deviceId: String, entries: List<IntroSyncEntry>): String = gson.toJson(
        IntroSyncPayload(
            version = VERSION,
            deviceId = deviceId,
            count = entries.size,
            entries = entries,
        ),
    )

    fun parseStats(json: String?): IntroSyncStats? {
        if (json.isNullOrBlank()) return null
        val stats = runCatching { gson.fromJson(json, IntroSyncStats::class.java) }.getOrNull()
            ?: return null
        if (stats.version != VERSION || stats.count < 0) return null
        return stats
    }

    fun parsePayload(json: String?): IntroSyncPayload? {
        if (json.isNullOrBlank()) return null
        val payload = runCatching { gson.fromJson(json, IntroSyncPayload::class.java) }.getOrNull()
            ?: return null
        if (payload.version != VERSION) return null
        return payload
    }

    fun fromEntry(entry: SongIntroCacheDb.Entry): IntroSyncEntry {
        val sections = if (entry.kind == IntroKind.DETAILED) decodeIntroSections(entry.content) else emptyList()
        val structured = sections.isNotEmpty()
        return IntroSyncEntry(
            title = entry.title,
            kind = entry.kind.dbValue,
            // 老版本仍会直接朗读 content。新版从可选字段恢复段落和关键词。
            content = if (structured) sections.joinToString("\n") { it.text } else entry.content,
            model = entry.model,
            sections = entry.content.takeIf { structured },
            requestId = entry.requestId,
            requestTitle = entry.requestTitle,
            movementTitle = entry.movementTitle,
            movementIndex = entry.movementIndex,
            identity = entry.identity.takeIf(String::isNotEmpty),
        )
    }

    /** 转成数据库条目；丢掉空字段和无法识别的类型。 */
    fun toEntries(payload: IntroSyncPayload): List<SongIntroCacheDb.Entry> {
        return payload.entries
            .asSequence()
            .filter { it.title.isNotBlank() && it.content.isNotBlank() }
            .mapNotNull { entry ->
                val kind = when (entry.kind) {
                    IntroKind.DETAILED.dbValue -> IntroKind.DETAILED
                    IntroKind.BRIEF.dbValue -> IntroKind.BRIEF
                    else -> return@mapNotNull null
                }
                SongIntroCacheDb.Entry(
                    title = entry.title,
                    kind = kind,
                    content = entry.sections?.takeIf {
                        kind == IntroKind.DETAILED && decodeIntroSections(it).isNotEmpty()
                    } ?: entry.content,
                    model = entry.model,
                    requestId = entry.requestId,
                    requestTitle = entry.requestTitle,
                    movementTitle = entry.movementTitle,
                    movementIndex = entry.movementIndex,
                    identity = entry.identity.orEmpty(),
                )
            }
            .toList()
    }
}

/** 什么时候值得拉一次全量；和译文同步同一套判断。 */
object IntroSyncPolicy {
    fun shouldPull(localCount: Int, peerCount: Int, lastPulledPeerCount: Int?): Boolean =
        peerCount != localCount && peerCount != lastPulledPeerCount
}

/** 设置页展示的介绍同步状态。 */
data class IntroSyncStatus(
    val enabled: Boolean = true,
    val localCount: Int = 0,
    val localDetailed: Int = 0,
    val localBrief: Int = 0,
    val peerName: String = "",
    val peerCount: Int = 0,
    val lastSyncAt: Long = 0L,
    val lastImported: Int = 0,
    val lastDevice: String = "",
)

/**
 * 局域网歌曲介绍缓存同步（客户端 + 服务端实现）。
 *
 * 行为与 [com.aurora.music.data.llm.TranslationLanSync] 一致：
 * - 常驻发现里的其他设备 → 问 `/intro/stats`；
 * - 条目数和自己不同 → 拉 `/intro/all` 全量，逐条并入本机；
 * - 同标题同类型永远保留本机，只补缺失条目；
 * - 新设备出现（1.5s 防抖）、30s 定时、换网立即重试。
 */
class IntroCacheSync(
    private val discovery: CastDiscovery,
    private val db: SongIntroCacheDb,
    private val identity: CastIdentity,
    private val settings: SettingsStore,
    private val networkChanges: StateFlow<Long>? = null,
) : IntroCacheLibraryProvider {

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

    private val _status = MutableStateFlow(IntroSyncStatus())
    val status: StateFlow<IntroSyncStatus> = _status.asStateFlow()

    init {
        scope.launch {
            settings.introLanSync.collect { on ->
                enabled = on
                _status.update { it.copy(enabled = on) }
                if (on) requestPass()
            }
        }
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
        scope.launch {
            delay(SETTLE_MS)
            while (scope.isActive) {
                requestPass()
                delay(REFRESH_MS)
            }
        }
        networkChanges?.let { flow ->
            scope.launch {
                flow.drop(1).collect {
                    delay(NETWORK_SETTLE_MS)
                    requestPass()
                }
            }
        }
        scope.launch { refreshLocalCount() }
    }

    // ---- 服务端 ----

    override fun introStatsJson(): String? {
        if (!enabled) return null
        val counts = runCatching { db.counts() }.getOrNull() ?: return null
        return IntroSyncWire.statsJson(
            deviceId = identity.id,
            count = counts.total,
            detailed = counts.detailed,
            brief = counts.brief,
        )
    }

    override fun introEntriesJson(): String? {
        if (!enabled) return null
        val entries = runCatching { db.all() }.getOrDefault(emptyList())
            .map(IntroSyncWire::fromEntry)
        return IntroSyncWire.entriesJson(identity.id, entries)
    }

    // ---- 客户端 ----

    private fun requestPass() {
        scope.launch {
            if (!passMutex.tryLock()) return@launch
            try {
                syncPass()
            } catch (t: Throwable) {
                Log.w(TAG, "intro sync pass failed", t)
            } finally {
                passMutex.unlock()
            }
        }
    }

    private suspend fun syncPass() {
        if (!enabled) return
        refreshLocalCount()
        freshDevices().forEach { device -> syncDevice(device) }
    }

    private fun freshDevices(): List<CastDevice> {
        val now = SystemClock.elapsedRealtime()
        return runCatching { discovery.devices.value }.getOrDefault(emptyList())
            .filter { it.kind == CastDeviceKind.APP && it.port > 0 && it.id != identity.id }
            .filter { it.lastSeen <= 0L || now - it.lastSeen < DEVICE_FRESH_MS }
            .distinctBy { it.id }
    }

    private suspend fun syncDevice(device: CastDevice) {
        val stats = IntroSyncWire.parseStats(fetch(statsUrl(device))) ?: return
        val local = runCatching { db.counts() }.getOrDefault(SongIntroCacheDb.CacheStats())
        _status.update {
            it.copy(
                localCount = local.total,
                localDetailed = local.detailed,
                localBrief = local.brief,
                peerName = device.name,
                peerCount = stats.count,
            )
        }
        if (!IntroSyncPolicy.shouldPull(local.total, stats.count, lastPulledPeerCount[device.id])) return

        val startedAt = System.currentTimeMillis()
        val payload = IntroSyncWire.parsePayload(fetch(entriesUrl(device))) ?: return
        val incoming = IntroSyncWire.toEntries(payload)
        val result = runCatching { db.mergeFromPeer(incoming) }.getOrNull() ?: return
        lastPulledPeerCount[device.id] = stats.count
        val now = System.currentTimeMillis()
        if (result.added > 0) {
            Log.i(
                TAG,
                "merged ${result.added} intros from ${device.name} (${stats.count} total, ${now - startedAt}ms)",
            )
        }
        val after = runCatching { db.counts() }.getOrDefault(local)
        _status.update {
            it.copy(
                localCount = after.total,
                localDetailed = after.detailed,
                localBrief = after.brief,
                peerName = device.name,
                peerCount = stats.count,
                lastSyncAt = now,
                lastImported = result.added,
                lastDevice = device.name,
            )
        }
    }

    private fun refreshLocalCount() {
        val counts = runCatching { db.counts() }.getOrNull() ?: return
        _status.update {
            it.copy(
                localCount = counts.total,
                localDetailed = counts.detailed,
                localBrief = counts.brief,
            )
        }
    }

    private fun statsUrl(device: CastDevice): String = "${device.baseUrl}/intro/stats"

    private fun entriesUrl(device: CastDevice): String = "${device.baseUrl}/intro/all"

    private fun fetch(url: String): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("X-Aurora-Device-Id", identity.id)
            .get()
            .build()
        client.newCall(req).execute().use { r -> if (r.isSuccessful) r.body?.string() else null }
    }.getOrNull()

    private companion object {
        const val TAG = "AuroraIntroSync"
        const val SETTLE_MS = 1_500L
        const val REFRESH_MS = 30_000L
        const val NETWORK_SETTLE_MS = 700L
        const val DEVICE_FRESH_MS = 120_000L
    }
}
