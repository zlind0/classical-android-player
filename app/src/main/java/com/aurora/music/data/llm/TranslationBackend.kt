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
    /**
     * 生成者标识：模型 + 翻译方式（`|audio` / `|text`）。
     *
     * 只写进缓存行用于诊断，**不参与命中判断**：换模型不会重译，只有换目标语言、
     * 原文变化（文字模式）或用户手动清空缓存才会重新生成。
     */
    val generatorKey: String
    /** 日志和界面里显示的翻译方式名称。 */
    val modeLabel: String get() = if (requiresAudio) "直接听音频" else "读取字幕文字"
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

    /**
     * 「读取字幕文字」模式的批量翻译：输入和输出都是 JSON，一行字幕对应一行译文。
     * 音频后端不实现（会抛异常），只有文字后端可用。
     */
    suspend fun translateJson(
        prompt: String,
        inputJson: String,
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
    override val generatorKey: String get() = "${spec.id}|audio"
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

    override suspend fun translateJson(
        prompt: String,
        inputJson: String,
        onReady: () -> Unit,
        onToken: (String) -> Unit,
    ): String = throw UnsupportedOperationException("当前是「直接听音频」模式，不支持文字翻译")
}

class LocalTextBackend(
    private val client: LlmClient,
    private val spec: LlmModelSpec,
    private val prefs: LlmGenerationPrefs,
) : TranslationBackend {
    override val modelId: String get() = spec.id
    override val modelTitle: String get() = spec.shortTitle
    override val generatorKey: String get() = "${spec.id}|text"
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

    override suspend fun translateJson(
        prompt: String,
        inputJson: String,
        onReady: () -> Unit,
        onToken: (String) -> Unit,
    ): String = client.generate(
        spec = spec,
        prefs = prefs,
        system = "",
        user = "$prompt\n\n$inputJson",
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
    override val generatorKey: String get() = "${modelId}|audio"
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

    override suspend fun translateJson(
        prompt: String,
        inputJson: String,
        onReady: () -> Unit,
        onToken: (String) -> Unit,
    ): String = throw UnsupportedOperationException("当前是「直接听音频」模式，不支持文字翻译")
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
    override val generatorKey: String get() = "${modelId}|text"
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

    override suspend fun translateJson(
        prompt: String,
        inputJson: String,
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
            user = "$prompt\n\n$inputJson",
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
    override val generatorKey: String get() = "${primary.generatorKey}->${fallback.generatorKey}"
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

    override suspend fun translateJson(
        prompt: String,
        inputJson: String,
        onReady: () -> Unit,
        onToken: (String) -> Unit,
    ): String = try {
        primary.translateJson(prompt, inputJson, onReady, onToken)
    } catch (c: CancellationException) {
        throw c
    } catch (t: Throwable) {
        // 文字模式下调用方只统计增量、不展示半截结果，所以直接透传流式回调，
        // tok/s 才能实时看到；失败后由 fallback 重新生成，结果以返回值为准。
        LlmDebug.i("TranslationBackend", "primary failed, fallback: ${t.message}")
        fallback.translateJson(prompt, inputJson, onReady, onToken)
    }
}
