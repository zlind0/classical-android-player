package com.aurora.music.data.llm

import android.content.Context
import com.aurora.music.data.AiNetwork
import com.aurora.music.data.OnlineLlmConfig
import com.aurora.music.data.llm.service.LlmClient
import com.aurora.music.data.llm.service.LlmLoadStatus
import kotlinx.coroutines.CancellationException
import com.aurora.music.data.remote.LlmClient as OnlineLlmClient

/**
 * 翻译后端抽象：有声书翻译既可能走本地多模态模型，也可能走在线端点，
 * 还可能先本地 ASR 再交给文字模型翻译。会话只依赖这个接口。
 */
interface TranslationBackend {
    val modelId: String
    val modelTitle: String
    /** false = 只用字幕文字，不需要切音频。 */
    val requiresAudio: Boolean
    /** 是否用到本机 :llm 服务；只用在线端点时不需要拉起本地模型服务。 */
    val usesLocalModel: Boolean
    val loadStatus: LlmLoadStatus
    /** 本地模型界面开着才提交请求；在线后端始终可用。 */
    val isActive: Boolean get() = true
    val loadMessage: String get() = ""
    fun prepare()
    suspend fun translate(
        wavBytes: ByteArray?,
        sourceText: String,
        prompt: String,
        onReady: () -> Unit,
        onToken: (String) -> Unit,
    ): String
}

class LocalAudioBackend(
    private val client: LlmClient,
    private val spec: LlmModelSpec,
    private val prefs: LlmGenerationPrefs,
) : TranslationBackend {
    override val modelId: String get() = spec.id
    override val modelTitle: String get() = spec.shortTitle
    override val requiresAudio: Boolean get() = true
    override val usesLocalModel: Boolean get() = true
    override val loadStatus: LlmLoadStatus get() = client.state.value.load
    override val isActive: Boolean get() = client.isActive
    override val loadMessage: String get() = client.state.value.message
    override fun prepare() = client.load(spec, prefs)
    override suspend fun translate(
        wavBytes: ByteArray?,
        sourceText: String,
        prompt: String,
        onReady: () -> Unit,
        onToken: (String) -> Unit,
    ): String = client.translate(
        spec = spec,
        prefs = prefs,
        wavBytes = requireNotNull(wavBytes) { "这一段没有可读取的音频" },
        prompt = prompt,
        onReady = onReady,
        onToken = onToken,
    )
}

class LocalTextBackend(
    private val client: LlmClient,
    private val spec: LlmModelSpec,
    private val prefs: LlmGenerationPrefs,
) : TranslationBackend {
    override val modelId: String get() = spec.id
    override val modelTitle: String get() = spec.shortTitle
    override val requiresAudio: Boolean get() = false
    override val usesLocalModel: Boolean get() = true
    override val loadStatus: LlmLoadStatus get() = client.state.value.load
    override val isActive: Boolean get() = client.isActive
    override val loadMessage: String get() = client.state.value.message
    override fun prepare() = client.load(spec, prefs)
    override suspend fun translate(
        wavBytes: ByteArray?,
        sourceText: String,
        prompt: String,
        onReady: () -> Unit,
        onToken: (String) -> Unit,
    ): String = client.generate(
        spec = spec,
        prefs = prefs,
        system = "",
        user = "$prompt\n\n原文：\n$sourceText",
        onReady = onReady,
        onToken = onToken,
    )
}

class OnlineAudioBackend(
    private val context: Context,
    private val client: OnlineLlmClient,
    private val config: OnlineLlmConfig,
    private val maxTokens: Int,
    private val temperature: Float,
) : TranslationBackend {
    override val modelId: String get() = "online:${config.id}:${config.model}"
    override val modelTitle: String get() = "${config.name} · ${config.model}"
    override val requiresAudio: Boolean get() = true
    override val usesLocalModel: Boolean get() = false
    override val loadStatus: LlmLoadStatus get() = LlmLoadStatus.READY
    override fun prepare() = Unit
    override suspend fun translate(
        wavBytes: ByteArray?,
        sourceText: String,
        prompt: String,
        onReady: () -> Unit,
        onToken: (String) -> Unit,
    ): String {
        if (!AiNetwork.isAvailable(context)) throw IllegalStateException("网络不可用")
        onReady()
        return client.translateAudio(
            endpoint = config.endpoint,
            apiKey = config.apiKey,
            model = config.model,
            prompt = prompt,
            wavBytes = requireNotNull(wavBytes) { "这一段没有可读取的音频" },
            maxTokens = maxTokens,
            temperature = temperature,
            onToken = onToken,
        )
    }
}

class OnlineTextBackend(
    private val context: Context,
    private val client: OnlineLlmClient,
    private val config: OnlineLlmConfig,
    private val maxTokens: Int,
    private val temperature: Float,
) : TranslationBackend {
    override val modelId: String get() = "online:${config.id}:${config.model}"
    override val modelTitle: String get() = "${config.name} · ${config.model}"
    override val requiresAudio: Boolean get() = false
    override val usesLocalModel: Boolean get() = false
    override val loadStatus: LlmLoadStatus get() = LlmLoadStatus.READY
    override fun prepare() = Unit
    override suspend fun translate(
        wavBytes: ByteArray?,
        sourceText: String,
        prompt: String,
        onReady: () -> Unit,
        onToken: (String) -> Unit,
    ): String {
        if (!AiNetwork.isAvailable(context)) throw IllegalStateException("网络不可用")
        onReady()
        val acc = StringBuilder()
        client.chatStream(
            endpoint = config.endpoint,
            apiKey = config.apiKey,
            model = config.model,
            system = "",
            user = "$prompt\n\n原文：\n$sourceText",
            maxTokens = maxTokens,
            temperature = temperature,
        ) { delta ->
            acc.append(delta)
            onToken(delta)
            true
        }
        return acc.toString().trim()
    }
}

/**
 * 在线优先、失败降级本地。主后端产生的增量先缓存在这里，只有整段成功才
 * 交给界面；否则丢掉半截结果，直接让本地后端从头生成。
 */
class FallbackBackend(
    private val primary: TranslationBackend,
    private val fallback: TranslationBackend,
) : TranslationBackend {
    override val modelId: String get() = "${primary.modelId}->${fallback.modelId}"
    override val modelTitle: String get() = "${primary.modelTitle} → ${fallback.modelTitle}"
    override val requiresAudio: Boolean get() = primary.requiresAudio
    override val usesLocalModel: Boolean get() = primary.usesLocalModel || fallback.usesLocalModel
    override val loadStatus: LlmLoadStatus get() = primary.loadStatus
    override val isActive: Boolean get() = primary.isActive
    override val loadMessage: String get() = primary.loadMessage
    override fun prepare() = primary.prepare()
    override suspend fun translate(
        wavBytes: ByteArray?,
        sourceText: String,
        prompt: String,
        onReady: () -> Unit,
        onToken: (String) -> Unit,
    ): String {
        val buffered = StringBuilder()
        val result = try {
            primary.translate(
                wavBytes = wavBytes,
                sourceText = sourceText,
                prompt = prompt,
                onReady = onReady,
                onToken = { delta -> buffered.append(delta) },
            )
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            LlmDebug.i("TranslationBackend", "primary failed, fallback: ${t.message}")
            return fallback.translate(wavBytes, sourceText, prompt, onReady, onToken)
        }
        if (buffered.isNotEmpty()) onToken(buffered.toString())
        return result
    }
}
