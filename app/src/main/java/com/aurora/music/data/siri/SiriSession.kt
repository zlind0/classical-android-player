package com.aurora.music.data.siri

import android.content.Context
import com.aurora.music.data.AiTaskId
import com.aurora.music.data.AiTaskPrefs
import com.aurora.music.data.AppContainer
import com.aurora.music.data.SiriListeningMode
import com.aurora.music.data.llm.LlmGenerationPrefs
import com.aurora.music.data.remote.ChatMessage
import com.aurora.music.model.Song
import com.google.gson.Gson
import com.google.gson.JsonObject
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class SiriPhase { READY, LISTENING, THINKING, SPEAKING }
internal data class SiriLine(val text: String, val activity: Boolean = false, val user: Boolean = false)
internal data class SiriState(
    val visible: Boolean = false,
    val phase: SiriPhase = SiriPhase.READY,
    val listening: Boolean = false,
    val holdMode: Boolean = false,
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
    private val libraryCache = SiriLibrary.Cache(container)
    private var library: SiriLibrary? = null
    private var conversation = SiriConversation()
    private sealed interface Event {
        data class Audio(val frame: SiriFrame, val capture: Int) : Event
        data class Text(val version: SiriRevision, val value: String) : Event
        data class Done(val version: SiriRevision, val again: Boolean) : Event
        object Press : Event
        object Release : Event
        object Tap : Event
    }

    private var events = Channel<Event>(Channel.UNLIMITED)
    private var recognizer = SiriRecognizer(container)
    private val speaker = SiriSpeaker { container.siriDucking.value = it }

    fun hold(pressed: Boolean) {
        // On the opening press the preference may still be loading. Queue both
        // edges in order and let runTurns apply the resolved listening mode.
        if (!_state.value.visible) return
        if (pressed && job?.isActive != true) activate()
        events.trySend(if (pressed) Event.Press else Event.Release)
    }

    fun activate() {
        if (job?.isActive == true) {
            events.trySend(Event.Tap)
            return
        }
        if (!_state.value.visible) {
            scope.launch(Dispatchers.Default) {
                try {
                    libraryCache.warmUp()
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    // A real lookup retries and reports any load failure.
                }
            }
            sessionId = UUID.randomUUID().toString()
            library = null
            _state.value = SiriState(visible = true)
        }
        val activeSession = sessionId
        val inbox = Channel<Event>(Channel.UNLIMITED)
        events = inbox
        val asr = recognizer
        val previous = job
        phase(SiriPhase.READY)
        job = scope.launch {
            val token = UUID.randomUUID().toString()
            var musicPaused = false
            fun pauseMusic(value: Boolean) {
                if (value == musicPaused) return
                musicPaused = value
                setMusicPaused(token, value)
            }
            try {
                previous?.join()
                val prefs = container.settingsStore.aiTaskPrefs(AiTaskId.SIRI).first()
                _state.update { it.copy(holdMode = prefs.siriListeningMode == SiriListeningMode.HOLD) }
                val vad = container.asrModels.ensureVadModel()
                coroutineScope {
                    val ready = async { asr.prepare(vad) }
                    runTurns(inbox, asr, ready, vad, prefs, ::pauseMusic)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (sessionId == activeSession) line(error.message ?: "Siri 请求失败，请重试。")
            } finally {
                inbox.cancel()
                pauseMusic(false)
                if (_state.value.visible && sessionId == activeSession) {
                    _level.value = 0f
                    _state.update { it.copy(phase = SiriPhase.READY, listening = false) }
                }
            }
        }
    }

    // Only this main-thread loop advances the input revision. Workers return tagged results.
    private suspend fun runTurns(
        inbox: Channel<Event>, asr: SiriRecognizer, ready: Deferred<Unit>,
        vad: File, prefs: AiTaskPrefs, pauseMusic: (Boolean) -> Unit,
    ) = coroutineScope {
        val hold = prefs.siriListeningMode == SiriListeningMode.HOLD
        // Ignore frames queued before a release or a manual restart.
        var capture = 0
        val recorderLock = Mutex()
        var mic: Job? = null
        var recording = false
        fun record(enabled: Boolean) {
            if (recording == enabled) return
            recording = enabled
            val id = ++capture
            mic?.cancel()
            if (enabled) {
                mic = launch {
                    recorderLock.withLock {
                        captureSiri(context, if (hold) null else vad) { inbox.send(Event.Audio(it, id)) }
                    }
                }
            } else {
                _level.value = 0f
                _state.update { it.copy(listening = false) }
            }
        }
        record(!hold)
        val endpoint = SiriEndpoint()
        val ring = ArrayDeque<ShortArray>()
        val audio = ShortArray(16000 * 60)
        var size = 0
        var silence = 0
        var version = SiriRevision()
        var work: Job? = null
        var text: String? = null
        var pending = ""
        // A submitted clip can still be decoding when the user taps to add more.
        var prefix: Deferred<String>? = null
        var decoding: Deferred<String>? = null
        var responding = false
        var forced = false

        fun reset() {
            version = version.invalidate()
            work?.cancel()
            decoding?.cancel()
            decoding = null
            speaker.stop()
            work = null
            text = null
            forced = false
            responding = false
            silence = 0
            size = 0
            pauseMusic(false)
            phase(if (hold && !recording) SiriPhase.READY else SiriPhase.LISTENING)
        }

        fun append(samples: ShortArray) {
            val count = minOf(samples.size, audio.size - size)
            samples.copyInto(audio, size, 0, count)
            size += count
        }

        val activeId = sessionId
        while (true) {
            when (val event = inbox.receive()) {
                Event.Press -> {
                    if (!hold || recording) continue
                    record(true)
                    reset()
                    pauseMusic(prefs.siriPauseMusicWhileListening)
                    ring.clear()
                    continue
                }
                Event.Release -> {
                    if (!hold || !recording) continue
                    record(false)
                    pauseMusic(false)
                    if (size == 0) {
                        reset()
                        continue
                    }
                    forced = true
                }
                Event.Tap -> {
                    if (hold) continue
                    record(true)
                    if (responding || forced) {
                        if (!responding) {
                            // Keep the decode, but discard its old submission event.
                            prefix = decoding
                            decoding = null
                        }
                        reset()
                        ring.clear()
                        continue
                    }
                    if (size == 0) ring.forEach(::append)
                    forced = true
                }
                is Event.Done -> {
                    if (event.version != version) continue
                    if (!event.again && !hold) {
                        break
                    }
                    record(!hold)
                    pending = ""
                    reset()
                    ring.clear()
                    continue
                }
                is Event.Text -> {
                    if (event.version != version) continue
                    text = event.value
                    if (event.value.isNotBlank()) {
                        val request = listOf(pending, event.value).filter { it.isNotBlank() }.joinToString("，")
                        val gate = version.confirmed
                        val revision = version
                        work = launch {
                            val again = try {
                                respond(request, gate)
                            } catch (error: Exception) {
                                currentCoroutineContext().ensureActive()
                                gate.await()
                                line(error.message ?: "Siri 请求失败，请重试。")
                                false
                            }
                            inbox.send(Event.Done(revision, again))
                        }
                    }
                }
                is Event.Audio -> {
                    if (event.capture != capture) continue
                    val frame = event.frame
                    if (!_state.value.listening) {
                        _state.update { it.copy(listening = true, phase = SiriPhase.LISTENING) }
                    }
                    _level.value = frame.level
                    if (hold) {
                        append(frame.samples)
                        if (size < audio.size) continue
                    } else {
                        if (ring.size == 20) ring.removeFirst()
                        ring.addLast(frame.samples)
                        if (frame.voice) {
                            if (prefs.siriPauseMusicWhileListening) pauseMusic(true)
                            if (size > 0 && silence >= 320) {
                                endpoint.resumedAfter(silence)
                                version = version.invalidate()
                                work?.cancel()
                                decoding?.cancel()
                                decoding = null
                                work = null
                                text = null
                            }
                            silence = 0
                            if (size == 0) ring.forEach(::append) else append(frame.samples)
                        } else {
                            silence = (silence + 32).coerceAtMost(8000)
                            if (size > 0) append(frame.samples)
                            else if (silence >= 8000) {
                                line("没有听清。点麦克风再说一次。")
                                break
                            }
                        }
                    }
                    if (size == audio.size) forced = true
                }
            }
            if (responding) continue
            if (forced) {
                pauseMusic(false)
                record(false)
                phase(SiriPhase.THINKING)
            }
            if (size == 0 && forced) break
            if (size == 0 || (!forced && silence < 320)) continue
            if (work == null) {
                val revision = version
                val clip = audio.copyOf(size)
                val previous = prefix
                val result = async {
                    ready.await()
                    val first = previous?.await().orEmpty()
                    val next = asr.decode(clip)
                    listOf(first, next).filter { it.isNotBlank() }.joinToString("，")
                }
                decoding = result
                work = launch { inbox.send(Event.Text(revision, result.await())) }
            }
            val words = text ?: continue
            if (!forced && silence < endpoint.waitMs(words)) continue
            pauseMusic(false)
            if (words.isBlank()) {
                if (hold) {
                    reset()
                    ring.clear()
                    continue
                }
                line("没有听清。点麦克风再说一次。")
                break
            }
            record(false)
            prefix = null
            decoding = null
            responding = true
            pending = listOf(pending, words).filter { it.isNotBlank() }.joinToString("，")
            phase(SiriPhase.THINKING)
            line(words, user = true)
            val clip = audio.copyOf(size)
            launch(Dispatchers.IO) {
                try {
                    val buffer = java.nio.ByteBuffer.allocate(clip.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    buffer.asShortBuffer().put(clip)
                    container.siriHistory.recording(activeId, buffer.array())
                    container.siriHistory.event(activeId, SiriDebugEvent("用户", words))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w("Siri", "Cannot save recording", e)
                }
            }
            version.confirmed.complete(Unit)
        }
        decoding?.cancel()
        prefix?.cancel()
        record(false)
    }

    fun close() {
        job?.cancel()
        speaker.stop()
        val old = recognizer
        recognizer = SiriRecognizer(container)
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) { old.close() }
        }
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

    private suspend fun respond(text: String, confirmation: Deferred<Unit>): Boolean {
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
            val raw = try {
                generate(prefs, history.messages(system, memory), confirmation)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                confirmation.await()
                throw e
            }
            confirmation.await()
            currentCoroutineContext().ensureActive()
            phase(SiriPhase.THINKING)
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
                            if (reply.speak) {
                                try {
                                    readAloud(reply.text, prefs)
                                } catch (e: CancellationException) {
                                    // Preserve the options already shown for follow-ups like “就第二个”.
                                    val partial = results + mapOf("action" to name, "result" to mapOf("shown" to true)) +
                                        parsed.calls.drop(index + 1).map { mapOf("action" to it.action, "skipped" to true) }
                                    history.record(parsed, partial)
                                    throw e
                                }
                            }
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
                            currentCoroutineContext().ensureActive()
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
            currentCoroutineContext().ensureActive()
            container.settingsStore.setSiriMemory(text)
        } catch (error: java.io.IOException) {
            // A storage failure must never cause the model to replay a successful action.
            log("记忆", error.message.orEmpty())
        }
    }

    private suspend fun lookup(
        name: String, args: JsonObject, showHint: Boolean,
    ): Map<String, Any?> {
        val current = library ?: libraryCache.load().also { library = it }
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
            speaker.play(duckMusic = prefs.siriDuckMusicWhileSpeaking) { write ->
                container.ttsWorker.streamSiri(text, prefs.siriVoice, prefs.siriRate, write)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            line("内置语音播放失败", activity = true)
            log("语音", error.message.orEmpty())
        } finally {
            if (currentCoroutineContext()[Job]?.isActive == true && _state.value.visible) phase(SiriPhase.THINKING)
        }
    }

    private suspend fun generate(task: AiTaskPrefs, messages: List<ChatMessage>, confirmation: Deferred<Unit>): String {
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
            confirmation.await()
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
