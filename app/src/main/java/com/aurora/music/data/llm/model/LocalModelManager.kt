package com.aurora.music.data.llm.model

import com.aurora.music.data.llm.LlmDownloadSources
import com.aurora.music.data.llm.LlmModelCatalog
import com.aurora.music.data.llm.LlmModelStore
import com.aurora.music.data.subtitle.AsrModelCatalog
import com.aurora.music.data.subtitle.AsrModelStore
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/**
 * 生成模型与语音识别模型的统一门面。
 *
 * 这次只统一「模型管理界面」需要的数据和操作，底层仍然复用
 * [LlmModelStore] / [AsrModelStore]：下载、续传、删除、存储目录都不变。
 * 以后合并 Store 或接入新的本地引擎时，只改这里，不动界面。
 */
class LocalModelManager(
    private val llmModels: LlmModelStore,
    private val asrModels: AsrModelStore,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val refreshTick = MutableStateFlow(0)

    val items: StateFlow<List<LocalModelItem>> = combine(
        llmModels.states,
        asrModels.states,
        refreshTick,
    ) { llmStates, asrStates, _ ->
        buildItems(llmStates, asrStates)
    }.stateIn(
        scope = scope,
        started = SharingStarted.Eagerly,
        initialValue = buildItems(emptyMap(), emptyMap()),
    )

    /** 目录迁移、外部删除等 Store 状态没有覆盖到的变化，手动触发一次重算。 */
    fun refresh() {
        refreshTick.value++
    }

    fun stateOf(key: String): LocalModelState =
        items.value.firstOrNull { it.key == key }?.state ?: LocalModelState.NotInstalled

    fun startDownload(key: String, sourceId: String) {
        val item = items.value.firstOrNull { it.key == key } ?: return
        when (item.task) {
            LocalModelTask.GENERATION ->
                LlmModelCatalog.byId(item.rawId)?.let { llmModels.startDownload(it, sourceId) }

            LocalModelTask.SPEECH_TO_TEXT ->
                AsrModelCatalog.byId(item.rawId)?.let { asrModels.startDownload(it, sourceId) }
        }
    }

    fun cancel(key: String) {
        val item = items.value.firstOrNull { it.key == key } ?: return
        when (item.task) {
            LocalModelTask.GENERATION -> llmModels.cancel()
            LocalModelTask.SPEECH_TO_TEXT -> asrModels.cancel()
        }
    }

    suspend fun delete(key: String) {
        val item = items.value.firstOrNull { it.key == key } ?: return
        when (item.task) {
            LocalModelTask.GENERATION ->
                LlmModelCatalog.byId(item.rawId)?.let { llmModels.delete(it) }

            LocalModelTask.SPEECH_TO_TEXT ->
                AsrModelCatalog.byId(item.rawId)?.let { asrModels.delete(it) }
        }
        refresh()
    }

    fun installedBytes(): Long =
        items.value.filter { it.state is LocalModelState.Installed }.sumOf { it.installedBytes }

    /** 任务当前可用模型：优先用户选的，其次第一个已安装的。 */
    fun pickUsable(task: LocalModelTask, preferredId: String): LocalModelItem? {
        val candidates = items.value.filter { it.task == task }
        return candidates.firstOrNull { it.rawId == preferredId && it.state is LocalModelState.Installed }
            ?: candidates.firstOrNull { it.state is LocalModelState.Installed }
    }

    private fun buildItems(
        llmStates: Map<String, LlmModelStore.ModelState>,
        asrStates: Map<String, AsrModelStore.ModelState>,
    ): List<LocalModelItem> {
        val generation = LlmModelCatalog.all.map { spec ->
            val installed = llmModels.isInstalled(spec)
            val state = llmStates[spec.id]?.toLocalState()
                ?: if (installed) LocalModelState.Installed else LocalModelState.NotInstalled
            LocalModelItem(
                key = generationKey(spec.id),
                rawId = spec.id,
                task = LocalModelTask.GENERATION,
                title = spec.title,
                subtitle = "${spec.sizeGb} · ${spec.minRamGb} GB 内存起步",
                note = spec.note,
                sizeBytes = spec.bytes,
                installedBytes = if (installed) llmModels.modelFile(spec).length() else 0L,
                badges = listOf("文字", "音频"),
                state = state,
                sources = LlmDownloadSources.all.map { LocalDownloadSource(it.id, it.label) },
            )
        }

        val asr = AsrModelCatalog.all.map { spec ->
            val installed = asrModels.isInstalled(spec)
            val state = asrStates[spec.id]?.toLocalState()
                ?: if (installed) LocalModelState.Installed else LocalModelState.NotInstalled
            LocalModelItem(
                key = speechKey(spec.id),
                rawId = spec.id,
                task = LocalModelTask.SPEECH_TO_TEXT,
                title = spec.title,
                subtitle = "${spec.sizeMb} MB · ${spec.languages}",
                note = spec.note,
                sizeBytes = spec.totalBytes,
                installedBytes = if (installed) {
                    spec.files.sumOf { File(asrModels.modelDir(spec), it.name).length() }
                } else {
                    0L
                },
                badges = listOf("语音 → 文字"),
                state = state,
                sources = AsrModelStore.SOURCES.map { LocalDownloadSource(it.id, it.label) },
            )
        }

        return generation + asr
    }

    private fun LlmModelStore.ModelState.toLocalState(): LocalModelState = when (this) {
        is LlmModelStore.ModelState.Downloading -> LocalModelState.Downloading(doneBytes, totalBytes)
        is LlmModelStore.ModelState.Installed -> LocalModelState.Installed
        is LlmModelStore.ModelState.Failed -> LocalModelState.Failed(message)
        LlmModelStore.ModelState.NotInstalled -> LocalModelState.NotInstalled
    }

    private fun AsrModelStore.ModelState.toLocalState(): LocalModelState = when (this) {
        is AsrModelStore.ModelState.Downloading -> LocalModelState.Downloading(doneBytes, totalBytes)
        is AsrModelStore.ModelState.Installed -> LocalModelState.Installed
        is AsrModelStore.ModelState.Failed -> LocalModelState.Failed(message)
        AsrModelStore.ModelState.NotInstalled -> LocalModelState.NotInstalled
    }

    private companion object {
        fun generationKey(id: String) = "gen:$id"
        fun speechKey(id: String) = "asr:$id"
    }
}
