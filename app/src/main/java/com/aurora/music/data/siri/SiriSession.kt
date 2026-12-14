package com.aurora.music.data.siri

import android.content.Context
import com.aurora.music.data.AiTaskId
import com.aurora.music.data.AiTaskPrefs
import com.aurora.music.data.AppContainer
import com.aurora.music.data.llm.LlmGenerationPrefs
import com.aurora.music.data.remote.ChatMessage
import com.aurora.music.model.Song
import com.google.gson.Gson
import com.google.gson.JsonObject
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class SiriPhase { READY, LISTENING, THINKING, SPEAKING }
internal data class SiriLine(val text: String, val activity: Boolean = false, val user: Boolean = false)
internal data class SiriState(
    val visible: Boolean = false,
    val phase: SiriPhase = SiriPhase.READY,
    val lines: List<SiriLine> = emptyList(),
)

internal class SiriSession(
    private val context: Context,
    private val container: AppContainer,
    private val scope: CoroutineScope,
    private val setMusicPaused: (token: String, paused: Boolean) -> Unit,
    private val nowPlaying: () -> Map<String, Any>,
    private val playback: suspend (List<Song>, List<Song>, Boolean) -> Boolean,
) {
    private val gson = Gson()
    private val _state = MutableStateFlow(SiriState())
    val state = _state.asStateFlow()
    private val _level = MutableStateFlow(0f)
    val level = _level.asStateFlow()
    private var job: Job? = null
    private var sessionId = ""
    private var library: SiriLibrary? = null
    private var conversation = SiriConversation()
    @Volatile private var finishRecording = false

    fun activate() {
        if (_state.value.phase == SiriPhase.LISTENING) {
            finishRecording = true
            return
        }
        if (job?.isActive == true) return
        if (!_state.value.visible) {
            sessionId = UUID.randomUUID().toString()
            library = null
            _state.value = SiriState(visible = true)
        }
        val activeSession = sessionId
        job = scope.launch {
            try {
                while (true) {
                    val text = hear()
                    if (text.isBlank()) {
                        line("没有听清。点麦克风再说一次。")
                        break
                    }
                    line(text, user = true)
                    log("用户", text)
                    if (!respond(text)) break
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                line(error.message ?: "Siri 请求失败，请重试。")
            } finally {
                if (_state.value.visible && sessionId == activeSession) phase(SiriPhase.READY)
            }
        }
    }

    fun close() {
        job?.cancel()
        conversation = SiriConversation()
        library = null
        _state.value = SiriState()
        _level.value = 0f
    }

    private fun phase(phase: SiriPhase) = _state.update { it.copy(phase = phase) }

    private fun line(text: String, activity: Boolean = false, user: Boolean = false) {
        _state.update { it.copy(lines = it.lines + SiriLine(text, activity, user)) }
    }

    private suspend fun log(kind: String, text: String) {
        try {
            container.siriHistory.event(sessionId, SiriDebugEvent(kind, text))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            android.util.Log.w("Siri", "Cannot save debug event", error)
        }
    }

    private suspend fun hear(): String {
        finishRecording = false
        phase(SiriPhase.LISTENING)
        val pauseWhileListening = container.settingsStore.aiTaskPrefs(AiTaskId.SIRI).first().siriPauseMusicWhileListening
        var pauseToken: String? = null
        try {
            val pcm = recordSiri(context, { finishRecording }, { _level.value = it }) {
                if (pauseWhileListening) withContext(Dispatchers.Main.immediate) {
                    val token = UUID.randomUUID().toString()
                    pauseToken = token
                    setMusicPaused(token, true)
                }
            }
            if (pcm.isEmpty()) return ""
            phase(SiriPhase.THINKING)
            try {
                container.siriHistory.recording(sessionId, pcm)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                android.util.Log.w("Siri", "Cannot save recording", error)
            }
            return transcribeSiri(container, pcm)
        } finally {
            pauseToken?.let { token ->
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    setMusicPaused(token, false)
                }
            }
        }
    }

    private suspend fun respond(text: String): Boolean {
        val prefs = container.settingsStore.aiTaskPrefs(AiTaskId.SIRI).first()
        val template = withContext(Dispatchers.IO) {
            context.assets.open("siri_prompt.txt").bufferedReader().use { it.readText() }
        }
        val system = ChatMessage("system", siriPrompt(template, prefs.siriToolHintMode))
        val history = conversation
        history.begin(text)
        val memory = container.settingsStore.siriMemory.first()
        var searches = 0
        var answered = false
        // Bound the number of model responses independently of the individual lookup budget.
        repeat(prefs.maxLibrarySteps + 24) {
            phase(SiriPhase.THINKING)
            val raw = generate(prefs, history.messages(system, memory))
            val response = raw.substringAfterLast("</think>").trim()
            val parsed = parseSiriCommand(response)
            if (parsed == null || (parsed.calls.isEmpty() && !answered)) {
                val error = if (parsed == null) {
                    "Return a single tool call or a calls array of 1–8 calls. Put play_tracks or listen last."
                } else {
                    "Answer the user with display_or_speak before returning done."
                }
                val observation = gson.toJson(mapOf("error" to error))
                log("结果", observation)
                history.retry(error)
                return@repeat
            }
            if (parsed.calls.isEmpty()) {
                saveMemory(parsed)
                return false
            }

            val preamble = parsed.preamble.take(800)
            if (preamble.isNotBlank() && parsed.calls.first().action != "display_or_speak") {
                line(preamble)
                log("显示", preamble)
                if (prefs.siriToolHintMode.shouldAnnounce(parsed.json)) readAloud(preamble, prefs)
            }

            val results = mutableListOf<Map<String, Any>>()
            var listenAgain: Boolean? = null
            for ((index, call) in parsed.calls.withIndex()) {
                currentCoroutineContext().ensureActive()
                val (name, args, showHint) = call
                log("工具", "$name $args")
                val result: Map<String, Any?> = try {
                    when (name) {
                        "search", "album_entries", "composition_tracks" -> {
                            check(searches < prefs.maxLibrarySteps) { "Lookup budget exhausted. Answer using your observations." }
                            searches++
                            lookup(name, args, showHint)
                        }
                        "get_now_playing" -> nowPlaying()
                        "display_or_speak" -> {
                            val reply = parseSiriReply(args)
                            line(reply.text)
                            answered = true
                            if (index == parsed.calls.lastIndex) {
                                // The text is already visible even if the user dismisses Siri during speech.
                                saveMemory(parsed)
                                listenAgain = false
                            }
                            if (reply.speak) readAloud(reply.text, prefs)
                            mapOf("shown" to true)
                        }
                        "listen" -> {
                            check(answered) { "Ask the user a question before listening." }
                            saveMemory(parsed)
                            listenAgain = true
                            mapOf("listening" to true)
                        }
                        "play_tracks", "listen_queue" -> {
                            val currentLibrary = requireNotNull(library) { "Look up music first." }
                            val (songs, tail) = withContext(Dispatchers.Default) {
                                currentLibrary.withPlayableMusic {
                                    val selected = selection(args)
                                    selected to continuation(selected.last())
                                }
                            }
                            val queued = name == "listen_queue"
                            check(playback(songs, tail, queued)) { "音乐播放器暂不可用。" }
                            line(if (queued) "已加入队列：${songs.first().title}" else "正在播放：${songs.first().title}")
                            val output = currentLibrary.selectionResult(songs)
                            if (queued) answered = true
                            if (index == parsed.calls.lastIndex) {
                                saveMemory(parsed)
                                listenAgain = false
                            }
                            mapOf("entries" to output)
                        }
                        else -> error("Unknown action. Use a listed tool.")
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    mapOf("error" to (error.message ?: "Tool failed."))
                }
                log("结果", gson.toJson(result))
                results += mapOf("action" to name, "result" to result)
                if ("error" in result) {
                    for (skipped in parsed.calls.drop(index + 1)) {
                        results += mapOf("action" to skipped.action, "skipped" to true)
                    }
                    break
                }
            }
            history.record(parsed, results)
            listenAgain?.let { return it }
        }
        line("这次请求未完成。可以换一种说法再试。")
        return false
    }

    private suspend fun saveMemory(command: SiriCommand) {
        val text = command.memory ?: return
        try {
            withContext(NonCancellable) { container.settingsStore.setSiriMemory(text) }
        } catch (error: java.io.IOException) {
            // A storage failure must never cause the model to replay a successful action.
            log("记忆", error.message.orEmpty())
        }
    }

    private suspend fun lookup(
        name: String, args: JsonObject, showHint: Boolean,
    ): Map<String, Any?> {
        val current = library ?: SiriLibrary.load(container).also { library = it }
        val result = withContext(Dispatchers.Default) {
            current.withPlayableMusic {
                when (name) {
                    "search" -> search(args)
                    "album_entries" -> albumEntries(args)
                    else -> compositionTracks(args)
                }
            }
        }
        if (showHint) {
            val label = when (name) {
                "search" -> "搜索了“${args.get("query")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()}”"
                "album_entries" -> "浏览了专辑“${current.albumName(args)}”"
                else -> "查看了作品的乐章"
            }
            line(label, activity = true)
        }
        return result
    }

    private suspend fun readAloud(text: String, prefs: AiTaskPrefs) {
        phase(SiriPhase.SPEAKING)
        try {
            playSiriSpeech(container.ttsWorker.synthSiri(text, prefs.siriVoice, prefs.siriRate))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            line("内置语音播放失败", activity = true)
            log("语音", error.message.orEmpty())
        } finally {
            if (_state.value.visible) phase(SiriPhase.THINKING)
        }
    }

    private suspend fun generate(task: AiTaskPrefs, messages: List<ChatMessage>): String {
        val modelPrefs = container.settingsStore.multimodalPrefs.first()
        val spec = container.llmModels.pickUsable(modelPrefs.modelId).takeIf { task.localEnabled }
        val online = task.resolveOnline(container.settingsStore.onlineLlmConfigs.first()).takeIf { task.onlineEnabled }
        val context = currentCoroutineContext()
        suspend fun local(): String {
            val model = requireNotNull(spec)
            val tokens = container.settingsStore.localLlmContextTokens.first()[model.id] ?: modelPrefs.contextTokens
            return container.llmClient.generate(
                spec = model,
                prefs = LlmGenerationPrefs(maxOutputTokens = task.maxTokens, contextTokens = tokens,
                    temperature = task.temperature, useGpu = modelPrefs.useGpu),
                messages = messages,
                onToken = { context.ensureActive() },
            )
        }
        suspend fun remote(): String {
            val config = requireNotNull(online)
            val output = StringBuilder()
            container.onlineLlm.chatStream(config.endpoint, config.apiKey, config.model, messages,
                task.maxTokens, task.temperature) {
                context.ensureActive()
                output.append(it)
                true
            }
            return output.toString()
        }
        suspend fun fallback(first: suspend () -> String, second: suspend () -> String) = try {
            first()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            second()
        }
        return when {
            spec != null && online != null -> if (task.preferOnline) fallback(::remote, ::local) else fallback(::local, ::remote)
            spec != null -> local()
            online != null -> remote()
            else -> error("请先在「AI智能 → Siri」启用可用的本地或在线大模型。")
        }
    }
}
