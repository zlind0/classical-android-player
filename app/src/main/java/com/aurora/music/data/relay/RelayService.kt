package com.aurora.music.data.relay

import android.content.Context
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** 中继上缓存的书目元信息（客户端解密后）。 */
data class CachedBookMeta(
    val fileId: String,
    val path: String,
    val title: String,
    val author: String,
    val size: Long,
    val hasCover: Boolean,
    /** 中继侧 stat 的 mime；用于只有 file id 时选择本地解析器后缀。 */
    val mime: String = "",
    /** false = 旧缓存只有 file id，没有书名/作者。 */
    val hasMeta: Boolean,
)

/**
 * 公网中继的进程内服务：配置、连接、本机代理、快照身份。
 * 通过 [endpoint] 把自己伪装成一台「局域网设备」，同步逻辑无需区分传输方式。
 */
class RelayService(
    context: Context,
    /** 网络代次：Wi‑Fi⇄蜂窝切换时立刻重连，不等退避/心跳。 */
    networkChanges: StateFlow<Long>? = null,
) {

    data class Endpoint(
        val deviceId: String,
        val deviceName: String,
        val host: String,
        val port: Int,
    )

    data class State(
        val enabled: Boolean = false,
        val configured: Boolean = false,
        val connected: Boolean = false,
        val hostOnline: Boolean = false,
        val deviceId: String = "",
        val deviceName: String = "",
        val proxyPort: Int = 0,
        val libVersion: Long = 0,
        val storeUsed: Long = 0,
        val storeCap: Long = 0,
        val keyId: Long = 0,
        val lastError: String? = null,
        /** 中继明确拒绝认证，重试已停止；UI 应显示红色错误和删除入口。 */
        val authFailed: Boolean = false,
    )

    sealed class PairState {
        data object Idle : PairState()
        data object Joining : PairState()
        data class Failed(val message: String) : PairState()
        data class Joined(val deviceName: String) : PairState()
    }

    private val appContext = context.applicationContext
    val config = RelayConfig(appContext)
    private val client = RelayClient(config)
    private val store = RelayStore(appContext, config)
    private val proxy = RelayProxy(config, client, store)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val _pairState = MutableStateFlow<PairState>(PairState.Idle)
    val pairState: StateFlow<PairState> = _pairState.asStateFlow()

    private var identityJob: Job? = null

    init {
        // 冷启动时先用磁盘上的快照身份，避免重新同步前看不到中继设备。
        val cached = store.cachedVersion()
        if (cached != null) {
            _state.value = _state.value.copy(
                deviceId = cached.deviceId,
                deviceName = cached.deviceName,
                libVersion = cached.version,
                enabled = config.current.enabled,
                configured = config.current.isUsable(),
                keyId = config.current.keyId,
            )
        }
        // 换网后旧 TCP 连接可能已经半开：主动丢弃并立刻重连，同时刷新一次身份。
        networkChanges?.let { flow ->
            scope.launch {
                flow.drop(1).collect {
                    if (!config.current.isUsable()) return@collect
                    client.reconnectNow()
                    runCatching { refreshIdentity() }
                }
            }
        }
    }

    fun start() {
        val settings = config.current
        if (!settings.isUsable()) {
            _state.value = State(
                enabled = settings.enabled,
                configured = settings.isUsable(),
                keyId = settings.keyId,
            )
            return
        }
        client.start(scope)
        proxy.start(scope, settings.proxyPort)
        _state.value = _state.value.copy(
            enabled = true,
            configured = true,
            proxyPort = proxy.port,
            keyId = settings.keyId,
            lastError = null,
            authFailed = false,
        )
        identityJob?.cancel()
        identityJob = scope.launch {
            while (isActive) {
                refreshIdentity()
                delay(15_000)
            }
        }
    }

    private suspend fun refreshIdentity() {
        val status = client.status.value
        var error: String? = null
        if (!status.connected) {
            _state.value = _state.value.copy(
                connected = false,
                hostOnline = false,
                lastError = status.lastError,
                authFailed = status.authFailed,
            )
            return
        }
        val snapshot = runCatching { store.ensureSnapshot(client) }
            .onFailure { error = it.message }
            .getOrNull()
        val latest = client.status.value
        _state.value = _state.value.copy(
            connected = latest.connected,
            hostOnline = latest.hostOnline,
            libVersion = snapshot?.version ?: latest.libVersion,
            deviceId = snapshot?.deviceId ?: store.deviceId().orEmpty(),
            deviceName = snapshot?.deviceName ?: store.deviceName().orEmpty(),
            proxyPort = proxy.port,
            storeUsed = latest.storeUsed,
            storeCap = latest.storeCap,
            keyId = config.current.keyId,
            lastError = error ?: latest.lastError,
            authFailed = latest.authFailed,
        )
    }

    fun stop() {
        identityJob?.cancel()
        identityJob = null
        client.stop()
        proxy.stop()
        _state.value = _state.value.copy(connected = false, hostOnline = false, proxyPort = 0)
    }

    fun restart() {
        stop()
        start()
    }

    /**
     * 从 `podrelay://pair?...` 配对码加入：请求 NAS 的局域网接口，取回证书与密钥。
     * 返回 false 表示不是配对码。
     */
    fun acceptPairUri(raw: String?): Boolean {
        if (RelayRemotePairing.looksLike(raw)) {
            scope.launch {
                _pairState.value = PairState.Joining
                runCatching { RelayRemotePairing.decode(raw) }
                    .onSuccess { credentials ->
                        applyCredentials(
                            addr = credentials.relayAddr,
                            fingerprint = credentials.relayFingerprint,
                            certPem = credentials.certPem,
                            keyPem = credentials.keyPem,
                            mediaKey = credentials.mediaKeyB64,
                        )
                        _pairState.value = PairState.Joined(
                            credentials.deviceName.ifBlank { "公网中继" },
                        )
                    }
                    .onFailure { error ->
                        _pairState.value = PairState.Failed(error.message ?: "配对失败")
                    }
            }
            return true
        }
        val uri = RelayPairUri.parse(raw) ?: return false
        scope.launch {
            _pairState.value = PairState.Joining
            val deviceName = android.os.Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android"
            runCatching { RelayPairing.fetch(uri, deviceName) }
                .onSuccess { credentials ->
                    applyCredentials(
                        addr = credentials.relayAddr,
                        fingerprint = credentials.relayFingerprint,
                        certPem = credentials.certPem,
                        keyPem = credentials.keyPem,
                        mediaKey = credentials.mediaKeyB64,
                    )
                    _pairState.value = PairState.Joined(credentials.deviceName)
                }
                .onFailure { error ->
                    _pairState.value = PairState.Failed(error.message ?: "配对失败")
                }
        }
        return true
    }

    private fun applyCredentials(
        addr: String,
        fingerprint: String,
        certPem: String,
        keyPem: String,
        mediaKey: String,
    ) {
        val current = config.current
        config.save(
            current.copy(
                enabled = true,
                addr = addr,
                fingerprint = fingerprint,
                certPem = certPem,
                keyPem = keyPem,
                mediaKey = mediaKey,
            ),
        )
        store.clearSnapshot()
        restart()
    }

    fun clearPairState() {
        _pairState.value = PairState.Idle
    }

    fun saveSettings(settings: RelaySettings) {
        config.save(settings)
        store.clearSnapshot()
        restart()
    }

    /** 删除本机保存的中继配置、证书、密钥和快照。 */
    fun clearConfig() {
        stop()
        config.clear()
        store.clearSnapshot()
        _state.value = State()
        _pairState.value = PairState.Idle
    }

    /** 供 RemoteLibraryManager 使用的设备端点。 */
    fun endpoint(): Endpoint? {
        val state = _state.value
        if (!state.enabled || state.deviceId.isBlank() || state.proxyPort <= 0) return null
        return Endpoint(
            deviceId = state.deviceId,
            deviceName = state.deviceName.ifBlank { "公网中继" },
            host = "127.0.0.1",
            port = state.proxyPort,
        )
    }

    /**
     * 最新主机在线状态。直接读链路状态而不是 15 秒一次的身份刷新，
     * RemoteLibraryManager 刚探测完 /library/version 时就能拿到准确值。
     */
    fun hostOnlineNow(): Boolean = client.isConnected() && client.status.value.hostOnline

    /** 中继是否支持“完整缓存文件清单”（旧中继没有该能力位）。 */
    fun supportsCacheIndex(): Boolean = client.supportsCacheIndex()

    /** 中继上完整缓存的文件 id（小写 hex）；不支持/失败返回 null。 */
    suspend fun cachedFileIds(): Set<String>? {
        if (!client.supportsCacheIndex()) return null
        return runCatching { client.cacheIndex() }.getOrNull()
    }

    /** 中继是否支持加密 per-file meta / 缓存书目索引。 */
    fun supportsCacheMeta(): Boolean = client.supportsCacheMeta()

    /**
     * 中继上已缓存的电子书索引：有 meta 的解密后返回书名/作者；
     * 旧缓存没有 meta 时只返回 file id（[CachedBookMeta.hasMeta] = false）。
     * 不支持/失败返回 null。
     */
    suspend fun cachedBookMetas(): List<CachedBookMeta>? {
        if (!client.supportsCacheMeta()) return null
        val master = config.current.masterKey ?: return null
        return runCatching {
            client.cacheMetaIndex().mapNotNull { entry ->
                val hex = RelayFileId.hex(entry.fileId)
                if (entry.ct.isEmpty()) {
                    CachedBookMeta(hex, "", "", "", 0L, false, mime = entry.mime, hasMeta = false)
                } else {
                    runCatching {
                        val plain = RelayCrypto.openMeta(master, entry.fileId, entry.ct)
                        val obj = JsonParser.parseString(String(plain, Charsets.UTF_8)).asJsonObject
                        if (obj.get("kind")?.asString != "ebook") return@runCatching null
                        CachedBookMeta(
                            fileId = hex,
                            path = obj.get("path")?.asString.orEmpty(),
                            title = obj.get("title")?.asString.orEmpty(),
                            author = obj.get("author")?.asString.orEmpty(),
                            size = obj.get("size")?.asLong ?: 0L,
                            hasCover = obj.get("hasCover")?.asBoolean ?: false,
                            mime = entry.mime,
                            hasMeta = true,
                        )
                    }.getOrNull()
                }
            }
        }.getOrNull()
    }

    /**
     * 客户端读到一本只有 file id 的缓存书后，把 EPUB 内解析出的书名/作者
     * 加密回填给中继，下次就能按书名显示。
     */
    fun uploadEbookMeta(
        deviceId: String,
        path: String,
        title: String,
        author: String,
        size: Long,
        hasCover: Boolean,
    ) {
        if (title.isBlank() || path.isBlank()) return
        val fileId = RelayFileId.of("ebook", path)
        uploadMeta(deviceId, fileId, path, title, author, size, hasCover)
    }

    /** 只有 file id 的缓存书：路径未知，meta 里 path 留空，客户端继续用 `#id` 伪路径打开。 */
    fun uploadEbookMetaById(
        deviceId: String,
        fileIdHex: String,
        title: String,
        author: String,
        size: Long,
        hasCover: Boolean,
    ) {
        if (title.isBlank() || fileIdHex.length != 32) return
        val fileId = runCatching {
            ByteArray(16) { index ->
                fileIdHex.substring(index * 2, index * 2 + 2).toInt(16).toByte()
            }
        }.getOrNull() ?: return
        uploadMeta(deviceId, fileId, "", title, author, size, hasCover)
    }

    private fun uploadMeta(
        deviceId: String,
        fileId: ByteArray,
        path: String,
        title: String,
        author: String,
        size: Long,
        hasCover: Boolean,
    ) {
        if (!client.supportsCacheMeta()) return
        val relayDevice = store.deviceId()
        if (!relayDevice.isNullOrBlank() && deviceId != relayDevice) return
        val master = config.current.masterKey ?: return
        val payload = JsonObject().apply {
            addProperty("kind", "ebook")
            addProperty("path", path)
            addProperty("title", title)
            addProperty("author", author)
            addProperty("size", size)
            addProperty("hasCover", hasCover)
        }
        val sealed = runCatching {
            RelayCrypto.sealMeta(master, fileId, payload.toString().toByteArray(Charsets.UTF_8))
        }.getOrNull() ?: return
        client.sendFileMeta(fileId, sealed)
    }

    fun currentState(): State = _state.value

    fun keyId(): Long = config.current.keyId
}
