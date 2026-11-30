package com.aurora.music.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aurora.music.data.llm.TranslationLineView
import com.aurora.music.data.llm.TranslationSliceInfo
import com.aurora.music.data.llm.TranslationSliceState
import com.aurora.music.data.llm.TranslationStatus
import com.aurora.music.data.llm.TranslationUiState
import com.aurora.music.ui.ios5.Ios5Sans
import com.aurora.music.ui.ios5.Ios5SmallButton
import kotlin.math.roundToInt

/**
 * 播放页翻译遮罩：盖住封面区。
 *
 * - 「直接听音频」模式：显示当前翻译块，字号按可用宽高向下收缩，流式增长。
 * - 「读取字幕文字」模式：显示上一句 / 当前句 / 下一句，当前句还没有译文时先显示原文。
 */
@Composable
fun AudiobookTranslationOverlay(
    state: TranslationUiState,
    modelTitle: String,
    hasModel: Boolean,
    hasAsr: Boolean,
    unavailableReason: String = "",
    asrError: String = "",
    /** 调试信息：显示模型状态和当前 / 下一段切片（设置里开关控制）。 */
    debug: Boolean = false,
    /** 行模式当前句自动放大字体的上限（100–300%）。 */
    autoFontScale: Int = 200,
    onOpenSettings: () -> Unit,
    onOpenSubtitleSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.8f)),
    ) {
        Column(
            Modifier.fillMaxSize().padding(start = 18.dp, end = 18.dp, top = 14.dp, bottom = 26.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                when {
                    unavailableReason.isNotBlank() -> HintText(unavailableReason)
                    !hasModel -> MissingLlmHint(onOpenSettings, state.lineMode)
                    !hasAsr -> MissingAsrHint(onOpenSubtitleSettings, state.lineMode)
                    asrError.isNotBlank() -> {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            HintText(asrError, color = Color(0xFFFF8A80))
                            Spacer(Modifier.height(10.dp))
                            Ios5SmallButton(text = "打开字幕设置", onClick = onOpenSubtitleSettings)
                        }
                    }
                    state.status == TranslationStatus.ERROR && !state.lineMode -> {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            HintText(
                                state.message.ifBlank { "翻译失败" },
                                color = Color(0xFFFF8A80),
                            )
                            Spacer(Modifier.height(10.dp))
                            Ios5SmallButton(text = "打开翻译设置", onClick = onOpenSettings)
                        }
                    }
                    state.lineMode -> LineTranslationView(
                        state,
                        error = if (state.status == TranslationStatus.ERROR) {
                            state.message.ifBlank { "翻译失败" }
                        } else {
                            ""
                        },
                        autoFontScale = autoFontScale,
                    )
                    state.status == TranslationStatus.WAITING -> {
                        LoadingBlock(state.message.ifBlank { "正在准备字幕…" })
                    }
                    state.status == TranslationStatus.LOADING -> {
                        LoadingBlock(state.message.ifBlank { "正在加载模型…" })
                    }
                    state.status == TranslationStatus.GENERATING && state.blockText.isBlank() -> {
                        LoadingBlock(state.message.ifBlank { "正在听这一段…" })
                    }
                    state.blockText.isNotBlank() -> AutoSizeTranslation(state.blockText)
                    else -> LoadingBlock("正在准备翻译…")
                }
            }
        }

        val status = when {
            unavailableReason.isNotBlank() -> "无法翻译"
            !hasModel -> if (state.lineMode) "翻译模型未配置" else "多模态模型未下载"
            !hasAsr -> "字幕模型未下载"
            asrError.isNotBlank() -> "字幕生成失败"
            state.status == TranslationStatus.LOADING ->
                state.message.ifBlank { "$modelTitle · 准备中…" }
            // 行模式：当前句已有译文但还在翻后面的行，就是「提前翻译」。
            state.lineMode && state.preTranslating && state.current.translated ->
                "$modelTitle · 正在提前翻译 ${state.batchLines} 条"
            state.lineMode && state.preTranslating ->
                "$modelTitle · 正在翻译 ${state.batchLines} 条"
            state.status == TranslationStatus.GENERATING -> "$modelTitle · 翻译中…"
            state.status == TranslationStatus.READY -> "$modelTitle · 已翻译"
            else -> "$modelTitle"
        }
        if (debug) {
            // 调试信息（设置 → AI智能 → 有声书翻译 → 调试信息）：
            // 音频模式显示当前段 / 下一段；行模式显示「后续/目标」（低于目标立刻翻一批）、
            // 「已译/ASR 产出」和待翻行数。
            Column(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                DebugLine(status)
                if (state.lineMode) {
                    DebugLine(lineDebug(state))
                    DebugLine(lineDebug2(state))
                    DebugLine(lineDebug3(state))
                } else {
                    DebugLine(sliceLine("当前", state.currentSlice))
                    DebugLine(sliceLine("下一段", state.nextSlice))
                }
            }
        }
    }
}

/**
 * 行模式：上一句 / 当前句 / 下一句；没译到的行先显示原文（颜色更淡）。
 *
 * 开启自动增大字体后，上下各 20% 留给上一句 / 下一句，中间 60% 给当前句，
 * 并在中间区域里二分查找能放下的最大字号（上限 300%）。
 */
@Composable
private fun LineTranslationView(state: TranslationUiState, error: String, autoFontScale: Int) {
    if (state.previous.text.isBlank() && state.current.text.isBlank() && state.next.text.isBlank()) {
        LoadingBlock(state.message.ifBlank { "正在准备字幕…" })
        return
    }
    if (autoFontScale <= 100) {
        // 没开自动增大字体：保持原来的紧凑居中布局。
        Column(
            Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            TranslationLineText(state.previous, current = false)
            Spacer(Modifier.height(10.dp))
            TranslationLineText(state.current, current = true)
            Spacer(Modifier.height(10.dp))
            TranslationLineText(state.next, current = false)
            if (error.isNotBlank()) {
                Spacer(Modifier.height(12.dp))
                Text(
                    error,
                    color = Color(0xFFFF8A80),
                    fontSize = 12.sp,
                    fontFamily = Ios5Sans,
                    textAlign = TextAlign.Center,
                )
            }
        }
        return
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val bandHeight = maxHeight * 0.2f
        Column(
            Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                Modifier.fillMaxWidth().height(bandHeight),
                contentAlignment = Alignment.Center,
            ) {
                TranslationLineText(state.previous, current = false)
            }
            Box(
                Modifier.fillMaxWidth().weight(1f),
                contentAlignment = Alignment.Center,
            ) {
                AutoSizeLineText(state.current.text, maxScalePercent = autoFontScale)
                if (error.isNotBlank()) {
                    Text(
                        error,
                        color = Color(0xFFFF8A80),
                        fontSize = 12.sp,
                        fontFamily = Ios5Sans,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                    )
                }
            }
            Box(
                Modifier.fillMaxWidth().height(bandHeight),
                contentAlignment = Alignment.Center,
            ) {
                TranslationLineText(state.next, current = false)
            }
        }
    }
}

/** 当前句自动放大：在可用宽高内取能完整放下的最大字号，上限 [maxScalePercent]% × 22sp。 */
@Composable
private fun AutoSizeLineText(text: String, maxScalePercent: Int) {
    if (text.isBlank()) return
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val measurer = rememberTextMeasurer()
        val density = LocalDensity.current
        val widthPx = constraints.maxWidth
        val heightPx = constraints.maxHeight
        val maxSize = (22 * (maxScalePercent.coerceIn(100, 300) / 100f)).roundToInt()
        val base = TextStyle(
            color = Color.White,
            fontFamily = Ios5Sans,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
        val size = remember(text, widthPx, heightPx, maxSize) {
            if (widthPx <= 0 || heightPx <= 0) return@remember 22
            var best = 8
            var lo = 8
            var hi = maxSize
            while (lo <= hi) {
                val mid = (lo + hi) / 2
                val result = measurer.measure(
                    AnnotatedString(text),
                    style = base.copy(
                        fontSize = mid.sp,
                        lineHeight = (mid * 1.3f).sp,
                    ),
                    constraints = Constraints(maxWidth = widthPx),
                )
                if (result.size.height <= heightPx) {
                    best = mid
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
            best
        }
        val maxLines = remember(size, heightPx, density) {
            val lineHeightPx = with(density) { (size * 1.3f).sp.toPx() }.coerceAtLeast(1f)
            (heightPx / lineHeightPx).toInt().coerceAtLeast(1)
        }
        Text(
            text = text,
            color = Color.White,
            fontFamily = Ios5Sans,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            fontSize = size.sp,
            lineHeight = (size * 1.3f).sp,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun TranslationLineText(line: TranslationLineView, current: Boolean) {
    if (line.text.isBlank()) return
    val alpha = when {
        current && line.translated -> 1f
        current -> 0.72f
        line.translated -> 0.55f
        else -> 0.4f
    }
    Text(
        line.text,
        color = Color.White.copy(alpha = alpha),
        fontFamily = Ios5Sans,
        fontWeight = if (current) FontWeight.Bold else FontWeight.Normal,
        textAlign = TextAlign.Center,
        fontSize = if (current) 22.sp else 14.sp,
        lineHeight = if (current) 29.sp else 19.sp,
        maxLines = if (current) 4 else 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun DebugLine(text: String) {
    Text(
        text,
        color = Color.White.copy(alpha = 0.35f),
        fontSize = 10.sp,
        fontFamily = Ios5Sans,
        textAlign = TextAlign.Center,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth(),
    )
}

private fun sliceLine(label: String, slice: TranslationSliceInfo?): String {
    if (slice == null) return "$label —"
    return "$label ${clock(slice.start)}–${clock(slice.end)} · ${sliceStateLabel(slice.state)}"
}

private fun lineDebug(s: TranslationUiState): String = buildString {
    // 后续/目标：这一个数低于目标就会立刻再翻一批。
    append("后续 ${s.aheadLines}/${s.lineLimit}")
    append(" · 已译 ${s.translatedLines}/${s.totalLines}")
    append(" · 待翻 ${s.pendingLines}")
}

private fun lineDebug2(s: TranslationUiState): String = buildString {
    append("位置 ${clock(s.positionSec)} · 首行 ${clock(s.firstLineSec)} · ASR ${clock(s.asrFrontierSec)}")
}

/** 本批吞吐：模型生成阶段实时刷新的 tok/s（延迟到界面约 250ms）。 */
private fun lineDebug3(s: TranslationUiState): String = buildString {
    append(String.format(java.util.Locale.US, "%.1f tok/s", s.tokensPerSec))
    append(" · ${s.batchTokens} tok · 批 ${s.batchLines}")
    if (s.waitReason.isNotBlank()) append(" · ${s.waitReason}")
}

/** 章节内秒数 → m:ss。 */
private fun clock(sec: Double): String {
    val s = sec.toInt().coerceAtLeast(0)
    return "${s / 60}:${(s % 60).toString().padStart(2, '0')}"
}

private fun sliceStateLabel(state: TranslationSliceState): String = when (state) {
    TranslationSliceState.PENDING -> "待翻译"
    TranslationSliceState.PREPARING -> "准备中"
    TranslationSliceState.GENERATING -> "翻译中"
    TranslationSliceState.DONE -> "完成"
    TranslationSliceState.FAILED -> "失败"
    TranslationSliceState.SKIPPED -> "已跳过"
}

@Composable
private fun AutoSizeTranslation(text: String) {
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val measurer = rememberTextMeasurer()
        val density = LocalDensity.current
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val base = TextStyle(
            color = Color.White,
            fontFamily = Ios5Sans,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
        val size = remember(text, width, height) {
            if (width <= 0 || height <= 0) return@remember 16
            var best = 8
            var lo = 8
            var hi = 30
            while (lo <= hi) {
                val mid = (lo + hi) / 2
                val result = measurer.measure(
                    AnnotatedString(text),
                    style = base.copy(
                        fontSize = mid.sp,
                        lineHeight = (mid * 1.3f).sp,
                    ),
                    constraints = Constraints(maxWidth = width),
                )
                if (result.size.height <= height) {
                    best = mid
                    lo = mid + 1
                } else {
                    hi = mid - 1
                }
            }
            best
        }
        val maxLines = remember(size, height) {
            val lineHeightPx = with(density) { (size * 1.3f).sp.toPx() }.coerceAtLeast(1f)
            (height / lineHeightPx).toInt().coerceAtLeast(1)
        }
        Text(
            text = text,
            color = Color.White,
            fontFamily = Ios5Sans,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
            fontSize = size.sp,
            lineHeight = (size * 1.3f).sp,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun LoadingBlock(text: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        CircularProgressIndicator(
            color = Color.White,
            strokeWidth = 2.dp,
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text,
            color = Color.White.copy(alpha = 0.8f),
            fontSize = 13.sp,
            fontFamily = Ios5Sans,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun HintText(text: String, color: Color = Color.White.copy(alpha = 0.85f)) {
    Text(
        text,
        color = color,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontFamily = Ios5Sans,
        textAlign = TextAlign.Center,
    )
}

@Composable
private fun MissingLlmHint(onOpenSettings: () -> Unit, lineMode: Boolean) {
    Text(
        "还没有下载翻译模型",
        color = Color.White,
        fontSize = 15.sp,
        fontWeight = FontWeight.Bold,
        fontFamily = Ios5Sans,
        textAlign = TextAlign.Center,
    )
    Spacer(Modifier.height(6.dp))
    HintText(
        if (lineMode) {
            "去设置里下载 Gemma 4 E2B / E4B，或配置一条支持文字对话的在线模型；文字翻译只发送字幕文本。"
        } else {
            "去设置里下载 Gemma 4 E2B / E4B（2.6–3.7 GB），下载后本机推理、不上传音频。"
        },
    )
    Spacer(Modifier.height(12.dp))
    Ios5SmallButton(text = "去下载模型", onClick = onOpenSettings)
    Spacer(Modifier.height(4.dp))
}

@Composable
private fun MissingAsrHint(onOpenSubtitleSettings: () -> Unit, lineMode: Boolean) {
    Text(
        "翻译需要字幕模型来切句",
        color = Color.White,
        fontSize = 15.sp,
        fontWeight = FontWeight.Bold,
        fontFamily = Ios5Sans,
        textAlign = TextAlign.Center,
    )
    Spacer(Modifier.height(6.dp))
    HintText(
        if (lineMode) {
            "先用离线字幕模型把章节转写成句子，再把文字交给大模型翻译。"
        } else {
            "先用离线字幕模型把章节切成句子，再把每段语音交给多模态模型翻译。"
        },
    )
    Spacer(Modifier.height(12.dp))
    Ios5SmallButton(text = "去下载字幕模型", onClick = onOpenSubtitleSettings)
    Spacer(Modifier.height(4.dp))
}
